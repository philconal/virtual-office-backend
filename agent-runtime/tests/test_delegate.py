import httpx

from agent_runtime.backend import BackendUnavailable
from agent_runtime.agent import Ctx, build_agent
from agent_runtime.demo import DemoGraph


class Client:
    def __init__(self, statuses, create_error=None):
        self.statuses, self.create_error, self.created = list(statuses), create_error, []

    async def create_child(self, execution_id, agent_id, text):
        if self.create_error:
            raise self.create_error
        self.created.append((execution_id, agent_id, text))
        return "t2"

    async def get_task(self, task_id):
        item = self.statuses.pop(0) if len(self.statuses) > 1 else self.statuses[0]
        if isinstance(item, Exception):
            raise item
        return item


class Time:
    now = 0.0

    def clock(self):
        return self.now

    async def sleep(self, s):
        self.now += s


async def setup(tmp_path, statuses, delegates=("coding",), **kw):
    t = Time()
    client = Client(statuses, **kw)
    ctx = Ctx(tmp_path, client, "e1", sleep=t.sleep, clock=t.clock)
    config = {"model": "ollama:qwen3", "tools": [{"name": "delegate", "approval": "auto"}], "delegates": list(delegates)}
    graph = await build_agent(config, ctx, None)
    return graph.nodes["tools"].bound.tools_by_name["delegate"], client, t


async def test_delegate_waits_for_result(tmp_path):
    tool, client, t = await setup(tmp_path, [{"status": "queued"}, {"status": "running"}, {"status": "completed", "result": "ok"}])
    assert await tool.ainvoke({"agent_id": "coding", "task": "look"}) == "ok"
    assert client.created == [("e1", "coding", "look")]
    assert t.now == 2


async def test_delegate_reports_failure(tmp_path):
    tool, _, _ = await setup(tmp_path, [{"status": "running"}, {"status": "failed", "error": "boom"}])
    assert await tool.ainvoke({"agent_id": "coding", "task": "x"}) == "Error: coding failed: boom"


async def test_delegate_times_out(tmp_path):
    tool, _, t = await setup(tmp_path, [{"status": "running"}])
    assert await tool.ainvoke({"agent_id": "coding", "task": "x"}) == "Error: coding did not finish in 15 minutes"
    assert t.now >= 900


async def test_delegate_returns_error_on_rejected_child(tmp_path):
    response = httpx.Response(400, text="depth", request=httpx.Request("POST", "http://x"))
    err = httpx.HTTPStatusError("bad", request=response.request, response=response)
    tool, _, _ = await setup(tmp_path, [{"status": "running"}], create_error=err)
    assert (await tool.ainvoke({"agent_id": "coding", "task": "x"})).startswith("Error: cannot delegate to coding: 400")


async def test_delegate_to_archived_agent(tmp_path):
    response = httpx.Response(404, text="gone", request=httpx.Request("POST", "http://x"))
    err = httpx.HTTPStatusError("missing", request=response.request, response=response)
    tool, _, _ = await setup(tmp_path, [{"status": "running"}], create_error=err)
    assert await tool.ainvoke({"agent_id": "coding", "task": "x"}) == "Error: agent coding không còn tồn tại"


async def test_delegate_only_offers_delegates(tmp_path):
    tool, _, _ = await setup(tmp_path, [{"status": "running"}], delegates=("coding", "research"))
    assert tool.tool_call_schema.model_json_schema()["properties"]["agent_id"]["enum"] == ["coding", "research"]


async def test_demo_assistant_delegates(tmp_path):
    client = Client([{"status": "completed", "result": "readme says hi"}])
    graph = DemoGraph("assistant", Ctx(tmp_path, client, "e1"), delay=0)
    chunks = [c async for c in graph.astream({"messages": [("user", "x")]})]
    assert "readme says hi" in chunks[-1]["agent"]["messages"][0].content


async def test_delegate_keeps_polling_through_backend_outage(tmp_path):
    tool, _, _ = await setup(tmp_path, [{"status": "running"}, BackendUnavailable("down"), {"status": "completed", "result": "ok"}])
    assert await tool.ainvoke({"agent_id": "coding", "task": "x"}) == "ok"
