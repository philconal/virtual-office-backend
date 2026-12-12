import asyncio
from dataclasses import dataclass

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

    async def _send(self, method, path, body=None):
        for attempt in range(3):
            try:
                r = await self.http.request(method, path, json=_clean(body) if body is not None else None)
                if r.status_code < 500:
                    if r.status_code >= 400 and r.status_code != 409:
                        r.raise_for_status()
                    return r
            except httpx.TransportError:
                pass
            if attempt < 2:
                await self.sleep(2)
        raise BackendUnavailable(f"{method} {path}")

    async def claim(self):
        r = await self._send("POST", "/internal/executions/claim", {"workerId": self.worker_id})
        if r.status_code == 204:
            return None
        d = r.json()
        return Claimed(d["executionId"], d["taskId"], d["workspaceId"], d["agentId"], d["input"], d["config"])

    async def heartbeat(self, execution_id):
        r = await self._send("POST", f"/internal/executions/{execution_id}/heartbeat", {"workerId": self.worker_id})
        return r.status_code != 409

    async def event(self, execution_id, type, payload):
        r = await self._send(
            "POST",
            f"/internal/executions/{execution_id}/events",
            {"workerId": self.worker_id, "type": type, "payload": payload},
        )
        return r.status_code != 409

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

    async def get_task(self, task_id):
        r = await self._send("GET", f"/internal/tasks/{task_id}")
        return r.json()
