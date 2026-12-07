#!/usr/bin/env python3
"""Merge raw audit events and build draft registries.

Reads ai-audit/events/raw/*.json without modifying them, writes:
- ai-audit/events/events.jsonl      (all events sorted by observed_at, event_id)
- ai-audit/registry/runs.jsonl     (run.json records + txt-based bootstrap runs)
- ai-audit/registry/sessions.jsonl (draft, confirmed data only)
- ai-audit/registry/agents.jsonl   (draft, confirmed data only)

Rules:
- never invent identifiers; missing values stay null with a stated limitation;
- records that predate full instrumentation get "coverage": "partial";
- no cost estimation here; Stop.usage is the final step only, not a session total.
"""

from __future__ import annotations

import json
import sys
from pathlib import Path

SCHEMA_VERSION = 1
PROJECT_ROOT = Path(__file__).resolve().parents[2]
AUDIT = PROJECT_ROOT / "ai-audit"


def read_json(path: Path) -> dict | None:
    try:
        with open(path, "r", encoding="utf-8") as f:
            obj = json.load(f)
    except (OSError, json.JSONDecodeError):
        return None
    return obj if isinstance(obj, dict) else None


def read_txt(path: Path) -> str | None:
    try:
        text = path.read_text(encoding="utf-8").strip()
    except OSError:
        return None
    return text or None


def collect_events(audit: Path) -> list[dict]:
    raw = audit / "events" / "raw"
    events = []
    if raw.is_dir():
        for path in sorted(raw.glob("*.json")):
            obj = read_json(path)
            if obj is None:
                print(f"collect_audit: skipping unreadable {path}", file=sys.stderr)
                continue
            obj["_source_file"] = path.name
            events.append(obj)
    events.sort(key=lambda e: (e.get("observed_at") or "", e.get("event_id") or ""))
    out = audit / "events" / "events.jsonl"
    with open(out, "w", encoding="utf-8") as f:
        for obj in events:
            f.write(json.dumps(obj, ensure_ascii=False) + "\n")
    return events


def collect_runs(audit: Path) -> list[dict]:
    runs_dir = audit / "runs"
    records = []
    if runs_dir.is_dir():
        for run_dir in sorted(p for p in runs_dir.iterdir() if p.is_dir()):
            run_json = read_json(run_dir / "run.json")
            if run_json is not None:
                run_json.setdefault("coverage", "full")
                records.append(run_json)
                continue
            # txt-based record (bootstrap wrapper from section 0)
            run_id = read_txt(run_dir / "run_id.txt") or run_dir.name
            records.append({
                "schema_version": SCHEMA_VERSION,
                "run_id": run_id,
                "record_type": "process_run",
                "started_at": read_txt(run_dir / "started_at.txt"),
                "ended_at": read_txt(run_dir / "ended_at.txt"),
                "process_exit_code": _int_or_none(read_txt(run_dir / "exit-code.txt")),
                "process_status": _status_from_exit(
                    read_txt(run_dir / "exit-code.txt")),
                "tool": "kimi-code-cli",
                "tool_version": read_txt(run_dir / "tool_version.txt"),
                "git_head_before": read_txt(run_dir / "git_head_before.txt"),
                "git_head_after": read_txt(run_dir / "git_head_after.txt"),
                "task": read_txt(run_dir / "task.txt"),
                "stage": read_txt(run_dir / "stage.txt"),
                "session_id": read_txt(run_dir / "session_id.txt"),
                "outcome": "unknown",
                "verification_status": "not_checked",
                "coverage": "partial",
                "limitation": (
                    "run was started by the section-0 bootstrap wrapper without "
                    "run.json; fields limited to the txt sidecar files"
                ),
            })
    records.sort(key=lambda r: (r.get("started_at") or "", r.get("run_id") or ""))
    out = audit / "registry" / "runs.jsonl"
    with open(out, "w", encoding="utf-8") as f:
        for rec in records:
            f.write(json.dumps(rec, ensure_ascii=False) + "\n")
    return records


def _int_or_none(text: str | None) -> int | None:
    try:
        return int(text) if text is not None else None
    except ValueError:
        return None


def _status_from_exit(text: str | None) -> str:
    code = _int_or_none(text)
    if code is None:
        return "unknown"
    return "completed" if code == 0 else "failed"


def collect_sessions(events: list[dict], runs: list[dict], audit: Path) -> list[dict]:
    sessions: dict[str, dict] = {}

    def touch(session_id: str, ts: str | None, run_id: str | None) -> dict:
        rec = sessions.setdefault(session_id, {
            "schema_version": SCHEMA_VERSION,
            "session_id": session_id,
            "first_seen": None,
            "last_seen": None,
            "run_ids": [],
            "event_count": 0,
            "synthetic_event_count": 0,
            "coverage": "full",
            "limitation": None,
        })
        if ts:
            if rec["first_seen"] is None or ts < rec["first_seen"]:
                rec["first_seen"] = ts
            if rec["last_seen"] is None or ts > rec["last_seen"]:
                rec["last_seen"] = ts
        if run_id and run_id not in rec["run_ids"]:
            rec["run_ids"].append(run_id)
        return rec

    for ev in events:
        sid = ev.get("session_id")
        if not sid:
            continue
        rec = touch(sid, ev.get("observed_at"), ev.get("run_id"))
        rec["event_count"] += 1
        if ev.get("synthetic"):
            rec["synthetic_event_count"] += 1

    partial_runs = {r["run_id"] for r in runs if r.get("coverage") == "partial"}
    for run in runs:
        sid = run.get("session_id")
        if sid:
            touch(sid, run.get("started_at"), run.get("run_id"))

    for rec in sessions.values():
        rec["run_ids"].sort()
        if any(r in partial_runs for r in rec["run_ids"]):
            rec["coverage"] = "partial"
            rec["limitation"] = (
                "linked to a run that predates full instrumentation; "
                "events before hook installation are missing"
            )

    records = sorted(sessions.values(), key=lambda r: (r["first_seen"] or "", r["session_id"]))
    out = audit / "registry" / "sessions.jsonl"
    with open(out, "w", encoding="utf-8") as f:
        for rec in records:
            f.write(json.dumps(rec, ensure_ascii=False) + "\n")
    return records


def collect_agents(events: list[dict], audit: Path) -> list[dict]:
    records = []
    for ev in events:
        if ev.get("event") not in ("SubagentStart", "SubagentStop"):
            continue
        payload = ev.get("payload") or {}
        records.append({
            "schema_version": SCHEMA_VERSION,
            "event": ev.get("event"),
            "observed_at": ev.get("observed_at"),
            "session_id": ev.get("session_id"),
            "run_id": ev.get("run_id"),
            "agent_id": payload.get("agent_id"),
            "agent_name": payload.get("agent_name") or payload.get("name"),
            "wire_jsonl": None,
            "limitation": (
                "agent_id/wire path not present in hook payload; "
                "to be joined with native session data later"
            ) if not payload.get("agent_id") else None,
        })
    out = audit / "registry" / "agents.jsonl"
    with open(out, "w", encoding="utf-8") as f:
        for rec in records:
            f.write(json.dumps(rec, ensure_ascii=False) + "\n")
    return records


def main() -> int:
    audit = AUDIT
    (audit / "events").mkdir(parents=True, exist_ok=True)
    (audit / "registry").mkdir(parents=True, exist_ok=True)
    events = collect_events(audit)
    runs = collect_runs(audit)
    sessions = collect_sessions(events, runs, audit)
    agents = collect_agents(events, audit)
    print(
        f"collect_audit: events={len(events)} runs={len(runs)} "
        f"sessions={len(sessions)} agents={len(agents)}"
    )
    return 0


if __name__ == "__main__":
    sys.exit(main())
