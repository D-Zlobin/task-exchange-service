#!/usr/bin/env python3
"""Audit hook for Kimi Code CLI.

Reads one hook event JSON from stdin and, when the event's cwd belongs to a
whitelisted project, appends one JSON file per event to
<project>/ai-audit/events/raw/.

Canonical source. The executable copy lives in
$KIMI_CODE_HOME/hooks/audit_hook.py and is what config.toml invokes; keep the
two in sync deliberately (see AUDIT.md).

Contract:
- never writes to stdout;
- exit 0 for events outside the whitelist (nothing recorded);
- exit 0 after a successful write;
- exit 1 with a stderr message on configuration or write errors
  (Kimi Code treats non-zero/non-2 exits as fail-open, so this never blocks
  the CLI, while local tests still see the failure).
"""

from __future__ import annotations

import json
import os
import sys
import uuid
from datetime import datetime, timezone
from pathlib import Path

SCHEMA_VERSION = 1


def _fail(message: str) -> int:
    print(f"audit_hook: {message}", file=sys.stderr)
    return 1


def resolve_kimi_home() -> Path:
    env = os.environ.get("KIMI_CODE_HOME")
    if env:
        return Path(env).resolve()
    # hooks/audit_hook.py -> <kimi_home>/hooks/audit_hook.py
    return Path(__file__).resolve().parents[1]


def load_projects(kimi_home: Path, *, include_previous: bool = False) -> list[Path]:
    config = kimi_home / "audit-projects.json"
    with open(config, "r", encoding="utf-8") as f:
        data = json.load(f)
    projects = data.get("projects")
    if not isinstance(projects, list) or not all(isinstance(p, str) for p in projects):
        raise ValueError("audit-projects.json: 'projects' must be a list of strings")
    paths = list(projects)
    if include_previous:
        previous = data.get("previous_projects", [])
        if not isinstance(previous, list) or not all(isinstance(p, str) for p in previous):
            raise ValueError("audit-projects.json: 'previous_projects' must be a list of strings")
        paths.extend(previous)
    return [Path(p).resolve() for p in paths]


def match_project(cwd: Path, projects: list[Path]) -> Path | None:
    matches = [p for p in projects if cwd == p or p in cwd.parents]
    if not matches:
        return None
    return max(matches, key=lambda p: len(p.parts))


def main() -> int:
    try:
        raw = sys.stdin.read()
        payload = json.loads(raw)
    except (json.JSONDecodeError, ValueError) as exc:
        return _fail(f"invalid JSON on stdin: {exc}")
    if not isinstance(payload, dict):
        return _fail("stdin JSON must be an object")

    cwd_raw = payload.get("cwd")
    if not isinstance(cwd_raw, str) or not cwd_raw:
        return _fail("payload has no usable 'cwd'")
    cwd = Path(cwd_raw).resolve()

    try:
        projects = load_projects(resolve_kimi_home())
    except (OSError, ValueError, json.JSONDecodeError) as exc:
        return _fail(f"cannot load whitelist: {exc}")

    project = match_project(cwd, projects)
    if project is None:
        return 0

    event_id = str(uuid.uuid4())
    observed_at = datetime.now(timezone.utc)
    synthetic = payload.get("synthetic") is True or os.environ.get("KIMI_AUDIT_SYNTHETIC") == "1"

    envelope = {
        "schema_version": SCHEMA_VERSION,
        "event_id": event_id,
        "synthetic": synthetic,
        "source": "kimi_code_hook",
        "observed_at": observed_at.isoformat(),
        "collector_pid": os.getpid(),
        "run_id": os.environ.get("KIMI_RUN_ID") or None,
        "event": payload.get("hook_event_name"),
        "session_id": payload.get("session_id"),
        "payload": payload,
    }

    raw_dir = project / "ai-audit" / "events" / "raw"
    stamp = observed_at.strftime("%Y%m%dT%H%M%S.%fZ")
    target = raw_dir / f"{stamp}_{event_id}.json"
    tmp = raw_dir / f".{stamp}_{event_id}.tmp"
    try:
        raw_dir.mkdir(parents=True, exist_ok=True)
        with open(tmp, "w", encoding="utf-8") as f:
            json.dump(envelope, f, ensure_ascii=False)
            f.write("\n")
        os.replace(tmp, target)
    except OSError as exc:
        try:
            tmp.unlink(missing_ok=True)
        except OSError:
            pass
        return _fail(f"cannot write event: {exc}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
