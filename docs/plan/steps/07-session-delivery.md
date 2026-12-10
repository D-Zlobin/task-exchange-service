# WP-07-04. Реестр сессий, экспортов и вмешательств (промежуточная поставка)

Дата сборки: 2026-12-09. HEAD при сборке: `989b7b814a238d2802cf1871d412245276dca467`.
Владение: `docs/plan/steps/07-session-delivery.md`, `scripts/delivery/`, `delivery/audit/`,
staging `ai-audit/exports/step7/`. Окончательную связь с итоговым коммитом обновляет шаг 8.

Машиночитаемая поставка: `delivery/audit/` (собирается `python3 scripts/delivery/build_delivery.py`,
проверяется `python3 scripts/delivery/validate_delivery.py`, повторная сборка даёт байт-в-байт
те же SHA256). Этот документ — человекочитаемый реестр поверх неё; все числа взяты из реестров
и журналов, неполнота помечена `partial` / `unknown` / `limitation`.

## 1. Проверки аудит-инструментов (фактические итоги)

Команды и полные логи: `ai-audit/exports/step7/tool-collect.log`, `tool-validate.log`, `tool-test.log`.

| Команда | Результат |
| --- | --- |
| `python3 tools/audit/collect_audit.py` | rc=0; events=27034, runs=30, sessions=23, agents=230 |
| `python3 tools/audit/validate_audit.py` | rc=1; **19/20**, FAIL `no_secrets_in_fixtures` — secret-паттерн в raw-событии `309c2e35` (PostToolUse, run `392c91ff`, Read tool_output) |
| `python3 tools/audit/test_audit.py` | rc=0; 16 тестов OK, 1 skipped by design |

FAIL валидатора не исправлялся и не маскировался: raw-корпус остаётся локальным (gitignored),
секрет вычищен только из очищенных копий поставки (см. §6). `git check-ignore` подтвердил
ignore для `.kimi-code-home/`, `ai-audit/`, `tools/audit` (строки 1–3 `.gitignore`, rc=0).
`delivery/` в `.gitignore` не входит — каталог пока untracked, решение о коммите/ignore — координатору.

## 2. Реестр сессий (23 записи: 21 реальная + 1 bootstrap partial + 1 synthetic)

Закрытие: `session_end_event` — есть событие SessionEnd; `wall_clock` — процессы завершены (rc=0),
но SessionEnd нет, исход `unknown`; `partial` — до полной инструментации. Коммиты — полные хэши
из `git_head_before`/`git_head_after` связанных run.json. Экспорты: штатный
`kimi export <sid> -o ai-audit/exports/step7/exports-raw/<sid>.zip -y --no-include-global-log`
с `KIMI_CODE_HOME=/home/dzlobin/dev/test-assignments/Secreate/.kimi-code-home` (21/21 rc=0),
в поставку входят очищенные копии.

| Сессия | run_ids | Задача / этап | Закрытие | Коммиты (before→after) | Экспорт |
| --- | --- | --- | --- | --- | --- |
| session_492bb449-…-bb9d949d642b | c9617601 | Настройка и проверка аудита / bootstrap | partial | n/a (head_after=`HEAD`) | exported (пере-экспорт 2026-12-09, обновлён `ai-audit/exports/bootstrap_session_492bb449.zip`, открытое действие AUDIT.md закрыто) |
| session_60b3f0a3-…-02638b9acccb | 14f12019, b6d6742c (resume) | Телеметрия smoke | wall_clock | — | exported |
| session_a8d1c92e-…-b1d8b74c219a | 400c6f75 | Ручная проверка Ctrl+C | session_end | — | exported |
| session_ec55db77-…-a337ded78186 | 17031f96 | Инициализация спецификации (попытка) | wall_clock (run `unknown`) | — | exported |
| session_0cf7dbc1-…-c2b084d97402 | b112cfc5, 50200d38 (resume) | Телеметрия после переименования каталога | wall_clock | — | exported |
| session_0faa8f0a-…-be4aeda7c7ad | b1aa5336 | Инициализация спецификации | session_end | —→c0392e88 | exported |
| session_6f7200b7-…-11ad915fded5 | fbdd58e0 | Проверка телеметрии | session_end | c0392e88 | exported |
| session_638048f8-…-86e474e1abb7 | 6c27430b | Разработка плана | session_end | c0392e88→898e2099 | exported |
| session_84498737-…-196dec1802a8 | db15a190 | Выполнение плана | session_end | 898e2099→4fcb2838 | exported |
| session_2e8a6a09-…-2f3125cdb7c5 | 392c91ff | Выполнение плана, этап 0 | session_end | 4fcb2838→c0d74d84 | exported, **1 secret-замена** |
| session_2045dba5-…-1b0919bf5ff5 | 930febe8 | План этап 1 | session_end | c0d74d84→025d0a45 | exported |
| session_2ae3b271-…-f6a15b9aaa27 | b459a4e0 | План, шаг 1B | session_end | 025d0a45→a352f677 | exported (1 PNG исключён) |
| session_e083626b-…-2748d853f776 | eb0fe714 | План фаза 2 | session_end | a352f677→0d6c961a | exported, **1 cookie-замена** |
| session_03bab7c0-…-3ab918849345 | 43c46dbf | План 3B | session_end | 0d6c961a→40b74ff9 | exported |
| session_5f95c839-…-a4a21f9f2be1 | 837cdbc6 | План 3D | session_end | 40b74ff9→83f8e383 | exported |
| session_a0c4b60f-…-18c5d233525b | 0cb58feb | План 3E | session_end | 83f8e383→816a4c5c | exported |
| session_c5f87bed-…-f9e4b55ae938 | ac440528 | План 4A | session_end | 816a4c5c→fb74d38a | exported |
| session_ba320774-…-dc2188fd8930 | c9fedf65 | План 4B | session_end | fb74d38a→7697d4c4 | exported |
| session_929693ab-…-beecfc209632 | d7392bb1 | План 4D | session_end | 7697d4c4→13b6b266 | exported (4 PNG исключены) |
| session_f71cffac-…-6f848a89ad89 | 5c7d8d20 | План 5B | session_end | 13b6b266→c3e42cec | exported |
| session_e2d2298a-…-54a49ff3de6c | fe77d06c | План 6 | session_end | c3e42cec→989b7b81 | exported |
| session_5dc76c48-…-2f632e07d940 | af96447b | План 7 (текущая) | **active** | 989b7b81 | **unavailable** — повторный экспорт после закрытия |
| session_synthetic_9_1 | c9617601 | synthetic-проба реестра | partial | — | unavailable (не реальная сессия) |

## 3. Реестр запусков (30): основные, failed, resumed

- Завершены rc=0: 25 запусков (таблица в §2 связывает их с сессиями).
- **failed (не скрыты, без retry):**
  - `fd2ac8d2` rc=1 — намеренно неудачный smoke (`--definitely-invalid-flag`), сессия не создалась;
  - `97197644` rc=1 — баг разбора аргументов обёртки (исправлен в `tools/audit/audit_run.py`, тесты ParseArgvTest), заметка в `ai-audit/runs/97197644…/notes.md`;
  - `70fb9bd6` rc=1 — ожидаемый отказ resume старой сессии после переименования каталога проекта.
- **unknown:** `17031f96` (попытка Spec Init, run.json без завершения), `af96447b` (текущий, активен).
- **resumed:** `b6d6742c`←`14f12019` (сессия 60b3f0a3), `50200d38`←`b112cfc5` (сессия 0cf7dbc1), `70fb9bd6`←`14f12019` (failed).
- **Дочерние агенты:** 230 событий SubagentStart/SubagentStop в `registry/agents.jsonl`
  (родители `db15a190`, `392c91ff` и др.; wire.jsonl агентов — внутри экспортов родительских сессий).
  agent_id/wire-путь в hook-payload не фиксировались — limitation реестра, как в AUDIT.md.
- Запуски без session_id (`05abf204`, `16e1d792`, `7e21bdbe`, `--version`-пробы): остаются в runs.jsonl
  с `session_id: null` и причиной в `session_id_absent_reason`.

## 4. Ручные вмешательства (`manual-interventions.jsonl`, 21 запись)

- 19 событий `Interrupt` (reason=`cancelled`) по 10 различным run_id — прерывания оператором/пользователем,
  включая документированную проверку Ctrl+C (`400c6f75`, AUDIT.md §9.5).
- 1 заметка `notes.md` run `97197644` — ручное исправление бага обёртки (см. §3).
- Сводка: 35 `PermissionRequest` (все Bash) — разрешены документированными правилами
  неинтерактивного режима; ручных перекрытий в событиях не зафиксировано.
- Пустых «ручных коммитов» не выявлено; существенных правок вне агентских сессий по журналам нет.

## 5. Статистика usage и стоимость

Не вычисляются: `Stop.payload.usage` — usage последнего шага, а не сессии, суммирование запрещено
правилами пакета; денежная стоимость — `{"value": null, "status": "unavailable"}` в manifest.json.
Числовая сводка поставки — только counts событий/запусков из реестров.

## 6. Очистка поставки (`redactions.jsonl`, 7 записей; blockers=0)

- `secret` ×2: api_key-паттерн в `session_2e8a6a09…zip:agents/main/wire.jsonl` (Read вывел чужой
  shell-конфиг; тот же паттерн — причина FAIL §1) и cookie-подобное значение в
  `session_e083626b…zip:agents/agent-2/wire.jsonl` → `[REDACTED:SECRET]`. Исходные значения не сохранялись.
- `binary_media_excluded` ×5: PNG-вложения сессий `2ae3b271` (1) и `929693ab` (4) — бинарник не
  прoscанировать текстом, исключены из очищенных копий (правило «не ослаблять проверки»).
- Cookies: реальных значений нет — встречаются только фрагменты кода/документации
  (Set-Cookie, Playwright-переменные, пример `SECREATE_SESSION=xyz`); замены не потребовались.
- Пароли: только публичные демо-значения репозитория (docker-compose defaults, OpenAPI-демо);
  замены не потребовались. Пути `.kimi-code-home` в текстах — только строковые упоминания
  (команды воспроизведения), не содержимое каталога; каталоги credentials/oauth в zips отсутствуют.
- Повторный поиск секретов по поставке: валидатор `no_secret_patterns_anywhere` — PASS (12/12).

## 7. Ограничения и открытые действия

- **Активная сессия `session_5dc76c48` (run `af96447b`, шаг 7)** в поставку не входит: после
  закрытия нужен повторный `kimi export` (та же изолированная среда, `--no-include-global-log`) и
  повторная сборка. В событиях этой сессии тоже зафиксирован secret-паттерн — её экспорт обязан
  пройти тот же санитайзер (`build_delivery.py` подхватит zip автоматически).
- Bootstrap-сессия `session_492bb449` — `coverage: partial` (до установки Hooks); пере-экспорт выполнен.
- `wall_clock`-сессии (60b3f0a3, 0cf7dbc1, ec55db77): SessionEnd отсутствует, исход `unknown`, не успех.
- Сырые события (27k+) в поставку не копируются — остаются локально; итоговый архив собирает шаг 8
  тем же скриптом. `tools/audit/` версионируются отдельно (не коммитятся, восстанавливаются вручную).
- Связь run_id→commit промежуточная (по записям обёртки на момент запуска), финальную сверку
  с полным хешем итогового коммита делает шаг 8.

## 8. Воспроизведение

```bash
python3 tools/audit/collect_audit.py && python3 tools/audit/validate_audit.py; python3 tools/audit/test_audit.py
export KIMI_CODE_HOME=$PWD/.kimi-code-home
kimi export <session_id> -o ai-audit/exports/step7/exports-raw/<session_id>.zip -y --no-include-global-log
python3 scripts/delivery/build_delivery.py && python3 scripts/delivery/validate_delivery.py
sha256sum -c delivery/audit/SHA256SUMS  # из каталога delivery/audit
```
