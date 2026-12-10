#!/usr/bin/env python3
"""Генерация сопроводительной сводки шага 7 только из сохранённых JSON."""

from __future__ import annotations

import argparse
import json
import os
from datetime import datetime, timezone
from pathlib import Path

ROOT = Path(__file__).resolve().parents[3]


def read(path: Path):
    return json.loads(path.read_text(encoding="utf-8"))


def link(target: Path, output: Path) -> str:
    return os.path.relpath(target, output.parent).replace(os.sep, "/")


def status(value: bool) -> str:
    return "passed" if value else "failed"


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("--p18-run", required=True)
    parser.add_argument("--p19-manifest")
    parser.add_argument("--output", default=str(ROOT / "docs/plan/steps/07-results.md"))
    args = parser.parse_args()
    output = Path(args.output).resolve()
    p18 = Path(args.p18_run).resolve()
    verdict = read(p18 / "verdict.json")
    config = read(p18 / "run-config.json")
    if verdict.get("mode") != "p18" or config.get("mode") != "p18":
        raise ValueError("Публикация П18 принимает только mode=p18, не smoke")
    if config.get("profile", {}).get("measureDuration") != "15m" or not 840 <= verdict.get("windowSpanSec", 0) <= 960:
        raise ValueError("Публикация П18 требует фактического 15-минутного окна")
    environment = read(p18 / "environment-manifest.json")
    drain = read(p18 / "drain-report.json")
    p01 = [
        read(ROOT / f"e2e/test-results/step7/p01/wp07-05-clean-{index}/manifest.json")
        for index in (1, 2)
    ]
    dataset = read(ROOT / "e2e/test-results/step7/p01/wp07-05-clean-1/initial-seed/dataset-manifest.json")

    repeatability = [
        read(ROOT / f"e2e/test-results/step7/p01/wp07-05-clean-{index}/repeatability.json")
        for index in (1, 2)
    ]
    p01_counts_ok = all(
        row["checks"]["initialDataset"]["sourceTaskCount"] == 5000
        and row["checks"]["repeatedDataset"]["sourceTaskCount"] == 5000
        for row in p01
    )
    p01_repeat_ok = all(row["status"] == "passed" and row["actualCountsEqual"] for row in repeatability)
    p01_hash_ok = len({row["checks"]["initialDataset"]["contentHash"] for row in p01}) == 1
    p01_ok = all(row["status"] == "passed" and row["cleanupExitCode"] == 0 for row in p01)
    p01_ok = p01_ok and p01_counts_ok and p01_repeat_ok and p01_hash_ok
    p18_ok = verdict["passed"] and drain["status"] == "passed"
    lines = [
        "# Фактические результаты П01 и П18 (шаг 7)",
        "",
        "<!-- Сгенерировано scripts/e2e/step7/publish_results.py из исходных JSON; не редактировать числа вручную. -->",
        "",
        f"Сформировано: {datetime.now(timezone.utc).isoformat()}. Исходный П18: `{verdict.get('runDir', p18)}`.",
        "",
        "## П01 — чистый запуск и повторная подготовка",
        "",
        "| Запуск | Compose project | HTTP initial / seeded / repeat | Dataset checks | Content hash | Cleanup | Итог |",
        "| --- | --- | --- | --- | --- | --- | --- |",
    ]
    for row in p01:
        checks = row["checks"]
        initial = read(ROOT / f"e2e/test-results/step7/p01/{row['runId']}/initial-seed/dataset-manifest.json")
        lines.append(
            f"| `{row['runId']}` | `{row['composeProject']}` | "
            f"{checks['initialHttp']['passed']}/{checks['initialHttp']['total']} / "
            f"{checks['seededHttp']['passed']}/{checks['seededHttp']['total']} / "
            f"{checks['repeatedHttp']['passed']}/{checks['repeatedHttp']['total']} | "
            f"{initial['verification']['passed']}/{initial['verification']['total']} | "
            f"`{checks['initialDataset']['contentHash']}` | {row['cleanupExitCode']} | **{row['status']}** |"
        )
    lines += [
        "",
        f"Ровно 5000 заданий в обоих запусках: **{status(p01_counts_ok)}**; "
        f"canonical/counts при повторном seed: **{status(p01_repeat_ok)}**; "
        f"одинаковый hash независимых сред: **{status(p01_hash_ok)}**. "
        f"Общий итог П01: **{status(p01_ok)}**. Исходные manifests: "
        f"[run 1]({link(ROOT / 'e2e/test-results/step7/p01/wp07-05-clean-1/manifest.json', output)}), "
        f"[run 2]({link(ROOT / 'e2e/test-results/step7/p01/wp07-05-clean-2/manifest.json', output)}).",
        "",
        "Датасет включает ожидание отправки/повтора/результата, приём без фактического результата, "
        "актуальные SUCCESS/FAILURE, постоянные ошибки, ручные закрытия, поздние и дублированные "
        f"результаты, операции/correlation ID и внешний аудит. Актуальных успехов: "
        f"{dataset['canonical']['counts']['main']['actualSuccessReportRows']}; ручных закрытий: "
        f"{dataset['canonical']['counts']['main']['manualClosures']}.",
        "",
        "## П18 — 20 пользователей, 15 минут",
        "",
        f"Профиль: {verdict['roleDistribution']['INITIATOR']} инициаторов / "
        f"{verdict['roleDistribution']['OPERATOR']} операторов / {verdict['roleDistribution']['MANAGER']} "
        f"руководителя; фактическая смесь read/create/history = "
        f"{verdict['measuredShares']['read'] * 100:.2f}% / {verdict['measuredShares']['create'] * 100:.2f}% / "
        f"{verdict['measuredShares']['history'] * 100:.2f}%. Измеряемый интервал: "
        f"{verdict['windowSpanSec'] / 60:.2f} мин; warmup и drain не входят в него. Владелец не участвует.",
        "",
        "| Метрика | Факт | Порог | Итог |",
        "| --- | ---: | ---: | --- |",
        f"| p95 чтения | {verdict['p95Ms']['read']:.3f} мс | ≤ 500 мс | {status(verdict['p95Ms']['read'] <= 500)} |",
        f"| p95 HTTP-создания | {verdict['p95Ms']['create']:.3f} мс | ≤ 1000 мс | {status(verdict['p95Ms']['create'] <= 1000)} |",
        f"| Ошибки API | {verdict['apiErrorRate'] * 100:.3f}% | < 1% | {status(verdict['apiErrorRate'] < 0.01)} |",
        f"| Потерянные подтверждённые задания | {drain['lostAccepted']} | 0 | {status(drain['lostAccepted'] == 0)} |",
        "",
        f"Измеренных намеренных операций: {verdict['measuredRequests']}; подтверждено и сохранено созданий: "
        f"{verdict['confirmedCreates']}/{drain['storedCreates']}. Неожиданных дублей очереди: "
        f"{drain['finalCounts']['main']['unexpectedQueueDuplicates']}; повторных внешних исполнений: "
        f"{drain['finalCounts']['emulator']['unexpectedExecutionDuplicates']}. Drain: **{drain['status']}**.",
        "",
        f"Асинхронное исполнение измерено отдельно: samples={drain['asynchronousExecutionMs']['samples']}, "
        f"p95={drain['asynchronousExecutionMs']['p95']} мс, max={drain['asynchronousExecutionMs']['max']} мс. "
        "Эти значения не входят в p95 HTTP-создания.",
        "",
        "### Среда и исходные данные",
        "",
        f"Фактическая среда: {environment['host']['cpu']['vcpus']} vCPU, "
        f"{environment['host']['memory']['totalBytes'] / 1073741824:.1f} GiB RAM; диски: "
        + ", ".join(f"{disk['name']} rotational={str(disk['rotational']).lower()}" for disk in environment['host']['disks'])
        + f"; internal network={str(environment['network']['internal']).lower()}.",
        "",
        f"`referenceEquivalent={str(environment['referenceEquivalent']).lower()}`. Отличия от эталона:",
        *[f"- {difference}" for difference in environment["differencesFromReference"]],
        "",
        "Результат не выдаётся за измерение на эталонных 4 vCPU/8 ГБ/SSD. Пороги при этом не изменялись.",
        "",
        "Исходные артефакты: "
        f"[raw k6]({link(p18 / 'raw-metrics.jsonl', output)}), "
        f"[environment]({link(p18 / 'environment-manifest.json', output)}), "
        f"[dataset]({link(p18 / 'input/dataset-manifest.json', output)}), "
        f"[verdict]({link(p18 / 'verdict.json', output)}), "
        f"[drain]({link(p18 / 'drain-report.json', output)}), "
        f"[time bounds]({link(p18 / 'time-bounds.json', output)}).",
        "",
        f"Общий итог П18: **{status(p18_ok)}**. Измерения подтверждают работу API и последующую обработку "
        "только в зафиксированной среде; внешнее асинхронное исполнение не подменяется HTTP-временем.",
        "",
        "## Сопровождение и ограничения",
        "",
        "- П02–П17 и доступная часть П19 дважды зелёные в шаге 6: "
        "[readiness manifest](../../../e2e/test-results/step6/regression/readiness/manifest.json).",
        "- [Команды запуска и демонстрации](07-demo-runbook.md), "
        "[реестр сессий и очищенные экспорты](07-session-delivery.md).",
        "- Активная сессия шага 7 требует повторного экспорта после закрытия; денежная стоимость и "
        "полный session usage не вычисляются. Сырые аудит-события не публикуются.",
    ]
    if args.p19_manifest:
        p19_path = Path(args.p19_manifest).resolve()
        p19 = read(p19_path)
        lines += [
            "",
            "## Полный П01–П19",
            "",
            f"Запуск `{p19['runId']}`: **{p19['status']}**; runner rc={p19['runnerExitCode']}, "
            f"cleanup rc={p19['cleanupExitCode']}. [Исходный manifest]({link(p19_path, output)}).",
        ]
    else:
        lines += ["", "Полный П01–П19 на объединённом состоянии публикуется после WP-07-09 отдельным manifest."]
    output.parent.mkdir(parents=True, exist_ok=True)
    output.write_text("\n".join(lines) + "\n", encoding="utf-8")
    print(f"Опубликовано: {output}; П01={status(p01_ok)}, П18={status(p18_ok)}")


if __name__ == "__main__":
    main()
