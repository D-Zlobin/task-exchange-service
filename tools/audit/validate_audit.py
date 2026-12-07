#!/usr/bin/env python3
"""Validate the audit infrastructure: schemas, links and completeness.

Runs the checks from section 8 of the setup document. Prints one line per
check: PASS/FAIL/SKIP <name> - <detail>. Exits 1 if any check fails.

Never reads credential files; the shared ~/.kimi-code is only compared by
path, mtime and sha256 recorded at setup time.
"""

from __future__ import annotations

import hashlib
import json
import os
import re
import subprocess
import sys
from datetime import datetime
from pathlib import Path

PROJECT_ROOT = Path(__file__).resolve().parents[2]
AUDIT = PROJECT_ROOT / "ai-audit"
KIMI_HOME = PROJECT_ROOT / ".kimi-code-home"
GLOBAL_HOME = Path.home() / ".kimi-code"

sys.path.insert(0, str(PROJECT_ROOT / "tools" / "audit"))
import audit_hook  # noqa: E402
import audit_run  # noqa: E402

REQUIRED_HOOK_EVENTS = [
    "SessionStart", "SessionEnd", "SessionHeartbeat", "TurnStarted",
    "UserPromptSubmit", "UserPromptQueued", "PreToolUse", "PostToolUse",
    "PostToolUseFailure", "PermissionRequest", "PermissionResult",
    "SubagentStart", "SubagentStop", "TaskStarted", "Stop", "StopFailure",
    "Interrupt", "PreCompact", "PostCompact", "Notification",
]

SECRET_PATTERNS = [
    re.compile(r"sk-[A-Za-z0-9]{16,}"),
    re.compile(r"Bearer\s+eyJ[A-Za-z0-9_-]{10,}"),
    re.compile(r"-----BEGIN [A-Z ]*PRIVATE KEY-----"),
]

results: list[tuple[str, str, str]] = []


def check(name: str):
    def wrap(fn):
        try:
            ok, detail = fn()
        except Exception as exc:  # a broken check is a failed check
            ok, detail = False, f"exception: {type(exc).__name__}: {exc}"
        results.append((name, "PASS" if ok else "FAIL", detail))
        return fn
    return wrap


def skip(name: str, detail: str) -> None:
    results.append((name, "SKIP", detail))


def read_json(path: Path):
    with open(path, "r", encoding="utf-8") as f:
        return json.load(f)


def load_events() -> list[dict]:
    events = []
    raw = AUDIT / "events" / "raw"
    if raw.is_dir():
        for path in sorted(raw.glob("*.json")):
            events.append(read_json(path))
    return events


def load_runs() -> list[dict]:
    runs = []
    runs_dir = AUDIT / "runs"
    if runs_dir.is_dir():
        for run_dir in sorted(p for p in runs_dir.iterdir() if p.is_dir()):
            rj = run_dir / "run.json"
            if rj.exists():
                runs.append(read_json(rj))
    return runs


def known_run_ids() -> set[str]:
    """All run ids, including txt-based bootstrap runs without run.json."""
    ids = set()
    runs_dir = AUDIT / "runs"
    if runs_dir.is_dir():
        for run_dir in runs_dir.iterdir():
            if not run_dir.is_dir():
                continue
            ids.add(run_dir.name)
            txt = run_dir / "run_id.txt"
            if txt.exists():
                ids.add(txt.read_text().strip())
            rj = run_dir / "run.json"
            if rj.exists():
                ids.add(read_json(rj).get("run_id"))
    ids.discard(None)
    ids.discard("")
    return ids


def parse_rfc3339(value: str) -> datetime:
    dt = datetime.fromisoformat(value)
    if dt.tzinfo is None:
        raise ValueError(f"no timezone: {value}")
    return dt


@check("kimi_code_home_is_project_local")
def _():
    env_home = os.environ.get("KIMI_CODE_HOME")
    expected = KIMI_HOME.resolve()
    if env_home and Path(env_home).resolve() != expected:
        return False, f"env KIMI_CODE_HOME={env_home}, expected {expected}"
    resolved = audit_run.resolve_kimi_home(PROJECT_ROOT)
    if resolved != expected:
        return False, f"wrapper resolves {resolved}, expected {expected}"
    return True, str(expected)


@check("wrapper_ignores_external_home_env")
def _():
    # resolve_kimi_home takes only the project root: there is no code path
    # that accepts ~/.kimi-code or any external directory.
    home = audit_run.resolve_kimi_home(PROJECT_ROOT)
    if home == (Path.home() / ".kimi-code").resolve():
        return False, "wrapper resolved to the shared home"
    for run in load_runs():
        if run.get("kimi_code_home_relative") != ".kimi-code-home":
            return False, f"run {run.get('run_id')} used {run.get('kimi_code_home_relative')}"
        if run.get("isolation_verified") is not True:
            return False, f"run {run.get('run_id')} lacks isolation_verified"
    return True, "all recorded runs used the isolated home"


@check("global_kimi_code_untouched")
def _():
    base = AUDIT / "bootstrap"
    sha_file = base / "global_config_sha256.txt"
    if not sha_file.exists():
        return False, "no baseline hash recorded"
    cfg = GLOBAL_HOME / "config.toml"
    if not cfg.exists():
        return True, "shared config.toml absent (nothing modified)"
    digest = hashlib.sha256(cfg.read_bytes()).hexdigest()
    expected = sha_file.read_text().strip()
    if digest != expected:
        return False, "shared ~/.kimi-code/config.toml changed since baseline"
    return True, "shared config.toml hash matches baseline"


@check("gitignore_and_check_ignore")
def _():
    lines = (PROJECT_ROOT / ".gitignore").read_text().splitlines()
    for entry in (".kimi-code-home/", "ai-audit/"):
        if entry not in lines:
            return False, f"{entry} missing from .gitignore"
    proc = subprocess.run(
        ["git", "check-ignore", ".kimi-code-home", "ai-audit"],
        cwd=PROJECT_ROOT, capture_output=True, text=True,
    )
    if proc.returncode != 0:
        return False, f"git check-ignore rc={proc.returncode}"
    return True, "both entries present and ignored"


@check("json_validity")
def _():
    count = 0
    for path in (AUDIT / "events" / "raw").glob("*.json"):
        read_json(path)
        count += 1
    for path in AUDIT.rglob("*.jsonl"):
        with open(path, "r", encoding="utf-8") as f:
            for i, line in enumerate(f, 1):
                if line.strip():
                    try:
                        json.loads(line)
                    except json.JSONDecodeError as exc:
                        return False, f"{path}:{i}: {exc}"
    for path in (AUDIT / "runs").glob("*/run.json"):
        read_json(path)
    return True, f"{count} raw events and all jsonl/json parsed"


@check("unique_event_and_run_ids")
def _():
    events = load_events()
    ids = [e.get("event_id") for e in events]
    if len(ids) != len(set(ids)) or any(i is None for i in ids):
        return False, "duplicate or missing event_id"
    runs = load_runs()
    rids = [r.get("run_id") for r in runs]
    if len(rids) != len(set(rids)) or any(r is None for r in rids):
        return False, "duplicate or missing run_id"
    return True, f"event_id x{len(ids)}, run_id x{len(rids)} unique"


@check("rfc3339_timestamps")
def _():
    for ev in load_events():
        parse_rfc3339(ev["observed_at"])
    for run in load_runs():
        for key in ("started_at", "ended_at"):
            if run.get(key):
                parse_rfc3339(run[key])
    return True, "all present timestamps parse with timezone"


@check("ended_after_started")
def _():
    for run in load_runs():
        if run.get("started_at") and run.get("ended_at"):
            if parse_rfc3339(run["ended_at"]) < parse_rfc3339(run["started_at"]):
                return False, f"run {run['run_id']}: ended_at < started_at"
    return True, "ok"


@check("session_id_present_or_reason")
def _():
    for run in load_runs():
        if run.get("process_status") == "unknown" and not run.get("ended_at"):
            continue
        if not run.get("session_id") and not run.get("session_id_absent_reason"):
            return False, f"run {run['run_id']}: no session_id and no reason"
    return True, "ok"


@check("resume_and_fork_links_exist")
def _():
    runs = load_runs()
    known = known_run_ids()
    sessions = {r["run_id"]: r.get("session_id") for r in runs}
    for run in runs:
        ref = run.get("resumed_from_run_id")
        if ref:
            if ref not in known:
                return False, f"run {run['run_id']} resumes unknown {ref}"
            if run.get("session_id") and sessions.get(ref) and \
                    run["session_id"] != sessions[ref]:
                return False, f"run {run['run_id']} resumed with a new session_id"
        parent = run.get("parent_session_id")
        if parent and not any(r.get("session_id") == parent for r in runs):
            return False, f"run {run['run_id']} claims unknown parent session"
    return True, "ok"


@check("event_run_ids_known")
def _():
    known = known_run_ids()
    for ev in load_events():
        rid = ev.get("run_id")
        if rid and rid not in known:
            return False, f"event {ev.get('event_id')} has unknown run_id {rid}"
    return True, "ok"


@check("no_events_outside_whitelist")
def _():
    projects = audit_hook.load_projects(KIMI_HOME, include_previous=True)
    for ev in load_events():
        cwd = (ev.get("payload") or {}).get("cwd")
        if not cwd:
            return False, f"event {ev.get('event_id')} lacks payload.cwd"
        resolved = Path(cwd).resolve()
        if not any(resolved == p or p in resolved.parents for p in projects):
            return False, f"event {ev.get('event_id')} from {resolved}"
    return True, "all events inside current or historical project roots"


@check("nested_dir_filtering")
def _():
    projects = [Path(p).resolve() for p in
                read_json(KIMI_HOME / "audit-projects.json")["projects"]]
    nested = PROJECT_ROOT / "tools" / "audit"
    if audit_hook.match_project(nested.resolve(), projects) is None:
        return False, "nested project dir not matched"
    if audit_hook.match_project(Path("/tmp").resolve(), projects) is not None:
        return False, "/tmp wrongly matched"
    return True, "nested allowed, /tmp rejected"


@check("hook_rules_complete_and_unique")
def _():
    text = (KIMI_HOME / "config.toml").read_text()
    blocks = re.findall(
        r'\[\[hooks\]\]\s*\nevent\s*=\s*"([^"]+)"\s*\ncommand\s*=\s*"([^"]+)"',
        text,
    )
    pairs = [(e, c) for e, c in blocks]
    if len(pairs) != len(set(pairs)):
        return False, "duplicate [[hooks]] rules"
    events = [e for e, _ in blocks]
    missing = [e for e in REQUIRED_HOOK_EVENTS if events.count(e) != 1]
    if missing:
        return False, f"missing/duplicated events: {missing}"
    expected_cmd = f"/usr/bin/python3 {KIMI_HOME}/hooks/audit_hook.py"
    bad = [e for e, c in blocks if c != expected_cmd]
    if bad:
        return False, f"unexpected hook command for {bad}"
    return True, f"{len(blocks)} rules, all 20 events exactly once"


@check("installed_hook_matches_source")
def _():
    src = PROJECT_ROOT / "tools" / "audit" / "audit_hook.py"
    dst = KIMI_HOME / "hooks" / "audit_hook.py"
    if not dst.exists():
        return False, "installed hook missing"
    h = lambda p: hashlib.sha256(p.read_bytes()).hexdigest()
    if h(src) != h(dst):
        return False, "installed hook differs from canonical source"
    return True, "sha256 match"


@check("no_secrets_in_fixtures")
def _():
    scanned = 0
    for path in list((PROJECT_ROOT / "tools" / "audit").glob("*.py")) + \
            list((AUDIT / "events" / "raw").glob("*.json")):
        text = path.read_text(encoding="utf-8", errors="replace")
        scanned += 1
        for pat in SECRET_PATTERNS:
            if pat.search(text):
                return False, f"secret-like pattern in {path}"
    return True, f"{scanned} files scanned"


@check("failed_smoke_run_recorded")
def _():
    for run in load_runs():
        if run.get("stage") == "telemetry-smoke-test" and \
                run.get("process_status") == "failed" and \
                run.get("process_exit_code"):
            return True, f"run {run['run_id']} rc={run['process_exit_code']}"
    return False, "no failed telemetry-smoke-test run found"


@check("bootstrap_record_partial")
def _():
    registry = AUDIT / "registry" / "runs.jsonl"
    if not registry.exists():
        return False, "registry/runs.jsonl missing (run collect_audit.py)"
    for line in registry.read_text().splitlines():
        if not line.strip():
            continue
        rec = json.loads(line)
        if rec.get("stage") == "bootstrap" and rec.get("coverage") == "partial":
            return True, f"bootstrap run {rec['run_id']}"
    return False, "no bootstrap record with coverage=partial"


@check("success_run_with_stream")
def _():
    for run in load_runs():
        if run.get("stage") == "telemetry-smoke-test" and \
                run.get("process_status") == "completed":
            run_dir = AUDIT / "runs" / run["run_id"]
            if not (run_dir / "stream.jsonl").exists():
                return False, f"run {run['run_id']} lacks stream.jsonl"
            if not run.get("session_id"):
                return False, f"run {run['run_id']} lacks session_id"
            return True, f"run {run['run_id']} session {run['session_id']}"
    return False, "no completed telemetry-smoke-test run found"


@check("resume_pair_recorded")
def _():
    runs = load_runs()
    by_id = {r["run_id"]: r for r in runs}
    for run in runs:
        ref = run.get("resumed_from_run_id")
        if ref and ref in by_id and run.get("session_id") and \
                run["session_id"] == by_id[ref].get("session_id"):
            return True, f"run {run['run_id']} resumes {ref}"
    return False, "no confirmed resume pair found"


def main() -> int:
    failed = 0
    for name, status, detail in results:
        print(f"{status:4} {name} - {detail}")
        if status == "FAIL":
            failed += 1
    print(f"\n{len(results) - failed}/{len(results)} checks passed")
    return 1 if failed else 0


if __name__ == "__main__":
    sys.exit(main())
