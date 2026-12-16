import pytest
from langgraph.checkpoint.memory import InMemorySaver

from agent_runtime import agent
from agent_runtime.agent import ConfigError, Ctx, build_agent
from agent_runtime.demo import DemoGraph


def ctx(tmp_path):
    return Ctx(tmp_path, None, "e1", connections={"anthropic": {"kind": "anthropic", "token": "sk-ws"}})


def config(model="ollama:qwen3", tools=("read_file",)):
    return {"name": "X", "systemPrompt": "p", "model": model, "temperature": 0.2,
            "tools": [{"name": t, "approval": "auto"} for t in tools]}


async def test_builds_ollama_agent_with_listed_tools(tmp_path):
    graph = await build_agent(config(), ctx(tmp_path), InMemorySaver())
    assert list(graph.nodes["tools"].bound.tools_by_name) == ["read_file"]


async def test_rejects_unknown_model_and_tool(tmp_path):
    with pytest.raises(ConfigError, match="unsupported model gpt:x"):
        await build_agent(config(model="gpt:x"), ctx(tmp_path), None)
    with pytest.raises(ConfigError, match="unknown tool rm"):
        await build_agent(config(tools=("rm",)), ctx(tmp_path), None)


async def test_web_search_needs_anthropic(tmp_path):
    with pytest.raises(ConfigError, match="requires an anthropic model"):
        await build_agent(config(tools=("web_search",)), ctx(tmp_path), None)


async def test_demo_model_uses_demo_graph(tmp_path):
    assert isinstance(await build_agent(config("demo"), ctx(tmp_path), None), DemoGraph)


async def test_demo_coding_reads_the_real_readme(tmp_path):
    (tmp_path / "README.md").write_text("# Virtual Office\nA 3D office.\n")
    graph = DemoGraph("coding", ctx(tmp_path), delay=0)
    chunks = [c async for c in graph.astream({"messages": [("user", "x")]})]
    assert "# Virtual Office" in chunks[-1]["agent"]["messages"][0].content


async def test_temperature_prompt_and_anthropic_web_search(tmp_path, monkeypatch):
    seen = {}
    monkeypatch.setattr(agent, "init_chat_model", lambda name, **kw: seen.update(model=(name, kw)) or "m")
    monkeypatch.setattr(agent, "create_react_agent", lambda model, tools, **kw: seen.update(tools=tools, **kw))
    cfg = {**config("anthropic:claude-x", ("web_search", "read_file")), "systemPrompt": "be brief"}
    await build_agent(cfg, ctx(tmp_path), "saver")
    assert seen["model"] == ("claude-x", {"model_provider": "anthropic", "api_key": "sk-ws", "temperature": 0.2})
    assert seen["prompt"] == "be brief" and seen["checkpointer"] == "saver"
    assert seen["tools"][0]["name"] == "web_search"


async def test_ollama_output_is_capped(tmp_path, monkeypatch):
    seen = {}
    monkeypatch.setattr(agent, "init_chat_model", lambda name, **kw: seen.update(model=(name, kw)) or "m")
    monkeypatch.setattr(agent, "create_react_agent", lambda model, tools, **kw: None)
    await build_agent(config(), ctx(tmp_path), None)
    assert seen["model"][0] == "qwen3" and seen["model"][1]["num_predict"] == agent.OLLAMA_NUM_PREDICT


async def test_web_search_cannot_require_approval(tmp_path):
    cfg = config("anthropic:claude-x", ("web_search",))
    cfg["tools"][0]["approval"] = "ask"
    with pytest.raises(ConfigError, match="cannot require approval"):
        await build_agent(cfg, ctx(tmp_path), None)
