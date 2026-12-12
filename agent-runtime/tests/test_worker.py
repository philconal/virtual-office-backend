import asyncio

import httpx

from agent_runtime.backend import BackendClient, BackendUnavailable, Claimed
from agent_runtime.worker import Worker


def job(n):
    return Claimed(f"e{n}", f"t{n}", "w", "a", "x", {})


class FakeClient:
    def __init__(self, jobs=(), claim_error=None, heartbeats=None):
        self.jobs = list(jobs)
        self.claims = 0
        self.claim_error = claim_error
        self.heartbeats = heartbeats or []
        self.beats = 0
        self.events = []

    async def claim(self):
        self.claims += 1
        if self.claim_error:
            raise self.claim_error
        return self.jobs.pop(0) if self.jobs else None

    async def heartbeat(self, execution_id):
        self.beats += 1
        result = self.heartbeats.pop(0) if self.heartbeats else True
        if isinstance(result, Exception):
            raise result
        return result

    async def event(self, execution_id, type, payload):
        self.events.append(type)
        return True


async def tick(n=20):
    for _ in range(n):
        await asyncio.sleep(0)


async def yield_sleep(_):
    await asyncio.sleep(0)


async def test_runs_up_to_concurrency():
    client = FakeClient([job(i) for i in range(6)])
    release = asyncio.Event()
    started = []

    async def run(claimed, lease):
        started.append(claimed.execution_id)
        await release.wait()

    stop = asyncio.Event()
    w = Worker(client, run, concurrency=2, sleep=yield_sleep)
    main = asyncio.create_task(w.run_forever(stop))
    await tick()
    assert client.claims == 2 and len(started) == 2
    release.set()
    await tick()
    assert client.claims > 2
    stop.set()
    await main


async def test_backoff_when_backend_down():
    sleeps = []
    stop = asyncio.Event()

    async def sleep(s):
        sleeps.append(s)
        if len(sleeps) == 6:
            stop.set()

    w = Worker(FakeClient(claim_error=BackendUnavailable()), None, sleep=sleep)
    await w.run_forever(stop)
    assert sleeps == [1, 2, 4, 8, 15, 15]


async def test_heartbeat_409_cancels_job_and_frees_slot():
    calls = []

    def handler(req):
        calls.append(req.url.path)
        if req.url.path.endswith("/claim"):
            return httpx.Response(200, json={
                "executionId": "e1", "taskId": "t", "workspaceId": "w", "agentId": "a", "input": "x", "config": {}
            }) if not calls[:-1] else httpx.Response(204)
        return httpx.Response(409)

    client = BackendClient("http://b", "t", "w", httpx.MockTransport(handler), yield_sleep)
    state = {}

    async def run(claimed, lease):
        try:
            await asyncio.Event().wait()
        except asyncio.CancelledError:
            state["cancelled"] = True
            state["lost"] = lease.lost.is_set()
            n = len(calls)
            await lease.event("AGENT_MESSAGE", {"text": "late"})
            state["extra_calls"] = len(calls) - n
            raise

    stop = asyncio.Event()
    w = Worker(client, run, concurrency=1, heartbeat_s=0, sleep=yield_sleep)
    main = asyncio.create_task(w.run_forever(stop))
    await asyncio.sleep(0.05)
    assert state == {"cancelled": True, "lost": True, "extra_calls": 0}
    assert calls.count("/internal/executions/claim") > 1
    stop.set()
    await main


async def test_heartbeat_4xx_cancels_job():
    class Client(FakeClient):
        async def heartbeat(self, execution_id):
            raise httpx.HTTPStatusError("x", request=httpx.Request("POST", "http://b"), response=httpx.Response(404))

    client = Client([job(1)])
    cancelled = asyncio.Event()

    async def run(claimed, lease):
        try:
            await asyncio.Event().wait()
        finally:
            cancelled.set()

    stop = asyncio.Event()
    main = asyncio.create_task(Worker(client, run, heartbeat_s=0, sleep=yield_sleep).run_forever(stop))
    await asyncio.wait_for(cancelled.wait(), 1)
    stop.set()
    await main


async def test_heartbeat_unavailable_keeps_job_alive():
    client = FakeClient([job(1)], heartbeats=[BackendUnavailable(), BackendUnavailable()])
    done = []

    async def run(claimed, lease):
        while client.beats < 4:
            await asyncio.sleep(0)
        done.append(lease.lost.is_set())

    stop = asyncio.Event()
    main = asyncio.create_task(Worker(client, run, heartbeat_s=0, sleep=yield_sleep).run_forever(stop))
    await tick(50)
    assert done == [False]
    stop.set()
    await main


async def test_stop_drains_running_jobs():
    client = FakeClient([job(i) for i in range(3)])
    release = asyncio.Event()
    finished = []

    async def run(claimed, lease):
        await release.wait()
        finished.append(claimed.execution_id)

    stop = asyncio.Event()
    w = Worker(client, run, concurrency=2, sleep=yield_sleep)
    main = asyncio.create_task(w.run_forever(stop))
    await tick()
    stop.set()
    await tick()
    assert not main.done()
    claims = client.claims
    release.set()
    await asyncio.wait_for(main, 1)
    assert sorted(finished) == ["e0", "e1"] and client.claims == claims


async def test_drain_timeout_cancels_stuck_jobs():
    client = FakeClient([job(1)])
    cancelled = []

    async def run(claimed, lease):
        try:
            await asyncio.Event().wait()
        except asyncio.CancelledError:
            cancelled.append(1)
            raise

    stop = asyncio.Event()
    w = Worker(client, run, sleep=yield_sleep, drain_s=0.05)
    main = asyncio.create_task(w.run_forever(stop))
    await tick()
    stop.set()
    await asyncio.wait_for(main, 1)
    assert cancelled == [1]
