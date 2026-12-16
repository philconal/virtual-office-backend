import asyncio
import json
import os
import time
from collections.abc import Callable
from dataclasses import dataclass, field
from pathlib import Path
from typing import Literal

from langchain.chat_models import init_chat_model
from langchain_core.tools import tool
from langgraph.prebuilt import create_react_agent

from agent_runtime import tools as files
from agent_runtime.backend import BackendClient
from agent_runtime.delegate import run_delegate
from agent_runtime.demo import DemoGraph
from agent_runtime.mcp import GITHUB_MCP_URL, github_tools, guarded, model_name

OLLAMA_NUM_PREDICT = 4096  # token đầu ra tối đa mỗi lượt gọi (gồm cả phần suy luận)
WEB_SEARCH = {"type": "web_search_20260318", "name": "web_search", "max_uses": 5}


class ConfigError(Exception):
    pass


@dataclass
class Ctx:
    workspace_root: Path
    client: BackendClient
    execution_id: str
    sleep: Callable = asyncio.sleep
    clock: Callable = time.monotonic
    connections: dict = field(default_factory=dict)


def _file_tools(root: Path):
    @tool
    def list_dir(path: str = ".") -> str:
        """List a folder in the workspace (folders end with /). Paths are relative to the workspace root."""
        return files.list_dir(root, path)

    @tool
    def grep(pattern: str, path: str = ".") -> str:
        """Search workspace files for a Python regex; returns path:line: text."""
        return files.grep(root, pattern, path)

    @tool
    def read_file(path: str) -> str:
        """Read a text file in the workspace."""
        return files.read_file(root, path)

    return {"list_dir": list_dir, "grep": grep, "read_file": read_file}


def _delegate_tool(ctx: Ctx, delegates: list[str]):
    if not delegates:
        raise ConfigError("tool delegate needs other agents in the workspace")

    @tool
    async def delegate(agent_id: Literal[*delegates], task: str) -> str:
        """Give a self-contained sub-task to a teammate and wait for their result."""
        return await run_delegate(ctx, agent_id, task)

    return delegate


def _status_tool(ctx: Ctx):
    @tool
    async def status_overview() -> str:
        """Read the current status of every team (steps, meetings, waits, part counts, alerts, people). JSON."""
        return json.dumps(await ctx.client.status_overview(ctx.execution_id), ensure_ascii=False)

    return status_overview


async def _github(ctx: Ctx, entries: list[dict]) -> list:
    found = []
    for connection in {e["connection"] for e in entries}:
        wanted = {e["name"].removeprefix("github."): e["approval"] for e in entries if e["connection"] == connection}
        secret = ctx.connections.get(connection)
        if not secret:
            raise ConfigError(f"connection {connection} is missing")
        tools = await github_tools(secret["token"], wanted, GITHUB_MCP_URL)
        got = {t.name.removeprefix("github.") for t in tools}
        if wanted.keys() - got:
            raise ConfigError(f"tools not found on the GitHub MCP server: {sorted(wanted.keys() - got)}")
        for t in tools:
            t = t.model_copy(update={"name": model_name(t.name)})
            found.append(guarded(t) if wanted[t.name.removeprefix("github__")] == "ask" else t)
    return found


def _anthropic_key(connections: dict) -> dict:
    if secret := connections.get("anthropic"):
        return {"api_key": secret["token"]}
    if os.environ.get("ALLOW_ENV_ANTHROPIC_KEY") == "true":
        return {}
    raise ConfigError("Workspace chưa có API key Anthropic")


def _model(spec: str, temperature, connections: dict):
    provider, _, name = spec.partition(":")
    extra = {} if temperature is None else {"temperature": temperature}
    if provider == "ollama" and name:
        # Ollama mặc định không giới hạn đầu ra: model suy luận (qwen3) đôi khi lặp tới đầy context, giữ worker ~25 phút
        # mà lease vẫn được gia hạn. Anthropic đã có max_tokens mặc định.
        # ponytail: hằng số chung cho mọi model Ollama, thêm cấu hình theo agent khi có model cần trả lời dài hơn
        return init_chat_model(name, model_provider="ollama", base_url=os.environ.get("OLLAMA_BASE_URL"),
                               num_predict=OLLAMA_NUM_PREDICT, **extra)
    if provider == "anthropic" and name:
        return init_chat_model(name, model_provider="anthropic", **_anthropic_key(connections), **extra)
    raise ConfigError(f"unsupported model {spec}")


async def build_agent(config: dict, ctx: Ctx, checkpointer):
    entries = config.get("tools") or []
    spec, names = config["model"], [t["name"] for t in entries]
    if spec == "demo":
        kind = ("tracker" if "status_overview" in names else "assistant" if "delegate" in names
                else "coding" if "read_file" in names else "research")
        return DemoGraph(kind, ctx)
    model = _model(spec, config.get("temperature"), ctx.connections)
    available = _file_tools(ctx.workspace_root)
    approval = {t["name"]: t.get("approval", "auto") for t in entries}
    chosen = []
    for name in names:
        if name.startswith("github."):
            continue
        if name in available:
            chosen.append(available[name])
        elif name == "web_search":
            if not spec.startswith("anthropic:"):
                raise ConfigError("tool web_search requires an anthropic model")
            if approval[name] == "ask":
                raise ConfigError("tool web_search cannot require approval")
            chosen.append(WEB_SEARCH)
        elif name == "delegate":
            chosen.append(_delegate_tool(ctx, config.get("delegates") or []))
        elif name == "status_overview":
            chosen.append(_status_tool(ctx))
        else:
            raise ConfigError(f"unknown tool {name}")
        if approval[name] == "ask":
            chosen[-1] = guarded(chosen[-1])
    chosen += await _github(ctx, [e for e in entries if e["name"].startswith("github.")])
    return create_react_agent(model, chosen, prompt=config.get("systemPrompt"), checkpointer=checkpointer)
