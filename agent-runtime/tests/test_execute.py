import asyncio

import httpx
from langchain_core.language_models.fake_chat_models import GenericFakeChatModel
from langchain_core.messages import AIMessage
from langchain_core.tools import tool
from langgraph.checkpoint.memory import InMemorySaver
from langgraph.prebuilt import create_react_agent

from agent_runtime.backend import BackendUnavailable, Claimed
from agent_runtime.execute import run_execution
from agent_runtime.worker import Lease


class FakeModel(GenericFakeChatModel):
    def bind_tools(self, tools, **kwargs):
        return self


class BrokenModel(FakeModel):
    def _generate(self, *a, **k):
        raise httpx.ConnectError("refused")


class Client:
    def __init__(self, fail=False):
        self.events, self.fail = [], fail

    async def event(self, execution_id, type, payload):
        if self.fail:
            raise BackendUnavailable("down")
        self.events.append((type, payload))
        return True


def claimed():
    return Claimed("e1", "t1", "w", "coding", "list files", {})


def agent(*messages, model=FakeModel):
    @tool
    def read_file(path: str) -> str:
        """Read."""
        return "x" * 1000

    return create_react_agent(model(messages=iter(messages)), [read_file], checkpointer=InMemorySaver())


async def test_stream_becomes_events():
    client = Client()
    graph = agent(
        AIMessage(content="", tool_calls=[{"name": "read_file", "args": {"path": "a"}, "id": "1"}]),
        AIMessage(content="done"))
    await run_execution(claimed(), Lease(client, "e1"), graph)
    assert [t for t, _ in client.events] == ["AGENT_TOOL_STARTED", "AGENT_TOOL_COMPLETED", "AGENT_MESSAGE", "TASK_COMPLETED"]
    assert len(client.events[1][1]["preview"]) == 300
    assert client.events[-1][1] == {"result": "done"}


async def test_refusal_fails_task():
    client = Client()
    graph = agent(AIMessage(content="no", response_metadata={"stop_reason": "refusal"}))
    await run_execution(claimed(), Lease(client, "e1"), graph)
    assert client.events == [("TASK_FAILED", {"error": "model refused"})]


async def test_ollama_down_fails_with_hint():
    client = Client()
    await run_execution(claimed(), Lease(client, "e1"), agent(model=BrokenModel))
    assert client.events[0][0] == "TASK_FAILED" and "OLLAMA_BASE_URL" in client.events[0][1]["error"]


async def test_no_events_after_lease_lost():
    client = Client()
    lease = Lease(client, "e1")
    graph = agent(
        AIMessage(content="", tool_calls=[{"name": "read_file", "args": {"path": "a"}, "id": "1"}]),
        AIMessage(content="done"))
    original = client.event

    async def lose_after_first(*a):
        r = await original(*a)
        lease.lost.set()
        return r

    client.event = lose_after_first
    await run_execution(claimed(), lease, graph)
    assert [t for t, _ in client.events] == ["AGENT_TOOL_STARTED"]


async def test_backend_down_on_terminal_event_does_not_raise():
    await asyncio.wait_for(run_execution(claimed(), Lease(Client(fail=True), "e1"), agent(AIMessage(content="ok"))), 1)
