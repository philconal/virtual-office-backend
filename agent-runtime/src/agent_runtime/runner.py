"""Runs one task on one agent's LangGraph graph and turns its stream into office events."""
import asyncio

from langchain_core.messages import AIMessage, ToolMessage

PREVIEW = 300


class AgentBusy(Exception):
    pass


def _text(msg: AIMessage) -> str:
    if isinstance(msg.content, str):
        return msg.content.strip()
    return "".join(b.get("text", "") for b in msg.content if isinstance(b, dict) and b.get("type") == "text").strip()


def _tool_calls(msg: AIMessage) -> list[tuple[str, dict]]:
    calls = [(c["name"], c["args"]) for c in msg.tool_calls]
    if isinstance(msg.content, list):  # server tools (web_search) run on Anthropic's side: only a content block
        calls += [(b["name"], b.get("input", {})) for b in msg.content
                  if isinstance(b, dict) and b.get("type") == "server_tool_use"]
    return calls


class Runner:
    def __init__(self, bus, store, graphs: dict):
        self.bus, self.store, self.graphs = bus, store, graphs
        self.busy: set[str] = set()
        self._background: set[asyncio.Task] = set()

    def _claim(self, agent_id: str, text: str) -> dict:
        if agent_id not in self.graphs:
            raise KeyError(agent_id)
        if agent_id in self.busy:  # one task at a time per agent
            raise AgentBusy(agent_id)
        self.busy.add(agent_id)
        return self.store.create(agent_id, text)

    async def run(self, agent_id: str, text: str) -> str:
        """Run and wait; raises if the task fails (used by `delegate`)."""
        return await self._execute(agent_id, text, self._claim(agent_id, text))

    def start(self, agent_id: str, text: str) -> dict:
        """Claim the agent now (so KeyError/AgentBusy reach the caller) and run in the background."""
        task = self._claim(agent_id, text)
        job = asyncio.create_task(self._execute(agent_id, text, task))
        self._background.add(job)
        job.add_done_callback(lambda j: (self._background.discard(j), j.cancelled() or j.exception()))
        return task

    async def _execute(self, agent_id: str, text: str, task: dict) -> str:
        tid, pub = task["id"], self.bus.publish
        pub("AGENT_STATUS_CHANGED", agent_id, status="working")
        pub("TASK_STARTED", agent_id, tid, input=text)
        result = ""
        try:
            stream = self.graphs[agent_id].astream(
                {"messages": [("user", text)]}, {"configurable": {"thread_id": agent_id}}, stream_mode="updates")
            async for update in stream:
                for node in update.values():
                    for msg in (node or {}).get("messages", []):
                        if isinstance(msg, AIMessage):
                            if msg.response_metadata.get("stop_reason") == "refusal":
                                raise RuntimeError("Claude refused this request")
                            if said := _text(msg):
                                result = said
                                pub("AGENT_MESSAGE", agent_id, tid, text=said)
                            for name, args in _tool_calls(msg):
                                pub("AGENT_TOOL_STARTED", agent_id, tid, tool=name, args=args)
                        elif isinstance(msg, ToolMessage):
                            pub("AGENT_TOOL_COMPLETED", agent_id, tid, tool=msg.name,
                                preview=str(msg.content)[:PREVIEW], error=msg.status == "error")
            self.store.finish(tid, result)
            pub("TASK_COMPLETED", agent_id, tid, result=result)
            return result
        except Exception as e:
            self.store.fail(tid, str(e))
            pub("TASK_FAILED", agent_id, tid, error=str(e))
            raise
        finally:
            self.busy.discard(agent_id)
            pub("AGENT_STATUS_CHANGED", agent_id, status="idle")
