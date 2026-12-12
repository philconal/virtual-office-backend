"""Demo mode (agent model "demo"): scripted agents that need no API key or credits, but drive the office the same way.

Each DemoGraph streams the same LangGraph "updates" chunks a real agent would; the Coding Agent really reads
README.md and the Assistant really delegates to it, so desks, events and the panel all move.
"""
import asyncio
from types import SimpleNamespace

from langchain_core.messages import AIMessage, ToolMessage

from agent_runtime import tools as files
from agent_runtime.delegate import run_delegate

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
