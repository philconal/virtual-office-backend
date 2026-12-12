import httpx

LIMIT_S = 15 * 60


async def run_delegate(ctx, agent_id: str, task: str) -> str:
    try:
        task_id = await ctx.client.create_child(ctx.execution_id, agent_id, task)
    except httpx.HTTPStatusError as e:
        return f"Error: cannot delegate to {agent_id}: {e.response.status_code} {e.response.text}"
    deadline = ctx.clock() + LIMIT_S
    while ctx.clock() < deadline:
        child = await ctx.client.get_task(task_id)
        if child["status"] == "completed":
            return child["result"] or ""
        if child["status"] == "failed":
            return f"Error: {agent_id} failed: {child['error']}"
        await ctx.sleep(1)
    return f"Error: {agent_id} did not finish in 15 minutes"
