import asyncio

from agent_runtime.demo import DemoGraph
from agent_runtime.events import EventBus
from agent_runtime.runner import Runner
from agent_runtime.store import TaskStore


def team(root):
    bus = EventBus(["assistant", "coding", "research"])
    runner = Runner(bus, TaskStore(":memory:"), {})
    for a in ("assistant", "coding", "research"):
        runner.graphs[a] = DemoGraph(a, runner, root, delay=0)
    q = bus.subscribe()
    q.get_nowait()  # snapshot
    return runner, q


def drain(q):
    out = []
    while not q.empty():
        out.append(q.get_nowait())
    return out


def test_coding_demo_really_reads_the_readme(tmp_path):
    (tmp_path / "README.md").write_text("# Virtual Office\nA 3D office.\n")
    runner, q = team(tmp_path)
    result = asyncio.run(runner.run("coding", "summarise the repo"))
    events = drain(q)
    started = next(e for e in events if e["type"] == "AGENT_TOOL_STARTED")
    done = next(e for e in events if e["type"] == "AGENT_TOOL_COMPLETED")
    assert started["payload"] == {"tool": "read_file", "args": {"path": "README.md"}}
    assert done["payload"]["preview"].startswith("# Virtual Office")
    assert "demo" in result.lower() and "# Virtual Office" in result


def test_research_demo_shows_a_web_search(tmp_path):
    runner, q = team(tmp_path)
    asyncio.run(runner.run("research", "three.js lighting"))
    started = next(e for e in drain(q) if e["type"] == "AGENT_TOOL_STARTED")
    assert started["payload"] == {"tool": "web_search", "args": {"query": "three.js lighting"}}


def test_assistant_demo_delegates_to_coding(tmp_path):
    (tmp_path / "README.md").write_text("# Virtual Office\n")
    runner, q = team(tmp_path)
    result = asyncio.run(runner.run("assistant", "what is this project?"))
    events = drain(q)
    coding = [e["type"] for e in events if e["agentId"] == "coding"]
    assert coding[0] == "AGENT_STATUS_CHANGED" and "TASK_COMPLETED" in coding  # coding went to work and finished
    assert any(e["type"] == "AGENT_TOOL_STARTED" and e["payload"]["tool"] == "delegate" for e in events)
    assert "Coding Agent" in result
