"""Read-only file tools for the Coding Agent, locked inside one folder (WORKSPACE_ROOT)."""
import re
from pathlib import Path

MAX_CHARS = 60_000
MAX_ENTRIES = 500
MAX_MATCHES = 200
SKIP_DIRS = {".git", "node_modules", ".venv", "__pycache__", "dist", "build"}


def is_secret(f: Path) -> bool:
    return f.name == ".env" or (f.name.startswith(".env.") and f.name != ".env.example")


def safe_path(root: Path, p: str) -> Path:
    """Resolve p under root; symlinks are followed first, so one pointing outside is refused too."""
    base = Path(root).resolve()
    target = (base / p).resolve()
    if not target.is_relative_to(base):
        raise ValueError(f"{p} is outside the workspace")
    if is_secret(target):
        raise ValueError(f"{p} holds secrets and cannot be read")
    return target


def read_file(root: Path, path: str) -> str:
    try:
        text = safe_path(root, path).read_text(errors="replace")
    except (OSError, ValueError) as e:
        return f"Error: {e}"
    return text if len(text) <= MAX_CHARS else text[:MAX_CHARS] + "\n[truncated]"


def list_dir(root: Path, path: str = ".") -> str:
    try:
        d = safe_path(root, path)
        entries = sorted(d.iterdir(), key=lambda e: e.name)
    except (OSError, ValueError) as e:
        return f"Error: {e}"
    lines = [e.name + "/" if e.is_dir() else e.name for e in entries[:MAX_ENTRIES]]
    if len(entries) > MAX_ENTRIES:
        lines.append(f"[{len(entries) - MAX_ENTRIES} more]")
    return "\n".join(lines)


def grep(root: Path, pattern: str, path: str = ".") -> str:
    try:
        rx = re.compile(pattern)
        start = safe_path(root, path)
    except (re.error, ValueError) as e:
        return f"Error: {e}"
    base, hits = Path(root).resolve(), []
    files = [start] if start.is_file() else sorted(start.rglob("*"))
    for f in files:
        if not f.is_file() or is_secret(f.resolve()) or SKIP_DIRS & set(f.relative_to(base).parts):
            continue
        try:
            if not f.resolve().is_relative_to(base):  # symlinked file pointing outside
                continue
            for n, line in enumerate(f.read_text().splitlines(), 1):
                if rx.search(line):
                    hits.append(f"{f.relative_to(base)}:{n}: {line.strip()[:300]}")
                    if len(hits) >= MAX_MATCHES:
                        return "\n".join(hits + ["[more matches truncated]"])
        except (OSError, UnicodeDecodeError):  # binary or unreadable file
            continue
    return "\n".join(hits) or "No matches"
