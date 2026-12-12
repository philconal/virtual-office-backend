import httpx
import pytest

from agent_runtime.backend import BackendClient, BackendUnavailable, Claimed

CLAIM = {
    "executionId": "e1",
    "taskId": "t1",
    "workspaceId": "w1",
    "agentId": "a1",
    "input": "hi",
    "config": {"model": "demo"},
}


async def no_sleep(_):
    pass


def client(handler, sleeps=None):
    async def sleep(s):
        if sleeps is not None:
            sleeps.append(s)

    return BackendClient("http://b", "tok", "w-1", httpx.MockTransport(handler), sleep)


async def test_claim_parses_execution():
    seen = []

    def handler(req):
        seen.append(req)
        return httpx.Response(200, json=CLAIM) if len(seen) == 1 else httpx.Response(204)

    c = client(handler)
    assert await c.claim() == Claimed("e1", "t1", "w1", "a1", "hi", {"model": "demo"})
    assert seen[0].headers["X-Internal-Token"] == "tok"
    assert seen[0].url.path == "/internal/executions/claim"
    assert await c.claim() is None


async def test_retries_then_raises():
    codes = iter([503, 503, 200])
    sleeps = []
    c = client(lambda r: httpx.Response(next(codes), json=CLAIM), sleeps)
    assert (await c.claim()).execution_id == "e1"
    assert sleeps == [2, 2]

    def down(req):
        raise httpx.ConnectError("down")

    with pytest.raises(BackendUnavailable):
        await client(down).claim()


async def test_event_strips_nul_and_409_is_false():
    bodies = []

    def handler(req):
        bodies.append(req.content)
        return httpx.Response(409)

    assert await client(handler).event("e1", "TASK_FAILED", {"error": "a\u0000b"}) is False
    assert b"\\u0000" not in bodies[0] and b"ab" in bodies[0]
    assert len(bodies) == 1
