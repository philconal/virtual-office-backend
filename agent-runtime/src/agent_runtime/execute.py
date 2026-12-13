import asyncio
import logging
import os

import httpx
from langchain_core.messages import AIMessage, ToolMessage
from langgraph.errors import GraphRecursionError
from langgraph.types import Command

from agent_runtime.backend import BackendUnavailable
from agent_runtime.mcp import UNAUTHORIZED, is_unauthorized, public_name

log = logging.getLogger("execute")
PREVIEW = 300


def describe(e: BaseException) -> str:
    while isinstance(e, BaseExceptionGroup) and len(e.exceptions) == 1:
        e = e.exceptions[0]
    if is_unauthorized(e):
        return UNAUTHORIZED
    return str(e).split("\n")[0] or type(e).__name__


def _preview(content) -> str:
    if isinstance(content, list):
        content = "".join(b if isinstance(b, str) else b.get("text", "") for b in content)
    return str(content)[:PREVIEW]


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


def _max_steps(claimed) -> int:
    return claimed.config.get("maxSteps", 12)


async def _stream(claimed, lease, graph):
    result = ""
    cfg = {"configurable": {"thread_id": claimed.task_id}, "recursion_limit": 2 * _max_steps(claimed) + 1}
    state = await graph.aget_state(cfg)
    if claimed.resume and state.interrupts:
        answer = {"approved": claimed.resume["decision"] == "approve", "reason": claimed.resume.get("reason")}
        start = Command(resume={state.interrupts[0].id: answer})
    else:
        start = None if state.next else {"messages": [("user", claimed.input)]}
    async for update in graph.astream(start, cfg, stream_mode="updates"):
        if "__interrupt__" in update:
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
                        "tool": public_name(msg.name), "preview": _preview(msg.content), "error": msg.status == "error"})
    pending = (await graph.aget_state(cfg)).interrupts
    return result, pending[0].value if pending else None


def add_usage(claimed, messages, payload: dict) -> dict:
    total = {"inputTokens": 0, "outputTokens": 0, "cacheReadTokens": 0}
    for msg in messages:
        if isinstance(msg, AIMessage) and msg.usage_metadata:
            cache = (msg.usage_metadata.get("input_token_details") or {}).get("cache_read", 0)
            total["inputTokens"] += msg.usage_metadata.get("input_tokens", 0) - cache
            total["outputTokens"] += msg.usage_metadata.get("output_tokens", 0)
            total["cacheReadTokens"] += cache
    if any(total.values()):
        payload["usage"] = {"model": claimed.config.get("model"), **total}
    return payload


async def _with_usage(claimed, graph, payload: dict) -> dict:
    try:
        state = await graph.aget_state({"configurable": {"thread_id": claimed.task_id}})
        add_usage(claimed, (getattr(state, "values", None) or {}).get("messages", []), payload)
    except Exception:
        log.warning("execution %s: cannot read token usage", claimed.execution_id)
    return payload


async def run_execution(claimed, lease, graph) -> None:
    try:
        try:
            result, asked = await _stream(claimed, lease, graph)
            if asked:
                if not lease.lost.is_set() and await lease.client.request_approval(
                        claimed.execution_id, public_name(asked["tool"]), asked["args"]) is None:
                    await lease.event("TASK_CANCELLED", await _with_usage(claimed, graph, {}))
                return
            await lease.event("TASK_COMPLETED", await _with_usage(claimed, graph, {"result": result}))
        except BackendUnavailable:
            raise
        except GraphRecursionError:
            await lease.event("TASK_FAILED", await _with_usage(claimed, graph, {"error": f"Vượt giới hạn maxSteps ({_max_steps(claimed)})"}))
        except (httpx.ConnectError, ConnectionError):
            await lease.event("TASK_FAILED", await _with_usage(claimed, graph, {
                "error": f"cannot reach the model server; check OLLAMA_BASE_URL ({os.environ.get('OLLAMA_BASE_URL')})"}))
        except Exception as e:
            await lease.event("TASK_FAILED", await _with_usage(claimed, graph, {"error": describe(e)}))
    except BackendUnavailable:
        log.exception("execution %s: backend unavailable, leaving it to the sweeper", claimed.execution_id)
    except asyncio.CancelledError:
        if lease.cancelled:
            lease.cancel_payload = await _with_usage(claimed, graph, {})
        raise
