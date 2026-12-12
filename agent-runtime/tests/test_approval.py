import pytest
from langchain_core.language_models.fake_chat_models import GenericFakeChatModel
from langchain_core.messages import AIMessage
from langgraph.checkpoint.memory import InMemorySaver
from langgraph.prebuilt import create_react_agent

from agent_runtime import agent
from agent_runtime.agent import Ctx, build_agent
from agent_runtime.backend import Claimed
from agent_runtime.execute import describe, run_execution
from agent_runtime.worker import make_run
from agent_runtime.worker import Lease
from fake_mcp import fake_github

ARGS = {"pull_number": 7, "body": "LGTM"}
TOOL = "github.create_pull_request_review"


class FakeModel(GenericFakeChatModel):
    def bind_tools(self, tools, **kwargs):
        return self


class Client:
    def __init__(self, approval="a1"):
        self.events, self.approvals, self.approval = [], [], approval

    async def event(self, execution_id, type, payload):
        self.events.append((type, payload))
        return True

    async def request_approval(self, execution_id, tool, args):
        self.approvals.append((tool, args))
        return self.approval


def claimed(resume=None):
    return Claimed("e1", "t1", "w", "reviewer", "review PR 7", {}, {}, resume)


async def make_graph(monkeypatch, tmp_path, url, saver, replies, token="good", tools=(TOOL,), approval="ask"):
    monkeypatch.setattr(agent, "GITHUB_MCP_URL", url)
    monkeypatch.setattr(agent, "_model", lambda spec, temperature, connections: FakeModel(messages=iter(replies)))
    config = {"model": "ollama:x", "tools": [{"name": t, "approval": approval, "connection": "c1"} for t in tools]}
    return await build_agent(config, Ctx(tmp_path, None, "e1", connections={"c1": {"kind": "github", "token": token}}), saver)


def review_call():
    return AIMessage(content="", tool_calls=[{"name": "github__create_pull_request_review", "args": ARGS, "id": "1"}])


async def test_ask_tool_interrupts_and_requests_approval(monkeypatch, tmp_path):
    async with fake_github() as (url, calls):
        graph = await make_graph(monkeypatch, tmp_path, url, InMemorySaver(), [review_call()])
        client = Client()
        await run_execution(claimed(), Lease(client, "e1"), graph)
    assert client.approvals == [(TOOL, ARGS)]
    assert not [t for t, _ in client.events if t.startswith("TASK_")]
    assert calls == []


async def test_resume_approved_calls_tool(monkeypatch, tmp_path):
    saver = InMemorySaver()
    async with fake_github() as (url, calls):
        replies = [review_call(), AIMessage(content="done")]
        await run_execution(claimed(), Lease(Client(), "e1"), await make_graph(monkeypatch, tmp_path, url, saver, replies))
        client = Client()
        graph = await make_graph(monkeypatch, tmp_path, url, saver, replies[1:])
        await run_execution(claimed({"approvalId": "a1", "decision": "approve", "reason": None}), Lease(client, "e1"), graph)
    assert calls == [("create_pull_request_review", ARGS)]
    assert client.events[-1] == ("TASK_COMPLETED", {"result": "done"})
    done = next(p for t, p in client.events if t == "AGENT_TOOL_COMPLETED")
    assert done["tool"] == TOOL and done["preview"] == "review created"


async def test_resume_rejected_tells_model(monkeypatch, tmp_path):
    saver = InMemorySaver()
    async with fake_github() as (url, calls):
        replies = [review_call(), AIMessage(content="ok, stopping")]
        await run_execution(claimed(), Lease(Client(), "e1"), await make_graph(monkeypatch, tmp_path, url, saver, replies))
        client = Client()
        graph = await make_graph(monkeypatch, tmp_path, url, saver, replies[1:])
        await run_execution(claimed({"approvalId": "a1", "decision": "reject", "reason": "sai repo"}), Lease(client, "e1"), graph)
    assert calls == []
    done = [p for t, p in client.events if t == "AGENT_TOOL_COMPLETED"]
    assert done[0]["preview"] == "User rejected this action: sai repo"
    assert client.events[-1][0] == "TASK_COMPLETED"


async def test_refused_approval_request_reports_cancelled(monkeypatch, tmp_path):
    async with fake_github() as (url, _):
        graph = await make_graph(monkeypatch, tmp_path, url, InMemorySaver(), [review_call()])
        client = Client(approval=None)
        lease = Lease(client, "e1")
        await run_execution(claimed(), lease, graph)
    assert client.events == [("AGENT_TOOL_STARTED", {"tool": TOOL, "args": ARGS}), ("TASK_CANCELLED", {})]


async def test_revoked_token_fails_task(monkeypatch, tmp_path):
    async with fake_github() as (url, _):
        with pytest.raises(Exception) as e:
            await make_graph(monkeypatch, tmp_path, url, InMemorySaver(), [], token="revoked")
    assert describe(e.value) == "GitHub token bị từ chối, cập nhật kết nối"


def resume_of(decision="approve", reason=None):
    return {"approvalId": "a", "decision": decision, "reason": reason}


async def test_two_ask_calls_in_one_turn_are_approved_one_by_one(monkeypatch, tmp_path):
    saver = InMemorySaver()
    two = AIMessage(content="", tool_calls=[
        {"name": "github__create_pull_request_review", "args": {"pull_number": 1, "body": "a"}, "id": "1"},
        {"name": "github__create_pull_request_review", "args": {"pull_number": 2, "body": "b"}, "id": "2"}])
    replies = [two, AIMessage(content="done")]
    async with fake_github() as (url, calls):
        client = Client()
        graph = await make_graph(monkeypatch, tmp_path, url, saver, replies)
        await run_execution(claimed(), Lease(client, "e1"), graph)
        for _ in range(2):
            graph = await make_graph(monkeypatch, tmp_path, url, saver, replies[1:])
            await run_execution(claimed(resume_of()), Lease(client, "e1"), graph)
    assert [a["pull_number"] for _, a in client.approvals] == [1, 2]
    assert sorted(a["pull_number"] for _, a in calls) == [1, 2]
    assert client.events[-1] == ("TASK_COMPLETED", {"result": "done"})


async def test_requeue_without_resume_asks_again_instead_of_failing(monkeypatch, tmp_path):
    saver = InMemorySaver()
    async with fake_github() as (url, calls):
        client = Client()
        for _ in range(2):
            graph = await make_graph(monkeypatch, tmp_path, url, saver, [review_call()])
            await run_execution(claimed(), Lease(client, "e1"), graph)
    assert client.approvals == [(TOOL, ARGS)] * 2
    assert calls == [] and not [t for t, _ in client.events if t.startswith("TASK_")]


async def test_guarded_tool_keeps_mcp_error_status(monkeypatch, tmp_path):
    saver = InMemorySaver()
    call = AIMessage(content="", tool_calls=[{"name": "github__delete_repo", "args": {"name": "x"}, "id": "1"}])
    replies = [call, AIMessage(content="done")]
    async with fake_github() as (url, _):
        kw = dict(tools=("github.delete_repo",))
        await run_execution(claimed(), Lease(Client(), "e1"), await make_graph(monkeypatch, tmp_path, url, saver, replies, **kw))
        client = Client()
        graph = await make_graph(monkeypatch, tmp_path, url, saver, replies[1:], **kw)
        await run_execution(claimed(resume_of()), Lease(client, "e1"), graph)
    done = next(p for t, p in client.events if t == "AGENT_TOOL_COMPLETED")
    assert done["error"] is True and "not allowed" in done["preview"]


async def test_token_revoked_mid_run_fails_task(monkeypatch, tmp_path):
    state = {"token": "good"}
    call = AIMessage(content="", tool_calls=[{"name": "github__get_file_contents", "args": {"path": "a"}, "id": "1"}])
    async with fake_github(state) as (url, _):
        graph = await make_graph(monkeypatch, tmp_path, url, InMemorySaver(), [call], tools=("github.get_file_contents",), approval="auto")
        state["token"] = "rotated"
        client = Client()
        await run_execution(claimed(), Lease(client, "e1"), graph)
    assert client.events[-1] == ("TASK_FAILED", {"error": "GitHub token bị từ chối, cập nhật kết nối"})


async def test_worker_run_fails_task_when_token_revoked_at_build(monkeypatch, tmp_path):
    async with fake_github() as (url, _):
        monkeypatch.setattr(agent, "GITHUB_MCP_URL", url)
        config = {"model": "ollama:x", "tools": [{"name": TOOL, "approval": "ask", "connection": "c1"}]}
        c = Claimed("e1", "t1", "w", "a", "go", config, {"c1": {"kind": "github", "token": "revoked"}}, None)
        client = Client()
        await make_run(tmp_path, None, InMemorySaver())(c, Lease(client, "e1"))
    assert client.events == [("TASK_FAILED", {"error": "GitHub token bị từ chối, cập nhật kết nối"})]
