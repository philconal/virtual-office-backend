"""Demo mode (AGENT_DEMO=1): scripted agents that need no API key or credits, but drive the office the same way.

Each DemoGraph streams the same LangGraph "updates" chunks a real agent would; the Coding Agent really reads
README.md and the Assistant really delegates to the Coding Agent, so desks, events and the panel all move.
"""
import asyncio
from pathlib import Path

from langchain_core.messages import AIMessage, ToolMessage

from . import tools as files

NOTE = "(demo: a scripted answer. Add API credits and run without AGENT_DEMO for real work.)"


class DemoGraph:
    def __init__(self, agent_id: str, runner, root: Path, delay: float = 2.5):
        self.agent_id, self.runner, self.root, self.delay = agent_id, runner, root, delay

    async def astream(self, inputs, config=None, stream_mode=None):
        task = inputs["messages"][-1][1]
        step = getattr(self, f"_{self.agent_id}")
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
        readme = files.read_file(self.root, "README.md")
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
        try:
            answer = await self.runner.run("coding", task)
        except Exception as e:  # busy or failed: report it like the real delegate tool does
            answer = f"Error: {e}"
        yield self._result("delegate", answer)
        yield self._say(f"Coding Agent reported back:\n{answer}")
