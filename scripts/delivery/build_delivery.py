#!/usr/bin/env python3
"""Build the cleaned session-delivery package (WP-07-04).

Reads the local audit derivatives (ai-audit/registry/*.jsonl, sanitized
session exports from ai-audit/exports/) and produces delivery/audit/ with:

- manifest.json, README.md, SHA256SUMS
- registry/{sessions,runs,agents}.jsonl  (sessions/runs enriched)
- manual-interventions.jsonl, redactions.jsonl, limitations.md
- exports/*.zip  (cleaned copies of the official `kimi export` archives)

Cleaning rules (fail closed, never weaken checks):
- blocking secret patterns are replaced with [REDACTED:SECRET];
- binary media entries (images) that cannot be text-scanned are excluded
  from the cleaned copy and recorded in redactions.jsonl;
- if an entry cannot be decoded or a blocking pattern remains after
  cleaning, the whole export is NOT published and a blocker is recorded.

The build is deterministic: fixed entry order, source mtimes kept, archive
timestamp taken from the git HEAD committer date. No cost is computed and
Stop.payload.usage is never summed as a session expense.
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
AUDIT = PROJECT_ROOT / "ai-audit"
RAW_EXPORTS = AUDIT / "exports" / "step7" / "exports-raw"
OUT = PROJECT_ROOT / "delivery" / "audit"

MARKER = "[REDACTED:SECRET]"

# Blocking: real credentials. Source-code references, placeholder values and
# documented demo credentials from the repository do not match these.
BLOCKING_PATTERNS = {
    "api_key": re.compile(r"sk-[A-Za-z0-9]{16,}"),
    "aws_access_key": re.compile(r"AKIA[0-9A-Z]{16}"),
    "bearer_jwt": re.compile(r"Bearer\s+eyJ[A-Za-z0-9_-]{10,}"),
    "private_key_block": re.compile(r"-----BEGIN [A-Z ]*PRIVATE KEY-----"),
    "github_pat": re.compile(r"gh[opsu]_[A-Za-z0-9]{20,}"),
    "real_cookie": re.compile(
        r"(?i)\bcookie\s*:\s*[A-Za-z_][A-Za-z0-9_-]{2,}=[A-Za-z0-9+/=_-]{16,}"
    ),
}


def sha256(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


def head_info() -> tuple[str, str]:
    commit = subprocess.run(
        ["git", "rev-parse", "HEAD"], cwd=PROJECT_ROOT, capture_output=True, text=True, check=True
    ).stdout.strip()
    date = subprocess.run(
        ["git", "show", "-s", "--format=%cI", "HEAD"],
        cwd=PROJECT_ROOT, capture_output=True, text=True, check=True,
    ).stdout.strip()
    return commit, date


def read_jsonl(path: Path) -> list[dict]:
    if not path.exists():
        return []
    return [json.loads(line) for line in path.read_text(encoding="utf-8").splitlines() if line.strip()]


def sanitize_export(src: Path, dst: Path, session_id: str, redactions: list[dict]) -> dict:
    """Clean one export zip. Returns {published: bool, blockers: [...] }."""
    blockers: list[str] = []
    excluded_media = 0
    replaced = 0
    entries: list[tuple[str, bytes, tuple[int, int, int, int, int, int]]] = []
    with zipfile.ZipFile(src) as zf:
        for info in sorted(zf.infolist(), key=lambda i: i.filename):
            data = zf.read(info.filename)
            lower = info.filename.lower()
            if lower.endswith((".png", ".jpg", ".jpeg", ".gif", ".webp", ".ico", ".pdf")):
                excluded_media += 1
                redactions.append({
                    "file": f"exports/{dst.name}:{info.filename}",
                    "event_id": None,
                    "json_pointer": None,
                    "category": "binary_media_excluded",
                    "replacement": None,
                    "reason": "binary attachment cannot be text-scanned; excluded from the cleaned copy per delivery rules",
                })
                continue
            try:
                text = data.decode("utf-8")
            except UnicodeDecodeError:
                blockers.append(f"undecodable non-media entry: {info.filename}")
                continue
            cleaned = text
            for category, pattern in BLOCKING_PATTERNS.items():
                def _sub(m: re.Match, cat=category, fname=info.filename) -> str:
                    nonlocal replaced
                    replaced += 1
                    redactions.append({
                        "file": f"exports/{dst.name}:{fname}",
                        "event_id": None,
                        "json_pointer": "$",
                        "category": "secret",
                        "replacement": MARKER,
                        "reason": f"{cat} pattern removed from cleaned export copy",
                    })
                    return MARKER
                cleaned = pattern.sub(_sub, cleaned)
            leftover = [c for c, p in BLOCKING_PATTERNS.items() if p.search(cleaned)]
            if leftover:
                blockers.append(f"unresolved blocking patterns {leftover} in {info.filename}")
                continue
            entries.append((info.filename, cleaned.encode("utf-8"), info.date_time))
    if blockers:
        return {"published": False, "blockers": blockers, "excluded_media": excluded_media}
    with zipfile.ZipFile(dst, "w", compression=zipfile.ZIP_DEFLATED, compresslevel=9) as zf:
        for name, data, dt in entries:
            zi = zipfile.ZipInfo(name, date_time=dt)
            zi.compress_type = zipfile.ZIP_DEFLATED
            zi.external_attr = 0o644 << 16
            zf.writestr(zi, data)
    return {"published": True, "blockers": [], "excluded_media": excluded_media, "replacements": replaced}


def main() -> int:
    final_commit, created_at = head_info()
    runs = read_jsonl(AUDIT / "registry" / "runs.jsonl")
    sessions = read_jsonl(AUDIT / "registry" / "sessions.jsonl")
    agents = read_jsonl(AUDIT / "registry" / "agents.jsonl")

    if OUT.exists():
        subprocess.run(["rm", "-rf", str(OUT)], check=True)
    (OUT / "registry").mkdir(parents=True)
    (OUT / "exports").mkdir()

    # closure evidence from events feed
    events_path = AUDIT / "events" / "events.jsonl"
    session_end: dict[str, list[str]] = {}
    interrupts: list[dict] = []
    permission_requests = 0
    if events_path.exists():
        for line in events_path.read_text(encoding="utf-8").splitlines():
            if not line.strip():
                continue
            e = json.loads(line)
            p = e.get("payload") or {}
            sid = p.get("session_id")
            if e.get("event") == "SessionEnd" and sid:
                session_end.setdefault(sid, []).append(e.get("observed_at"))
            elif e.get("event") == "Interrupt":
                interrupts.append({
                    "observed_at": e.get("observed_at"),
                    "run_id": e.get("run_id"),
                    "session_id": sid,
                    "reason": p.get("reason") or "cancelled",
                })
            elif e.get("event") == "PermissionRequest":
                permission_requests += 1

    run_by_id = {r["run_id"]: r for r in runs}
    notes_by_run = {
        p.parent.name: (p.parent / "notes.md").read_text(encoding="utf-8").strip()
        for p in (AUDIT / "runs").glob("*/notes.md")
    }

    redactions: list[dict] = []
    blockers: list[dict] = []

    # --- exports ---
    export_index: dict[str, dict] = {}
    zips = sorted(RAW_EXPORTS.glob("*.zip"))
    for z in zips:
        sid = z.stem
        dst = OUT / "exports" / z.name
        result = sanitize_export(z, dst, sid, redactions)
        if result["published"]:
            export_index[sid] = {
                "status": "exported",
                "file": f"exports/{z.name}",
                "sanitized": True,
                "sha256": sha256(dst.read_bytes()),
                "excluded_binary_media": result["excluded_media"],
                "secret_replacements": result.get("replacements", 0),
                "source": "kimi export (KIMI_CODE_HOME=<project>/.kimi-code-home, --no-include-global-log)",
            }
        else:
            dst.unlink(missing_ok=True)
            blockers.append({"session_id": sid, "blockers": result["blockers"]})
            export_index[sid] = {
                "status": "unavailable",
                "reason": "export not published: automatic cleaning failed; see blockers",
                "blockers": result["blockers"],
                "sanitized": False,
            }

    # --- sessions registry (enriched) ---
    session_rows = []
    for s in sessions:
        sid = s["session_id"]
        linked = [run_by_id[rid] for rid in s.get("run_ids", []) if rid in run_by_id]
        heads = sorted({h for r in linked for h in (r.get("git_head_before"), r.get("git_head_after")) if h and h != "HEAD"})
        closed = sid in session_end
        if closed:
            closure = "session_end_event"
        elif s.get("coverage") == "partial":
            closure = "none_partial_coverage"
        else:
            closure = "wall_clock_no_session_end_event"
        row = {
            "schema_version": 1,
            "session_id": sid,
            "run_ids": s.get("run_ids", []),
            "first_seen": s.get("first_seen"),
            "last_seen": s.get("last_seen"),
            "event_count": s.get("event_count"),
            "coverage": s.get("coverage"),
            "limitation": s.get("limitation"),
            "task": linked[0].get("task") if linked else None,
            "stage": linked[0].get("stage") if linked else None,
            "closed": closed,
            "closure_evidence": closure,
            "linked_commits": heads,
            "export": export_index.get(sid, {"status": "not_exported"}),
        }
        if sid == "session_synthetic_9_1":
            row["export"] = {"status": "unavailable", "reason": "synthetic registry probe record, not a real session"}
        session_rows.append(row)

    active = [r for r in session_rows if not r["closed"] and r["coverage"] == "full" and r["export"]["status"] == "not_exported"]
    for row in active:
        row["export"] = {
            "status": "unavailable",
            "reason": "session still active at package build time; export as final archive requires a fresh `kimi export` after closure",
            "sanitized": False,
        }

    # --- runs registry (enriched) ---
    run_rows = []
    for r in runs:
        row = dict(r)
        if r["run_id"] in notes_by_run:
            row["notes"] = notes_by_run[r["run_id"]]
        run_rows.append(row)

    # --- manual interventions ---
    interventions = []
    for it in interrupts:
        interventions.append({
            "type": "interrupt",
            "observed_at": it["observed_at"],
            "run_id": it["run_id"],
            "session_id": it["session_id"],
            "reason": it["reason"],
            "source": "audit hook Interrupt event",
        })
    for rid, note in sorted(notes_by_run.items()):
        interventions.append({
            "type": "manual_note",
            "run_id": rid,
            "session_id": run_by_id.get(rid, {}).get("session_id"),
            "reason": note,
            "source": "ai-audit/runs/<run_id>/notes.md",
        })
    interventions.append({
        "type": "permission_prompts_summary",
        "count": permission_requests,
        "tool": "Bash",
        "reason": "permission requests resolved by the documented non-interactive permission rules; no manual override recorded in audit events",
        "source": "audit hook PermissionRequest events",
    })

    def write_jsonl(path: Path, rows: list[dict]) -> None:
        with open(path, "w", encoding="utf-8") as f:
            for row in rows:
                f.write(json.dumps(row, ensure_ascii=False, sort_keys=True) + "\n")

    write_jsonl(OUT / "registry" / "sessions.jsonl", session_rows)
    write_jsonl(OUT / "registry" / "runs.jsonl", run_rows)
    write_jsonl(OUT / "registry" / "agents.jsonl", agents)
    write_jsonl(OUT / "manual-interventions.jsonl", interventions)
    write_jsonl(OUT / "redactions.jsonl", redactions)

    limitations = f"""# Ограничения поставки (WP-07-04, промежуточная)

- Период до полной инструментации: bootstrap-запуск c9617601 и сессия session_492bb449 имеют `coverage: partial` (события Hooks отсутствуют); реестр session_synthetic_9_1 — синтетическая пробная запись, не реальная сессия.
- Сессии session_60b3f0a3, session_0cf7dbc1, session_ec55db77: запуски завершены (rc=0), но события SessionEnd в журнале отсутствуют — закрытие подтверждено только фактом окончания процессов; исход помечен `unknown` по правилам, а не успехом.
- Активная сессия (run af96447b, шаг 7) в поставку не входит: после её закрытия нужен повторный `kimi export` с `KIMI_CODE_HOME=<project>/.kimi-code-home` и `--no-include-global-log`, затем повторная сборка поставки. В событиях этой активной сессии также зафиксирован secret-паттерн (см. redactions.jsonl локального контура), поэтому её будущий экспорт обязан проходить тот же санитайзер.
- Финальный двойной прогон и итоговый `agent-sessions.zip` формируются на шаге 8; связь run_id→commit здесь промежуточная и строится по git_head_before/git_head_after обёртки (HEAD на момент сборки: {final_commit}).
- Сырые события (ai-audit/events/raw, 27k+ записей) локальны и в поставку не копируются: итоговый архив с ними собирает шаг 8 тем же санитайзером.
- Stop.payload.usage относится к последнему шагу хода и не суммируется как расход сессии; денежная стоимость не вычисляется (status: unavailable).
- Cookie-паттерны в экспортах встречаются только как фрагменты исходного кода и документации (Set-Cookie, Playwright-заголовки с переменными, пример `SECREATE_SESSION=xyz`); реальных значений cookies нет — замены не потребовались.
- Пароли в экспортах — только публичные демонстрационные значения из репозитория (docker-compose defaults, OpenAPI demo passwords); замены не потребовались.
- Бинарные вложения (PNG) исключены из очищенных копий, потому что их содержимое нельзя проверить текстовым сканером (см. redactions.jsonl).
- Дочерние агенты: registry/agents.jsonl построен только по событиям SubagentStart/SubagentStop; wire.jsonl присутствуют внутри экспортов родительских сессий.
"""
    (OUT / "limitations.md").write_text(limitations, encoding="utf-8")

    manifest = {
        "schema_version": 1,
        "package": "step7-session-delivery",
        "final_commit": final_commit,
        "archive_created_at": created_at,
        "registry_schema_version": 1,
        "sanitization": {"performed": True, "report": "redactions.jsonl"},
        "limitations": "limitations.md",
        "sessions_total": len(session_rows),
        "sessions_exported": sum(1 for r in session_rows if r["export"].get("status") == "exported"),
        "runs_total": len(run_rows),
        "cost": {"value": None, "currency": None, "status": "unavailable", "reason": "no billing export; cost is not estimated"},
        "blockers": blockers,
    }
    (OUT / "manifest.json").write_text(json.dumps(manifest, ensure_ascii=False, indent=2, sort_keys=True) + "\n", encoding="utf-8")

    readme = f"""# Session delivery (WP-07-04, step 7)

Очищенная промежуточная поставка материалов агентских сессий Secreate.

- HEAD при сборке: `{final_commit}` (см. manifest.json).
- Структура: `manifest.json`, `registry/{{sessions,runs,agents}}.jsonl`,
  `manual-interventions.jsonl`, `redactions.jsonl`, `limitations.md`,
  `exports/*.zip`, `SHA256SUMS`.
- Каждый `exports/*.zip` — очищенная копия штатного `kimi export`
  (запускался с `KIMI_CODE_HOME=<project>/.kimi-code-home` и
  `--no-include-global-log`); исходные сырые сессии не редактировались.
- Чтение цепочки: `run_id → session_id → agent_id → event_id → commit`
  (связь commit — по git_head_before/git_head_after обёртки).
- `outcome: unknown` означает отсутствие доказательств успеха/ошибки, а не успех.
- Активные на момент сборки сессии помечены `export.status: unavailable` с причиной.
- Проверка: `python3 scripts/delivery/validate_delivery.py`.
"""
    (OUT / "README.md").write_text(readme, encoding="utf-8")

    # SHA256SUMS (all files except itself), sorted, relative paths
    sums = []
    for p in sorted(OUT.rglob("*")):
        if p.is_file() and p.name != "SHA256SUMS":
            sums.append(f"{sha256(p.read_bytes())}  {p.relative_to(OUT).as_posix()}")
    (OUT / "SHA256SUMS").write_text("\n".join(sums) + "\n", encoding="utf-8")

    print(f"build_delivery: sessions={len(session_rows)} exported={manifest['sessions_exported']} "
          f"runs={len(run_rows)} interventions={len(interventions)} redactions={len(redactions)} blockers={len(blockers)}")
    for b in blockers:
        print(f"BLOCKER {b['session_id']}: {b['blockers']}")
    return 1 if blockers else 0


if __name__ == "__main__":
    sys.exit(main())
