# AUDIT.md — аудит Kimi Code в проекте Secreate

Инфраструктура настроена по `docs/kimi-code-audit/01 Настройка и проверка перед разработкой.md`.
Все запуски Kimi Code в этом проекте идут через обёртку аудита. Инструменты
`tools/audit/` используются только этим локальным контуром, не входят в сборку
или проверки приложения и не версионируются. Сохраняйте их локальную копию;
после нового clone её необходимо восстановить отдельно перед запусками аудита.

## Команда обычного запуска

```bash
# интерактивный TUI
python3 tools/audit/audit_run.py --task "описание задачи" --stage <stage>

# неинтерактивно, со структурированным выводом
python3 tools/audit/audit_run.py --task "..." --stage <stage> -- \
  -p "промпт" --output-format stream-json

# продолжение сессии
python3 tools/audit/audit_run.py --task "..." --stage <stage> \
  --resumed-from-run-id <run_id> -- -S <session_id> -p "промпт" --output-format stream-json
```

Всё после `--` передаётся в `kimi` без изменений. Не добавляйте `--auto`/`--yolo`
к `-p`: неинтерактивный режим сам имеет документированные правила разрешений.

## Изоляция среды

- `KIMI_CODE_HOME` обязательно равен `<project>/.kimi-code-home`. Обёртка
  выставляет его принудительно для дочернего процесса независимо от
  унаследованного окружения; fallback на `~/.kimi-code` запрещён, флага для
  смены домашнего каталога нет. При несовпадении resolved path обёртка
  завершается ошибкой до запуска Kimi Code.
- Общий `~/.kimi-code` не изменяется. Контроль: sha256 и mtime его
  `config.toml` на момент настройки записаны в
  `ai-audit/bootstrap/global_config_sha256.txt` / `global_config_mtime.txt`;
  валидатор сверяет хэш.

## Расположение компонентов

| Компонент | Путь |
| --- | --- |
| Изолированная среда (конфиг, сессии, логи) | `.kimi-code-home/` |
| Учётные данные | `.kimi-code-home/credentials/`, `.kimi-code-home/oauth/` |
| Исполняемый обработчик Hook | `.kimi-code-home/hooks/audit_hook.py` |
| Локальный канонический исходник Hook | `tools/audit/audit_hook.py` |
| Whitelist разрешённых проектов | `.kimi-code-home/audit-projects.json` |
| Регистрация событий (20 правил `[[hooks]]`) | `.kimi-code-home/config.toml` |
| Обёртка запуска | `tools/audit/audit_run.py` |
| Сборщик / валидатор / тесты | `tools/audit/collect_audit.py`, `validate_audit.py`, `test_audit.py` |
| Сырые события (по файлу на событие) | `ai-audit/events/raw/` |
| Журналы запусков | `ai-audit/runs/<run_id>/` |
| Реестры (производные) | `ai-audit/registry/` |
| Экспорты сессий | `ai-audit/exports/` |

Канонический исходник Hook хранится только локально; исполняемая копия в
`.kimi-code-home/hooks/` обновляется только осознанно, с записью в
`ai-audit/bootstrap/setup_log.jsonl` (валидатор сверяет sha256 обеих копий).

После переименования родительского каталога проекта все 20 команд Hook и
текущий `projects` в `audit-projects.json` указывают на новый путь. Прежний путь
сохранён только в `previous_projects` для проверки архивных событий; Hook его не
разрешает для новых записей. Сырые события и штатные файлы сессий не
редактировались. Резервная копия конфигурации:
`.kimi-code-home/config.toml.backup-20261206T231612Z`.

**Внимание:** `.kimi-code-home/` содержит учётные данные. Его нельзя коммитить,
передавать целиком или включать в `agent-sessions.zip`. `.kimi-code-home/`,
`ai-audit/` и локальные `tools/audit/` внесены в `.gitignore` (проверяется
`git check-ignore`). Для сдачи
используются только подготовленные и очищенные экспорты из `ai-audit/exports/`.

## Поддерживаемые режимы

- TUI: `audit_run.py` без аргументов после `--` (терминал наследуется).
- `kimi -p`: stdout сохраняется в `stream.jsonl` (при `--output-format
  stream-json`) или `stdout.log`, stderr — всегда в `stderr.log`.
- `session_id` извлекается из `session.resume_hint` в `stream.jsonl`; для TUI —
  из событий Hook с тем же `run_id`. Если подтвердить нельзя, `session_id`
  остаётся `null` с явной причиной в `session_id_absent_reason`.

## task и stage

`--task` — описание задачи, `--stage` — метка этапа (например `bootstrap`,
`telemetry-smoke-test`, `feature-x`). Оба попадают в
`ai-audit/runs/<run_id>/run.json` и в реестр `ai-audit/registry/runs.jsonl`.

## Ручные вмешательства

- Запуск с говорящими `--task`/`--stage` (например `manual-intervention`).
- Заметки о вмешательстве — в `ai-audit/runs/<run_id>/notes.md` (сборщик и
  валидатор не трогают лишние файлы в каталоге запуска).
- Ручная проверка Ctrl+C: `bash tools/audit/manual_ctrl_c_check.sh`.

## Связь коммитов с run_id

Обёртка записывает `git_head_before`/`git_head_after` в `run.json` каждого
запуска, поэтому коммит связывается с запуском через
`git merge-base --is-ancestor <commit> <git_head_after>` либо прямым совпадением
хэшей в `ai-audit/registry/runs.jsonl`.

## Сборка и проверка

```bash
python3 tools/audit/collect_audit.py    # events.jsonl + реестры (raw не изменяет)
python3 tools/audit/validate_audit.py   # 20 проверок схем, связей и полноты
python3 tools/audit/test_audit.py       # unit-тесты без сети и секретов
```

## Результаты проверок настройки

Машиночитаемая версия: `ai-audit/reports/setup_checks.json`.

| Проверка | Результат |
| --- | --- |
| Изоляция (KIMI_CODE_HOME, doctor, check-ignore, общий дом не тронут) | passed |
| 9.1 синтетический фильтр (проект/вложенный/чужой cwd) | passed |
| 9.2 намеренно неудачный запуск (`fd2ac8d2-…`, rc=1) | passed |
| 9.3 успешный запуск со stream-json (`14f12019-…`) | passed |
| 9.4 resume (`b6d6742c-…`, прежний session_id) | passed |
| 9.5 ручная проверка Ctrl+C (`400c6f75-…`, события Interrupt и SessionEnd) | passed |
| 9.6 дочерний агент | passed: `agent-0`/`agent-1`, родитель `session_2e8a6a09-0fa6-4d91-ba77-2f3125cdb7c5`; `SubagentStart`/`SubagentStop` и оба `wire.jsonl` подтверждены |
| Переименование каталога: новая сессия и resume | passed (`b112cfc5-…`, `50200d38-…`) |
| Unit-тесты (16 шт.) | passed (1 skip by design) |
| validate_audit.py | passed (20/20) |

## Известные ограничения

- Bootstrap-сессия (`session_492bb449-5214-4964-ad70-bb9d949d642b`) стартовала
  до регистрации Hooks и не порождает событий; её покрытие — `partial`.
- События `Stop.payload.usage` относятся к последнему шагу хода, а не ко всей
  сессии; суммировать их как расход сессии нельзя. Денежная стоимость на этом
  этапе не вычисляется.
- `kimi export` активной сессии — снимок на момент экспорта; финальные события
  bootstrap-сессии попадут в архив только при повторном экспорте после её
  закрытия.
- Сессии, созданные до переименования родительского каталога, хранят прежний
  рабочий путь и не продолжаются после его удаления (проверка
  `70fb9bd6-…`, rc=1). По решению пользователя продолжаются только новые сессии;
  старые остаются доступными для экспорта и архива. Compatibility symlink и
  ручное редактирование `.kimi-code-home/sessions/` не применяются.
- Реестры `sessions.jsonl`/`agents.jsonl` — черновые, строятся только по
  подтверждённым данным; пробелы помечены `limitation`.

## Незавершённые обязательные действия

1. После закрытия bootstrap-сессии повторить её экспорт с тем же
   `KIMI_CODE_HOME`: `kimi export session_492bb449-5214-4964-ad70-bb9d949d642b
   -o ai-audit/exports/bootstrap_session_492bb449.zip -y --no-include-global-log`.
