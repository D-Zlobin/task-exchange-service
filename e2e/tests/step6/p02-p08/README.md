# Группа П02–П08 (WP-06-06, шаг 6 волна 6A)

Консолидированная воспроизводимая Playwright-группа приёмочных проверок
**П02–П08** против выделенного Compose. Группа не содержит собственных
spec-реализаций: выбор тестов строится по `manifest.json`, который повторяет
точные file/line/title mappings [матрицы трассируемости шага 5](../../../docs/plan/steps/05-acceptance-traceability.md).
Test IDs остаются исходными (`file:line` + title Playwright); новые сценарии не
добавлялись — по матрице покрытие П02–П08 полное, пробелов нет, поэтому ID
`S06-WP06-06-nn` не выделялись.

## Состав

- 36 тестов: 35 сценариев П02–П08 + 1 инфраструктурный prereq
  (`step5/recovery/recovery.spec.ts:118` — доступная инфраструктурная часть П01:
  миграции, health, вход демонстрационных пользователей). **Полный П01 не
  заявлен** (итоговые демонстрационные задания — объём шага 7); П18 и полный П19
  группой не заявляются.
- Каждая запись manifest связывает test ID с конкретным правилом
  `docs/spec/06-acceptance-tests.md` (П02.1–П08.10).

## Конфигурация и запуск

- Конфиг группы: `e2e/step6-p02-p08.config.ts` (workers=1, retries=0,
  trace/screenshot/video при дефекте, JSON/JUnit/HTML отчёты).
- Runner двух чистых последовательных прогонов:
  `scripts/e2e/step6/p02-p08-run-twice.sh` — перед каждым прогоном удаляются
  только контейнеры/сеть/тома проекта `secreate-s6-a`
  (порты backend/emulator/frontend/main-db/emulator-db 58280/58281/58200/55632/55633),
  повторный запуск не требует ручной очистки.
- Общий стек WP-06-07 (`secreate-s6-b`) не используется.

Команда запуска (строго под общей блокировкой сервисных проверок шага 6):

```bash
sg docker -c "flock /tmp/secreate-step6-service-tests.lock -c 'bash scripts/e2e/step6/p02-p08-run-twice.sh'"
```

В параллельной волне 6A деревья соседних пакетов могут временно не проходить
сборку; `scripts/e2e/step6/p02-p08-wait-and-run.sh` сначала короткими заходами
под той же блокировкой (без её удержания между опросами) дожидается зелёного
`mvnw -q -DskipTests test-compile` backend, затем запускает двойной прогон:

```bash
sg docker -c 'bash scripts/e2e/step6/p02-p08-wait-and-run.sh'
```

## Верификация

`scripts/e2e/step6/p02-p08-verify.mjs` проверяет: стабильность test IDs
(строка spec-файла содержит исходный `test('<title>'`), равенство набора
`playwright test --list` и manifest, совпадение результатов каждого прогона с
manifest, `passed` для каждого теста, `skipped=0`, `unexpected=0`, rc=0.
Результаты прогонов: `e2e/test-results/step6/wp06-06/{run-1,run-2}/`
(run.log, results.json, junit.xml, html-report/, compose-diagnostics.log,
artifacts/ при дефекте), сводка — `e2e/test-results/step6/wp06-06/verify-summary.json`.
