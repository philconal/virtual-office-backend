import logging
import os

import httpx
from langchain_core.messages import AIMessage, ToolMessage
from langgraph.types import Command

from agent_runtime.backend import BackendUnavailable
from agent_runtime.mcp import UNAUTHORIZED, is_unauthorized, public_name

log = logging.getLogger("execute")
PREVIEW = 300


def describe(e: Exception) -> str:
    return UNAUTHORIZED if is_unauthorized(e) else str(e) or type(e).__name__


def _text(msg: AIMessage) -> str:
    if isinstance(msg.content, str):
        return msg.content.strip()
    return "".join(b.get("text", "") for b in msg.content if isinstance(b, dict) and b.get("type") == "text").strip()


def _tool_calls(msg: AIMessage) -> list[tuple[str, dict]]:
    calls = [(c["name"], c["args"]) for c in msg.tool_calls]
    if isinstance(msg.content, list):
        calls += [(b["name"], b.get("input", {})) for b in msg.content
                  if isinstance(b, dict) and b.get("type") == "server_tool_use"]
    return calls


async def _stream(claimed, lease, graph):
    result, asked = "", None
    cfg = {"configurable": {"thread_id": claimed.task_id}}
    state = await graph.aget_state(cfg)
    if claimed.resume:
        start = Command(resume={"approved": claimed.resume["decision"] == "approve", "reason": claimed.resume.get("reason")})
    else:
        start = None if state.next else {"messages": [("user", claimed.input)]}
    async for update in graph.astream(start, cfg, stream_mode="updates"):
        if "__interrupt__" in update:
            asked = update["__interrupt__"][0].value
            continue
        for node in update.values():
            for msg in (node or {}).get("messages", []):
                if isinstance(msg, AIMessage):
                    if msg.response_metadata.get("stop_reason") == "refusal":
                        raise RuntimeError("model refused")
                    if said := _text(msg):
                        result = said
                        await lease.event("AGENT_MESSAGE", {"text": said})
                    for name, args in _tool_calls(msg):
                        await lease.event("AGENT_TOOL_STARTED", {"tool": public_name(name), "args": args})
                elif isinstance(msg, ToolMessage):
                    await lease.event("AGENT_TOOL_COMPLETED", {
                        "tool": public_name(msg.name), "preview": str(msg.content)[:PREVIEW], "error": msg.status == "error"})
    return result, asked


async def run_execution(claimed, lease, graph) -> None:
    try:
        try:
            result, asked = await _stream(claimed, lease, graph)
            if asked:
                if not lease.lost.is_set() and await lease.client.request_approval(
                        claimed.execution_id, public_name(asked["tool"]), asked["args"]) is None:
                    lease.lose()
                return
            await lease.event("TASK_COMPLETED", {"result": result})
        except BackendUnavailable:
            raise
        except (httpx.ConnectError, ConnectionError):
            await lease.event("TASK_FAILED", {"error": f"cannot reach the model server; check OLLAMA_BASE_URL ({os.environ.get('OLLAMA_BASE_URL')})"})
        except Exception as e:
            await lease.event("TASK_FAILED", {"error": describe(e)})
    except BackendUnavailable:
        log.exception("execution %s: backend unavailable, leaving it to the sweeper", claimed.execution_id)
