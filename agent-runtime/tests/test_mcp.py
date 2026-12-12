import pytest

from agent_runtime.mcp import github_tools, is_unauthorized
from fake_mcp import fake_github


async def test_github_tools_are_prefixed_and_filtered():
    async with fake_github() as (url, _):
        tools = await github_tools("good", {"get_file_contents": "auto", "create_pull_request_review": "ask"}, url)
    assert sorted(t.name for t in tools) == ["github.create_pull_request_review", "github.get_file_contents"]


async def test_bad_token_is_unauthorized():
    async with fake_github() as (url, _):
        with pytest.raises(BaseException) as e:
            await github_tools("revoked", {"get_file_contents": "auto"}, url)
    assert is_unauthorized(e.value)
