#!/usr/bin/env python3
"""Автоматическая проверка демонстрационного датасета Secreate (WP-07-01).

Проверяет согласованность двух независимых PostgreSQL после seed:
- фактические counts основной БД и БД эмулятора против детерминированного плана;
- ссылочные и семантические инварианты каждой БД (очередь, указатель актуального
  результата, отчёт фактического успеха, однократность исполнений, доставки,
  аудит);
- выборочное сопоставление П16: цепочки задание → операции (correlation ID) →
  результаты ↔ внешние операции/исполнения/результаты/аудит эмулятора.

Выход: JSON-отчёт (stdout и/или файл), код 0 только при полном успехе.
Запуск самостоятельно:
    python3 verify_demo_dataset.py --compose-project secreate-s7a-wp01-a --seed 1
"""

from __future__ import annotations

import argparse
import json
import sys
from datetime import datetime, timezone

import demo_db
import demo_generator

EXIT_OK = 0
EXIT_FAILED = 1


class CheckSuite:
    def __init__(self):
        self.checks: list[dict] = []

    def expect(self, name: str, actual, expected, kind="eq") -> bool:
        if kind == "eq":
            ok = actual == expected
        elif kind == "gte":
            ok = actual >= expected
        else:  # zero / falsy
            ok = not actual
        self.checks.append({"name": name, "ok": bool(ok), "actual": actual, "expected": expected})
        return bool(ok)

    def summary(self) -> dict:
        failed = [c for c in self.checks if not c["ok"]]
        return {
            "total": len(self.checks),
            "passed": len(self.checks) - len(failed),
            "failed": len(failed),
            "checks": self.checks,
        }


def main_targets(args) -> tuple:
    main = demo_db.DbTarget(
        "main", args.main_service, args.main_db, args.db_user, dsn=args.main_dsn)
    emulator = demo_db.DbTarget(
        "emulator", args.emulator_service, args.emulator_db, args.db_user, dsn=args.emulator_dsn)
    return main, emulator


def table_counts_sql() -> str:
    tables_main = ["tasks", "creation_keys", "delivery_queue", "delivery_operations",
                   "received_results", "manual_closures", "action_keys", "task_history",
                   "inbound_errors", "inbound_error_attempts", "reconciliation_runs",
                   "reconciliation_findings"]
    parts = [f"SELECT '{t}' AS t, count(*)::bigint AS c FROM {t}" for t in tables_main]
    return "(" + "\nUNION ALL\n".join(parts) + ")"


def emu_table_counts_sql() -> str:
    tables = ["external_task", "incoming_operation", "execution", "result",
              "delivery_command", "delivery_attempt", "external_audit", "idempotency_key"]
    parts = [f"SELECT '{t}' AS t, count(*)::bigint AS c FROM {t}" for t in tables]
    return "(" + "\nUNION ALL\n".join(parts) + ")"


def run_checks(main: demo_db.DbTarget, emulator: demo_db.DbTarget,
               project: str | None, seed: int) -> dict:
    suite = CheckSuite()
    # План регенерируется с фиксированным якорем: UUID/категории не зависят от времени.
    plans, _inbound = demo_generator.build_plans(seed, datetime(2026, 1, 1, tzinfo=timezone.utc))
    canonical = demo_generator.build_canonical(plans, seed)
    counts = canonical["counts"]

    counts_main = demo_db.query_json(main, project,
                                     f"SELECT json_object_agg(t, c) FROM {table_counts_sql()}")
    counts_emu = demo_db.query_json(emulator, project,
                                    f"SELECT json_object_agg(t, c) FROM {emu_table_counts_sql()}")

    m = counts["main"]
    for table, key in [("tasks", "tasks"), ("creation_keys", "creationKeys"),
                       ("delivery_queue", "deliveryQueue"),
                       ("delivery_operations", "deliveryOperations"),
                       ("received_results", "receivedResults"),
                       ("manual_closures", "manualClosures")]:
        suite.expect(f"main.{table}", counts_main.get(table), m[key])

    e = counts["emulator"]
    # external_task/incoming_operation/execution могли пополниться живой работой
    # планировщика после seed — проверяем не меньше планового объёма.
    suite.expect("emulator.incoming_operation", counts_emu.get("incoming_operation"),
                 e["incomingOperations"], kind="gte")
    suite.expect("emulator.execution", counts_emu.get("execution"), e["executions"], kind="gte")
    suite.expect("emulator.result", counts_emu.get("result"), e["results"], kind="gte")
    suite.expect("emulator.delivery_attempt", counts_emu.get("delivery_attempt"),
                 e["deliveredResults"], kind="gte")
    suite.expect("main.action_keys", counts_main.get("action_keys"),
                 m["manualClosures"], kind="gte")
    suite.expect("main.inbound_errors", counts_main.get("inbound_errors"),
                 m["inboundErrors"])
    seeded_runs = demo_db.query_json(main, project, "SELECT count(*)::bigint AS c"
        " FROM reconciliation_runs WHERE run_id::text IN (" +
        ", ".join("'" + str(demo_generator.det_uuid(
            "v", demo_generator.DATASET_VERSION, "seed", seed, "reconciliation-run", i)) + "'"
            for i in range(3)) + ")")
    suite.expect("main.reconciliation_runs_seeded_present",
                 seeded_runs["c"] if isinstance(seeded_runs, dict) else seeded_runs, 3)
    suite.expect("main.reconciliation_runs_total", counts_main.get("reconciliation_runs"),
                 3, kind="gte")
    suite.expect("main.reconciliation_findings", counts_main.get("reconciliation_findings"), 0)

    # --- Распределение состояний обмена и отчёт фактического успеха ---
    states = demo_db.query_json(main, project, """
        SELECT json_object_agg(exchange_state, c) FROM
        (SELECT exchange_state, count(*)::bigint AS c FROM delivery_queue
         GROUP BY exchange_state) s""")
    expected_states = {"PENDING_SEND": 400, "PENDING_RETRY": 500, "PENDING_RESULT": 700,
                       "ACTION_REQUIRED": 400, "MANUALLY_CLOSED": 400,
                       "PROCESSING_COMPLETED": 2600}
    suite.expect("main.exchange_state_distribution", states, expected_states)

    report = demo_db.query_json(main, project, """
        SELECT count(*)::bigint AS c FROM tasks t
        JOIN received_results lr ON lr.id = t.latest_received_result_id
                                 AND lr.outcome = 'SUCCESS'
        LEFT JOIN manual_closures mc ON mc.business_task_id = t.business_task_id""")
    suite.expect("main.report_actual_success_rows",
                 report["c"] if isinstance(report, dict) else report,
                 m["actualSuccessReportRows"])

    # --- Инварианты основной БД ---
    inv = demo_db.query_json(main, project, """
        SELECT json_build_object(
          'queue_attempt_mismatch', (SELECT count(*) FROM delivery_queue q
              WHERE q.attempt_count <> (SELECT count(*) FROM delivery_operations o
                                        WHERE o.business_task_id = q.business_task_id)),
          'accepted_without_op', (SELECT count(*) FROM tasks t
              WHERE (t.accepted_at IS NULL) <> (NOT EXISTS (SELECT 1 FROM delivery_operations o
                  WHERE o.business_task_id = t.business_task_id AND o.response_status = 'ACCEPTED'))),
          'completed_without_latest', (SELECT count(*) FROM delivery_queue q
              WHERE q.exchange_state = 'PROCESSING_COMPLETED'
                AND NOT EXISTS (SELECT 1 FROM tasks t
                                WHERE t.business_task_id = q.business_task_id
                                  AND t.latest_received_result_id IS NOT NULL)),
          'latest_with_active_state', (SELECT count(*) FROM delivery_queue q
              WHERE q.exchange_state IN ('PENDING_SEND', 'PENDING_RETRY', 'PENDING_RESULT', 'ACTION_REQUIRED')
                AND EXISTS (SELECT 1 FROM tasks t
                            WHERE t.business_task_id = q.business_task_id
                              AND t.latest_received_result_id IS NOT NULL)),
          'closed_inconsistency', (SELECT count(*) FROM delivery_queue q
              WHERE (q.exchange_state = 'MANUALLY_CLOSED')
                  <> (EXISTS (SELECT 1 FROM manual_closures mc
                              WHERE mc.business_task_id = q.business_task_id))),
          'closed_with_next_attempt', (SELECT count(*) FROM delivery_queue q
              WHERE q.exchange_state IN ('MANUALLY_CLOSED', 'ACTION_REQUIRED')
                AND q.next_attempt_at IS NOT NULL),
          'latest_pointer_not_max', (SELECT count(*) FROM tasks t
              WHERE t.latest_received_result_id IS NOT NULL AND EXISTS
                (SELECT 1 FROM received_results rr
                  WHERE rr.business_task_id = t.business_task_id
                    AND rr.receive_sequence >
                        (SELECT receive_sequence FROM received_results cur
                          WHERE cur.id = t.latest_received_result_id))),
          'pending_send_has_ops', (SELECT count(*) FROM delivery_queue q
              WHERE q.exchange_state = 'PENDING_SEND' AND q.attempt_count <> 0),
          'pending_result_has_latest', (SELECT count(*) FROM delivery_queue q
              WHERE q.exchange_state = 'PENDING_RESULT' AND EXISTS
                (SELECT 1 FROM tasks t WHERE t.business_task_id = q.business_task_id
                   AND t.latest_received_result_id IS NOT NULL)),
          'action_required_not_permanent', (SELECT count(*) FROM delivery_queue q
              WHERE q.exchange_state = 'ACTION_REQUIRED'
                AND q.last_error_class IS DISTINCT FROM 'PERMANENT_CONTENT'),
          'failure_payload_break', (SELECT count(*) FROM received_results
              WHERE (outcome = 'SUCCESS') <> (payload IS NOT NULL)
                 OR (outcome = 'SUCCESS') = (error_message IS NOT NULL)),
          'corrected_with_operation', (SELECT count(*) FROM received_results
              WHERE result_origin = 'CORRECTED' AND operation_id IS NOT NULL),
          'seq_gaps', (SELECT count(*) FROM (SELECT receive_sequence,
                lag(receive_sequence) OVER (ORDER BY receive_sequence) AS prev
              FROM received_results) s WHERE prev IS NOT NULL AND receive_sequence <> prev + 1)
        )""")
    mapping = {
        "queue_attempt_mismatch": "очередь: attempt_count = числу операций",
        "accepted_without_op": "приём ⇔ операция ACCEPTED",
        "completed_without_latest": "PROCESSING_COMPLETED ⇒ актуальный результат",
        "latest_with_active_state": "поздние результаты только у завершённых/закрытых",
        "closed_inconsistency": "MANUALLY_CLOSED ⇔ запись закрытия",
        "closed_with_next_attempt": "закрытые без next_attempt_at",
        "latest_pointer_not_max": "указатель актуальности = max receive_sequence",
        "pending_send_has_ops": "PENDING_SEND без операций",
        "pending_result_has_latest": "PENDING_RESULT без результата",
        "action_required_not_permanent": "ACTION_REQUIRED с PERMANENT_CONTENT",
        "failure_payload_break": "payload/error_message по исходу результата",
        "corrected_with_operation": "исправленные результаты без operation_id",
        "seq_gaps": "монотонность receive_sequence",
    }
    for key, label in mapping.items():
        suite.expect(f"main.invariant.{label}", inv[key], 0)

    origins = demo_db.query_json(main, project, """
        SELECT count(*)::bigint AS c FROM tasks
        WHERE origin_business_task_id IS NOT NULL""")
    suite.expect("main.corrected_copies",
                 origins["c"] if isinstance(origins, dict) else origins,
                 m["correctedCopies"])

    # --- Инварианты эмулятора ---
    emu_inv = demo_db.query_json(emulator, project, """
        SELECT json_build_object(
          'execution_multiple', (SELECT count(*) FROM (SELECT task_id FROM execution
              GROUP BY task_id HAVING count(*) > 1) s),
          'execution_bad_trigger', (SELECT count(*) FROM execution e
              WHERE NOT EXISTS (SELECT 1 FROM incoming_operation o
                                WHERE o.id = e.trigger_operation_id
                                  AND o.outcome = 'ACCEPTED')),
          'latest_seq_mismatch', (SELECT count(*) FROM external_task t
              WHERE t.latest_result_seq IS NOT NULL AND t.latest_result_seq <>
                  COALESCE((SELECT max(seq) FROM result r WHERE r.task_id = t.id), -1)),
          'status_vs_latest', (SELECT count(*) FROM external_task t
              WHERE t.latest_result_seq IS NOT NULL AND EXISTS
                (SELECT 1 FROM result r WHERE r.seq = t.latest_result_seq
                   AND ((r.outcome = 'FAILURE' AND t.status <> 'EXECUTION_FAILED')
                     OR (r.outcome = 'SUCCESS' AND t.status <> 'EXECUTION_SUCCEEDED')))),
          'delivered_without_attempt', (SELECT count(*) FROM result r
              WHERE r.delivery_status = 'DELIVERED' AND NOT EXISTS
                (SELECT 1 FROM delivery_attempt a WHERE a.result_seq = r.seq
                   AND a.status = 'SUCCESS')),
          'audit_delivered_missing', (SELECT count(*) FROM result r
              WHERE r.delivery_status = 'DELIVERED' AND r.delivery_mode = 'AUTOMATIC'
                AND NOT EXISTS (SELECT 1 FROM external_audit a
                                WHERE a.action = 'RESULT_DELIVERED'
                                  AND a.result_seq = r.seq)),
          'result_checks_break', (SELECT count(*) FROM result
              WHERE (outcome = 'SUCCESS') <> (payload IS NOT NULL))
        )""")
    emu_mapping = {
        "execution_multiple": "исполнение ровно одно на задание",
        "execution_bad_trigger": "исполнение ссылается на принятую операцию",
        "latest_seq_mismatch": "latest_result_seq = max(seq)",
        "status_vs_latest": "статус внешнего задания следует актуальному результату",
        "delivered_without_attempt": "доставленные результаты имеют успешную попытку",
        "audit_delivered_missing": "автодоставка зафиксирована в аудите",
        "result_checks_break": "payload результата по исходу",
    }
    for key, label in emu_mapping.items():
        suite.expect(f"emulator.invariant.{label}", emu_inv[key], 0)

    # --- Перекрёстная сверка операций (1:1 по operation_id и correlation_id) ---
    main_ops = demo_db.query_json(main, project, """
        SELECT coalesce(json_agg(json_build_object(
            'operation_id', o.operation_id::text, 'correlation_id', o.correlation_id::text,
            'business_task_id', o.business_task_id::text, 'attempt_no', o.attempt_no,
            'trigger', o.trigger)), '[]') FROM delivery_operations o""")
    emu_ops = demo_db.query_json(emulator, project, """
        SELECT coalesce(json_agg(json_build_object(
            'operation_id', o.operation_id::text, 'correlation_id', o.correlation_id::text)), '[]')
        FROM incoming_operation o""")
    main_by_id = {op["operation_id"]: op for op in main_ops}
    emu_by_id = {op["operation_id"]: op for op in emu_ops}
    planned_op_ids = {str(op.operation_id) for p in plans for op in p.operations}
    suite.expect("cross.all_planned_ops_in_main",
                 sorted(planned_op_ids - set(main_by_id)), [])
    suite.expect("cross.all_planned_ops_in_emulator",
                 sorted(planned_op_ids - set(emu_by_id)), [])
    corr_mismatch = [op_id for op_id in planned_op_ids & set(emu_by_id)
                     if main_by_id[op_id]["correlation_id"] != emu_by_id[op_id]["correlation_id"]]
    suite.expect("cross.correlation_ids_match", corr_mismatch[:5], [])

    # Перекрёстная сверка результатов: каждый плановый result_id доставленный ↔ получен.
    main_results = demo_db.query_json(main, project, """
        SELECT coalesce(json_agg(json_build_object(
            'result_id', r.result_id::text, 'external_seq', r.external_seq,
            'outcome', r.outcome, 'business_task_id', r.business_task_id::text,
            'receive_sequence', r.receive_sequence)), '[]') FROM received_results r""")
    main_res_by_id = {}
    for row in main_results:
        main_res_by_id.setdefault(row["result_id"], []).append(row)
    emu_results = demo_db.query_json(emulator, project, """
        SELECT coalesce(json_agg(json_build_object(
            'result_id', r.result_id::text, 'seq', r.seq, 'outcome', r.outcome,
            'delivery_status', r.delivery_status, 'source', r.source)), '[]') FROM result r""")
    emu_res_by_id = {row["result_id"]: row for row in emu_results}

    missing_received, seq_mismatch, outcome_mismatch = [], [], []
    for plan in plans:
        for result in plan.emu_results:
            rid = str(result["result_id"])
            emu_row = emu_res_by_id.get(rid)
            if emu_row is None:
                missing_received.append(rid)
                continue
            if emu_row["outcome"] != result["outcome"]:
                outcome_mismatch.append(rid)
            if result["delivery_status"] == "DELIVERED":
                rows = main_res_by_id.get(rid)
                if not rows:
                    missing_received.append(rid)
                else:
                    for row in rows:
                        if row["external_seq"] != emu_row["seq"]:
                            seq_mismatch.append(rid)
    suite.expect("cross.all_planned_results_in_emulator", missing_received[:5], [])
    suite.expect("cross.result_outcomes_match", outcome_mismatch[:5], [])
    suite.expect("cross.external_seq_matches_emulator", seq_mismatch[:5], [])

    cursor = demo_db.query_json(main, project,
                                "SELECT last_external_seq::bigint AS s FROM reconciliation_cursor WHERE id = 1")
    max_seq = demo_db.query_json(emulator, project, "SELECT COALESCE(max(seq), 0)::bigint AS s FROM result")
    suite.expect("cross.reconciliation_cursor_at_max",
                 cursor["s"] if isinstance(cursor, dict) else cursor,
                 max_seq["s"] if isinstance(max_seq, dict) else max_seq)

    # --- Выборочное сопоставление П16 ---
    suite.checks.extend(_p16_checks(main, emulator, project, plans))

    return suite.summary()


def _p16_checks(main: demo_db.DbTarget, emulator: demo_db.DbTarget,
                project: str | None, plans: list) -> list:
    """Цепочки задание → операции → результаты ↔ журналы эмулятора по ID/correlation."""
    results = []
    sample = []
    seen = set()
    for plan in plans:
        if plan.category not in seen:
            seen.add(plan.category)
            sample.append(plan)
    sample.extend([plans[1234], plans[3456], plans[4999]])

    task_ids = [str(p.business_task_id) for p in sample]
    id_list = ", ".join("'" + t + "'" for t in task_ids)

    main_rows = demo_db.query_json(main, project, f"""
        SELECT coalesce(json_agg(json_build_object(
            'task', t.business_task_id::text,
            'ops', (SELECT coalesce(json_agg(json_build_object(
                        'operation_id', o.operation_id::text,
                        'correlation_id', o.correlation_id::text,
                        'attempt_no', o.attempt_no, 'trigger', o.trigger)), '[]')
                    FROM delivery_operations o WHERE o.business_task_id = t.business_task_id),
            'results', (SELECT coalesce(json_agg(json_build_object(
                        'result_id', r.result_id::text, 'outcome', r.outcome,
                        'origin', r.result_origin, 'receive_sequence', r.receive_sequence,
                        'occurred_at', r.occurred_at::text)), '[]')
                    FROM received_results r WHERE r.business_task_id = t.business_task_id),
            'latest', (SELECT json_build_object('outcome', lr.outcome,
                        'receive_sequence', lr.receive_sequence)
                   FROM received_results lr WHERE lr.id = t.latest_received_result_id),
            'closure', (SELECT json_build_object('closed_by', u.login, 'reason', mc.reason,
                        'closed_at', mc.closed_at::text)
                    FROM manual_closures mc JOIN users u ON u.id = mc.closed_by
                    WHERE mc.business_task_id = t.business_task_id),
            'history_closure', (SELECT count(*) FROM task_history h
                    WHERE h.business_task_id = t.business_task_id
                      AND h.event_type = 'MANUALLY_CLOSED' AND h.actor_id IS NOT NULL)
        )), '[]') FROM tasks t WHERE t.business_task_id::text IN ({id_list})""")
    emu_rows = demo_db.query_json(emulator, project, f"""
        SELECT coalesce(json_agg(json_build_object(
            'task', t.business_task_id::text,
            'ops', (SELECT coalesce(json_agg(json_build_object(
                        'operation_id', o.operation_id::text,
                        'correlation_id', o.correlation_id::text,
                        'outcome', o.outcome, 'received_at', o.received_at::text)), '[]')
                    FROM incoming_operation o WHERE o.task_id = t.id),
            'executions', (SELECT coalesce(json_agg(json_build_object(
                        'outcome', e.outcome, 'completed_at', e.completed_at::text)), '[]')
                    FROM execution e WHERE e.task_id = t.id),
            'results', (SELECT coalesce(json_agg(json_build_object(
                        'result_id', r.result_id::text, 'outcome', r.outcome,
                        'source', r.source, 'seq', r.seq,
                        'occurred_at', r.occurred_at::text)), '[]')
                    FROM result r WHERE r.task_id = t.id),
            'latest_seq', t.latest_result_seq
        )), '[]') FROM external_task t WHERE t.business_task_id::text IN ({id_list})""")

    main_by_task = {row["task"]: row for row in main_rows}
    emu_by_task = {row["task"]: row for row in emu_rows}

    for plan in sample:
        task = str(plan.business_task_id)
        mrow = main_by_task.get(task)
        erow = emu_by_task.get(task)
        label = f"p16.{plan.category}[{plan.index}]"
        if mrow is None:
            results.append({"name": label + ".exists_main", "ok": False,
                            "actual": None, "expected": task})
            continue
        results.append({"name": label + ".exists_main", "ok": True,
                        "actual": task, "expected": task})
        if erow is None:
            expected_emu = plan.emu_status is not None
            results.append({"name": label + ".exists_emulator", "ok": not expected_emu,
                            "actual": None, "expected": plan.emu_status})
            continue
        # Операции 1:1 по operation_id, correlation ID совпадают.
        mops = {op["operation_id"]: op for op in mrow["ops"]}
        eops = {op["operation_id"]: op for op in erow["ops"]}
        results.append({"name": label + ".operations_1_to_1",
                        "ok": sorted(mops) == sorted(eops),
                        "actual": sorted(set(mops) ^ set(eops))[:3], "expected": "identical sets"})
        corr_bad = [op_id for op_id in set(mops) & set(eops)
                    if mops[op_id]["correlation_id"] != eops[op_id]["correlation_id"]]
        results.append({"name": label + ".correlation_ids", "ok": not corr_bad,
                        "actual": corr_bad[:3], "expected": "match"})
        # Одно исполнение на задание.
        results.append({"name": label + ".single_execution",
                        "ok": len(erow["executions"]) <= 1,
                        "actual": len(erow["executions"]), "expected": "<= 1"})
        # Исполнение ровно одно ⇔ есть принятая операция (приём всегда исполняет задание один раз).
        has_accepted_emu = any(o["outcome"] == "ACCEPTED" for o in erow["ops"])
        results.append({"name": label + ".execution_iff_accepted",
                        "ok": (len(erow["executions"]) == 1) == has_accepted_emu,
                        "actual": {"executions": len(erow["executions"]), "accepted": has_accepted_emu},
                        "expected": "coherent"})
        # Результаты: исходы совпадают по result_id.
        mres = {r["result_id"]: r for r in mrow["results"]}
        eres = {r["result_id"]: r for r in erow["results"]}
        outcome_bad = [rid for rid in set(mres) & set(eres)
                       if mres[rid]["outcome"] != eres[rid]["outcome"]]
        results.append({"name": label + ".result_outcomes_by_id", "ok": not outcome_bad,
                        "actual": outcome_bad[:3], "expected": "match"})
        # Актуальность по получению: max receive_sequence == latest, исход совпадает
        # с исходом внешнего результата с максимальным seq.
        if mrow["latest"] is not None and eres:
            latest_main = mrow["latest"]
            emu_latest = max(eres.values(), key=lambda r: r["seq"])
            ok = (latest_main["outcome"] == emu_latest["outcome"]
                  and latest_main["receive_sequence"] == max(r["receive_sequence"] for r in mres.values()))
            results.append({"name": label + ".actual_result_agrees",
                            "ok": bool(ok),
                            "actual": {"main": latest_main, "emu_seq": emu_latest["seq"],
                                       "emu_outcome": emu_latest["outcome"]},
                            "expected": "same outcome, latest by receive_sequence"})
        # Поздний результат после закрытия: закрытие сохранено с автором и причиной.
        if plan.closure:
            closure = mrow["closure"]
            results.append({"name": label + ".closure_author_reason",
                            "ok": bool(closure and closure["closed_by"] and closure["reason"]),
                            "actual": closure, "expected": "author, reason, time"})
            results.append({"name": label + ".closure_history_event",
                            "ok": mrow["history_closure"] >= 1,
                            "actual": mrow["history_closure"], "expected": ">= 1"})
    return results


def check_reseed_guard(main: demo_db.DbTarget, emulator: demo_db.DbTarget,
                     project: str | None, seed: int) -> dict:
    """Симулированное живое состояние (WP-07-F1): повторный seed SQL не откатывает
    external_task.status/latest_result_seq при более новом live latest_result_seq,
    но обновляет указатель, когда live-указатель старше сидового max (включая NULL).

    Мутирует состояние временно и гарантированно восстанавливает исходные строки.
    """
    del main  # свойство относится к БД эмулятора
    plans, _inbound = demo_generator.build_plans(seed, datetime(2026, 1, 1, tzinfo=timezone.utc))
    host_newer = next(p for p in plans if p.category == "success_simple" and p.emu_results)
    host_older = next(p for p in plans if p.category == "corrected_failure")

    def ext_state(plan):
        row = demo_db.query_json(emulator, project, """
            SELECT json_build_object('id', t.id::bigint, 'latest', t.latest_result_seq::bigint,
                                     'status', t.status)
            FROM external_task t WHERE t.business_task_id::text = '%s'""" % plan.business_task_id)
        return row

    def set_ext(plan, latest, status):
        demo_db.run_sql(emulator, project, """
            UPDATE external_task SET latest_result_seq = %s, status = '%s'
            WHERE business_task_id = '%s';""" % (
            "NULL" if latest is None else str(latest), status, plan.business_task_id))

    probe_id = demo_generator.det_uuid("v", demo_generator.DATASET_VERSION, "seed", seed,
                                       "live-guard-probe", 0)
    owner_ref = "(SELECT id FROM owner_account WHERE login = 'owner')"
    before_newer = ext_state(host_newer)
    before_older = ext_state(host_older)
    checks = []

    try:
        # Живой результат новее любого сидового: исправленный FAILURE владельца.
        demo_db.run_sql(emulator, project, """
            INSERT INTO result (result_id, task_id, origin_operation_id, source, outcome, payload,
                error_message, occurred_at, created_at, created_under_preset, correlation_id,
                delivery_mode, delivery_status, scheduled_delivery_at, created_by_owner_account_id)
            SELECT '%s', t.id, NULL, 'CORRECTED', 'FAILURE', NULL,
                'Живой исправленный результат новее снапшота', now(), now(), 'NORMAL', NULL,
                'MANUAL', 'PENDING', NULL, %s
            FROM external_task t WHERE t.business_task_id = '%s'
            ON CONFLICT (result_id) DO NOTHING;""" % (probe_id, owner_ref, host_newer.business_task_id))
        probe_seq = demo_db.query_json(emulator, project,
                                       "SELECT seq::bigint AS s FROM result WHERE result_id::text = '%s'"
                                       % probe_id)
        probe_seq = probe_seq["s"] if isinstance(probe_seq, dict) else probe_seq
        set_ext(host_newer, probe_seq, "EXECUTION_FAILED")
        # У второго хоста live-указатель намеренно старше сидового max (первый результат).
        old_seq = demo_db.query_json(emulator, project, """
            SELECT min(seq)::bigint AS s FROM result r
            JOIN external_task t ON t.id = r.task_id
            WHERE t.business_task_id::text = '%s'""" % host_older.business_task_id)
        old_seq = old_seq["s"] if isinstance(old_seq, dict) else old_seq
        set_ext(host_older, old_seq, "EXECUTION_SUCCEEDED")

        # Повторная подготовка: полный SQL эмулятора поверх живого состояния.
        _p, _i, _m, emulator_sql, _c = demo_generator.generate(seed, datetime.now(timezone.utc))
        demo_db.run_sql(emulator, project, emulator_sql)

        after_newer = ext_state(host_newer)
        after_older = ext_state(host_older)
        checks.append({
            "name": "reseed_guard.newer_live_result_not_rolled_back",
            "ok": after_newer["latest"] == probe_seq and after_newer["status"] == "EXECUTION_FAILED",
            "actual": after_newer, "expected": {"latest": probe_seq, "status": "EXECUTION_FAILED"},
        })
        seeded_max = demo_db.query_json(emulator, project, """
            SELECT max(seq)::bigint AS s FROM result r
            JOIN external_task t ON t.id = r.task_id
            WHERE t.business_task_id::text = '%s' AND r.result_id::text <> '%s'"""
            % (host_older.business_task_id, probe_id))
        seeded_max = seeded_max["s"] if isinstance(seeded_max, dict) else seeded_max
        checks.append({
            "name": "reseed_guard.older_live_pointer_catches_up",
            "ok": after_older["latest"] == seeded_max and after_older["status"] == "EXECUTION_FAILED",
            "actual": after_older,
            "expected": {"latest": seeded_max, "status": "EXECUTION_FAILED"},
        })
    finally:
        # Восстановление исходного состояния (включая удаление живого probe-результата).
        demo_db.run_sql(emulator, project, """
            UPDATE external_task SET latest_result_seq = %s, status = '%s'
            WHERE business_task_id = '%s';
            UPDATE external_task SET latest_result_seq = %s, status = '%s'
            WHERE business_task_id = '%s';
            DELETE FROM result WHERE result_id = '%s';""" % (
            "NULL" if before_newer["latest"] is None else str(before_newer["latest"]),
            before_newer["status"], host_newer.business_task_id,
            "NULL" if before_older["latest"] is None else str(before_older["latest"]),
            before_older["status"], host_older.business_task_id, probe_id))

    failed = [c for c in checks if not c["ok"]]
    return {"total": len(checks), "passed": len(checks) - len(failed), "failed": len(failed),
            "checks": checks}


def main() -> int:
    parser = argparse.ArgumentParser(description="Проверка демонстрационного датасета Secreate")
    parser.add_argument("--compose-project", default=None)
    parser.add_argument("--seed", type=int, default=demo_generator.DEFAULT_SEED)
    parser.add_argument("--main-service", default="main-db")
    parser.add_argument("--emulator-service", default="emulator-db")
    parser.add_argument("--main-db", default="secreate_main")
    parser.add_argument("--emulator-db", default="secreate_emulator")
    parser.add_argument("--db-user", default="secreate")
    parser.add_argument("--main-dsn", default=None, help="DSP основной БД (режим без Compose)")
    parser.add_argument("--emulator-dsn", default=None)
    parser.add_argument("--report", default=None, help="файл JSON-отчёта")
    parser.add_argument("--check-reseed-guard", action="store_true",
                        help="проверка WP-07-F1 на симулированном живом состоянии (временно мутирует и восстанавливает)")
    args = parser.parse_args()

    main_t, emu_t = main_targets(args)
    if args.check_reseed_guard:
        guard = check_reseed_guard(main_t, emu_t, args.compose_project, args.seed)
        print(json.dumps(guard, ensure_ascii=False, indent=2, sort_keys=True))
        if guard["failed"]:
            print(f"FAILED: {guard['failed']} guard-проверок не пройдено", file=sys.stderr)
            return EXIT_FAILED
        print(f"OK: {guard['passed']}/{guard['total']} guard-проверок пройдено")
        return EXIT_OK
    summary = run_checks(main_t, emu_t, args.compose_project, args.seed)
    summary["seed"] = args.seed
    summary["checkedAt"] = datetime.now(timezone.utc).isoformat()

    text = json.dumps(summary, ensure_ascii=False, indent=2, sort_keys=True)
    print(text)
    if args.report:
        with open(args.report, "w", encoding="utf-8") as handle:
            handle.write(text + "\n")
    if summary["failed"]:
        print(f"FAILED: {summary['failed']} из {summary['total']} проверок не пройдено",
              file=sys.stderr)
        return EXIT_FAILED
    print(f"OK: {summary['passed']}/{summary['total']} проверок пройдено")
    return EXIT_OK


if __name__ == "__main__":
    sys.exit(main())
