#!/usr/bin/env python3
"""Validate the cleaned session-delivery package (WP-07-04).

Usage: python3 scripts/delivery/validate_delivery.py [delivery-dir]

Checks (fail closed, exit 1 on any FAIL):
- manifest.json schema and that final_commit exists in this repository;
- SHA256SUMS matches every file in the package;
- no blocking secret patterns in any package file, including inside zips;
- no binary media left inside export zips;
- registry link integrity: sessions <-> runs, resumed_from links,
  every non-synthetic session has an export zip or an explicit
  export.status=unavailable with a reason;
- redactions.jsonl and manual-interventions.jsonl parse and carry
  required fields;
- paths referenced by the manifest exist.
"""

from __future__ import annotations

import hashlib
import json
import re
import subprocess
import sys
import zipfile
from pathlib import Path

PROJECT_ROOT = Path(__file__).resolve().parents[2]

BLOCKING_PATTERNS = {
    "api_key": re.compile(r"sk-[A-Za-z0-9]{16,}"),
    "aws_access_key": re.compile(r"AKIA[0-9A-Z]{16}"),
    "bearer_jwt": re.compile(r"Bearer\s+eyJ[A-Za-z0-9_-]{10,}"),
    "private_key_block": re.compile(r"-----BEGIN [A-Z ]*PRIVATE KEY-----"),
    "github_pat": re.compile(r"gh[opsu]_[A-Za-z0-9]{20,}"),
    "real_cookie": re.compile(r"(?i)\bcookie\s*:\s*[A-Za-z_][A-Za-z0-9_-]{2,}=[A-Za-z0-9+/=_-]{16,}"),
}

FORBIDDEN_ENTRY = re.compile(r"(?i)(credentials|oauth|\.kimi-code-home)/")

results: list[tuple[str, str, str]] = []


def check(name: str):
    def wrap(fn):
        try:
            detail = fn()
            results.append(("PASS", name, detail if isinstance(detail, str) else "ok"))
        except AssertionError as exc:
            results.append(("FAIL", name, str(exc)))
        return fn
    return wrap


def sha256(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


def scan_text(text: str) -> list[str]:
    return [name for name, pat in BLOCKING_PATTERNS.items() if pat.search(text)]


def read_jsonl(path: Path) -> list[dict]:
    return [json.loads(l) for l in path.read_text(encoding="utf-8").splitlines() if l.strip()]


def main() -> int:
    out = Path(sys.argv[1]).resolve() if len(sys.argv) > 1 else PROJECT_ROOT / "delivery" / "audit"
    assert out.is_dir(), f"delivery dir not found: {out}"

    manifest = json.loads((out / "manifest.json").read_text(encoding="utf-8"))

    @check("manifest_schema")
    def _():
        for key in ("schema_version", "final_commit", "archive_created_at", "sanitization", "limitations"):
            assert key in manifest, f"missing key {key}"
        assert manifest["sanitization"]["performed"] is True
        return f"final_commit={manifest['final_commit'][:12]}"

    @check("final_commit_exists_in_repo")
    def _():
        rc = subprocess.run(
            ["git", "cat-file", "-e", f"{manifest['final_commit']}^{{commit}}"],
            cwd=PROJECT_ROOT, capture_output=True,
        ).returncode
        assert rc == 0, f"commit {manifest['final_commit']} not found in repository"
        return manifest["final_commit"][:12]

    @check("sha256sums")
    def _():
        sums_file = out / "SHA256SUMS"
        assert sums_file.exists(), "SHA256SUMS missing"
        declared = {}
        for line in sums_file.read_text(encoding="utf-8").splitlines():
            digest, rel = line.split("  ", 1)
            declared[rel] = digest
        actual = {
            p.relative_to(out).as_posix(): sha256(p.read_bytes())
            for p in out.rglob("*") if p.is_file() and p.name != "SHA256SUMS"
        }
        missing = set(actual) - set(declared)
        stale = set(declared) - set(actual)
        bad = {k for k in set(actual) & set(declared) if actual[k] != declared[k]}
        assert not missing and not stale and not bad, f"missing={missing} stale={stale} bad_digest={bad}"
        return f"{len(declared)} files verified"

    @check("no_secret_patterns_anywhere")
    def _():
        hits = []
        for p in sorted(out.rglob("*")):
            if not p.is_file() or p.name == "SHA256SUMS":
                continue
            if p.suffix == ".zip":
                with zipfile.ZipFile(p) as zf:
                    for info in zf.infolist():
                        try:
                            text = zf.read(info.filename).decode("utf-8")
                        except UnicodeDecodeError:
                            hits.append(f"binary entry {p.name}:{info.filename}")
                            continue
                        for name in scan_text(text):
                            hits.append(f"{name} in {p.name}:{info.filename}")
            else:
                for name in scan_text(p.read_text(encoding="utf-8", errors="replace")):
                    hits.append(f"{name} in {p.relative_to(out)}")
        assert not hits, "; ".join(hits[:10])
        return "no blocking patterns in files and zip entries"

    @check("no_forbidden_entries_in_zips")
    def _():
        hits = []
        for p in sorted((out / "exports").glob("*.zip")):
            with zipfile.ZipFile(p) as zf:
                for info in zf.infolist():
                    if FORBIDDEN_ENTRY.search(info.filename):
                        hits.append(f"{p.name}:{info.filename}")
                    if info.filename.lower().endswith((".png", ".jpg", ".jpeg", ".gif", ".webp", ".ico", ".pdf")):
                        hits.append(f"media left in package {p.name}:{info.filename}")
        assert not hits, "; ".join(hits[:10])
        return "no credential paths, no binary media in exports"

    @check("registries_parse")
    def _():
        sessions = read_jsonl(out / "registry" / "sessions.jsonl")
        runs = read_jsonl(out / "registry" / "runs.jsonl")
        agents = read_jsonl(out / "registry" / "agents.jsonl")
        assert sessions and runs, "empty registries"
        return f"sessions={len(sessions)} runs={len(runs)} agents={len(agents)}"

    @check("session_run_link_integrity")
    def _():
        sessions = read_jsonl(out / "registry" / "sessions.jsonl")
        runs = read_jsonl(out / "registry" / "runs.jsonl")
        run_ids = {r["run_id"] for r in runs}
        session_ids = {s["session_id"] for s in sessions}
        bad = [(s["session_id"], rid) for s in sessions for rid in s.get("run_ids", []) if rid not in run_ids]
        assert not bad, f"sessions reference unknown runs: {bad[:5]}"
        bad = [r["run_id"] for r in runs if r.get("session_id") and r["session_id"] not in session_ids]
        assert not bad, f"runs reference unknown sessions: {bad[:5]}"
        return "all run_id/session_id links resolve"

    @check("resume_links_exist")
    def _():
        runs = read_jsonl(out / "registry" / "runs.jsonl")
        run_ids = {r["run_id"] for r in runs}
        bad = [r["run_id"] for r in runs if r.get("resumed_from_run_id") and r["resumed_from_run_id"] not in run_ids]
        assert not bad, f"resumed_from unknown: {bad}"
        return "ok"

    @check("sessions_exported_or_explained")
    def _():
        sessions = read_jsonl(out / "registry" / "sessions.jsonl")
        problems = []
        for s in sessions:
            exp = s.get("export") or {}
            if exp.get("status") == "exported":
                if not (out / exp["file"]).exists():
                    problems.append(f"{s['session_id']}: missing file {exp['file']}")
                elif not exp.get("sanitized"):
                    problems.append(f"{s['session_id']}: exported but not marked sanitized")
            elif exp.get("status") == "unavailable":
                if not exp.get("reason"):
                    problems.append(f"{s['session_id']}: unavailable without reason")
            else:
                problems.append(f"{s['session_id']}: export status {exp.get('status')}")
        assert not problems, "; ".join(problems[:8])
        exported = sum(1 for s in sessions if (s.get("export") or {}).get("status") == "exported")
        return f"exported={exported}/{len(sessions)}"

    @check("redactions_schema")
    def _():
        rows = read_jsonl(out / "redactions.jsonl")
        for r in rows:
            for key in ("file", "category", "reason"):
                assert key in r, f"redaction row missing {key}: {r}"
            if r["category"] == "secret":
                assert r.get("replacement") == "[REDACTED:SECRET]", "secret redaction must use the marker"
        cats = {}
        for r in rows:
            cats[r["category"]] = cats.get(r["category"], 0) + 1
        return f"{len(rows)} rows, categories={cats}"

    @check("interventions_schema")
    def _():
        rows = read_jsonl(out / "manual-interventions.jsonl")
        for r in rows:
            assert r.get("type") and r.get("source") and ("run_id" in r or r["type"].endswith("summary")), f"bad row {r}"
        return f"{len(rows)} rows"

    @check("manifest_referenced_paths_exist")
    def _():
        rel = manifest["sanitization"]["report"]
        assert (out / rel).exists(), f"manifest path missing: {rel}"
        assert (out / manifest["limitations"]).exists(), f"manifest path missing: {manifest['limitations']}"
        assert (out / "README.md").exists()
        return "ok"

    for status, name, detail in results:
        print(f"{status} {name} - {detail}")
    failed = sum(1 for s, _, _ in results if s == "FAIL")
    print(f"{len(results) - failed}/{len(results)} checks passed")
    return 1 if failed else 0


if __name__ == "__main__":
    sys.exit(main())
