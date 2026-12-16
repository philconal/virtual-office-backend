"""Demo mode (agent model "demo"): scripted agents that need no API key or credits, but drive the office the same way.

Each DemoGraph streams the same LangGraph "updates" chunks a real agent would; the Coding Agent really reads
README.md and the Assistant really delegates to it, so desks, events and the panel all move.
"""
import asyncio
import re
import json
from types import SimpleNamespace

from langchain_core.messages import AIMessage, ToolMessage

from agent_runtime import tools as files
from agent_runtime.delegate import run_delegate


def team_label(name) -> str:
    """"Nhóm A" stays "Nhóm A", "Web" becomes "Nhóm Web" (VIRT-83)."""
    name = str(name or "")
    return name if name.lower().startswith("nhóm") else f"Nhóm {name}"

NOTE = "(demo: a scripted answer. Add API credits and switch the agent model for real work.)"


class DemoGraph:
    def __init__(self, kind: str, ctx, delay: float = 2.5):
        self.kind, self.ctx, self.delay = kind, ctx, delay

    async def aget_state(self, config):
        return SimpleNamespace(next=(), interrupts=())

    async def astream(self, inputs, config=None, stream_mode=None):
        task = inputs["messages"][-1][1]
        step = getattr(self, f"_{self.kind}")
        async for chunk in step(task):
            yield chunk
            await asyncio.sleep(self.delay)  # long enough to watch the avatar walk and type

    @staticmethod
    def _say(text, tool=None, args=None, call_id="demo-1"):
        calls = [{"name": tool, "args": args, "id": call_id}] if tool else []
        return {"agent": {"messages": [AIMessage(content=text, tool_calls=calls)]}}

    @staticmethod
    def _result(tool, content, call_id="demo-1"):
        return {"tools": {"messages": [ToolMessage(content=content, name=tool, tool_call_id=call_id)]}}

    async def _coding(self, task):
        yield self._say("Let me look at the repository first.", "read_file", {"path": "README.md"})
        readme = files.read_file(self.ctx.workspace_root, "README.md")
        yield self._result("read_file", readme)
        lines = [l for l in readme.splitlines() if l.strip()][:3]
        yield self._say(f"README.md starts with:\n" + "\n".join(lines) + f"\n\n{NOTE}")

    async def _research(self, task):
        yield {"agent": {"messages": [AIMessage(content=[
            {"type": "text", "text": "Searching the web."},
            {"type": "server_tool_use", "id": "demo-s1", "name": "web_search", "input": {"query": task}}])]}}
        yield self._say(f"I would summarise the top sources on “{task}” here. {NOTE}")

    async def _assistant(self, task):
        yield self._say("I'll ask the Coding Agent to look into it.", "delegate",
                        {"agent_id": "coding", "task": task})
        answer = await run_delegate(self.ctx, "coding", task)
        yield self._result("delegate", answer)
        yield self._say(f"Coding Agent reported back:\n{answer}")


    async def _tracker(self, task):
        yield self._say("Để tôi xem trạng thái các nhóm.", "status_overview", {})
        data = await self.ctx.client.status_overview(self.ctx.execution_id)
        yield self._result("status_overview", json.dumps(data, ensure_ascii=False))
        lines = []
        for team in data["teams"]:
            items = team["requirements"]
            lines.append(f"{team_label(team['name'])}: " + ("không có việc đang chạy." if not items else "; ".join(
                f"{i['title']} ở bước {i['stepNumber']}/{i['stepCount']} ({i['step']}), {i['partsDone']}/{i['partsTotal']} phần xong"
                + (f", chờ owner {i['waitingOwnerFor']}" if i["waitingOwnerFor"] else "")
                + (f", cảnh báo: {', '.join(i['alerts'])}" if i["alerts"] else "") for i in items)))
        yield self._say("\n".join(lines) or "Chưa có nhóm nào.")


DEMO_QUESTION = "Demo: kết quả cần bàn giao ở dạng nào?"


def _members(config) -> list[dict]:
    seen = {}
    for team in config.get("teams") or []:
        for m in team.get("roster") or []:
            seen.setdefault(m.get("slug"), m)
    return list(seen.values())


ROSTER_HEADER = "Người trong nhóm (agent: vai trò):"
PARTS_HEADER = "Kết quả các phần việc:"


def _roster(text: str) -> list[dict]:
    """Người làm (trừ leader) của đúng nhóm yêu cầu, theo mục roster Spring ghi vào đầu vào; config["teams"] gộp mọi nhóm
    leader dẫn nên không dùng được. Chỉ đọc khối dòng liền sau tiêu đề để không nhầm dòng "- ..." của mục khác."""
    if ROSTER_HEADER not in text:
        return []
    block = text.split(ROSTER_HEADER, 1)[1].lstrip("\n").split("\n\n", 1)[0]
    return [{"slug": s, "name": s, "role": role} for s, role in re.findall(r"^- ([\w-]+): (.+)$", block, re.M) if role != "leader"]


def _part_results(text: str) -> list[dict]:
    """Phần việc thật của yêu cầu, theo dòng "- tiêu đề (agent, trạng thái): kết quả" mà Spring liệt kê (partResults)."""
    if PARTS_HEADER not in text:
        return []
    block = text.split(PARTS_HEADER, 1)[1]
    return [{"title": t, "agent": "" if a == "?" else a, "status": st, "result": res or "Demo: đã xong."}
            for t, a, st, res in re.findall(r"^- (.+?) \(([\w-]+|\?), (\w+)\): (.*)$", block, re.M)]


def scripted(schema: str, config: dict, text: str) -> dict:
    """Kết quả cố định, đúng schema cho task điều phối (NFR-9): chạy hết quy trình không cần LLM. Không giữ trạng thái: clarify
    hỏi một câu ở vòng đầu, vòng sau đầu vào đã chứa câu hỏi đó (Spring đưa hỏi đáp trước vào đầu vào) thì báo đã rõ."""
    members = _members(config)
    name = config.get("name") or "agent"
    if schema == "clarify":
        ready = DEMO_QUESTION in text
        return {"questions": [] if ready else [DEMO_QUESTION], "ready": ready}
    if schema == "meeting_turn":
        return {"text": f"{name}: tôi đồng ý với hướng đi, phần của tôi sẵn sàng. {NOTE}"}
    if schema == "meeting_close":
        return {"summary": f"Demo: nhóm thống nhất hướng làm. {NOTE}", "decisions": ["Làm theo plan đã bàn"], "needMoreRounds": False}
    if schema == "plan":
        # Spring đòi plan kỹ thuật (quy trình Software feature) có kiến trúc và nhánh; plan nghiệp vụ để null/rỗng.
        technical = "plan kỹ thuật" in text
        return {"summary": f"Demo: plan mẫu. {NOTE}", "details": "Chia việc theo vai trò, mỗi người một phần.",
                "architecture": "Demo: một service mới gọi API bên ngoài, giữ nguyên luồng cũ làm dự phòng." if technical else None,
                "branches": ["feature/demo"] if technical else [],
                "tasks": [f"Phần của {m.get('name')}" for m in _roster(text) or members] or ["Phần việc chính"]}
    if schema == "split":
        crew = _roster(text) or members
        return {"parts": [{"title": f"Phần của {m.get('name')}", "details": "Demo: làm phần việc theo vai trò.",
                           "role": m.get("role"), "agent": m.get("slug"), "dueInHours": 4, "needsPerson": False}
                          for m in crew]}
    if schema == "review":
        return {"passed": True, "issues": []}
    if schema == "alert_decision":
        # Phần việc đã lỗi thì chờ không bao giờ xong: bỏ phần đó để yêu cầu vẫn đi tới báo cáo (tiêu chí nghiệm thu 5).
        if "Phần việc lỗi" in text:
            return {"action": "drop", "agent": None, "reason": "Demo: phần việc lỗi, bỏ để đi tiếp tới báo cáo."}
        return {"action": "wait", "agent": None, "reason": "Demo: chờ thêm."}
    if schema == "report":
        # Báo cáo kể phần việc đã thật sự có; không có danh sách đó mới đoán theo người trong nhóm.
        return {"summary": f"Demo: yêu cầu đã xong. {NOTE}", "unfinished": [],
                "parts": _part_results(text) or [{"title": f"Phần của {m.get('name')}", "agent": m.get("slug") or "",
                                                  "status": "completed", "result": "Demo: đã xong."}
                                                 for m in _roster(text) or members]}
    if schema == "noop":
        return {"ok": True}
    raise ValueError(f"không có kịch bản demo cho schema {schema}")
