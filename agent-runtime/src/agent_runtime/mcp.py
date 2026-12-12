import os

import httpx
from langchain_core.tools import StructuredTool
from langchain_mcp_adapters.client import MultiServerMCPClient
from langgraph.types import interrupt

GITHUB_MCP_URL = os.environ.get("GITHUB_MCP_URL", "https://api.githubcopilot.com/mcp/")
UNAUTHORIZED = "GitHub token bị từ chối, cập nhật kết nối"


def model_name(name: str) -> str:
    return name.replace(".", "__")


def public_name(name: str) -> str:
    return name.replace("github__", "github.", 1) if name.startswith("github__") else name


def is_unauthorized(e: BaseException) -> bool:
    if isinstance(e, BaseExceptionGroup):
        return any(is_unauthorized(x) for x in e.exceptions)
    return isinstance(e, httpx.HTTPStatusError) and e.response.status_code == 401


async def github_tools(token: str, wanted: dict[str, str], url: str = GITHUB_MCP_URL):
    client = MultiServerMCPClient({"github": {
        "transport": "streamable_http", "url": url, "headers": {"Authorization": f"Bearer {token}"}}})
    tools = await client.get_tools()
    return [t.model_copy(update={"name": f"github.{t.name}"}) for t in tools if t.name in wanted]


def guarded(tool):
    async def run(**args):
        decision = interrupt({"tool": tool.name, "args": args})
        if not decision["approved"]:
            return f"User rejected this action: {decision.get('reason') or 'no reason given'}"
        return await tool.ainvoke(args)

    return StructuredTool(name=tool.name, description=tool.description, args_schema=tool.args_schema, coroutine=run)
