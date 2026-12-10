# Фактические результаты П01 и П18 (шаг 7)

<!-- Сгенерировано scripts/e2e/step7/publish_results.py из исходных JSON; не редактировать числа вручную. -->

Сформировано: 2026-12-10T00:19:04.901281+00:00. Исходный П18: `/home/dzlobin/dev/test-assignments/Secreate/e2e/test-results/step7/p18/wp07-09-full-3-p18`.

## П01 — чистый запуск и повторная подготовка

| Запуск | Compose project | HTTP initial / seeded / repeat | Dataset checks | Content hash | Cleanup | Итог |
| --- | --- | --- | --- | --- | --- | --- |
| `wp07-05-clean-1` | `secreate-s7-p01-1` | 26/26 / 26/26 / 26/26 | 176/176 | `sha256:a99bd55b1e40661f59b92537792ae660a9899b1c81aefe76621ac092743a2982` | 0 | **passed** |
| `wp07-05-clean-2` | `secreate-s7-p01-2` | 26/26 / 26/26 / 26/26 | 176/176 | `sha256:a99bd55b1e40661f59b92537792ae660a9899b1c81aefe76621ac092743a2982` | 0 | **passed** |

Ровно 5000 заданий в обоих запусках: **passed**; canonical/counts при повторном seed: **passed**; одинаковый hash независимых сред: **passed**. Общий итог П01: **passed**. Исходные manifests: [run 1](../../../e2e/test-results/step7/p01/wp07-05-clean-1/manifest.json), [run 2](../../../e2e/test-results/step7/p01/wp07-05-clean-2/manifest.json).

Датасет включает ожидание отправки/повтора/результата, приём без фактического результата, актуальные SUCCESS/FAILURE, постоянные ошибки, ручные закрытия, поздние и дублированные результаты, операции/correlation ID и внешний аудит. Актуальных успехов: 2250; ручных закрытий: 400.

## П18 — 20 пользователей, 15 минут

Профиль: 14 инициаторов / 4 операторов / 2 руководителя; фактическая смесь read/create/history = 59.90% / 30.08% / 10.01%. Измеряемый интервал: 15.00 мин; warmup и drain не входят в него. Владелец не участвует.

| Метрика | Факт | Порог | Итог |
| --- | ---: | ---: | --- |
| p95 чтения | 10.610 мс | ≤ 500 мс | passed |
| p95 HTTP-создания | 7.770 мс | ≤ 1000 мс | passed |
| Ошибки API | 0.000% | < 1% | passed |
| Потерянные подтверждённые задания | 0 | 0 | passed |

Измеренных намеренных операций: 8978; подтверждено и сохранено созданий: 2701/2701. Неожиданных дублей очереди: 0; повторных внешних исполнений: 0. Drain: **passed**.

Асинхронное исполнение измерено отдельно: samples=2701, p95=972.732 мс, max=1064.539 мс. Эти значения не входят в p95 HTTP-создания.

### Среда и исходные данные

Фактическая среда: 12 vCPU, 30.3 GiB RAM; диски: sda rotational=true; internal network=true.

`referenceEquivalent=false`. Отличия от эталона:
- cpu: actual 12 vCPU, reference 4 vCPU
- ram: actual 30 GiB, reference 8 GiB
- disk: rotational disk present (reference: SSD)

Результат не выдаётся за измерение на эталонных 4 vCPU/8 ГБ/SSD. Пороги при этом не изменялись.

Исходные артефакты: [raw k6](../../../e2e/test-results/step7/p18/wp07-09-full-3-p18/raw-metrics.jsonl), [environment](../../../e2e/test-results/step7/p18/wp07-09-full-3-p18/environment-manifest.json), [dataset](../../../e2e/test-results/step7/p18/wp07-09-full-3-p18/input/dataset-manifest.json), [verdict](../../../e2e/test-results/step7/p18/wp07-09-full-3-p18/verdict.json), [drain](../../../e2e/test-results/step7/p18/wp07-09-full-3-p18/drain-report.json), [time bounds](../../../e2e/test-results/step7/p18/wp07-09-full-3-p18/time-bounds.json).

Общий итог П18: **passed**. Измерения подтверждают работу API и последующую обработку только в зафиксированной среде; внешнее асинхронное исполнение не подменяется HTTP-временем.

## Сопровождение и ограничения

- П02–П17 и доступная часть П19 дважды зелёные в шаге 6: [readiness manifest](../../../e2e/test-results/step6/regression/readiness/manifest.json).
- [Команды запуска и демонстрации](07-demo-runbook.md), [реестр сессий и очищенные экспорты](07-session-delivery.md).
- Активная сессия шага 7 требует повторного экспорта после закрытия; денежная стоимость и полный session usage не вычисляются. Сырые аудит-события не публикуются.

## Полный П01–П19

Запуск `wp07-09-full-3`: **passed**; runner rc=0, cleanup rc=0. [Исходный manifest](../../../e2e/test-results/step7/full-regression/wp07-09-full-3/manifest.json).
