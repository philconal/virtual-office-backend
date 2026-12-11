"""HTTP + WebSocket API of the agent runtime.

    uv run --env-file .env uvicorn agent_runtime.app:build --factory --port 8000
"""
import os
from contextlib import asynccontextmanager
from pathlib import Path
from typing import Annotated

from fastapi import FastAPI, HTTPException, WebSocket, WebSocketDisconnect
from pydantic import BaseModel, StringConstraints

from .events import EventBus
from .runner import AgentBusy, Runner
from .store import TaskStore

HERE = Path(__file__).resolve().parents[2]  # agent-runtime/


class TaskIn(BaseModel):
    text: Annotated[str, StringConstraints(strip_whitespace=True, min_length=1, max_length=20000)]


def create_app(agents: list[dict], runner: Runner, store: TaskStore, bus: EventBus, lifespan=None) -> FastAPI:
    app = FastAPI(title="Virtual Office agent runtime", lifespan=lifespan)

    @app.get("/api/agents")
    def list_agents():
        return [{**a, "status": bus.status[a["id"]]} for a in agents]

    @app.post("/api/agents/{agent_id}/tasks", status_code=202)
    async def create_task(agent_id: str, body: TaskIn):  # async: runner.start needs the event loop
        try:
            task = runner.start(agent_id, body.text)
        except KeyError:
            raise HTTPException(404, f"no agent {agent_id}")
        except AgentBusy:
            raise HTTPException(409, f"{agent_id} is busy")
        return {"taskId": task["id"]}

    @app.get("/api/tasks")
    def list_tasks(agent: str | None = None):
        return store.list(agent)

    @app.websocket("/ws")
    async def events(ws: WebSocket):
        await ws.accept()
        q = bus.subscribe()
        try:
            while True:
                await ws.send_json(await q.get())
        except WebSocketDisconnect:
            pass
        finally:
            bus.unsubscribe(q)

    return app


def build() -> FastAPI:
    from langgraph.checkpoint.sqlite.aio import AsyncSqliteSaver

    from .agents import AGENTS, build_graphs, public

    data = HERE / "data"
    data.mkdir(exist_ok=True)
    workspace = Path(os.environ.get("WORKSPACE_ROOT") or HERE.parent).resolve()  # `or`: .env.example ships it blank
    bus, store = EventBus([a["id"] for a in AGENTS]), TaskStore(data / "tasks.sqlite")
    runner = Runner(bus, store, {})

    @asynccontextmanager
    async def lifespan(_):
        if os.environ.get("AGENT_DEMO") == "1":  # scripted agents: no API key or credits needed
            from .demo import DemoGraph
            runner.graphs.update({a["id"]: DemoGraph(a["id"], runner, workspace) for a in AGENTS})
            yield
            return
        # shortcut: each agent keeps one ever-growing conversation thread; add compaction or a reset when long.
        async with AsyncSqliteSaver.from_conn_string(str(data / "checkpoints.sqlite")) as checkpointer:
            build_graphs(runner, workspace, checkpointer)
            yield

    return create_app([public(a) for a in AGENTS], runner, store, bus, lifespan)

