# Группа П09–П17 (WP-06-07)

Консолидированная воспроизводимая Playwright/API-группа приёмочных проверок
**П09–П17** на шаге 6: все сценарии — существующие тесты шага 5, новых
реализаций и дублей нет. Test ID — исходные `file:line` + полное название
Playwright; `manifest.json` связывает каждый тест с проверкой П09–П17 и
пунктом `docs/spec/06-acceptance-tests.md` (поле `specRef`).

## Состав

| Проверка | Тестов | Источники |
| --- | ---: | --- |
| П09 | 8 | `security/inbound-errors.spec.ts` (7), `step5/errors-reconciliation/` №1 |
| П10 | 3 | `delivery-ui.spec.ts` (П10), `step5/role-outcomes/` №3, `integration/corrected-results-reports.spec.ts` №4 |
| П11 | 2 | `delivery-ui.spec.ts` (П11/П12), `integration/corrected-results-reports.spec.ts` №5 |
| П12 | 3 | `delivery-ui.spec.ts` (П11/П12), `integration/corrected-results-reports.spec.ts` №6, `step5/duplicates/` |
| П13 | 2 | `delivery-resilience.spec.ts` №9, `step5/errors-reconciliation/` №2 |
| П14 | 6 | `step5/concurrency/p14-concurrency.spec.ts` |
| П15 | 5 | `step5/independence/p15-independence.spec.ts` |
| П16 | 3 | `step5/history-mapping/` (2), `full-journey/full-journey.spec.ts` №7 |
| П17 | 1 | `step5/ui-accessibility/ui-accessibility.spec.ts` |
| **Итого** | **32** | 12 файлов |

Тест `delivery-ui.spec.ts` «П11/П12» связывается с обеими проверками (как в
матрице шага 5), поэтому записей связи test↔проверка в manifest 33 при 32
уникальных тестах.

## Запуск

```bash
sg docker -c 'bash scripts/e2e/step6/p09-p17-run.sh'
```

Runner (versioned, `scripts/e2e/step6/p09-p17-run.sh`) дважды последовательно
прогоняет группу на чистом выделенном Compose project `secreate-s6-b`
(backend 58380, emulator 58381, frontend 58300, main-db 55732, emulator-db
55733); перед каждым прогоном удаляются только контейнеры, сеть и тома этого
проекта. Оба прогона выполняются под общей блокировкой
`/tmp/secreate-step6-service-tests.lock`, которую runner удерживает от подъёма
Compose до финальной очистки. Конфиг группы: `e2e/step6-p09-p17.config.ts`
(workers=1, retries=0, trace/screenshot/video on failure, JSON/JUnit/HTML).

П15 с остановкой основного приложения и П14 с гонками выполняются в собственном
последовательном окружении этой группы. Общий стек WP-06-06 (`secreate-s6-a`)
не используется. П18 и полный П19 этой группой не заявляются.

## Результаты

`e2e/test-results/step6/wp06-07/`: `run-1/` и `run-2/` (run.log, results.json,
junit.xml, html-report/, compose-diagnostics.log, exit-code.txt, artifacts/),
`expected-tests.json`, `summary.json` (per-run counts, skipped=0 и статус
каждой проверки П09–П17 по обоим прогонам). Прежние результаты автоматически
архивируются в `e2e/test-results/step6/wp06-07-attempts/<метка>/`.

## Синхронизация manifest

После изменения состава тестов перегенерируйте manifest из фактического
списка (Docker не нужен):

```bash
cd e2e
./node_modules/.bin/playwright test --list --reporter=json --config step6-p09-p17.config.ts > /tmp/p09-p17-expected.json
node ../scripts/e2e/step6/p09-p17-manifest.mjs /tmp/p09-p17-expected.json tests/step6/p09-p17/manifest.json
```
