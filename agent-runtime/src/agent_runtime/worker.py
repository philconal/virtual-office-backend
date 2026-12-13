import asyncio
import logging
import os
import secrets
import signal
import socket
from pathlib import Path

import httpx
from langgraph.checkpoint.postgres.aio import AsyncPostgresSaver
from psycopg.rows import dict_row
from psycopg_pool import AsyncConnectionPool

from agent_runtime.agent import Ctx, build_agent
from agent_runtime.backend import BackendClient, BackendUnavailable
from agent_runtime.execute import describe, run_execution
from agent_runtime.schemas import run_structured

log = logging.getLogger("worker")

BACKOFF = (1, 2, 4, 8, 15)


class Lease:
    def __init__(self, client, execution_id):
        self.client = client
        self.execution_id = execution_id
        self.lost = asyncio.Event()
        self.cancelled = False
        self.cancel_payload = {}
        self.task = None

    def lose(self):
        self.lost.set()
        if self.task:
            self.task.cancel()

    def cancel(self):
        self.cancelled = True
        self.task.cancel()

    async def event(self, type, payload):
        if self.lost.is_set():
            return
        if not await self.client.event(self.execution_id, type, payload):
            self.lose()


class Worker:
    def __init__(self, client, run, concurrency=4, heartbeat_s=30, idle_s=1, sleep=asyncio.sleep, drain_s=30):
        self.client = client
        self.run = run
        self.concurrency = concurrency
        self.heartbeat_s = heartbeat_s
        self.idle_s = idle_s
        self.sleep = sleep
        self.drain_s = drain_s

    async def _pause(self, seconds, stop):
        waiters = {asyncio.ensure_future(self.sleep(seconds)), asyncio.ensure_future(stop.wait())}
        _, pending = await asyncio.wait(waiters, return_when=asyncio.FIRST_COMPLETED)
        for p in pending:
            p.cancel()

    async def _heartbeats(self, lease):
        while True:
            await self.sleep(self.heartbeat_s)
            try:
                beat = await self.client.heartbeat(lease.execution_id)
                if beat == "cancel":
                    lease.cancel()
                    return
                if not beat:
                    lease.lose()
                    return
            except httpx.HTTPStatusError as e:
                if e.response.status_code < 500:
                    lease.lose()
                    return
                log.warning("heartbeat failed for %s: %s", lease.execution_id, e)
            except BackendUnavailable:
                log.warning("heartbeat failed for %s", lease.execution_id)

    async def _job(self, claimed):
        lease = Lease(self.client, claimed.execution_id)
        lease.task = asyncio.current_task()
        beat = asyncio.create_task(self._heartbeats(lease))
        try:
            try:
                await self.run(claimed, lease)
            except asyncio.CancelledError:
                if not lease.cancelled:
                    raise
                await lease.event("TASK_CANCELLED", lease.cancel_payload)
        except Exception:
            log.exception("execution %s crashed", claimed.execution_id)
        finally:
            beat.cancel()

    async def run_forever(self, stop):
        running = set()
        failures = 0
        while not stop.is_set():
            if len(running) >= self.concurrency:
                waiter = asyncio.ensure_future(stop.wait())
                await asyncio.wait(running | {waiter}, return_when=asyncio.FIRST_COMPLETED)
                waiter.cancel()
                continue
            try:
                claimed = await self.client.claim()
            except BackendUnavailable:
                await self._pause(BACKOFF[min(failures, len(BACKOFF) - 1)], stop)
                failures += 1
                continue
            failures = 0
            if claimed is None:
                await self._pause(self.idle_s, stop)
                continue
            job = asyncio.create_task(self._job(claimed))
            running.add(job)
            job.add_done_callback(running.discard)
        if running:
            _, pending = await asyncio.wait(running, timeout=self.drain_s)
            for p in pending:
                p.cancel()
            await asyncio.gather(*pending, return_exceptions=True)


def make_run(root, client, saver):
    async def run(claimed, lease):
        if claimed.config.get("outputSchema"):
            await run_structured(claimed, lease)
            return
        try:
            graph = await build_agent(claimed.config, Ctx(root, client, claimed.execution_id, connections=claimed.connections), saver)
        except Exception as e:
            await lease.event("TASK_FAILED", {"error": describe(e)})
            return
        await run_execution(claimed, lease, graph)

    return run


async def main():
    worker_id = f"{socket.gethostname()}-{os.getpid()}-{secrets.token_hex(3)}"
    client = BackendClient(os.environ["BACKEND_URL"], os.environ["INTERNAL_TOKEN"], worker_id)
    root = Path(os.environ.get("WORKSPACE_ROOT", "."))
    stop = asyncio.Event()
    loop = asyncio.get_running_loop()
    for sig in (signal.SIGTERM, signal.SIGINT):
        loop.add_signal_handler(sig, stop.set)
    pool = AsyncConnectionPool(
        os.environ["DATABASE_URL"],
        kwargs={"autocommit": True, "prepare_threshold": 0, "row_factory": dict_row},
        open=False,
    )
    async with client.http, pool:
        saver = AsyncPostgresSaver(pool)
        await saver.setup()

        run = make_run(root, client, saver)

        await Worker(client, run, int(os.environ.get("WORKER_CONCURRENCY", "4"))).run_forever(stop)


if __name__ == "__main__":
    asyncio.run(main())
