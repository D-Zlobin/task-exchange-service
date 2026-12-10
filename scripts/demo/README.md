# Демонстрационный датасет Secreate (WP-07-01)

Воспроизводимый versioned generator/seed ровно 5000 исходных бизнес-заданий с
согласованной историей в основной PostgreSQL и независимой PostgreSQL эмулятора.
Запускается **явно** после чистого подъёма Compose — обычные E2E-среды датасет
не получают и остаются пустыми.

## Состав

- `demo_generator.py` — детерминированный генератор (datasetVersion=1):
  план заданий + два SQL-сценария. Все UUID — `uuid5(datasetVersion, seed,
  индекс)`; выборы полей — splitmix64 PRNG. Канонический manifest не зависит
  от времени запуска: два прогона с одним seed дают одинаковый contentHash.
- `seed_demo_dataset.py` — оркестратор: генерация → применение в обе БД →
  проверка инвариантов/П16 → фактический `dataset-manifest.json` в каталоге
  запуска. Идемпотентен: повторный запуск не создаёт дублей.
- `verify_demo_dataset.py` — самостоятельная проверка counts, инвариантов обеих
  БД, перекрёстной сверки операций/результатов и выборочного сопоставления П16.
- `demo_db.py` — выполнение psql через `docker compose exec -T` (режим
  Compose, по умолчанию) или локальный psql с DSN.
- `dataset-manifest-v1.json` — машинный контракт (schema/template), не результат
  прогона.

## Запуск

```bash
# 1. Чистый подъём своего проекта (порты — уникальные свободные; при конфликте
#    подставьте другой свободный диапазон)
MAIN_DB_PORT=25432 EMULATOR_DB_PORT=25433 BACKEND_PORT=28080 EMULATOR_PORT=28081 \
FRONTEND_PORT=28090 sg docker -c \
  'docker compose -p secreate-s7a-wp01-a up -d --build'

# 2. Дождаться health checks всех сервисов

# 3. Seed (из каталога scripts/demo)
sg docker -c 'python3 seed_demo_dataset.py --compose-project secreate-s7a-wp01-a \
  --results-dir ../../e2e/test-results/step7/wp07-01/run-1'

# Повторная подготовка на той же среде — без дублей, те же counts:
sg docker -c 'python3 seed_demo_dataset.py --compose-project secreate-s7a-wp01-a \
  --results-dir ../../e2e/test-results/step7/wp07-01/run-1-repeat'

# Только проверка уже посеянной среды:
python3 verify_demo_dataset.py --compose-project secreate-s7a-wp01-a
```

Среду без Compose (локальный psql): `--main-dsn postgresql://… --emulator-dsn
postgresql://…` вместо `--compose-project`.

Если shell-сессия не входит в группу `docker` (см. ограничения STATUS.md),
запускайте инструменты через `sg docker -c 'python3 seed_demo_dataset.py …'`.

## Нагрузочные учётные записи

Создаются миграцией `backend/src/main/resources/db/migration/V7__seed_load_demo_users.sql`
(повторяема, как V4): `load-initiator-01…14`, `load-operator-01…04`,
`load-manager-01…02`; пароли — `load-initiator-password`, `load-operator-password`,
`load-manager-password` (BCrypt-хэши, только локальный demo-контур). Владелец
внешнего сервиса в нагрузочный профиль не входит. Задания датасета принадлежат
14 нагрузочным инициаторам (round-robin), ручные действия — операторам 1–4.

## Модельные решения снапшота

- Категории «ожидания» (`pending_send`, `pending_retry`) получают
  `next_attempt_at` через 30–90 минут после якоря применения: планировщик
  (тик 1 с) не захватывает их ни во время проверок, ни во время П01, а позже
  дорабатывает в штатном режиме.
- Повторный seed не откатывает живое состояние эмулятора: обновления
  `external_task.latest_result_seq/status` имеют монотонный guard
  (`latest_result_seq IS NULL OR <= seeded max`), поэтому более новый live
  результат никогда не перезаписывается сидом, а старый/NULL-указатель
  догоняет сидовое состояние (WP-07-F1). Живая проверка:
  `verify_demo_dataset.py --check-reseed-guard`; статическая:
  `selfcheck_reseed_guard.py`.
- `pending_result` и `manually_closed_accepted`: результат эмулятора создан под
  пресетом `MANUAL_RESULT_DELIVERY` (MANUAL/PENDING) и ждёт ручного release
  владельца — стабильно при активном пресете NORMAL, является сценарием П13.
- Курсор сверки выставляется на максимальный `external_seq`: периодическая
  сверка (тик 5 с) не перечитывает журнал результатов и не меняет снапшот.
- Распределение, counts и contentHash для `(datasetVersion=1, seed=1)` —
  в `dataset-manifest-v1.json`; фактические значения любого запуска —
  в `dataset-manifest.json` каталога запуска.
