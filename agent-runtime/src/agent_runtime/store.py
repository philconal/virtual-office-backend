"""Task history in SQLite."""
import sqlite3
import uuid
from datetime import datetime, timezone

SCHEMA = """CREATE TABLE IF NOT EXISTS tasks (
    id TEXT PRIMARY KEY, agent_id TEXT NOT NULL, input TEXT NOT NULL,
    status TEXT NOT NULL CHECK (status IN ('running', 'completed', 'failed')),
    result TEXT, error TEXT, created_at TEXT NOT NULL, finished_at TEXT)"""


def _now() -> str:
    return datetime.now(timezone.utc).isoformat()


class TaskStore:
    def __init__(self, path=":memory:"):
        self.db = sqlite3.connect(str(path), check_same_thread=False)
        self.db.row_factory = sqlite3.Row
        self.db.execute(SCHEMA)
        # A task still 'running' at startup belonged to a process that died: it will never finish.
        self.db.execute("UPDATE tasks SET status='failed', error='runtime restarted', finished_at=? "
                        "WHERE status='running'", (_now(),))
        self.db.commit()

    def create(self, agent_id: str, text: str) -> dict:
        tid = str(uuid.uuid4())
        self.db.execute("INSERT INTO tasks (id, agent_id, input, status, created_at) VALUES (?, ?, ?, 'running', ?)",
                        (tid, agent_id, text, _now()))
        self.db.commit()
        return self.get(tid)

    def finish(self, task_id: str, result: str) -> None:
        self._end(task_id, "completed", result=result)

    def fail(self, task_id: str, error: str) -> None:
        self._end(task_id, "failed", error=error)

    def _end(self, task_id, status, result=None, error=None):
        self.db.execute("UPDATE tasks SET status=?, result=?, error=?, finished_at=? WHERE id=?",
                        (status, result, error, _now(), task_id))
        self.db.commit()

    def get(self, task_id: str) -> dict | None:
        row = self.db.execute("SELECT * FROM tasks WHERE id=?", (task_id,)).fetchone()
        return dict(row) if row else None

    def list(self, agent_id: str | None = None, limit: int = 50) -> list[dict]:
        sql, args = "SELECT * FROM tasks", ()
        if agent_id:
            sql, args = sql + " WHERE agent_id=?", (agent_id,)
        rows = self.db.execute(sql + " ORDER BY created_at DESC, rowid DESC LIMIT ?", (*args, limit))
        return [dict(r) for r in rows]
