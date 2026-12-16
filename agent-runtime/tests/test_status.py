"""Tool status_overview của agent Tracker (VIRT-70, FR-8.5): chỉ đọc /internal/status-overview của đúng execution."""
import json

import httpx

from agent_runtime.agent import Ctx, build_agent
from agent_runtime.backend import BackendClient
from agent_runtime.demo import DemoGraph

OVERVIEW = {"teams": [
    {"name": "Core", "leader": "lead", "people": [], "requirements": [
        {"id": "r1", "title": "Ví", "status": "waiting_owner", "stepNumber": 2, "stepCount": 5, "step": "Duyệt plan",
         "stepType": "approval", "meeting": None, "waitingOwnerFor": "duyệt plan", "partsDone": 1, "partsTotal": 3,
         "alerts": ["Phần việc quá hạn"]}]},
    {"name": "Web", "leader": "wl", "people": [], "requirements": []}]}


def client(seen):
    def handler(request):
        seen.append(str(request.url))
        return httpx.Response(200, json=OVERVIEW)
    return BackendClient("http://b", "tok", "w-1", httpx.MockTransport(handler))


async def test_tool_reads_the_overview_of_its_own_execution(tmp_path):
    seen = []
    cfg = {"name": "Tracker", "systemPrompt": "p", "model": "ollama:qwen3", "temperature": 0.2,
           "tools": [{"name": "status_overview", "approval": "auto"}]}
    graph = await build_agent(cfg, Ctx(tmp_path, client(seen), "e1"), None)
    tool = graph.nodes["tools"].bound.tools_by_name["status_overview"]
    assert json.loads(await tool.ainvoke({})) == OVERVIEW
    assert seen == ["http://b/internal/status-overview?executionId=e1&workerId=w-1"]


async def test_demo_tracker_answers_from_the_overview(tmp_path):
    cfg = {"name": "Tracker", "systemPrompt": "p", "model": "demo", "tools": [{"name": "status_overview", "approval": "auto"}]}
    graph = await build_agent(cfg, Ctx(tmp_path, client([]), "e1"), None)
    assert isinstance(graph, DemoGraph) and graph.kind == "tracker"
    graph.delay = 0
    chunks = [c async for c in graph.astream({"messages": [("user", "nhóm Core đang ở đâu")]})]
    answer = chunks[-1]["agent"]["messages"][0].content
    assert "Ví ở bước 2/5 (Duyệt plan), 1/3 phần xong, chờ owner duyệt plan, cảnh báo: Phần việc quá hạn" in answer
    assert "Nhóm Web: không có việc đang chạy." in answer


def test_team_label_does_not_repeat_nhom():
    from agent_runtime.demo import team_label
    assert team_label("Nhóm A") == "Nhóm A" and team_label("nhóm b") == "nhóm b" and team_label("Web") == "Nhóm Web"
