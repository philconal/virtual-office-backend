import asyncio
import logging
import os
import secrets
import signal
import socket

from agent_runtime.backend import BackendClient, BackendUnavailable

log = logging.getLogger("worker")


class Lease:
    def __init__(self, client, execution_id):
        self.client = client
        self.execution_id = execution_id
        self.lost = asyncio.Event()

    async def event(self, type, payload):
        if self.lost.is_set():
            return
        if not await self.client.event(self.execution_id, type, payload):
            self.lost.set()


class Worker:
    def __init__(self, client, run, concurrency=4, heartbeat_s=30, idle_s=1, sleep=asyncio.sleep):
        self.client = client
        self.run = run
        self.concurrency = concurrency
        self.heartbeat_s = heartbeat_s
        self.idle_s = idle_s
        self.sleep = sleep

    async def _pause(self, seconds, stop):
        waiters = {asyncio.ensure_future(self.sleep(seconds)), asyncio.ensure_future(stop.wait())}
        _, pending = await asyncio.wait(waiters, return_when=asyncio.FIRST_COMPLETED)
        for p in pending:
            p.cancel()

    async def _heartbeats(self, lease):
        while True:
            await self.sleep(self.heartbeat_s)
            try:
                if not await self.client.heartbeat(lease.execution_id):
                    lease.lost.set()
                    return
            except BackendUnavailable:
                log.warning("heartbeat failed for %s", lease.execution_id)

    async def _job(self, claimed):
        lease = Lease(self.client, claimed.execution_id)
        beat = asyncio.create_task(self._heartbeats(lease))
        try:
            await self.run(claimed, lease)
        except Exception:
            log.exception("execution %s crashed", claimed.execution_id)
        finally:
            beat.cancel()

    async def run_forever(self, stop):
        running = set()
        delays = iter([1, 2, 4, 8])
        while not stop.is_set():
            if len(running) >= self.concurrency:
                waiter = asyncio.ensure_future(stop.wait())
                await asyncio.wait(running | {waiter}, return_when=asyncio.FIRST_COMPLETED)
                waiter.cancel()
                continue
            try:
                claimed = await self.client.claim()
            except BackendUnavailable:
                await self._pause(next(delays, 15), stop)
                continue
            delays = iter([1, 2, 4, 8])
            if claimed is None:
                await self._pause(self.idle_s, stop)
                continue
            job = asyncio.create_task(self._job(claimed))
            running.add(job)
            job.add_done_callback(running.discard)
        if running:
            _, pending = await asyncio.wait(running, timeout=30)
            for p in pending:
                p.cancel()


async def _placeholder(claimed, lease):
    await lease.event("TASK_FAILED", {"error": "no runner configured"})


async def main(run=_placeholder):
    worker_id = f"{socket.gethostname()}-{os.getpid()}-{secrets.token_hex(3)}"
    client = BackendClient(os.environ["BACKEND_URL"], os.environ["INTERNAL_TOKEN"], worker_id)
    stop = asyncio.Event()
    loop = asyncio.get_running_loop()
    for sig in (signal.SIGTERM, signal.SIGINT):
        loop.add_signal_handler(sig, stop.set)
    await Worker(client, run, int(os.environ.get("WORKER_CONCURRENCY", "4"))).run_forever(stop)


if __name__ == "__main__":
    asyncio.run(main())
