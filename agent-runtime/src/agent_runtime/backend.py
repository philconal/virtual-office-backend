import asyncio
from dataclasses import dataclass, field

import httpx


class BackendUnavailable(Exception):
    pass


@dataclass
class Claimed:
    execution_id: str
    task_id: str
    workspace_id: str
    agent_id: str
    input: str
    config: dict
    connections: dict = field(default_factory=dict)
    resume: dict | None = None


def _clean(value):
    if isinstance(value, str):
        return value.replace("\u0000", "")
    if isinstance(value, dict):
        return {k: _clean(v) for k, v in value.items()}
    if isinstance(value, list):
        return [_clean(v) for v in value]
    return value


class BackendClient:
    def __init__(self, base_url, token, worker_id, transport=None, sleep=asyncio.sleep):
        self.worker_id = worker_id
        self.sleep = sleep
        self.http = httpx.AsyncClient(
            base_url=base_url,
            headers={"X-Internal-Token": token},
            transport=transport,
            timeout=30,
        )

    async def _send(self, method, path, body=None, timeout=30, idempotent=False):
        for attempt in range(3):
            try:
                r = await self.http.request(method, path, json=_clean(body), timeout=timeout)
            except httpx.TransportError as e:
                if not (idempotent or isinstance(e, (httpx.ConnectError, httpx.ConnectTimeout))):
                    raise BackendUnavailable(f"{method} {path}") from e
            else:
                if r.status_code < 500:
                    if r.status_code >= 400 and r.status_code != 409:
                        r.raise_for_status()
                    return r
                if not (idempotent or r.status_code in (502, 503, 504)):
                    raise BackendUnavailable(f"{method} {path} {r.status_code}")
            if attempt < 2:
                await self.sleep(2)
        raise BackendUnavailable(f"{method} {path}")

    async def claim(self):
        r = await self._send("POST", "/internal/executions/claim", {"workerId": self.worker_id})
        if r.status_code == 204:
            return None
        d = r.json()
        return Claimed(d["executionId"], d["taskId"], d["workspaceId"], d["agentId"], d["input"], d["config"],
                       d.get("connections") or {}, d.get("resume"))

    async def heartbeat(self, execution_id):
        r = await self._send(
            "POST", f"/internal/executions/{execution_id}/heartbeat", {"workerId": self.worker_id}, timeout=10, idempotent=True
        )
        return "cancel" if r.status_code == 200 else r.status_code != 409

    async def event(self, execution_id, type, payload):
        r = await self._send(
            "POST",
            f"/internal/executions/{execution_id}/events",
            {"workerId": self.worker_id, "type": type, "payload": payload},
        )
        return r.status_code != 409

    async def request_approval(self, execution_id, tool, args):
        r = await self._send(
            "POST", f"/internal/executions/{execution_id}/approvals", {"workerId": self.worker_id, "tool": tool, "args": args}
        )
        return None if r.status_code == 409 else r.json()["approvalId"]

    async def create_child(self, parent_execution_id, agent_id, text):
        r = await self._send(
            "POST",
            "/internal/tasks",
            {
                "workerId": self.worker_id,
                "parentExecutionId": parent_execution_id,
                "agentId": agent_id,
                "text": text,
            },
        )
        r.raise_for_status()
        return r.json()["taskId"]

    async def status_overview(self, execution_id):
        r = await self._send(
            "GET", f"/internal/status-overview?executionId={execution_id}&workerId={self.worker_id}", idempotent=True
        )
        r.raise_for_status()
        return r.json()

    async def get_task(self, task_id):
        r = await self._send("GET", f"/internal/tasks/{task_id}", idempotent=True)
        return r.json()
