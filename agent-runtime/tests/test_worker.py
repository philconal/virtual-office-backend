import asyncio

import httpx

from agent_runtime.backend import BackendClient, BackendUnavailable, Claimed
from agent_runtime.worker import Lease, Worker


def job(n):
    return Claimed(f"e{n}", f"t{n}", "w", "a", "x", {})


class FakeClient:
    def __init__(self, jobs=(), claim_error=None):
        self.jobs = list(jobs)
        self.claims = 0
        self.claim_error = claim_error

    async def claim(self):
        self.claims += 1
        if self.claim_error:
            raise self.claim_error
        return self.jobs.pop(0) if self.jobs else None

    async def heartbeat(self, execution_id):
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


async def test_heartbeat_409_marks_lease_lost():
    calls = []

    def handler(req):
        calls.append(req.url.path)
        return httpx.Response(409)

    client = BackendClient("http://b", "t", "w", httpx.MockTransport(handler), yield_sleep)
    lost_seen = asyncio.Event()
    after = []

    async def run(claimed, lease):
        await asyncio.wait_for(lease.lost.wait(), 1)
        n = len(calls)
        await lease.event("AGENT_MESSAGE", {"text": "late"})
        after.append(len(calls) - n)
        lost_seen.set()

    client.jobs = [job(1)]

    async def claim():
        return client.jobs.pop(0) if client.jobs else None

    client.claim = claim
    stop = asyncio.Event()
    w = Worker(client, run, heartbeat_s=0, sleep=yield_sleep)
    main = asyncio.create_task(w.run_forever(stop))
    await asyncio.wait_for(lost_seen.wait(), 1)
    stop.set()
    await main
    assert after == [0]
    assert "/internal/executions/e1/heartbeat" in calls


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
