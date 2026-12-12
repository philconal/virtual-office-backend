import asyncio

import pytest
from langchain_core.messages import AIMessage
from langchain_core.tools import tool
from langgraph.checkpoint.memory import InMemorySaver
from langgraph.prebuilt import create_react_agent

from agent_runtime import agent
from agent_runtime.agent import ConfigError
from agent_runtime.backend import Claimed
from agent_runtime.execute import run_execution
from agent_runtime.worker import Lease, Worker, make_run
from test_execute import Client, FakeModel


@tool
def noop() -> str:
    """Do nothing."""
    return "ok"


def usage(i, o, cache=0):
    return {"input_tokens": i, "output_tokens": o, "total_tokens": i + o, "input_token_details": {"cache_read": cache}}


async def test_usage_summed_from_ai_messages():
    client = Client()
    graph = create_react_agent(FakeModel(messages=iter([
        AIMessage(content="", tool_calls=[{"name": "noop", "args": {}, "id": "1"}], usage_metadata=usage(100, 10, cache=40)),
        AIMessage(content="done", usage_metadata=usage(200, 20)),
    ])), [noop], checkpointer=InMemorySaver())
    claimed = Claimed("e1", "t1", "w", "claude", "go", {"model": "anthropic:claude-x"})
    await run_execution(claimed, Lease(client, "e1"), graph)
    assert client.events[-1] == ("TASK_COMPLETED", {"result": "done", "usage": {
        "model": "anthropic:claude-x", "inputTokens": 260, "outputTokens": 30, "cacheReadTokens": 40}})


async def test_usage_sent_with_task_failed():
    client = Client()
    graph = create_react_agent(FakeModel(messages=iter([
        AIMessage(content="", response_metadata={"stop_reason": "refusal"}, usage_metadata=usage(50, 5)),
    ])), [noop], checkpointer=InMemorySaver())
    claimed = Claimed("e1", "t1", "w", "claude", "go", {"model": "anthropic:claude-x"})
    await run_execution(claimed, Lease(client, "e1"), graph)
    assert client.events[-1] == ("TASK_FAILED", {"error": "model refused", "usage": {
        "model": "anthropic:claude-x", "inputTokens": 50, "outputTokens": 5, "cacheReadTokens": 0}})


def test_env_key_only_when_allowed(tmp_path, monkeypatch):
    seen = {}
    monkeypatch.setattr(agent, "init_chat_model", lambda name, **kw: seen.update(kw) or "m")
    monkeypatch.setenv("ANTHROPIC_API_KEY", "sk-env")
    monkeypatch.delenv("ALLOW_ENV_ANTHROPIC_KEY", raising=False)
    with pytest.raises(ConfigError, match="Workspace chưa có API key Anthropic"):
        agent._model("anthropic:claude-x", None, {})
    monkeypatch.setenv("ALLOW_ENV_ANTHROPIC_KEY", "true")
    agent._model("anthropic:claude-x", None, {})
    assert "api_key" not in seen
    monkeypatch.delenv("ALLOW_ENV_ANTHROPIC_KEY")
    agent._model("anthropic:claude-x", None, {"anthropic": {"kind": "anthropic", "token": "sk-ws"}})
    assert seen["api_key"] == "sk-ws"


async def test_missing_key_fails_task_when_env_not_allowed(tmp_path, monkeypatch):
    monkeypatch.delenv("ALLOW_ENV_ANTHROPIC_KEY", raising=False)
    client = Client()
    claimed = Claimed("e1", "t1", "w", "claude", "go", {"model": "anthropic:claude-x", "tools": []})
    await make_run(tmp_path, client, None)(claimed, Lease(client, "e1"))
    assert client.events == [("TASK_FAILED", {"error": "Workspace chưa có API key Anthropic"})]


async def test_usage_sent_with_task_cancelled():
    entered = asyncio.Event()

    @tool
    async def hang() -> str:
        """Hang."""
        entered.set()
        await asyncio.Event().wait()

    client = Client()
    client.heartbeat = lambda execution_id: asyncio.Event().wait()
    graph = create_react_agent(FakeModel(messages=iter([
        AIMessage(content="", tool_calls=[{"name": "hang", "args": {}, "id": "1"}], usage_metadata=usage(70, 7)),
    ])), [hang], checkpointer=InMemorySaver())
    leases = []

    async def run(claimed, lease):
        leases.append(lease)
        await run_execution(claimed, lease, graph)

    claimed = Claimed("e1", "t1", "w", "claude", "go", {"model": "anthropic:claude-x"})
    job = asyncio.create_task(Worker(client, run)._job(claimed))
    await asyncio.wait_for(entered.wait(), 2)
    leases[0].cancel()
    await job
    assert client.events[-1] == ("TASK_CANCELLED", {"usage": {
        "model": "anthropic:claude-x", "inputTokens": 70, "outputTokens": 7, "cacheReadTokens": 0}})
