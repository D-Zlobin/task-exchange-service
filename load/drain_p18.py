#!/usr/bin/env python3
"""Постнагрузочный drain П18: raw k6 ↔ обе PostgreSQL, без изменения данных."""

from __future__ import annotations

import argparse
import json
import sys
import time
from datetime import datetime, timezone
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(ROOT / "scripts" / "demo"))
import demo_db  # noqa: E402


def literal(value: str) -> str:
    return "'" + value.replace("'", "''") + "'"


def like_pattern(value: str) -> str:
    # Экранирование шаблона LIKE: backslash, % и _ получают префикс '\',
    # сам escape-символ — backslash (PostgreSQL, standard_conforming_strings).
    # Без этого допустимые в RUN_ID символы '_' и '%' работали бы как wildcards
    # и захватывали задания других прогонов на том же стеке.
    return value.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_")


def read_created_requests(raw_path: Path) -> tuple[set[str], set[str], int]:
    intended: set[str] = set()
    accepted: set[str] = set()
    attempts = 0
    with raw_path.open(encoding="utf-8") as handle:
        for line_number, line in enumerate(handle, 1):
            if not line.strip():
                continue
            try:
                row = json.loads(line)
            except json.JSONDecodeError as exc:
                raise ValueError(f"raw JSON повреждён на строке {line_number}") from exc
            if row.get("type") != "Point" or row.get("metric") != "http_reqs":
                continue
            data = row.get("data", {})
            tags = data.get("tags", {})
            if tags.get("window") != "measure" or tags.get("op") != "create_task":
                continue
            key = tags.get("key")
            if not key:
                raise ValueError(f"создание без Idempotency-Key на строке {line_number}")
            intended.add(key)
            attempts += 1
            if str(tags.get("status")) in {"200", "201"}:
                accepted.add(key)
    return intended, accepted, attempts


def percentile95(values: list[float]) -> float | None:
    if not values:
        return None
    ordered = sorted(values)
    index = max(0, min(len(ordered) - 1, (95 * len(ordered) + 99) // 100 - 1))
    return round(ordered[index], 3)


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--run-dir", required=True)
    parser.add_argument("--compose-project", required=True)
    parser.add_argument("--timeout-seconds", type=int, default=600)
    parser.add_argument("--poll-seconds", type=int, default=5)
    args = parser.parse_args()

    run_dir = Path(args.run_dir).resolve()
    config = json.loads((run_dir / "run-config.json").read_text(encoding="utf-8"))
    verdict = json.loads((run_dir / "verdict.json").read_text(encoding="utf-8"))
    run_id = config["runId"]
    intended, accepted, attempts = read_created_requests(run_dir / "raw-metrics.jsonl")
    if verdict.get("confirmedCreates") != len(accepted):
        raise ValueError(
            f"confirmedCreates={verdict.get('confirmedCreates')} не совпадает с raw accepted={len(accepted)}"
        )

    main_target = demo_db.DbTarget("main", "main-db", "secreate_main", "secreate")
    emulator_target = demo_db.DbTarget("emulator", "emulator-db", "secreate_emulator", "secreate")
    prefix = f"П18 нагрузочное задание {run_id} "
    predicate = f"t.title LIKE {literal(like_pattern(prefix))} || '%' ESCAPE '\\'"

    stored_rows = demo_db.query_json(
        main_target,
        args.compose_project,
        f"""SELECT coalesce(json_agg(ck.idempotency_key::text), '[]') AS keys
            FROM creation_keys ck JOIN tasks t ON t.business_task_id = ck.business_task_id
            WHERE {predicate}""",
    )
    stored = set(stored_rows or [])
    lost_accepted = sorted(accepted - stored)
    unexpected = sorted(stored - intended)

    started = time.monotonic()
    history = []
    while True:
        main_counts = demo_db.query_json(
            main_target,
            args.compose_project,
            f"""WITH load_tasks AS (
                    SELECT t.* FROM tasks t WHERE {predicate}
                ), load_queue AS (
                    SELECT q.* FROM delivery_queue q JOIN load_tasks t USING (business_task_id)
                )
                SELECT json_build_object(
                    'tasks', (SELECT count(*) FROM load_tasks),
                    'queueRows', (SELECT count(*) FROM load_queue),
                    'acceptedByExternal', (SELECT count(*) FROM load_tasks WHERE accepted_at IS NOT NULL),
                    'actualSuccess', (SELECT count(*) FROM load_tasks t
                        JOIN received_results r ON r.id = t.latest_received_result_id AND r.outcome = 'SUCCESS'),
                    'notActuallySuccessful', (SELECT count(*) FROM load_tasks t
                        WHERE NOT EXISTS (SELECT 1 FROM received_results r
                            WHERE r.id = t.latest_received_result_id AND r.outcome = 'SUCCESS')),
                    'queueWithoutTask', (SELECT count(*) FROM delivery_queue q
                        WHERE NOT EXISTS (SELECT 1 FROM tasks t WHERE t.business_task_id = q.business_task_id)),
                    'unexpectedQueueDuplicates', (SELECT count(*) - count(DISTINCT business_task_id) FROM load_queue)
                )""",
        )
        emulator_counts = demo_db.query_json(
            emulator_target,
            args.compose_project,
            f"""WITH load_external AS (
                    SELECT et.* FROM external_task et
                    WHERE et.title LIKE {literal(like_pattern(prefix))} || '%' ESCAPE '\\'
                )
                SELECT json_build_object(
                    'externalTasks', (SELECT count(*) FROM load_external),
                    'executions', (SELECT count(*) FROM execution e
                        JOIN load_external t ON t.id = e.task_id),
                    'successfulExecutions', (SELECT count(*) FROM execution e
                        JOIN load_external t ON t.id = e.task_id AND e.outcome = 'SUCCESS'),
                    'unexpectedExecutionDuplicates', (SELECT count(*) - count(DISTINCT e.task_id)
                        FROM execution e JOIN load_external t ON t.id = e.task_id)
                )""",
        )
        elapsed = round(time.monotonic() - started, 3)
        history.append({"elapsedSeconds": elapsed, "main": main_counts, "emulator": emulator_counts})
        complete = (
            len(lost_accepted) == 0
            and len(unexpected) == 0
            and main_counts["tasks"] == len(accepted)
            and main_counts["queueRows"] == len(accepted)
            and main_counts["acceptedByExternal"] == len(accepted)
            and main_counts["actualSuccess"] == len(accepted)
            and main_counts["notActuallySuccessful"] == 0
            and emulator_counts["externalTasks"] == len(accepted)
            and emulator_counts["successfulExecutions"] == len(accepted)
            and main_counts["unexpectedQueueDuplicates"] == 0
            and emulator_counts["unexpectedExecutionDuplicates"] == 0
        )
        print(
            f"[drain] {elapsed}s tasks={main_counts['tasks']}/{len(accepted)} "
            f"external={emulator_counts['successfulExecutions']}/{len(accepted)} "
            f"actual={main_counts['actualSuccess']}/{len(accepted)}"
        )
        if complete:
            break
        if elapsed >= args.timeout_seconds:
            break
        time.sleep(args.poll_seconds)

    main_times = demo_db.query_json(
        main_target,
        args.compose_project,
        f"""SELECT coalesce(json_agg(json_build_object('id', business_task_id::text,
                'createdAt', created_at)), '[]') AS rows FROM tasks t WHERE {predicate}""",
    )
    emulator_times = demo_db.query_json(
        emulator_target,
        args.compose_project,
        f"""SELECT coalesce(json_agg(json_build_object('id', t.business_task_id::text,
                'completedAt', e.completed_at)), '[]') AS rows
            FROM external_task t JOIN execution e ON e.task_id = t.id
            WHERE t.title LIKE {literal(like_pattern(prefix))} || '%' ESCAPE '\\'""",
    )
    created_by_id = {row["id"]: datetime.fromisoformat(row["createdAt"]) for row in main_times}
    asynchronous_ms = []
    for row in emulator_times:
        created = created_by_id.get(row["id"])
        if created:
            completed = datetime.fromisoformat(row["completedAt"])
            asynchronous_ms.append((completed - created).total_seconds() * 1000)

    failures = []
    if not accepted:
        failures.append("нет подтверждённых HTTP-созданий")
    if lost_accepted:
        failures.append(f"потеряны подтверждённые создания: {len(lost_accepted)}")
    if unexpected:
        failures.append(f"неожиданные creation keys: {len(unexpected)}")
    for name, actual, expected in [
        ("tasks", main_counts["tasks"], len(accepted)),
        ("queue", main_counts["queueRows"], len(accepted)),
        ("acceptedByExternal", main_counts["acceptedByExternal"], len(accepted)),
        ("actualSuccess", main_counts["actualSuccess"], len(accepted)),
        ("notActuallySuccessful", main_counts["notActuallySuccessful"], 0),
        ("externalTasks", emulator_counts["externalTasks"], len(accepted)),
        ("successfulExecutions", emulator_counts["successfulExecutions"], len(accepted)),
    ]:
        if actual != expected:
            failures.append(f"{name}: {actual} != {expected}")
    for name, value in [
        ("queueWithoutTask", main_counts["queueWithoutTask"]),
        ("unexpectedQueueDuplicates", main_counts["unexpectedQueueDuplicates"]),
        ("unexpectedExecutionDuplicates", emulator_counts["unexpectedExecutionDuplicates"]),
    ]:
        if value != 0:
            failures.append(f"{name}: {value} != 0")

    report = {
        "testId": "S07-WP07-07-P18-DRAIN",
        "runId": run_id,
        "checkedAt": datetime.now(timezone.utc).isoformat(),
        "intendedCreates": len(intended),
        "httpAttempts": attempts,
        "confirmedCreates": len(accepted),
        "storedCreates": len(stored),
        "lostAccepted": len(lost_accepted),
        "lostAcceptedKeysPreview": lost_accepted[:20],
        "unexpectedKeys": len(unexpected),
        "unexpectedKeysPreview": unexpected[:20],
        "finalCounts": {"main": main_counts, "emulator": emulator_counts},
        "asynchronousExecutionMs": {
            "samples": len(asynchronous_ms),
            "p95": percentile95(asynchronous_ms),
            "max": round(max(asynchronous_ms), 3) if asynchronous_ms else None,
            "includedInHttpCreateP95": False,
        },
        "drainTimedOut": not complete,
        "history": history,
        "failures": failures,
        "status": "passed" if not failures else "failed",
    }
    (run_dir / "drain-report.json").write_text(
        json.dumps(report, ensure_ascii=False, indent=2) + "\n", encoding="utf-8"
    )
    print(json.dumps({key: value for key, value in report.items() if key != "history"}, ensure_ascii=False))
    return 0 if not failures else 1


if __name__ == "__main__":
    sys.exit(main())
