import pytest

from agent_runtime.tools import MAX_CHARS, grep, list_dir, read_file, safe_path


@pytest.fixture
def root(tmp_path):
    (tmp_path / "src").mkdir()
    (tmp_path / "src" / "app.py").write_text("def hello():\n    return 'hi'\n")
    (tmp_path / "README.md").write_text("# demo\nhello world\n")
    (tmp_path / "node_modules").mkdir()
    (tmp_path / "node_modules" / "dep.js").write_text("hello from a dependency\n")
    return tmp_path


def test_safe_path_allows_paths_inside_root(root):
    assert safe_path(root, "src/app.py") == (root / "src" / "app.py").resolve()
    assert safe_path(root, ".") == root.resolve()


@pytest.mark.parametrize("p", ["../outside.txt", "src/../../outside.txt", "/etc/passwd", "../../etc/passwd"])
def test_safe_path_rejects_escapes(root, p):
    with pytest.raises(ValueError):
        safe_path(root, p)


def test_safe_path_rejects_symlink_pointing_outside(root, tmp_path_factory):
    secret = tmp_path_factory.mktemp("elsewhere") / "secret.txt"
    secret.write_text("token")
    (root / "link.txt").symlink_to(secret)
    with pytest.raises(ValueError):
        safe_path(root, "link.txt")


def test_read_file_returns_text_and_truncates(root):
    assert "return 'hi'" in read_file(root, "src/app.py")
    (root / "big.txt").write_text("x" * (MAX_CHARS + 500))
    out = read_file(root, "big.txt")
    assert len(out) < MAX_CHARS + 100 and out.endswith("[truncated]")


def test_read_file_errors_are_reported_not_raised(root):
    assert read_file(root, "missing.py").startswith("Error:")
    assert read_file(root, "../../etc/passwd").startswith("Error:")


def test_list_dir_marks_directories(root):
    out = list_dir(root, ".").splitlines()
    assert "src/" in out and "README.md" in out


def test_grep_finds_matches_and_skips_dependency_folders(root):
    out = grep(root, "hello")
    assert "README.md:2: hello world" in out
    assert "src/app.py:1: def hello():" in out
    assert "node_modules" not in out


def test_grep_rejects_bad_regex(root):
    assert grep(root, "(").startswith("Error:")


def test_env_files_are_never_read(root):
    (root / ".env").write_text("MASTER_KEY=s3cret\n")
    (root / ".env.local").write_text("TOKEN=s3cret\n")
    (root / ".env.example").write_text("MASTER_KEY=\n")
    (root / "alias").symlink_to(root / ".env")
    assert read_file(root, ".env").startswith("Error:")
    assert read_file(root, "alias").startswith("Error:")
    assert read_file(root, ".env.example") == "MASTER_KEY=\n"
    assert "s3cret" not in grep(root, "s3cret")
    assert grep(root, "MASTER_KEY") == ".env.example:1: MASTER_KEY="
