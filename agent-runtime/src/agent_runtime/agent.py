import asyncio
import os
import time
from collections.abc import Callable
from dataclasses import dataclass
from pathlib import Path
from typing import Literal

from langchain.chat_models import init_chat_model
from langchain_core.tools import tool
from langgraph.prebuilt import create_react_agent

from agent_runtime import tools as files
from agent_runtime.backend import BackendClient
from agent_runtime.delegate import run_delegate
from agent_runtime.demo import DemoGraph

WEB_SEARCH = {"type": "web_search_20260318", "name": "web_search", "max_uses": 5}


class ConfigError(Exception):
    pass


@dataclass
class Ctx:
    workspace_root: Path
    client: BackendClient
    execution_id: str
    depth: int
    sleep: Callable = asyncio.sleep
    clock: Callable = time.monotonic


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


def _tool_names(config: dict) -> list[str]:
    return [t["name"] if isinstance(t, dict) else t for t in config.get("tools") or []]


def _model(spec: str, temperature):
    provider, _, name = spec.partition(":")
    extra = {} if temperature is None else {"temperature": temperature}
    if provider == "ollama" and name:
        return init_chat_model(name, model_provider="ollama", base_url=os.environ.get("OLLAMA_BASE_URL"), **extra)
    if provider == "anthropic" and name:
        return init_chat_model(name, model_provider="anthropic", **extra)
    raise ConfigError(f"unsupported model {spec}")


def build_agent(config: dict, ctx: Ctx, checkpointer):
    spec, names = config["model"], _tool_names(config)
    if spec == "demo":
        kind = "assistant" if "delegate" in names else "coding" if "read_file" in names else "research"
        return DemoGraph(kind, ctx)
    model = _model(spec, config.get("temperature"))
    available = _file_tools(ctx.workspace_root)
    chosen = []
    for name in names:
        if name in available:
            chosen.append(available[name])
        elif name == "web_search":
            if not spec.startswith("anthropic:"):
                raise ConfigError("tool web_search requires an anthropic model")
            chosen.append(WEB_SEARCH)
        elif name == "delegate":
            chosen.append(_delegate_tool(ctx, config.get("delegates") or []))
        else:
            raise ConfigError(f"unknown tool {name}")
    return create_react_agent(model, chosen, prompt=config.get("systemPrompt"), checkpointer=checkpointer)
