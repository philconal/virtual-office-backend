"""In-process event bus: every WebSocket client gets a snapshot, then each event as it happens."""
import asyncio
import uuid
from datetime import datetime, timezone


class EventBus:
    def __init__(self, agent_ids):
        self.status = {a: "idle" for a in agent_ids}
        self._subs: set[asyncio.Queue] = set()

    def _envelope(self, type_, agent_id, task_id, payload) -> dict:
        return {"eventId": str(uuid.uuid4()), "type": type_, "agentId": agent_id, "taskId": task_id,
                "ts": datetime.now(timezone.utc).isoformat(), "payload": payload}

    def subscribe(self) -> asyncio.Queue:
        # shortcut: unbounded queue per client; add a max size and drop slow clients if many browsers connect.
        q: asyncio.Queue = asyncio.Queue()
        q.put_nowait(self._envelope("SNAPSHOT", None, None, {"agents": dict(self.status)}))
        self._subs.add(q)
        return q

    def unsubscribe(self, q: asyncio.Queue) -> None:
        self._subs.discard(q)

    def publish(self, type_: str, agent_id: str, task_id: str | None = None, **payload) -> dict:
        if type_ == "AGENT_STATUS_CHANGED":
            self.status[agent_id] = payload["status"]
        event = self._envelope(type_, agent_id, task_id, payload)
        for q in self._subs:
            q.put_nowait(event)
        return event
