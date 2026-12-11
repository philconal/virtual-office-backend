import asyncio

import pytest
from fastapi.testclient import TestClient
from langchain_core.messages import AIMessage

from agent_runtime.app import create_app
from agent_runtime.events import EventBus
from agent_runtime.runner import Runner
from agent_runtime.store import TaskStore

AGENTS = [{"id": "coding", "name": "Coding Agent", "role": "code", "avatar": "human"}]


class Graph:
    def __init__(self, gate=None):
        self.gate = gate

    async def astream(self, inputs, config=None, stream_mode=None):
        if self.gate:
            await self.gate.wait()
        yield {"agent": {"messages": [AIMessage(content="done")]}}


@pytest.fixture
def make_client():
    def make(graph=None):
        bus, store = EventBus(["coding"]), TaskStore(":memory:")
        runner = Runner(bus, store, {"coding": graph or Graph()})
        return TestClient(create_app(AGENTS, runner, store, bus))
    return make


def test_list_agents_includes_status(make_client):
    r = make_client().get("/api/agents")
    assert r.status_code == 200
    assert r.json() == [{**AGENTS[0], "status": "idle"}]


def test_create_task_runs_it_and_records_history(make_client):
    with make_client() as c:
        with c.websocket_connect("/ws") as ws:
            assert ws.receive_json()["type"] == "SNAPSHOT"
            r = c.post("/api/agents/coding/tasks", json={"text": "  read the README  "})
            assert r.status_code == 202
            task_id = r.json()["taskId"]
            types = []
            while "AGENT_STATUS_CHANGED" not in types[1:]:
                types.append(ws.receive_json()["type"])
            assert types == ["AGENT_STATUS_CHANGED", "TASK_STARTED", "AGENT_MESSAGE", "TASK_COMPLETED",
                             "AGENT_STATUS_CHANGED"]
        [t] = c.get("/api/tasks", params={"agent": "coding"}).json()
        assert t["id"] == task_id and t["input"] == "read the README" and t["result"] == "done"


def test_unknown_agent_is_404(make_client):
    assert make_client().post("/api/agents/nobody/tasks", json={"text": "x"}).status_code == 404


@pytest.mark.parametrize("body", [{"text": ""}, {"text": "   "}, {}, {"text": "x" * 20001}])
def test_invalid_task_body_is_422(make_client, body):
    assert make_client().post("/api/agents/coding/tasks", json=body).status_code == 422


def test_busy_agent_is_409():
    gate = asyncio.Event()
    bus, store = EventBus(["coding"]), TaskStore(":memory:")
    runner = Runner(bus, store, {"coding": Graph(gate)})
    with TestClient(create_app(AGENTS, runner, store, bus)) as c:
        assert c.post("/api/agents/coding/tasks", json={"text": "one"}).status_code == 202
        assert c.post("/api/agents/coding/tasks", json={"text": "two"}).status_code == 409
        c.portal.call(gate.set)
