import asyncio
import json

import httpx

from agent_runtime.backend import BackendClient, Claimed
from agent_runtime.worker import Worker


async def yield_sleep(_):
    await asyncio.sleep(0)


async def test_cancel_flag_stops_run():
    sent = []
    types = []

    def handler(req):
        sent.append(req.url.path)
        if req.url.path.endswith("/claim"):
            if len(sent) > 1:
                return httpx.Response(204)
            return httpx.Response(200, json={"executionId": "e1", "taskId": "t", "workspaceId": "w", "agentId": "a", "input": "x", "config": {}})
        if req.url.path.endswith("/events"):
            types.append(json.loads(req.content)["type"])
        if req.url.path.endswith("/heartbeat"):
            return httpx.Response(200, json={"cancel": True})
        return httpx.Response(202, json={"eventId": "1"})

    client = BackendClient("http://b", "t", "w", httpx.MockTransport(handler), yield_sleep)
    state = {"cancelled": False}

    async def run(claimed, lease):
        try:
            await asyncio.Event().wait()
        except asyncio.CancelledError:
            state["cancelled"] = True
            raise

    stop = asyncio.Event()
    main = asyncio.create_task(Worker(client, run, concurrency=1, heartbeat_s=0, sleep=yield_sleep).run_forever(stop))
    await asyncio.sleep(0.05)
    assert state["cancelled"]
    assert types == ["TASK_CANCELLED"]
    assert sent.count("/internal/executions/claim") > 1
    stop.set()
    await main
    assert await client.heartbeat("e1") == "cancel"


async def test_cancel_during_hanging_tool_sends_only_cancelled():
    from langchain_core.language_models.fake_chat_models import GenericFakeChatModel
    from langchain_core.messages import AIMessage
    from langchain_core.tools import tool
    from langgraph.checkpoint.memory import InMemorySaver
    from langgraph.prebuilt import create_react_agent

    from agent_runtime.execute import run_execution
    from agent_runtime.worker import Lease

    class Model(GenericFakeChatModel):
        def bind_tools(self, tools, **kwargs):
            return self

    entered = asyncio.Event()

    @tool
    async def hang(path: str) -> str:
        """Hang."""
        entered.set()
        await asyncio.Event().wait()

    class Client:
        events = []

        async def event(self, execution_id, type, payload):
            self.events.append(type)
            return True

    client = Client()
    graph = create_react_agent(
        Model(messages=iter([AIMessage(content="", tool_calls=[{"name": "hang", "args": {"path": "a"}, "id": "c1"}])])),
        [hang],
        checkpointer=InMemorySaver(),
    )
    lease = Lease(client, "e1")
    claimed = Claimed("e1", "t1", "w", "coding", "go", {})

    async def job():
        try:
            await run_execution(claimed, lease, graph)
        except asyncio.CancelledError:
            await lease.event("TASK_CANCELLED", {})

    lease.task = asyncio.create_task(job())
    await asyncio.wait_for(entered.wait(), 2)
    lease.cancel()
    await lease.task
    assert client.events.count("TASK_CANCELLED") == 1
    assert "TASK_FAILED" not in client.events
