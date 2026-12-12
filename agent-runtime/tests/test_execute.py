import asyncio
from itertools import count

import httpx
import pytest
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


async def test_lease_lost_cancels_without_task_failed():
    client = Client()

    async def refuse(*a):
        return False

    client.event = refuse
    lease = Lease(client, "e1")
    graph = agent(AIMessage(content="hello"))
    lease.task = asyncio.ensure_future(run_execution(claimed(), lease, graph))
    with pytest.raises(asyncio.CancelledError):
        await lease.task
    assert lease.lost.is_set()


async def test_retry_resumes_from_checkpoint():
    gate = asyncio.Event()
    seen = []

    class Spy(FakeModel):
        def _generate(self, messages, *a, **k):
            seen.append([type(m).__name__ for m in messages])
            return super()._generate(messages, *a, **k)

    @tool
    async def slow(x: str) -> str:
        """Slow."""
        await gate.wait()
        return "r"

    graph = create_react_agent(
        Spy(messages=iter([AIMessage(content="", tool_calls=[{"name": "slow", "args": {"x": "a"}, "id": "1"}]),
                           AIMessage(content="final")])),
        [slow], checkpointer=InMemorySaver())
    first = asyncio.create_task(run_execution(claimed(), Lease(Client(), "e1"), graph))
    await asyncio.sleep(0.2)
    first.cancel()
    with pytest.raises(asyncio.CancelledError):
        await first
    gate.set()
    client = Client()
    await run_execution(claimed(), Lease(client, "e1"), graph)
    assert client.events[-1] == ("TASK_COMPLETED", {"result": "final"})
    assert seen[-1].count("HumanMessage") == 1


async def test_recursion_limit_from_max_steps():
    client = Client()
    forever = (AIMessage(content="", tool_calls=[{"name": "read_file", "args": {"path": "a"}, "id": str(i)}]) for i in count())
    graph = agent(model=lambda messages: FakeModel(messages=forever))
    await run_execution(Claimed("e1", "t1", "w", "coding", "list files", {"maxSteps": 3}), Lease(client, "e1"), graph)
    assert client.events[-1][0] == "TASK_FAILED" and "maxSteps (3)" in client.events[-1][1]["error"]
    assert [t for t, _ in client.events].count("AGENT_TOOL_STARTED") == 3


def test_describe_unwraps_single_member_groups():
    from agent_runtime.execute import describe

    err = httpx.HTTPStatusError("Client error '403 Forbidden' for url 'u'\nFor more", request=None, response=httpx.Response(403))
    assert describe(ExceptionGroup("unhandled errors in a TaskGroup", [err])) == "Client error '403 Forbidden' for url 'u'"


async def test_demo_graph_runs_through_execution(tmp_path):
    from agent_runtime.agent import Ctx
    from agent_runtime.demo import DemoGraph
    (tmp_path / "README.md").write_text("# Virtual Office\n")
    client = Client()
    await run_execution(claimed(), Lease(client, "e1"), DemoGraph("coding", Ctx(tmp_path, None, "e1"), delay=0))
    assert client.events[-1][0] == "TASK_COMPLETED"
