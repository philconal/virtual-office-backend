import httpx

from agent_runtime.backend import BackendUnavailable

LIMIT_S = 15 * 60


async def run_delegate(ctx, agent_id: str, task: str) -> str:
    try:
        task_id = await ctx.client.create_child(ctx.execution_id, agent_id, task)
    except httpx.HTTPStatusError as e:
        if e.response.status_code == 404:
            return f"Error: agent {agent_id} không còn tồn tại"
        return f"Error: cannot delegate to {agent_id}: {e.response.status_code} {e.response.text}"
    deadline = ctx.clock() + LIMIT_S
    while ctx.clock() < deadline:
        try:
            child = await ctx.client.get_task(task_id)
        except BackendUnavailable:
            child = {"status": "unknown"}
        if child["status"] == "completed":
            return child["result"] or ""
        if child["status"] == "failed":
            return f"Error: {agent_id} failed: {child['error']}"
        if child["status"] == "cancelled":
            return f"Error: {agent_id} was cancelled"
        await ctx.sleep(1)
    return f"Error: {agent_id} did not finish in 15 minutes"
