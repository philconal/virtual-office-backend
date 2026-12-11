import asyncio

import pytest
from langchain_core.messages import AIMessage, ToolMessage

from agent_runtime.events import EventBus
from agent_runtime.runner import AgentBusy, Runner
from agent_runtime.store import TaskStore


class FakeGraph:
    """Stands in for a compiled LangGraph agent: replays stream_mode="updates" chunks."""

    def __init__(self, updates=(), error=None, gate=None):
        self.updates, self.error, self.gate, self.calls = list(updates), error, gate, []

    async def astream(self, inputs, config=None, stream_mode=None):
        self.calls.append((inputs, config, stream_mode))
        if self.gate:
            await self.gate.wait()
        for u in self.updates:
            yield u
        if self.error:
            raise self.error


def setup(graphs):
    bus, store = EventBus(graphs), TaskStore(":memory:")
    q = bus.subscribe()
    q.get_nowait()  # snapshot
    return Runner(bus, store, graphs), store, q


def drain(q):
    out = []
    while not q.empty():
        out.append(q.get_nowait())
    return out


TOOL_RUN = [
    {"agent": {"messages": [AIMessage(content="Let me look.", tool_calls=[
        {"name": "read_file", "args": {"path": "README.md"}, "id": "c1"}])]}},
    {"tools": {"messages": [ToolMessage(content="# Virtual Office", name="read_file", tool_call_id="c1")]}},
    {"agent": {"messages": [AIMessage(content=[{"type": "text", "text": "It is a 3D office."}])]}},
]


def test_successful_run_emits_events_in_order_and_stores_result():
    graph = FakeGraph(TOOL_RUN)
    runner, store, q = setup({"coding": graph})
    result = asyncio.run(runner.run("coding", "What is this repo?"))

    assert result == "It is a 3D office."
    events = drain(q)
    assert [e["type"] for e in events] == [
        "AGENT_STATUS_CHANGED", "TASK_STARTED", "AGENT_MESSAGE", "AGENT_TOOL_STARTED",
        "AGENT_TOOL_COMPLETED", "AGENT_MESSAGE", "TASK_COMPLETED", "AGENT_STATUS_CHANGED"]
    assert events[0]["payload"] == {"status": "working"} and events[-1]["payload"] == {"status": "idle"}
    assert events[1]["payload"]["input"] == "What is this repo?"
    assert events[3]["payload"] == {"tool": "read_file", "args": {"path": "README.md"}}
    assert events[4]["payload"]["tool"] == "read_file" and events[4]["payload"]["preview"] == "# Virtual Office"
    task_id = events[1]["taskId"]
    assert all(e["taskId"] == task_id for e in events[1:-1])
    assert store.get(task_id)["status"] == "completed" and store.get(task_id)["result"] == "It is a 3D office."


def test_each_agent_keeps_its_own_conversation_thread():
    graph = FakeGraph(TOOL_RUN)
    runner, _, _ = setup({"coding": graph})
    asyncio.run(runner.run("coding", "hi"))
    inputs, config, mode = graph.calls[0]
    assert inputs == {"messages": [("user", "hi")]}
    assert config["configurable"]["thread_id"] == "coding" and mode == "updates"


def test_server_tool_use_block_is_reported_as_a_tool():
    graph = FakeGraph([{"agent": {"messages": [AIMessage(content=[
        {"type": "server_tool_use", "id": "s1", "name": "web_search", "input": {"query": "three.js"}},
        {"type": "text", "text": "Found it."}])]}}])
    runner, _, q = setup({"research": graph})
    asyncio.run(runner.run("research", "search"))
    started = [e for e in drain(q) if e["type"] == "AGENT_TOOL_STARTED"]
    assert started[0]["payload"] == {"tool": "web_search", "args": {"query": "three.js"}}


def test_graph_error_fails_task_and_returns_agent_to_idle():
    runner, store, q = setup({"coding": FakeGraph(error=RuntimeError("boom"))})
    with pytest.raises(RuntimeError):
        asyncio.run(runner.run("coding", "x"))
    events = drain(q)
    failed = next(e for e in events if e["type"] == "TASK_FAILED")
    assert failed["payload"]["error"] == "boom"
    assert events[-1]["payload"] == {"status": "idle"}
    assert store.get(failed["taskId"])["status"] == "failed"
    assert "coding" not in runner.busy


def test_refusal_is_a_failed_task():
    refused = AIMessage(content="", response_metadata={"stop_reason": "refusal"})
    runner, store, q = setup({"coding": FakeGraph([{"agent": {"messages": [refused]}}])})
    with pytest.raises(RuntimeError):
        asyncio.run(runner.run("coding", "x"))
    failed = next(e for e in drain(q) if e["type"] == "TASK_FAILED")
    assert "refused" in failed["payload"]["error"]


def test_busy_agent_rejects_a_second_task():
    async def scenario():
        gate = asyncio.Event()
        runner, _, _ = setup({"coding": FakeGraph(TOOL_RUN, gate=gate)})
        first = asyncio.create_task(runner.run("coding", "one"))
        await asyncio.sleep(0)
        with pytest.raises(AgentBusy):
            await runner.run("coding", "two")
        gate.set()
        await first

    asyncio.run(scenario())


def test_unknown_agent_raises_key_error():
    runner, _, _ = setup({"coding": FakeGraph()})
    with pytest.raises(KeyError):
        asyncio.run(runner.run("nobody", "x"))
