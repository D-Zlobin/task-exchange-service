#!/usr/bin/env python3
"""Статическая проверка WP-07-F1 по сгенерированному SQL (без Docker/PostgreSQL).

Проверяет:
- canonical contentHash datasetVersion=1/seed=1 не изменился относительно
  зафиксированного в контракте (время генерации в хэш не входит);
- монотонный guard есть у КАЖДОГО ``UPDATE external_task SET latest_result_seq``
  и ни одного неограниченного UPDATE нет (повторный seed не откатывает живое
  состояние при более новом live latest_result_seq, включая NULL/старый указатель);
- горизонт категорий pending_send/pending_retry — минимум 30 минут после якоря
  (П01 не зависит от короткого запаса);
- counts датасета не изменились (5000 заданий).

Выход: код 0 только при полном успехе. Тяжёлые среды не нужны; живую проверку
на симулированном состоянии выполняет verify_demo_dataset.py --check-reseed-guard.
"""

from __future__ import annotations

import re
import sys
from datetime import datetime, timedelta, timezone

import demo_generator

PINNED_CONTENT_HASH = "sha256:a99bd55b1e40661f59b92537792ae660a9899b1c81aefe76621ac092743a2982"
MIN_PENDING_HORIZON = timedelta(minutes=30)
BASE_TIME = datetime(2026, 1, 1, tzinfo=timezone.utc)


def main() -> int:
    failures: list[str] = []

    plans, _inbound = demo_generator.build_plans(demo_generator.DEFAULT_SEED, BASE_TIME)
    canonical = demo_generator.build_canonical(plans, demo_generator.DEFAULT_SEED)
    _p, _i, main_sql, emulator_sql, _c = demo_generator.generate(
        demo_generator.DEFAULT_SEED, BASE_TIME)

    def check(name: str, ok: bool, detail: str = "") -> None:
        print(("PASS " if ok else "FAIL ") + name + (f" — {detail}" if detail else ""))
        if not ok:
            failures.append(name)

    check("canonical.contentHash pinned",
          canonical["contentHash"] == PINNED_CONTENT_HASH,
          canonical["contentHash"])
    check("canonical.sourceTaskCount", canonical["sourceTaskCount"] == 5000)

    pending = [p for p in plans if p.category in ("pending_send", "pending_retry")]
    too_close = [p.index for p in pending
                 if p.queue_next_attempt is None
                 or p.queue_next_attempt < BASE_TIME + MIN_PENDING_HORIZON]
    check("pending horizon >= 30 минут после якоря", not too_close,
          f"нарушений: {len(too_close)}")

    updates = re.findall(
        r"UPDATE external_task SET latest_result_seq = .*?;", emulator_sql, flags=re.DOTALL)
    with_results = sum(1 for p in plans if p.emu_results)
    guarded = [u for u in updates
               if "latest_result_seq IS NULL OR latest_result_seq <=" in u]
    check("UPDATE external_task: число = числу заданий с результатами",
          len(updates) == with_results, f"{len(updates)} == {with_results}")
    check("UPDATE external_task: guard монотонности у каждого оператора",
          len(guarded) == len(updates), f"{len(guarded)}/{len(updates)}")
    unguarded = [u for u in updates
                 if "latest_result_seq IS NULL OR latest_result_seq <=" not in u]
    check("UPDATE external_task: неограниченных UPDATE нет", not unguarded)
    scoped = [u for u in updates if "AND result_id IN (" in u]
    check("UPDATE external_task: seeded max исключает новые live result_id",
          len(scoped) == len(updates), f"{len(scoped)}/{len(updates)}")

    # В основной БД указатель задач уже защищён строгим сравнением receive_sequence.
    main_updates = re.findall(r"UPDATE tasks t SET latest_received_result_id = .*?;", main_sql,
                              flags=re.DOTALL)
    main_guarded = [u for u in main_updates if "< " in u and "latest_received_result_id IS NULL" in u]
    check("UPDATE tasks: монотонный guard указателя актуального результата",
          len(main_updates) == len(main_guarded) and len(main_updates) > 0,
          f"{len(main_guarded)}/{len(main_updates)}")

    if failures:
        print(f"FAILED: {len(failures)} проверок: {failures}", file=sys.stderr)
        return 1
    print(f"OK: все статические проверки WP-07-F1 пройдены "
          f"({len(updates)} guarded UPDATE external_task)")
    return 0


if __name__ == "__main__":
    sys.exit(main())
