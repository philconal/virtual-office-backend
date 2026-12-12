import asyncio
from contextlib import asynccontextmanager

import uvicorn
from mcp.server.fastmcp import FastMCP
from mcp.server.transport_security import TransportSecuritySettings
from starlette.middleware.base import BaseHTTPMiddleware
from starlette.responses import Response


@asynccontextmanager
async def fake_github(state=None):
    state = state or {"token": "good"}
    calls = []
    server = FastMCP("github", transport_security=TransportSecuritySettings(enable_dns_rebinding_protection=False))

    @server.tool()
    def get_file_contents(path: str) -> str:
        calls.append(("get_file_contents", {"path": path}))
        return f"contents of {path}"

    @server.tool()
    def create_pull_request_review(pull_number: int, body: str) -> str:
        calls.append(("create_pull_request_review", {"pull_number": pull_number, "body": body}))
        return "review created"

    @server.tool()
    def delete_repo(name: str) -> str:
        raise ValueError("not allowed")

    app = server.streamable_http_app()

    async def auth(request, call_next):
        if request.headers.get("authorization") != f"Bearer {state['token']}":
            return Response("bad credentials", status_code=401)
        return await call_next(request)

    app.add_middleware(BaseHTTPMiddleware, dispatch=auth)

    srv = uvicorn.Server(uvicorn.Config(app, host="127.0.0.1", port=0, log_level="error"))
    task = asyncio.create_task(srv.serve())
    while not srv.started:
        await asyncio.sleep(0.01)
    port = srv.servers[0].sockets[0].getsockname()[1]
    try:
        yield f"http://127.0.0.1:{port}/mcp", calls
    finally:
        srv.should_exit = True
        await task
