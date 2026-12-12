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

    attempts = []

    def down(req):
        attempts.append(1)
        raise httpx.ConnectError("down")

    with pytest.raises(BackendUnavailable):
        await client(down).claim()
    assert len(attempts) == 3


async def test_read_timeout_and_500_are_not_retried_for_posts():
    attempts = []

    def slow(req):
        attempts.append(1)
        raise httpx.ReadTimeout("slow")

    with pytest.raises(BackendUnavailable):
        await client(slow).claim()
    with pytest.raises(BackendUnavailable):
        await client(lambda r: attempts.append(1) or httpx.Response(500)).event("e1", "X", {})
    assert len(attempts) == 2


async def test_non_409_4xx_raises_without_retry():
    attempts = []

    def handler(req):
        attempts.append(1)
        return httpx.Response(404)

    with pytest.raises(httpx.HTTPStatusError):
        await client(handler).heartbeat("e1")
    assert len(attempts) == 1


async def test_heartbeat_retries_read_timeout_with_short_timeout():
    seen = []

    def handler(req):
        seen.append(req.extensions["timeout"]["read"])
        if len(seen) < 3:
            raise httpx.ReadTimeout("slow")
        return httpx.Response(204)

    assert await client(handler).heartbeat("e1") is True
    assert seen == [10, 10, 10]


async def test_event_strips_nul_and_409_is_false():
    bodies = []

    def handler(req):
        bodies.append(req.content)
        return httpx.Response(409)

    assert await client(handler).event("e1", "TASK_FAILED", {"error": "a\u0000b"}) is False
    assert b"\\u0000" not in bodies[0] and b"ab" in bodies[0]
    assert len(bodies) == 1


async def test_claim_carries_connections_and_resume():
    resume = {"approvalId": "a1", "decision": "approve", "reason": None}
    body = {**CLAIM, "connections": {"c1": {"kind": "github", "token": "t"}}, "resume": resume}
    c = await client(lambda r: httpx.Response(200, json=body)).claim()
    assert c.connections["c1"]["token"] == "t" and c.resume == resume


async def test_request_approval_returns_id_or_none_on_409():
    seen = []

    def handler(r):
        seen.append(r.url.path)
        return httpx.Response(201, json={"approvalId": "a1"}) if len(seen) == 1 else httpx.Response(409)

    c = client(handler)
    assert await c.request_approval("e1", "github.x", {"a": 1}) == "a1"
    assert await c.request_approval("e1", "github.x", {"a": 1}) is None
    assert seen[0] == "/internal/executions/e1/approvals"
