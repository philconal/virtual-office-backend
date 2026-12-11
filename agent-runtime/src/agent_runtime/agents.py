"""The office team: three LangGraph ReAct agents on Claude."""
from pathlib import Path
from typing import Literal

from langchain_anthropic import ChatAnthropic
from langchain_core.tools import tool
from langgraph.prebuilt import create_react_agent

from . import tools as files
from .runner import AgentBusy

MODEL = "claude-opus-5-5"
STYLE = "Reply in the language the user writes in. Be concise; finish with a short, clear result."

AGENTS = [
    {"id": "assistant", "name": "Conal Assistant", "role": "Plans work and coordinates the team", "avatar": "robot",
     "prompt": "You are Conal Assistant, the coordinator of a small AI team in a virtual office. Answer simple "
               "questions yourself. For work that needs reading code, use delegate with the coding agent; for "
               "work that needs facts from the web, delegate to the research agent. Delegate independent pieces "
               "in parallel, then combine the results into one answer."},
    {"id": "coding", "name": "Coding Agent", "role": "Code analysis, debugging and review", "avatar": "human",
     "prompt": "You are the Coding Agent. You can read files in one workspace folder (read-only): list_dir, "
               "grep and read_file. Look at the actual code before answering; cite file paths."},
    {"id": "research", "name": "Research Agent", "role": "Research and documentation", "avatar": "human",
     "prompt": "You are the Research Agent. Use web search for anything current or factual, and name your "
               "sources."},
]


def _model() -> ChatAnthropic:
    # fallbacks: on a policy refusal the API reruns the request on a fallback model inside the same call.
    return ChatAnthropic(model=MODEL, max_tokens=16000, effort="medium",
                         betas=["server-side-fallback-2026-07-01"], model_kwargs={"fallbacks": "default"})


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

    return [list_dir, grep, read_file]


def _delegate_tool(runner):
    @tool
    async def delegate(agent_id: Literal["coding", "research"], task: str) -> str:
        """Give a self-contained sub-task to a teammate and wait for their result."""
        try:
            return await runner.run(agent_id, task)
        except AgentBusy:
            return f"Error: {agent_id} is busy with another task; try again later or do it yourself."
        except Exception as e:
            return f"Error: {agent_id} failed: {e}"

    return delegate


def build_graphs(runner, workspace_root: Path, checkpointer) -> None:
    """Fill runner.graphs; the assistant's delegate tool calls back into the same runner."""
    toolsets = {"assistant": [_delegate_tool(runner)],
                "coding": _file_tools(workspace_root),
                "research": [{"type": "web_search_20260318", "name": "web_search", "max_uses": 5}]}
    for a in AGENTS:
        runner.graphs[a["id"]] = create_react_agent(
            _model(), toolsets[a["id"]], prompt=f"{a['prompt']}\n\n{STYLE}", checkpointer=checkpointer)


def public(agent: dict) -> dict:
    return {k: agent[k] for k in ("id", "name", "role", "avatar")}
