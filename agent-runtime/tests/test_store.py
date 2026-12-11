from agent_runtime.store import TaskStore


def test_task_lifecycle_completed():
    s = TaskStore(":memory:")
    t = s.create("coding", "read README")
    assert t["status"] == "running" and t["agent_id"] == "coding" and t["input"] == "read README"
    s.finish(t["id"], "It is a 3D office.")
    got = s.get(t["id"])
    assert got["status"] == "completed" and got["result"] == "It is a 3D office." and got["finished_at"]


def test_task_lifecycle_failed():
    s = TaskStore(":memory:")
    t = s.create("research", "x")
    s.fail(t["id"], "refused")
    got = s.get(t["id"])
    assert got["status"] == "failed" and got["error"] == "refused"


def test_list_filters_by_agent_newest_first():
    s = TaskStore(":memory:")
    a = s.create("coding", "first")
    s.create("research", "other")
    b = s.create("coding", "second")
    assert [t["id"] for t in s.list("coding")] == [b["id"], a["id"]]
    assert len(s.list()) == 3


def test_get_unknown_task_is_none():
    assert TaskStore(":memory:").get("nope") is None


def test_running_tasks_are_marked_failed_on_restart(tmp_path):
    db = tmp_path / "tasks.sqlite"
    t = TaskStore(db).create("coding", "x")  # process dies mid-task
    assert TaskStore(db).get(t["id"])["status"] == "failed"
