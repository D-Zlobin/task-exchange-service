#!/usr/bin/env python3
"""Wrapper around the Kimi Code CLI that enforces the isolated KIMI_CODE_HOME
and records a process-run journal entry for every launch.

Usage:
    audit_run.py [--task TEXT] [--stage TEXT] [--resumed-from-run-id UUID] -- <kimi args>

Everything after `--` is passed to `kimi` unchanged. Works for the
interactive TUI and for `kimi -p` (including --output-format stream-json).
The wrapper always exits with the Kimi Code exit code.

Rules (see docs/kimi-code-audit/01):
- KIMI_CODE_HOME is forced to <project>/.kimi-code-home, regardless of the
  inherited environment; there is no flag to override it;
- the resolved home must be exactly <project_root>/.kimi-code-home, otherwise
  the wrapper aborts before launching Kimi Code;
- .kimi-code-home/ and ai-audit/ must be git-ignored before any launch.
"""

from __future__ import annotations

import argparse
import json
import os
import subprocess
import sys
import time
import uuid
from datetime import datetime, timezone
from pathlib import Path

SCHEMA_VERSION = 1
KIMI_HOME_NAME = ".kimi-code-home"
AUDIT_DIR_NAME = "ai-audit"
GITIGNORE_REQUIRED = (".kimi-code-home/", "ai-audit/")

PROJECT_ROOT = Path(__file__).resolve().parents[2]


class IsolationError(RuntimeError):
    pass


def resolve_kimi_home(project_root: Path) -> Path:
    """Return the mandatory isolated home; raise IsolationError otherwise."""
    home = (project_root / KIMI_HOME_NAME).resolve()
    root = project_root.resolve()
    if home.parent != root or home.name != KIMI_HOME_NAME:
        raise IsolationError(
            f"resolved KIMI_CODE_HOME {home} is not <project>/{KIMI_HOME_NAME}"
        )
    return home


def ensure_gitignore(project_root: Path) -> None:
    gitignore = project_root / ".gitignore"
    existing = []
    if gitignore.exists():
        existing = gitignore.read_text(encoding="utf-8").splitlines()
    missing = [line for line in GITIGNORE_REQUIRED if line not in existing]
    if missing:
        with open(gitignore, "a", encoding="utf-8") as f:
            if existing and existing[-1].strip():
                f.write("\n")
            for line in missing:
                f.write(line + "\n")


def now_local() -> str:
    return datetime.now().astimezone().isoformat()


def git_head(cwd: Path) -> str | None:
    try:
        out = subprocess.run(
            ["git", "rev-parse", "HEAD"],
            cwd=cwd, capture_output=True, text=True, timeout=10,
        )
    except (OSError, subprocess.TimeoutExpired):
        return None
    head = out.stdout.strip()
    return head if out.returncode == 0 and head else None


def tool_version(env: dict, cwd: Path) -> str | None:
    try:
        out = subprocess.run(
            ["kimi", "--version"], env=env, cwd=cwd,
            capture_output=True, text=True, timeout=30,
        )
    except (OSError, subprocess.TimeoutExpired):
        return None
    version = out.stdout.strip()
    return version if out.returncode == 0 and version else None


def wants_prompt(args: list[str]) -> bool:
    return any(a == "-p" or a == "--prompt" or a.startswith("--prompt=") for a in args)


def wants_stream_json(args: list[str]) -> bool:
    for i, a in enumerate(args):
        if a == "--output-format" and i + 1 < len(args) and args[i + 1] == "stream-json":
            return True
        if a == "--output-format=stream-json":
            return True
    return False


def session_id_from_stream(stream_path: Path) -> str | None:
    if not stream_path.exists():
        return None
    session_id = None
    try:
        with open(stream_path, "r", encoding="utf-8") as f:
            for line in f:
                line = line.strip()
                if not line:
                    continue
                try:
                    obj = json.loads(line)
                except json.JSONDecodeError:
                    continue
                if obj.get("type") == "session.resume_hint" and obj.get("session_id"):
                    session_id = obj["session_id"]
    except OSError:
        return None
    return session_id


def session_id_from_events(events_dir: Path, run_id: str) -> str | None:
    if not events_dir.is_dir():
        return None
    found = set()
    for path in events_dir.glob("*.json"):
        try:
            with open(path, "r", encoding="utf-8") as f:
                obj = json.load(f)
        except (OSError, json.JSONDecodeError):
            continue
        if obj.get("run_id") == run_id and obj.get("session_id"):
            found.add(obj["session_id"])
    return found.pop() if len(found) == 1 else None


def parse_argv(argv: list[str]) -> tuple[argparse.Namespace, list[str]]:
    parser = argparse.ArgumentParser(
        prog="audit_run.py",
        description="Run Kimi Code with the isolated audit environment.",
    )
    parser.add_argument("--task", default=None, help="task description for run.json")
    parser.add_argument("--stage", default=None, help="stage label for run.json")
    parser.add_argument("--resumed-from-run-id", default=None,
                        help="run_id this run resumes from")
    if "--" in argv:
        idx = argv.index("--")
        wrapper_argv, kimi_args = argv[:idx], argv[idx + 1:]
        ns, unknown = parser.parse_known_args(wrapper_argv)
        if unknown:
            parser.error(f"unrecognized wrapper arguments: {unknown}")
        return ns, kimi_args
    # No separator: wrapper options are extracted, everything else goes to kimi.
    ns, kimi_args = parser.parse_known_args(argv)
    return ns, kimi_args


def main(argv: list[str]) -> int:
    ns, kimi_args = parse_argv(argv)

    project_root = PROJECT_ROOT
    try:
        kimi_home = resolve_kimi_home(project_root)
    except IsolationError as exc:
        print(f"audit_run: isolation check failed: {exc}", file=sys.stderr)
        return 2
    ensure_gitignore(project_root)

    run_id = str(uuid.uuid4())
    run_dir = project_root / AUDIT_DIR_NAME / "runs" / run_id
    run_dir.mkdir(parents=True, exist_ok=False)

    child_env = os.environ.copy()
    inherited_home = child_env.get("KIMI_CODE_HOME")
    child_env["KIMI_CODE_HOME"] = str(kimi_home)
    child_env["KIMI_RUN_ID"] = run_id

    interactive = not wants_prompt(kimi_args)
    stream_json = wants_stream_json(kimi_args)

    run = {
        "schema_version": SCHEMA_VERSION,
        "run_id": run_id,
        "record_type": "process_run",
        "started_at": now_local(),
        "monotonic_start_ns": time.monotonic_ns(),
        "cwd": os.getcwd(),
        "project_root": str(project_root),
        "kimi_code_home_relative": KIMI_HOME_NAME,
        "inherited_kimi_code_home": inherited_home,
        "isolation_verified": True,
        "argv": kimi_args,
        "mode": "interactive" if interactive else "print",
        "tool": "kimi-code-cli",
        "tool_version": tool_version(child_env, project_root),
        "git_head_before": git_head(project_root),
        "git_head_after": None,
        "task": ns.task,
        "stage": ns.stage,
        "parent_session_id": None,
        "resumed_from_run_id": ns.resumed_from_run_id,
        "session_id": None,
        "session_id_source": None,
        "session_id_absent_reason": None,
        "process_status": "unknown",
        "process_exit_code": None,
        "outcome": "unknown",
        "verification_status": "not_checked",
        "ended_at": None,
        "duration_seconds": None,
        "start_exception": None,
    }

    run_json = run_dir / "run.json"

    def flush() -> None:
        with open(run_json, "w", encoding="utf-8") as f:
            json.dump(run, f, ensure_ascii=False, indent=2)
            f.write("\n")

    flush()

    rc = 1
    try:
        if interactive:
            proc = subprocess.run(["kimi", *kimi_args], env=child_env, cwd=os.getcwd())
            rc = proc.returncode
        else:
            stdout_name = "stream.jsonl" if stream_json else "stdout.log"
            with open(run_dir / stdout_name, "wb") as out, \
                    open(run_dir / "stderr.log", "wb") as err:
                proc = subprocess.run(
                    ["kimi", *kimi_args], env=child_env, cwd=os.getcwd(),
                    stdout=out, stderr=err,
                )
            rc = proc.returncode
        run["process_status"] = "completed" if rc == 0 else "failed"
    except (OSError, subprocess.SubprocessError) as exc:
        run["process_status"] = "start_failed"
        run["start_exception"] = f"{type(exc).__name__}: {exc}"
        rc = 1
    finally:
        run["process_exit_code"] = rc if run["process_status"] != "start_failed" else None
        run["ended_at"] = now_local()
        run["duration_seconds"] = round(
            (time.monotonic_ns() - run["monotonic_start_ns"]) / 1e9, 6
        )
        run["git_head_after"] = git_head(project_root)

        session_id = session_id_from_stream(run_dir / "stream.jsonl")
        source = "stream_json_resume_hint" if session_id else None
        if session_id is None:
            session_id = session_id_from_events(
                project_root / AUDIT_DIR_NAME / "events" / "raw", run_id
            )
            source = "hook_events" if session_id else None
        run["session_id"] = session_id
        run["session_id_source"] = source
        if session_id is None:
            if run["process_status"] == "start_failed":
                run["session_id_absent_reason"] = "process failed to start"
            elif run["process_status"] == "failed":
                run["session_id_absent_reason"] = (
                    "kimi exited non-zero before a session was confirmed"
                )
            else:
                run["session_id_absent_reason"] = (
                    "no session.resume_hint in stream output and no hook event "
                    "with this run_id provided a session_id"
                )
        flush()

    return rc


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
