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
