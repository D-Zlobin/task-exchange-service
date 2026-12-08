# Концептуальная модель БД эмулятора

Артефакт пакета WP-00-09 (роль `DB-developer`). Владение: только этот файл.

Модель описывает отдельную PostgreSQL 16 базу эмулятора внешнего сервиса.
Это концептуальный документ: без DDL, миграций и production-кода. Типы полей
указаны для однозначности и будут перенесены в Flyway-миграции шага 1
(WP-01-02).

Версия 2 (2026-12-07): приведена к решениям координатора по ревью и сверена
с `emulator-api.openapi.yaml` (WP-00-07); остаточные расхождения с WP-00-07
перечислены в §9.

Источники истины (ссылки в тексте сокращены):

- `01` — [docs/spec/01-technology-and-structure.md](../../docs/spec/01-technology-and-structure.md);
- `02` — [docs/spec/02-domain-rules.md](../../docs/spec/02-domain-rules.md);
- `03` — [docs/spec/03-users-and-api.md](../../docs/spec/03-users-and-api.md), раздел «Владелец внешнего сервиса»;
- `04` — [docs/spec/04-emulator-contract.md](../../docs/spec/04-emulator-contract.md);
- `05` — [docs/spec/05-performance.md](../../docs/spec/05-performance.md);
- `07` — [emulator-api.openapi.yaml](emulator-api.openapi.yaml) (WP-00-07);
- `domain` — [docs/contracts/domain.md](domain.md) (WP-00-01).

Если модель противоречит спецификации, приоритет у спецификации.

## 1. Назначение и границы

БД эмулятора — единственное хранилище состояния внешнего сервиса: настройки,
внешние задания, входящие операции, исполнения, результаты, доставки и внешний
аудит. Всё это сохраняется после перезапуска эмулятора [04 §«Чтение из основного
приложения»] и не доступно транзакциям основной БД [01 §«Технологический
стек»].

Границы модели:

- никаких ссылок, FK или общих таблиц с основной БД (подробнее — §8);
- нет очереди отправки, курсора сверки, реестра входящих ошибок callback,
  внутренних пользователей и истории основного приложения — это сущности
  основной БД (WP-00-08); эмулятор хранит только свою сторону обмена;
- фактическое `receivedAt` — время получения результата **основным
  приложением** — факт основной БД; в БД эмулятора не хранится (см. §4.6);
- нет `draft_id` — это клиентский идентификатор черновика формы инициатора,
  сервером эмулятора не используется [domain §1];
- брокер сообщений не используется [01 §«Технологический стек»]; отложенные
  и удерживаемые доставки хранятся колонками таблиц и подбираются запросами;
- повреждённые или неавторизованные внешние запросы получают HTTP-ошибку
  (400/401) без отдельного реестра входящих ошибок: реестр входящих ошибок
  callback — контур основного приложения [02 §«Ошибки входящих сообщений»];
  журнальная запись операции создаётся для корректно идентифицированных
  запросов (§4.4).

## 2. Общие соглашения

1. Внешние идентификаторы `business_task_id`, `operation_id`, `result_id` и
   correlation ID — `uuid`; внутренние суррогатные ключи записей — `bigint`
   (`GENERATED ALWAYS AS IDENTITY`). Суррогатные ключи не подменяют внешние
   идентификаторы: на внешние поля наложены ограничения уникальности
   [domain §9, решение 2]. Наружу (JSON) суррогаты выставляются как read-only
   `executionId`, `auditId` и монотонный `sequence` [07].
2. Имена колонок — snake_case; JSONB-payload хранится как получен
   (camelCase: `businessTaskId`, `operationId`, `resultId`, `occurredAt`,
   `receivedAt`, `correlationId`, `sequence`, `nextCursor`).
3. Все времена — `timestamptz` в UTC [01 §«Обновление UI и
   воспроизводимость»]; во внешних JSON-представлениях сериализуются как
   OpenAPI `format: date-time`.
4. Перечисления моделируются `varchar` с фиксированным набором значений;
   в будущей DDL они закрепляются CHECK-ограничениями. Наборы значений
   сверены с решениями координатора (2026-12-07) и с WP-00-07; расхождения
   с WP-00-07, которые нельзя устранить в этом файле, перечислены в §9.
   Набор пресетов фиксирован ровно восемью значениями [04 §«Фиксированные
   пресеты»]: `NORMAL`, `UNAVAILABLE`, `THREE_TEMPORARY_FAILURES`,
   `LOST_RESPONSE_AFTER_EXECUTION`, `PERMANENT_CONTENT_REJECTION`,
   `EXECUTION_FAILURE`, `DELAYED_RESULT_10S`, `MANUAL_RESULT_DELIVERY`.
5. `Idempotency-Key` — строка 1…255; хранится и проверяется только на
   предусмотренных спецификацией операциях владельца: создание исправленного
   результата и команда доставки результатов [04 §«Независимая консоль
   владельца»].
6. Техническая аутентификация `/external-api/` — заголовок `X-Service-Token`;
   реальный секрет в документации не фиксируется. Сессия владельца консоли —
   cookie `EMULATOR_OWNER_SESSION`.
7. Реестровые ответы консоли и технического API пагинируются по общим
   соглашениям: `page` zero-based (default 0), `size` default 20 / max 100,
   тело содержит `content`, `page`, `size`, `totalElements`, `totalPages`;
   параметр `sort` в формате `createdAt,desc` и сортирует по временной
   колонке соответствующей сущности по убыванию [07].
8. Заголовки аутентификации и секреты в журнальных payload не сохраняются
   (принцип [02 §«Ошибки входящих сообщений»] применён к журналам эмулятора).

## 3. Состав сущностей и связи

Сущности: `owner_account`, `owner_session`, `external_task`,
`incoming_operation`, `execution`, `result`, `delivery_command`,
`delivery_attempt`, `scenario_state`, `idempotency_key`, `external_audit`.

Связи (направления FK):

- `owner_session.owner_account_id` → `owner_account`;
- `external_task.latest_result_seq` → `result` (слабая ссылка, см. §4.3);
- `incoming_operation.task_id` → `external_task`;
- `execution.task_id` → `external_task` (**UNIQUE** — не более одного
  исполнения); `execution.trigger_operation_id` → `incoming_operation`;
- `result.task_id` → `external_task`; `result.origin_operation_id` →
  `incoming_operation` (NULL для исправленного результата);
  `result.created_by_owner_account_id` → `owner_account`;
- `delivery_command.created_by_owner_account_id` → `owner_account`;
- `delivery_attempt.delivery_command_id` → `delivery_command`;
  `delivery_attempt.result_seq` → `result`;
- `idempotency_key.owner_account_id` → `owner_account`;
  `idempotency_key.created_result_seq` → `result`;
  `idempotency_key.created_command_id` → `delivery_command`;
- `scenario_state.updated_by_owner_account_id` → `owner_account`;
- `external_audit.actor_owner_account_id` → `owner_account`;
  `external_audit.result_seq` → `result`;
  `external_audit.delivery_command_id` → `delivery_command`.

Потоки данных:

- основной backend → эмулятор: `POST /external-api/tasks` создаёт
  `incoming_operation` (и `external_task` при первом контакте) [04 §«Вызовы
  основного приложения»];
- эмулятор → основной backend: callback `POST /api/integration/results`
  инициируется записями `delivery_attempt` по результатам из `result`
  [04 §«Callback основного приложения»]; сверка читает `result` по `seq`
  независимо от доставок;
- владелец → эмулятор: консольные операции создают `result`
  (исправленный результат), `delivery_command` + `delivery_attempt`
  (ручная доставка), меняют `scenario_state` и пишут `idempotency_key` и
  `external_audit` [03 §«API консоли»]; автоматический планировщик создаёт
  `delivery_command`/`delivery_attempt` и пишет `external_audit` с
  `actor_kind = SYSTEM`.

## 4. Сущности

Для каждой сущности: поля и типы, связи, ограничения, индексы ожидаемых
запросов и владелец записи (модули эмулятора — по [01 §«Структура папок»];
доступ — по матрице ролей [domain §5]).

### 4.1. `owner_account` — учётная запись владельца

Демонстрационный логин/пароль владельца, проверяемые эмулятором; основное
приложение и его БД для работы владельца не требуются [04 §«Независимая
консоль владельца»].

| Поле | Тип | NULL | Назначение |
| --- | --- | --- | --- |
| `id` | bigint | нет | суррогатный PK |
| `login` | varchar(64) | нет | логин владельца, уникален |
| `password_hash` | varchar(128) | нет | хэш пароля; пароль и хэш вне API и журналов не раскрываются |
| `display_name` | varchar(128) | нет | отображаемое имя (автор аудита) |
| `active` | boolean | нет | признак активной учётной записи |
| `created_at` | timestamptz | нет | время создания записи, UTC |

Ограничения: `UNIQUE(login)`.

Индексы: PK; `UNIQUE(login)` — поиск при входе `POST /management/api/auth/login`.

Владелец записи: код эмулятора (`management`, первичное заполнение при
инициализации демонстрационного контура). Чтение: владелец (`GET /management/api/me`).

### 4.2. `owner_session` — серверная сессия консоли

Сессия создаётся backend эмулятора после входа владельца; наружу выставляется
cookie `EMULATOR_OWNER_SESSION` [04 §«Независимая консоль владельца»].

| Поле | Тип | NULL | Назначение |
| --- | --- | --- | --- |
| `id` | bigint | нет | суррогатный PK |
| `token` | uuid | нет | значение cookie сессии, уникально |
| `owner_account_id` | bigint | нет | FK → `owner_account` |
| `created_at` | timestamptz | нет | время создания сессии |
| `expires_at` | timestamptz | нет | время истечения сессии |
| `last_seen_at` | timestamptz | нет | последняя активность |
| `revoked_at` | timestamptz | да | время выхода (`POST /management/api/auth/logout`); NULL — сессия жива |

Ограничения: `UNIQUE(token)`; `expires_at > created_at`;
`revoked_at IS NULL OR revoked_at >= created_at`.

Индексы: PK; `UNIQUE(token)` — аутентификация каждого запроса консоли;
`(owner_account_id)` — сессии учётной записи.

Владелец записи: код эмулятора (`management`). Пользователи запись не
редактируют; logout только помечает `revoked_at`.

### 4.3. `external_task` — внешнее задание

Задание как его видит внешний сервис. Запись создаётся при первом корректно
идентифицированном контакте по `business_task_id` — то есть при первой
операции, в которой распознан валидный `business_task_id`, — **включая**
запрос, получивший временную ошибку 503 (`UNAVAILABLE`,
`THREE_TEMPORARY_FAILURES`): операция всегда ссылается на существующее
задание, а приём фиксируется в `status`. До приёма задание находится в
состоянии `NOT_ACCEPTED`. Повторные операции того же задания новую запись не
создают (upsert). Исходные бизнес-поля неизменны [domain §7].

| Поле | Тип | NULL | Назначение |
| --- | --- | --- | --- |
| `id` | bigint | нет | суррогатный PK |
| `business_task_id` | uuid | нет | стабильный внешний идентификатор задания, уникален [04 §«Правила контракта»] |
| `title` | varchar(255) | нет | название как получено; неизменно; CHECK `char_length(title) BETWEEN 1 AND 255` |
| `description` | varchar(4000) | нет | описание как получено; неизменно; обязательное, CHECK `char_length(description) BETWEEN 1 AND 4000` |
| `created_at` | timestamptz | нет | время создания записи задания (= время первого контакта), UTC; JSON `createdAt` [07] |
| `status` | varchar(32) | нет | внешнее состояние для фильтров консоли (набор фиксирован решением координатора, см. §9): `NOT_ACCEPTED` (контакт был, приёма не было — только отказы 503), `ACCEPTED` (принято, результата нет), `REJECTED_CONTENT` (постоянный отказ 422), `EXECUTION_SUCCEEDED`, `EXECUTION_FAILED` (по исходу актуального результата — последнего по `seq`, [domain §2.3]) |
| `temporary_failure_count` | integer | нет | счётчик временных отказов 503 по этому заданию; для `THREE_TEMPORARY_FAILURES`; сохраняется, не сбрасывается после перезапуска [04 §«Фиксированные пресеты»] |
| `latest_result_seq` | bigint | да | слабая ссылка на актуальный результат (последний по `seq`); обновляется в транзакции вставки результата |

Ограничения: `UNIQUE(business_task_id)`; `temporary_failure_count >= 0`;
CHECK `status` в перечисленных пяти значениях. Ссылку `latest_result_seq`
намеренно не оформляем жёстким FK: она образует цикл с `result` и
поддерживается той же транзакцией, которая вставляет результат; откат вставки
откатывает и обновление.

Индексы: PK; `UNIQUE(business_task_id)` — `GET /external-api/tasks/{businessTaskId}`,
`GET /management/api/tasks/{businessTaskId}`, поиск `query=` в реестре;
`(status)` — фильтр реестра `GET /management/api/tasks?status=...`;
`(created_at DESC)` — реестр и сортировка `createdAt,desc`;
`(latest_result_seq)` — карточка задания с актуальным результатом.

Владелец записи: код эмулятора (`api`/`execution`) по входящим операциям.
Чтение: владелец через консоль; основной backend через техническое read-only
API (`GET /external-api/tasks/{businessTaskId}`) с `X-Service-Token`.
`operationsTotal`/`executionsTotal` представлений [07] — вычисляемые `COUNT`
по `incoming_operation` и `execution`.

### 4.4. `incoming_operation` — входящая операция

Отдельная запись **каждого** корректно идентифицированного входящего запроса
`POST /external-api/tasks`, даже если бизнес-задание уже исполнено [04
§«Правила контракта»]; один `operation_id` — одна запись. Запросы, не
прошедшие техническую аутентификацию или повреждённые до распознавания
идентификаторов, операции не создают: ответ — HTTP-ошибка 401/400 без
отдельного реестра (решение координатора, см. §9 и §1).

| Поле | Тип | NULL | Назначение |
| --- | --- | --- | --- |
| `id` | bigint | нет | суррогатный PK |
| `operation_id` | uuid | нет | идентификатор физической отправки; уникален [domain §1] |
| `task_id` | bigint | нет | FK → `external_task` |
| `received_at` | timestamptz | нет | время получения запроса эмулятором, UTC; JSON `receivedAt` [07] |
| `outcome` | varchar(32) | нет | исход обработки (набор фиксирован решением координатора, см. §9): `ACCEPTED` (принят к исполнению, ответ 202), `TEMPORARY_ERROR` (временная ошибка 503; исполнение не начинается), `PERMANENT_REJECTION` (постоянный отказ валидации содержимого 422 до исполнения) |
| `error_code` | varchar(64) | да | код/класс ошибки при отказе, иначе NULL |
| `error_message` | varchar(1024) | да | понятная диагностика при отказе; без секретов и stack trace; JSON `rejectionReason` для постоянного отказа [07] |
| `sync_response_lost` | boolean | нет | синхронный ответ не вернулся, клиент получил таймаут (`LOST_RESPONSE_AFTER_EXECUTION`); иначе false |
| `active_preset` | varchar(32) | нет | снапшот пресета, действовавшего на операцию; смена пресета прошлые записи не редактирует [04 §«Фиксированные пресеты»] |
| `request_payload` | jsonb | да | бизнес-поля запроса как получены (camelCase); без заголовков аутентификации |
| `correlation_id` | uuid | да | correlation ID трассировки запроса [domain §1] |

Ограничения: `UNIQUE(operation_id)`; CHECK `outcome` и `active_preset` в
фиксированных наборах; `TEMPORARY_ERROR`/`PERMANENT_REJECTION` ⇒
`error_code IS NOT NULL`.

Индексы: PK; `UNIQUE(operation_id)`; `(task_id, received_at)` — журнал
операций задания (`GET /management/api/operations?businessTaskId=...`);
`(received_at DESC)` — общий журнал с пагинацией и `receivedAt,desc` [07];
`(outcome, received_at)` — фильтр журнала по исходу [07].

Владелец записи: код эмулятора (`api`). Запись только добавляется; владелец и
оператор читают журналы (владелец — напрямую, оператор/руководитель — через
read-only прокси основного backend). Для `UNAVAILABLE`/`THREE_TEMPORARY_FAILURES`
запись создаётся на каждый отклонённый запрос — это и есть журнал временных
отказов задания.

### 4.5. `execution` — фактическое бизнес-исполнение

Независимый журнал исполнений: не более одной записи на `business_task_id`,
второе исполнение запрещено ограничением БД [03 §«Владелец внешнего
сервиса»; 04 §«Правила контракта»]. Счётчик исполнений — число записей этой
таблицы; он не зависит от данных основной БД.

| Поле | Тип | NULL | Назначение |
| --- | --- | --- | --- |
| `id` | bigint | нет | суррогатный PK; JSON `executionId` (read-only) [07] |
| `task_id` | bigint | нет | FK → `external_task`; **UNIQUE — второе исполнение невозможно** |
| `trigger_operation_id` | bigint | нет | операция, инициировавшая исполнение |
| `started_at` | timestamptz | нет | начало исполнения |
| `completed_at` | timestamptz | нет | завершение исполнения; `>= started_at`; JSON `occurredAt` = `completed_at` — время наступления исхода [07] |
| `outcome` | varchar(16) | нет | исход исполнения (единообразно с результатом): `SUCCESS` / `FAILURE` [07] |
| `failure_reason` | text | да | понятное описание ошибки исполнения; без stack trace и секретов; `FAILURE` ⇒ NOT NULL |

Ограничения: `UNIQUE(task_id)` — одно исполнение на задание навсегда, в том
числе после потери синхронного ответа [04 §«Правила контракта»];
CHECK `outcome IN ('SUCCESS','FAILURE')`; `FAILED`-значений в модели не
осталось (см. §9, решение 1).

Индексы: PK; `UNIQUE(task_id)`; `(completed_at DESC)` — независимый журнал
исполнений `GET /management/api/executions?...` и `GET /external-api/executions?...`
с сортировкой `occurredAt,desc` [07].

Владелец записи: код эмулятора (`execution`). Владелец не может создавать,
изменять или удалять записи — только читать [03 §«Ограничения»]. Повторные
операции уже исполненного задания не создают и не трогают запись исполнения.

### 4.6. `result` — исходящий результат

Иммутабельное внешнее сообщение результата. Первичный (последствие
исполнения) и исправленный результаты — разные записи с разными `result_id`;
исправленный результат не увеличивает счётчик исполнений [04 §«Исправленный
результат»]. Схема сообщения — `ResultMessage` [07]: `resultId`,
`businessTaskId`, `operationId?`, `outcome`, `payload`/`errorMessage`,
`occurredAt`, `sequence`; семантика единая для callback и сверки [04
§«Правила контракта»].

| Поле | Тип | NULL | Назначение |
| --- | --- | --- | --- |
| `seq` | bigint | нет | **PK**; монотонный внешний int64 из выделенной последовательности; курсор сверки `after`/`nextCursor`; JSON `sequence`; значения не переиспользуются, переживают перезапуск |
| `result_id` | uuid | нет | идентификатор содержимого результата; уникален; намеренный повтор доставки сохраняет прежний `result_id` [domain §1] |
| `task_id` | bigint | нет | FK → `external_task` |
| `origin_operation_id` | bigint | да | операция, породившая исходный результат; для `source = CORRECTED` — NULL (новой операции нет) [07]; JSON `operationId` = внешний uuid этой операции |
| `source` | varchar(16) | нет | происхождение [07]: `EXECUTION` (исход бизнес-исполнения) / `CORRECTED` (исправленная запись владельца) |
| `outcome` | varchar(16) | нет | исход сообщения, единый набор со исполнением: `SUCCESS` / `FAILURE` [07] |
| `payload` | jsonb | да | содержимое успешного результата (произвольный JSON, camelCase); `SUCCESS` ⇒ NOT NULL |
| `error_message` | varchar(4000) | да | понятное сообщение об ошибке исполнения без stack trace, секретов и деталей обмена; `FAILURE` ⇒ NOT NULL |
| `occurred_at` | timestamptz | нет | внешнее время наступления исхода; для исправленного результата задаётся владельцем и может быть раньше предыдущего сообщения (воспроизведение задержанного результата) [04 §«Исправленный результат»] |
| `created_at` | timestamptz | нет | время фиксации результата эмулятором, UTC; фактический `receivedAt` основной БД здесь **не хранится** — это отдельный факт получения основным приложением [07] |
| `created_under_preset` | varchar(32) | нет | снапшот активного пресета на момент создания записи |
| `correlation_id` | uuid | да | correlation ID, которым результат отправлен в callback; опционально |
| `delivery_mode` | varchar(16) | нет | кто доставляет: `AUTOMATIC` (планировщик) / `MANUAL` (только команда владельца) |
| `delivery_status` | varchar(24) | нет | состояние доставки, набор из [07] `DeliveryStatus`: `PENDING` (ожидает первой попытки или ручной доставки), `SCHEDULED_DELAY` (запланирована отложенная автодоставка, `DELAYED_RESULT_10S`), `HELD` (callback удержан `LOST_RESPONSE_AFTER_EXECUTION`; доставится автоматически после выбора `NORMAL`), `DELIVERED` (доставлен хотя бы раз; повторные доставки воспроизводят дубль и не меняют статус) |
| `scheduled_delivery_at` | timestamptz | да | момент автоматической доставки (`DELAYED_RESULT_10S` = `created_at` + 10 с); NULL — при ближайшем подборе; NULL, когда не требуется |
| `created_by_owner_account_id` | bigint | да | FK → `owner_account` для `CORRECTED`; NULL для `EXECUTION` |

Ограничения: `UNIQUE(result_id)`; CHECK фиксированных наборов (`source`,
`outcome`, `delivery_mode`, `delivery_status`, `created_under_preset`);
`outcome = 'SUCCESS'` ⇔ `payload IS NOT NULL`; `outcome = 'FAILURE'` ⇔
`error_message IS NOT NULL`; `source = 'CORRECTED'` ⇔ автор-владелец задан,
при этом `origin_operation_id IS NULL`; для `EXECUTION` автор-владелец NULL;
`scheduled_delivery_at IS NULL OR >= created_at`;
`delivery_status = 'SCHEDULED_DELAY'` ⇒ `scheduled_delivery_at IS NOT NULL`.
Допустимые переходы `delivery_status` (приложение): `PENDING` →
`SCHEDULED_DELAY`/`HELD`/`DELIVERED`; `SCHEDULED_DELAY` → `DELIVERED`;
`HELD` → `DELIVERED`. Записи не обновляются и не удаляются: жизненный цикл
доставки выражается `delivery_attempt`, исправленный результат — новой
записью `result`.

Индексы: `UNIQUE(result_id)`; `UNIQUE(seq)` — сверка
`GET /external-api/results?after=<seq>`: диапазон `seq > after ORDER BY seq ASC`,
`nextCursor` = последний `seq` [07]; `(task_id, seq)` — результаты задания в
порядке получения (актуальный = последний, [domain §2.3]); частичный
`(scheduled_delivery_at)` по записям `delivery_mode = 'AUTOMATIC' AND delivery_status = 'SCHEDULED_DELAY'`
— подбор отложенных доставщиком; `(delivery_status)` — подбор `PENDING`/`HELD`,
фильтр `deliveryStatus` [07] и счётчик ожидающих доставки; `(created_at DESC)`
— журнал результатов консоли; сортировка журнала по умолчанию —
`sequence,desc` [07].

Владелец записи: код эмулятора (`execution` — результаты `EXECUTION`;
`management` — исправленные результаты владельца). Чтение: владелец, сверка и
техническое read-only API. Право создавать исправленный результат ограничено
завершённым исполнением задания (проверяется приложением по `execution`, ответ
409 [07]); БД это не дублирует.

### 4.7. `delivery_command` — команда доставки результатов

Один исполняемый приказ доставить упорядоченный список `result_id`. Создаётся
ручным release владельца (`POST /management/api/results/release`) или
планировщиком автоматических доставок (в том числе снятие удержания при
переключении на `NORMAL`).

| Поле | Тип | NULL | Назначение |
| --- | --- | --- | --- |
| `id` | bigint | нет | суррогатный PK |
| `kind` | varchar(16) | нет | `MANUAL` (команда владельца) / `AUTOMATIC` (планировщик) |
| `ordered_result_ids` | jsonb | нет | упорядоченный массив `result_id` (UUID) как в команде; порядок фиксируется и не меняется; ответ release повторяет его же [07] |
| `created_at` | timestamptz | нет | время создания команды |
| `created_by_owner_account_id` | bigint | да | FK → `owner_account` для `MANUAL`; NULL для `AUTOMATIC` |
| `preset_at_command` | varchar(32) | нет | снапшот пресета на момент команды (контекст аудита) |

Ограничения: CHECK `kind` в наборе; `created_by_owner_account_id IS NOT NULL` ⇔ `kind = 'MANUAL'`.

Индексы: PK; `(created_at DESC)` — журнал команд; `(created_by_owner_account_id, created_at)` — команды владельца.

Владелец записи: код эмулятора (`callback`/`management`). Команды не
редактируются и не отменяются; ручная команда валидируется целиком до
доставки (неизвестный или недоставляемый `result_id` отклоняет команду целиком
с 422 без частичной доставки [07]); исполнение идёт попытками (§4.8).

### 4.8. `delivery_attempt` — попытка/элемент доставки

Отдельная попытка доставки одного результата в рамках команды. Намеренный
повтор `result_id` в новой команде создаёт новую попытку, но не переписывает
результат и не создаёт новый `result_id` [04 §«Независимая консоль
владельца»]. Дубль одного `result_id` внутри одной команды допустим и даёт
две попытки с разными позициями [07].

| Поле | Тип | NULL | Назначение |
| --- | --- | --- | --- |
| `id` | bigint | нет | суррогатный PK |
| `delivery_command_id` | bigint | нет | FK → `delivery_command` |
| `position_in_command` | integer | нет | позиция результата в команде (0-based); задаёт порядок доставки |
| `result_seq` | bigint | нет | FK → `result` |
| `status` | varchar(16) | нет | исход попытки, единый словарь: `SUCCESS` (callback принят основным backend) / `FAILURE` (временная недоступность, ошибка доставки); успешная попытка выставляет результату `delivery_status = DELIVERED` |
| `started_at` | timestamptz | нет | начало попытки; JSON `lastAttemptAt`/`deliveredAt` — вычисляемые [07] |
| `finished_at` | timestamptz | да | завершение попытки |
| `http_status` | integer | да | HTTP-статус ответа основного backend, если получен |
| `error_message` | varchar(1024) | да | диагностика неуспешной попытки; без секретов; `FAILURE` ⇒ NOT NULL |
| `correlation_id` | uuid | да | correlation ID попытки доставки |

Ограничения: `UNIQUE(delivery_command_id, position_in_command)`; CHECK
`status IN ('SUCCESS','FAILURE')`. Попытки только добавляются; повторная
доставка — новая попытка (новая команда или позиция), история не переписывается.

Индексы: PK; `UNIQUE(delivery_command_id, position_in_command)`;
`(result_seq)` — история попыток и дубли результата («журнал результатов,
дублей, задержек и попыток callback» [03 §«Независимый вход и UI»]);
`(status, started_at)` — неуспешные попытки; `(started_at DESC)` — журнал
попыток с пагинацией.

Владелец записи: код эмулятора (`callback`). Чтение: владелец и read-only
прокси. Неуспешная попытка не меняет результат и не блокирует повторную
доставку той же записи результата новой попыткой.

### 4.9. `scenario_state` — активный глобальный пресет

Однострочная таблица настроек поведения. Одновременно активен ровно один
пресет из восьми; он глобален для новых входящих операций, сохраняется в БД и
отображается в консоли и техническом состоянии [04 §«Фиксированные пресеты»].
JSON: `activeScenario` [07].

| Поле | Тип | NULL | Назначение |
| --- | --- | --- | --- |
| `id` | smallint | нет | PK; CHECK `id = 1` — гарантия единственной строки |
| `active_preset` | varchar(32) | нет | активный пресет из фиксированного набора восьми |
| `updated_at` | timestamptz | нет | время последней смены |
| `updated_by_owner_account_id` | bigint | да | FK → `owner_account`, автор последней смены |

Ограничения: CHECK `id = 1`; CHECK `active_preset` в наборе восьми пресетов.
Миграция создаёт единственную начальную строку с пресетом `NORMAL`.
Смена пресета обновляет только эту строку: прошлые операции, исполнения,
результаты и доставки не редактируются (снапшоты `active_preset`,
`created_under_preset`, `preset_at_command`), уже запланированные события не
отменяются [04 §«Фиксированные пресеты»]; каждая смена дублируется в
`external_audit` (`SCENARIO_CHANGED`).

Индексы: PK; отдельные индексы не требуются (одна строка).

Владелец записи: код эмулятора (`faults`/`management`) по `PUT /management/api/scenario`.

### 4.10. `idempotency_key` — ключи управляющих действий владельца

Хранение ключей двух операций, принимающих `Idempotency-Key` [04
§«Независимая консоль владельца»]: создание исправленного результата
(`endpoint = RESULT_CREATE`) и доставка результатов
(`endpoint = RESULT_RELEASE`). Других идемпотентных операций в эмуляторе нет;
`PUT /management/api/scenario` ключ не требует [07].

| Поле | Тип | NULL | Назначение |
| --- | --- | --- | --- |
| `id` | bigint | нет | суррогатный PK |
| `endpoint` | varchar(32) | нет | область ключа: `RESULT_CREATE` / `RESULT_RELEASE` |
| `key` | varchar(255) | нет | значение `Idempotency-Key` (1…255) |
| `owner_account_id` | bigint | нет | FK → `owner_account`; область уникальности — владелец |
| `request_hash` | varchar(128) | нет | хэш канонизированного тела запроса; тот же ключ с другим телом — конфликт, ранее зафиксированные данные не переписываются [domain §4.3] |
| `response_snapshot` | jsonb | нет | сохранённый ответ для безопасного повтора (двойной клик, сетевой retry) |
| `created_result_seq` | bigint | да | FK → `result` — результат, созданный по ключу (`RESULT_CREATE`) |
| `created_command_id` | bigint | да | FK → `delivery_command` — команда, созданная по ключу (`RESULT_RELEASE`) |
| `created_at` | timestamptz | нет | время успешной обработки |

Ограничения: `UNIQUE(endpoint, owner_account_id, key)`. Запись создаётся
только успешной операцией: повтор тем же ключом и тем же телом возвращает
`response_snapshot` без второго изменения; повтор с другим телом отклоняется
как конфликт. Намеренный повтор `result_id` в доставке выполняется **новым**
ключом новой командой — общее правило однократности ключа не нарушается
[domain §4.3].

Индексы: PK; `UNIQUE(endpoint, owner_account_id, key)` — проверка каждого
управляющего вызова.

Владелец записи: код эмулятора (`management`). Пользователи запись не
редактируют и не удаляют.

### 4.11. `external_audit` — append-only внешний аудит

Журнал значимых действий: смена пресета, создание исправленного результата и
**каждая** доставка результатов — ручная (владелец) и автоматическая
(планировщик) [решение координатора 5]. Содержит автора (`actor_kind` +
учётная запись), время, пресет и ссылки; пользователями не редактируется;
прошлые записи не переписываются; основной backend в записях не участвует и
авторство подменить не может [04 §«Чтение из основного приложения»]. JSON —
`AuditEntry`: `auditId`, `occurredAt`, `actor`, `action`, `scenario` (для
`SCENARIO_CHANGED`), `resultIds` [07].

| Поле | Тип | NULL | Назначение |
| --- | --- | --- | --- |
| `id` | bigint | нет | суррогатный PK; JSON `auditId` [07] |
| `occurred_at` | timestamptz | нет | время действия, UTC |
| `action` | varchar(32) | нет | набор из [07] `AuditAction`: `SCENARIO_CHANGED` / `CORRECTED_RESULT_CREATED` / `RESULTS_RELEASED` / `RESULT_DELIVERED` |
| `actor_kind` | varchar(8) | нет | `USER` — действие владельца (все `SCENARIO_CHANGED`, `CORRECTED_RESULT_CREATED`, ручные `RESULTS_RELEASED`); `SYSTEM` — автоматическая доставка планировщиком (`RESULT_DELIVERED`) |
| `actor_owner_account_id` | bigint | да | FK → `owner_account` — автор; `USER` ⇒ NOT NULL, `SYSTEM` ⇒ NULL; JSON `actor` — логин автора (представление SYSTEM-записей — см. §9) |
| `preset_at_action` | varchar(32) | нет | снапшот активного пресета на момент действия |
| `preset_to` | varchar(32) | да | новый пресет (для `SCENARIO_CHANGED`, JSON `scenario` [07]); NULL для остальных действий |
| `result_seq` | bigint | да | FK → `result` — созданный результат (`CORRECTED_RESULT_CREATED`) или автоматически доставленный (`RESULT_DELIVERED`, начиная с V4); для остальных действий — NULL |
| `delivery_command_id` | bigint | да | FK → `delivery_command` — команда ручной (`RESULTS_RELEASED`) или автоматической (`RESULT_DELIVERED`, начиная с V4) доставки |
| `details` | jsonb | да | параметры действия: упорядоченный список `result_id` команды (для `RESULTS_RELEASED`, JSON `resultIds` [07]); `resultSeq` у автоматической доставки сохраняется и для совместимости с записями до V4 |

Ограничения: CHECK `action` в наборе [07]; CHECK `actor_kind IN ('USER','SYSTEM')`;
`actor_kind = 'USER'` ⇒ `actor_owner_account_id IS NOT NULL`;
`actor_kind = 'SYSTEM'` ⇒ `actor_owner_account_id IS NULL`;
`SCENARIO_CHANGED` ⇒ `preset_to IS NOT NULL`. Начиная с V4 новые записи
`CORRECTED_RESULT_CREATED` и `RESULT_DELIVERED` требуют `result_seq`, а
`RESULTS_RELEASED` и `RESULT_DELIVERED` — `delivery_command_id`. Ограничения
ссылок добавлены как `NOT VALID`: старые `RESULT_DELIVERED` без прямых ссылок
сохраняются как есть, без восстановления ссылок задним числом; новые строки проверяются.
Журнал только пополняется: приложение не выполняет `UPDATE`/`DELETE`, а V2
отзывает эти права у PUBLIC.

Индексы: PK; `(occurred_at DESC)` — лента аудита `GET /management/api/audit?...`
и `GET /external-service/audit?...` с пагинацией и `occurredAt,desc` [07];
`(actor_owner_account_id, occurred_at)`; `(action, occurred_at)` — фильтры
журнала по типу действия [07].

Владелец записи: код эмулятора (`management`/`callback`). Чтение: владелец,
оператор и руководитель — только чтение [domain §5.4, §5.6].

## 5. Ключевые правила и обеспечивающие их ограничения

| Правило | Механизм модели |
| --- | --- |
| `business_task_id` уникален | `UNIQUE(external_task.business_task_id)` [04 §«Правила контракта»] |
| Каждый `operation_id` — отдельная уникальная запись | вставка `incoming_operation` на каждый корректно идентифицированный запрос; `UNIQUE(incoming_operation.operation_id)` [domain §1] |
| Несколько операций относятся к одному заданию | FK `incoming_operation.task_id`; индекс `(task_id, received_at)` |
| Не более одного исполнения на `business_task_id` | `UNIQUE(execution.task_id)`; повторные операции не создают и не меняют запись |
| `result_id` уникален | `UNIQUE(result.result_id)` |
| Монотонный внешний int64 для сверки | `result.seq` из выделенной последовательности, `UNIQUE(seq)`; `after`/`nextCursor` — значения `seq` [07] |
| Намеренный повтор `result_id` не переписывает результат | новые `delivery_command` + `delivery_attempt`; запись `result` и `delivery_status = DELIVERED` не меняются, новый `result_id` не создаётся |
| Порядок доставки | `position_in_command` внутри команды; автоматические доставки подбираются по возрастанию `seq`; дубль в команде — две попытки с разными позициями |
| Исправленный результат — новая запись без повторного исполнения | новая запись `result` (`source = CORRECTED`, новый `result_id`, новый `seq`, `origin_operation_id = NULL`); запись `execution` и счётчик исполнений не меняются |
| Три временных отказа на задание | `external_task.temporary_failure_count` + журнальные записи `incoming_operation.outcome = TEMPORARY_ERROR`; счётчик сохраняется в БД |
| Удержание / задержка / ручной release | `result.delivery_status = HELD` (`LOST_RESPONSE_AFTER_EXECUTION`, снятие переходом на `NORMAL` автодоставкой); `delivery_status = SCHEDULED_DELAY` + `scheduled_delivery_at` (`DELAYED_RESULT_10S`); `delivery_mode = MANUAL` и `PENDING` до ручной команды (`MANUAL_RESULT_DELIVERY`) |
| Активный пресет ровно один из восьми, сохраняется после перезапуска | однострочная `scenario_state` (CHECK `id = 1`, CHECK набора пресетов); смена не редактирует прошлое (снапшоты пресетов + `external_audit`) |
| Идемпотентность создания результата и доставки | `UNIQUE(endpoint, owner_account_id, key)` + `request_hash`; повтор возвращает сохранённый ответ без второго изменения |
| Аудит каждой ручной и автоматической доставки, смены пресета, создания исправленного результата | `external_audit`: ручная доставка — `RESULTS_RELEASED` с `actor_kind = USER`, автоматическая — `RESULT_DELIVERED` с `actor_kind = SYSTEM`; также `SCENARIO_CHANGED`, `CORRECTED_RESULT_CREATED`; append-only |
| Состояние переживает перезапуск | все флаги и планы — колонки БД: `delivery_status`, `scheduled_delivery_at`, `temporary_failure_count`, `scenario_state`, сессии владельца |
| Независимый счётчик исполнений | счётчик = число записей `execution` в этой БД; ни от чего в основной БД не зависит [04 §«Правила контракта»] |
| Исходы единообразны | `execution.outcome`, `result.outcome`, `delivery_attempt.status` используют один словарь `SUCCESS`/`FAILURE` [решение координатора 1] |

## 6. Ожидаемые запросы и индексы

Объёмный ориентир — 5000 внешних заданий с операциями, исполнениями и
результатами [05 §«Исходные данные и профиль»]. Роль владельца низкочастотная
[05 §«Исходные данные и профиль»]; сверка — периодический диапазон по `seq`;
порог чтения p95 ≤ 500 мс [05 §«Пороги приёмки»] покрыт индексами ниже.

| Чтение | Паттерн | Индексы |
| --- | --- | --- |
| `GET /management/api/tasks?query&status&page&sort` | фильтр `status`, поиск `businessTaskId`, `createdAt,desc`, page/size | `external_task(status)`, `(created_at DESC)`, `UNIQUE(business_task_id)` |
| `GET /management/api/tasks/{businessTaskId}` | точечное чтение + актуальный результат + исполнение + `operationsTotal`/`executionsTotal` | `UNIQUE(business_task_id)`, `(latest_result_seq)`, `UNIQUE(execution.task_id)`, `(task_id, received_at)` |
| `GET /management/api/operations?...` | общий журнал `receivedAt,desc`; фильтры по заданию и исходу | `(received_at DESC)`, `(task_id, received_at)`, `(outcome, received_at)` |
| `GET /management/api/executions?...` | журнал `occurredAt,desc`; фильтры по заданию и исходу | `(completed_at DESC)`, `UNIQUE(task_id)` |
| `GET /management/api/results?...` | журнал `sequence,desc`; фильтры по заданию, исходу, `source`, `deliveryStatus` | `(delivery_status)`, `(task_id, seq)`, `UNIQUE(seq)` |
| `GET /management/api/audit?...` | лента `occurredAt,desc`, фильтр по `action` | `(occurred_at DESC)`, `(action, occurred_at)`, `(actor_owner_account_id, occurred_at)` |
| `GET /management/api/state`, `GET /external-api/state` | активный пресет; счётчики [07]: `tasksReceived` = COUNT(`external_task`), `operationsReceived` = COUNT(`incoming_operation`), `executionsCompleted` = COUNT(`execution`), `resultsPendingDelivery` = COUNT(`result` WHERE `delivery_status <> 'DELIVERED'`) | счётчики — COUNT по перечисленным индексам; `result(delivery_status)` |
| `GET /external-api/results?after&limit` | `seq > after ORDER BY seq ASC`, `nextCursor`, `hasMore` | `UNIQUE(result.seq)` |
| `GET /external-api/tasks/{businessTaskId}` | задание + исполнение + последний результат | `UNIQUE(business_task_id)`, `UNIQUE(execution.task_id)`, `(task_id, seq)` |
| Подбор автоматических доставок | `delivery_mode = 'AUTOMATIC'` и (`delivery_status = 'PENDING'` или `delivery_status = 'SCHEDULED_DELAY' AND scheduled_delivery_at <= now` или `delivery_status = 'HELD'` при активном `NORMAL`) по возрастанию `seq` | частичный `(scheduled_delivery_at)`; `(delivery_status)` |
| Проверка `Idempotency-Key` | точечное чтение по ключу | `UNIQUE(endpoint, owner_account_id, key)` |

Оператор и руководитель читают те же представления через read-only прокси
основного backend (`/api/external-service/`) с теми же паттернами; изменяющих
операций у этих путей нет [domain §5.4].

## 7. Матрица поддержки пресетов и сценариев

| Сценарий | Механизм модели |
| --- | --- |
| `NORMAL` | операция `outcome = ACCEPTED` → одна запись `execution` (`outcome = SUCCESS`) → `result` (`source = EXECUTION`, `outcome = SUCCESS`, `delivery_mode = AUTOMATIC`, `delivery_status = PENDING`, без задержки) → автоматическая команда/попытка доставки по `seq`, `delivery_status = DELIVERED`; дублей нет |
| `UNAVAILABLE` | каждая операция журналируется с `outcome = TEMPORARY_ERROR` (503), исполнение не начинается, задание остаётся/становится `NOT_ACCEPTED`; консоль и БД работают |
| `THREE_TEMPORARY_FAILURES` | первые три операции задания: `TEMPORARY_ERROR` и рост `temporary_failure_count`; следующая операция обрабатывается по `NORMAL`; счётчики сохраняются после перезапуска; для уже исполненного задания операции лишь журналируются |
| `LOST_RESPONSE_AFTER_EXECUTION` | операция `ACCEPTED` с `sync_response_lost = true`; исполнение и результат сохраняются; `delivery_status = HELD` удерживает callback; сверка читает результат независимо; переход на `NORMAL` снимает удержание автодоставкой (`delivery_command.kind = AUTOMATIC`, аудит `RESULT_DELIVERED` с `actor_kind = SYSTEM`) |
| `PERMANENT_CONTENT_REJECTION` | операция `outcome = PERMANENT_REJECTION` с кодом и диагностикой (ответ 422) до исполнения; задание `REJECTED_CONTENT`; исполнения и результата нет |
| `EXECUTION_FAILURE` | одна запись `execution` (`outcome = FAILURE`, `failure_reason`) и результат `outcome = FAILURE` (`error_message`), доставляемый обычным автоматическим правилом |
| `DELAYED_RESULT_10S` | результат сохраняется сразу с `delivery_status = SCHEDULED_DELAY` и `scheduled_delivery_at = created_at + 10 с`; доставщик подбирает по частичному индексу; переживает перезапуск |
| `MANUAL_RESULT_DELIVERY` | результат сохраняется с `delivery_mode = MANUAL`, `delivery_status = PENDING`, без callback; владелец отдаёт упорядоченный release (`delivery_command.kind = MANUAL` с `ordered_result_ids` и ключом идемпотентности) → попытки в порядке позиций → `DELIVERED`; сверка видит результат до доставки |
| Дубли `result_id` | повтор идентификатора в новой команде создаёт новые `delivery_attempt` к той же записи `result`; результат, `delivery_status = DELIVERED` и `result_id` не меняются; дубль внутри одной команды — две позиции |
| Порядок доставки | ручные команды — `position_in_command`; автоматические — возрастание `seq`; снапшоты `ordered_result_ids` неизменны |
| Перезапуск эмулятора | удержания, отложенные доставки, счётчики отказов, пресет, сессии и все журналы — строки БД; потерь состояния нет |
| Независимый счётчик исполнений | число записей `execution`; подтверждается в консоли действием «несколько `operation_id` → одно исполнение» [03 §«Независимый вход и UI»]; от основной БД не зависит |
| Исправленный результат | новая запись `result` (`source = CORRECTED`, новый `result_id`, новый `seq`, `origin_operation_id = NULL`, явный `occurred_at`), счётчик исполнений и прошлые записи неизменны; при активном `MANUAL_RESULT_DELIVERY` остаётся `PENDING` до ручной доставки; аудит `CORRECTED_RESULT_CREATED` |
| Аудит доставок | каждая ручная доставка — `RESULTS_RELEASED`/`actor_kind = USER`; каждая автоматическая — `RESULT_DELIVERED`/`actor_kind = SYSTEM` |

## 8. Независимость от основной БД

- Модель не содержит ни одной ссылки, FK или общей таблицы с основной БД;
  внешние идентификаторы (`business_task_id`, `operation_id`, `result_id`)
  хранятся как **значения** (uuid) и не являются межбазовыми связями.
- Фактический `receivedAt` результата — факт получения основным приложением —
  в этой БД не хранится; эмулятор ведёт собственное `created_at` фиксации
  результата [07].
- Счётчики исполнений, состояние пресета, удержания, задержки и аудит
  полностью определяются этой БД; транзакции основной БД к ним не имеют
  доступа [01 §«Технологический стек»].
- Основной backend не пишет и не редактирует `external_audit` и не может
  подменить авторство записей [04 §«Чтение из основного приложения»].
- Обмен данными возможен только через сетевые контракты [04]: входящие
  операции, сверка по `after`/`nextCursor`, callback и техническое read-only
  API с `X-Service-Token`.
- При недоступном основном backend эмулятор и его БД продолжают работать:
  владелец читает журналы и меняет пресет через собственную консоль [04
  §«Независимая консоль владельца»].

## 9. Решения координатора (закрытые)

Закрытые решения координатора (2026-12-07, ревью WP-00-09):

1. **Единый словарь исходов**: `execution.outcome`, `result.outcome` и
   `delivery_attempt.status` используют `SUCCESS`/`FAILURE` (включая CHECK и
   матрицу пресетов). Старые значения `SUCCEEDED`/`FAILED` выведены.
2. **Бизнес-поля**: `title varchar(255)` (1…255), `description varchar(4000)`
   обязательное (1…4000); CHECK-ограничения в §4.3.
3. **Создание задания**: `external_task` создаётся при первом корректно
   идентифицированном контакте, включая временный отказ 503; до приёма —
   `NOT_ACCEPTED`. Наборы зафиксированы: статусы задания `NOT_ACCEPTED`,
   `ACCEPTED`, `REJECTED_CONTENT`, `EXECUTION_SUCCEEDED`, `EXECUTION_FAILED`;
   исходы операции `ACCEPTED`, `TEMPORARY_ERROR`, `PERMANENT_REJECTION`.
4. **Результат**: `result_id` UUID, монотонный `seq` int64, `source`
   (`EXECUTION`/`CORRECTED`), `operationId` отсутствует (NULL) для
   `CORRECTED`, опциональный `correlation_id`, `payload`/`error_message` по
   исходу; фактический `receivedAt` основной БД здесь не хранится.
5. **Внешний аудит**: фиксирует каждую ручную и автоматическую доставку,
   смену пресета и создание исправленного результата; `actor_kind`
   `USER`/`SYSTEM` (владелец / автоматическая доставка); прошлые записи
   append-only.
6. **Прочее подтверждено**: исправленный результат допускается только после
   завершённого исполнения (проверка приложением, ответ 409 [07]);
   повреждённые/неавторизованные внешние запросы получают HTTP-ошибку без
   отдельного inbound-errors-контура эмулятора.

Перекрёстная сверка после исправлений WP-00-07 подтверждает соответствие:
`ExternalTaskStatus` и `OperationOutcome` совпадают с решением 3; обязательное
поле `actor` для системных записей содержит `SYSTEM`, а `actorKind` — `SYSTEM`;
аудит описывает как действия владельца, так и автоматические доставки.

## 10. Проверки документа

Фактические проверки (выполнены автором пакета после версии 2):

1. Восемь пресетов: имена совпадают с [04 §«Фиксированные пресеты»] и с enum
   `ScenarioPreset` [07] посимвольно (поиск каждого токена в обоих файлах).
2. Старые enum выведены: в тексте нет `SUCCEEDED`, `OWNER_CORRECTED`,
   outcome-значения `AUTOMATIC` (оставшееся `AUTOMATIC` — только
   `delivery_mode`/`delivery_command.kind`, что значения не пересекаются);
   нет неопределённых `FAILED`-исходов (встречаются только в именах статуса
   `EXECUTION_FAILED` и пресета `EXECUTION_FAILURE`).
3. Наборы решения 3 присутствуют дословно: `NOT_ACCEPTED, ACCEPTED,
   REJECTED_CONTENT, EXECUTION_SUCCEEDED, EXECUTION_FAILED` и `ACCEPTED,
   TEMPORARY_ERROR, PERMANENT_REJECTION`; исходы `SUCCESS`/`FAILURE` — во
   всех трёх таблицах и в матрице §7.
4. Результат по решению 4: `UNIQUE(result_id)`, монотонный `seq`,
   `EXECUTION`/`CORRECTED`, `origin_operation_id` NULL для `CORRECTED`,
   `correlation_id`, `payload`/`error_message` по исходу, явное отсутствие
   `receivedAt` основной БД (§1, §4.6, §8).
5. Аудит по решению 5: `actor_kind USER/SYSTEM`, автоматические доставки
   пишутся, `SCENARIO_CHANGED`/`CORRECTED_RESULT_CREATED`/`RESULTS_RELEASED`/`RESULT_DELIVERED`
   совпадают с `AuditAction` [07], append-only.
6. Нет DDL: поиск `CREATE TABLE/INDEX/SEQUENCE`, `V\d+__`, `jdbc:` — пусто;
   есть только ссылка на Flyway шага 1 (WP-01-02).
7. Нет межбазовых ссылок: вхождения про основную БД — только заявления о
   независимости и описание ролей вызова; поиск FK/ссылок на `main` — пусто.
8. Полнота карточки: все обязательные сущности, матрица пресетов/дублей/
   перезапуска/независимого счётчика, §5 (правила → ограничения), §6 (запросы
   → индексы) присутствуют; `title`/`description` — с CHECK длины.
