import logging
import os

import httpx
from langchain_core.messages import AIMessage, ToolMessage

from agent_runtime.backend import BackendUnavailable

log = logging.getLogger("execute")
PREVIEW = 300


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


async def _stream(claimed, lease, graph) -> str:
    result = ""
    stream = graph.astream(
        {"messages": [("user", claimed.input)]}, {"configurable": {"thread_id": claimed.task_id}}, stream_mode="updates")
    async for update in stream:
        for node in update.values():
            for msg in (node or {}).get("messages", []):
                if lease.lost.is_set():
                    return result
                if isinstance(msg, AIMessage):
                    if msg.response_metadata.get("stop_reason") == "refusal":
                        raise RuntimeError("model refused")
                    if said := _text(msg):
                        result = said
                        await lease.event("AGENT_MESSAGE", {"text": said})
                    for name, args in _tool_calls(msg):
                        await lease.event("AGENT_TOOL_STARTED", {"tool": name, "args": args})
                elif isinstance(msg, ToolMessage):
                    await lease.event("AGENT_TOOL_COMPLETED", {
                        "tool": msg.name, "preview": str(msg.content)[:PREVIEW], "error": msg.status == "error"})
    return result


async def run_execution(claimed, lease, graph) -> None:
    try:
        try:
            result = await _stream(claimed, lease, graph)
            if not lease.lost.is_set():
                await lease.event("TASK_COMPLETED", {"result": result})
        except BackendUnavailable:
            raise
        except (httpx.ConnectError, ConnectionError):
            await lease.event("TASK_FAILED", {"error": f"cannot reach the model server; check OLLAMA_BASE_URL ({os.environ.get('OLLAMA_BASE_URL')})"})
        except Exception as e:
            await lease.event("TASK_FAILED", {"error": str(e) or type(e).__name__})
    except BackendUnavailable:
        log.exception("execution %s: backend unavailable, leaving it to the sweeper", claimed.execution_id)
