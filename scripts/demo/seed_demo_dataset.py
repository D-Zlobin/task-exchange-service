#!/usr/bin/env python3
"""Идемпотентный seed демонстрационного датасета Secreate (WP-07-01).

Запускается явно после чистого подъёма Compose (обычные E2E-среды датасет не
получают). Сценарий:
  1. детерминированная генерация плана и двух SQL-сценариев (demo_generator);
  2. применение SQL к основной PostgreSQL и независимой PostgreSQL эмулятора;
  3. автоматическая проверка инвариантов и выборочного П16 (verify_demo_dataset);
  4. фактический manifest в --results-dir: canonical-раздел (без run-specific
     времени, стабилен между прогонами) + environment/verification.

Повторный запуск на той же среде не создаёт дублей и возвращает фактические
counts из БД.

Пример:
    python3 seed_demo_dataset.py --compose-project secreate-s7a-wp01-a \
        --results-dir ../../e2e/test-results/step7/wp07-01/run-1
"""

from __future__ import annotations

import argparse
import json
import sys
from datetime import datetime, timezone

import demo_db
import demo_generator
import verify_demo_dataset

EXIT_OK = 0
EXIT_FAILED = 1


def main() -> int:
    parser = argparse.ArgumentParser(description="Seed демонстрационного датасета Secreate")
    parser.add_argument("--seed", type=int, default=demo_generator.DEFAULT_SEED)
    parser.add_argument("--base-time", default=None,
                        help="якорь времени ISO-8601 (по умолчанию текущее UTC)")
    parser.add_argument("--compose-project", default=None,
                        help="Compose-проект с сервисами main-db/emulator-db")
    parser.add_argument("--results-dir", required=True,
                        help="каталог фактического manifest, SQL и отчёта проверки")
    parser.add_argument("--main-service", default="main-db")
    parser.add_argument("--emulator-service", default="emulator-db")
    parser.add_argument("--main-db", default="secreate_main")
    parser.add_argument("--emulator-db", default="secreate_emulator")
    parser.add_argument("--db-user", default="secreate")
    parser.add_argument("--main-dsn", default=None, help="DSN основной БД (режим без Compose)")
    parser.add_argument("--emulator-dsn", default=None)
    parser.add_argument("--skip-verify", action="store_true")
    args = parser.parse_args()

    import os
    os.makedirs(args.results_dir, exist_ok=True)

    base_time = demo_generator.parse_base_time(args.base_time)
    plans, _inbound, main_sql, emulator_sql, canonical = demo_generator.generate(
        args.seed, base_time)

    main_sql_path = os.path.join(args.results_dir, "demo-dataset-main.sql")
    emulator_sql_path = os.path.join(args.results_dir, "demo-dataset-emulator.sql")
    with open(main_sql_path, "w", encoding="utf-8") as handle:
        handle.write(main_sql)
    with open(emulator_sql_path, "w", encoding="utf-8") as handle:
        handle.write(emulator_sql)

    main_target = demo_db.DbTarget(
        "main", args.main_service, args.main_db, args.db_user, dsn=args.main_dsn)
    emulator_target = demo_db.DbTarget(
        "emulator", args.emulator_service, args.emulator_db, args.db_user, dsn=args.emulator_dsn)

    print(f"[seed] применение основной БД ({main_target.compose_service or 'dsn'})...")
    demo_db.run_sql(main_target, args.compose_project, main_sql)
    print(f"[seed] применение БД эмулятора ({emulator_target.compose_service or 'dsn'})...")
    demo_db.run_sql(emulator_target, args.compose_project, emulator_sql)

    # Фактические counts из БД после применения (идемпотентный повтор их не меняет).
    counts_main = demo_db.query_json(
        main_target, args.compose_project,
        "SELECT json_object_agg(t, c) FROM (" + "\nUNION ALL\n".join(
            f"SELECT '{table}' AS t, count(*)::bigint AS c FROM {table}"
            for table in ["tasks", "delivery_operations", "received_results",
                          "manual_closures", "task_history", "inbound_errors"]) + ") s")
    counts_emulator = demo_db.query_json(
        emulator_target, args.compose_project,
        "SELECT json_object_agg(t, c) FROM (" + "\nUNION ALL\n".join(
            f"SELECT '{table}' AS t, count(*)::bigint AS c FROM {table}"
            for table in ["external_task", "incoming_operation", "execution", "result"]) + ") s")

    verification = None
    if not args.skip_verify:
        print("[seed] проверка инвариантов и сопоставления П16...")
        verification = verify_demo_dataset.run_checks(
            main_target, emulator_target, args.compose_project, args.seed)
        report_path = os.path.join(args.results_dir, "verify-report.json")
        with open(report_path, "w", encoding="utf-8") as handle:
            json.dump(verification, handle, ensure_ascii=False, indent=2, sort_keys=True)
        print(f"[seed] отчёт проверки: {report_path}")
        if verification["failed"]:
            print(f"[seed] ПРОВЕРКА НЕ ПРОЙДЕНА: {verification['failed']} проблем", file=sys.stderr)

    actual = {
        "datasetVersion": demo_generator.DATASET_VERSION,
        "seed": args.seed,
        "sourceTaskCount": len(plans),
        "canonical": canonical,
        "actualCounts": {"main": counts_main, "emulator": counts_emulator},
        "environment": {
            "composeProject": args.compose_project,
            "mainService": args.main_service,
            "emulatorService": args.emulator_service,
            "baseTime": base_time.isoformat(),
            "appliedAt": datetime.now(timezone.utc).isoformat(),
        },
        "verification": verification,
    }
    manifest_path = os.path.join(args.results_dir, "dataset-manifest.json")
    with open(manifest_path, "w", encoding="utf-8") as handle:
        json.dump(actual, handle, ensure_ascii=False, indent=2, sort_keys=True)

    print(f"[seed] tasks={counts_main['tasks']} operations={counts_main['delivery_operations']} "
          f"received={counts_main['received_results']} history={counts_main['task_history']}")
    print(f"[seed] emulator: ext_tasks={counts_emulator['external_task']} "
          f"operations={counts_emulator['incoming_operation']} "
          f"executions={counts_emulator['execution']} results={counts_emulator['result']}")
    print(f"[seed] manifest: {manifest_path}")
    print(f"[seed] contentHash: {canonical['contentHash']}")

    if verification is not None and verification["failed"]:
        return EXIT_FAILED
    return EXIT_OK


if __name__ == "__main__":
    sys.exit(main())
