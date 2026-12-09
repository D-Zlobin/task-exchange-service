# WP-06-02 — Backend API и конкурентность с реальной PostgreSQL 16

Консолидированный Testcontainers-набор всех API-групп и транзакционных рисков
основного backend в полном контексте приложения (`@SpringBootTest` + MockMvc +
реальная цепочка безопасности и планировщики) против реальной PostgreSQL 16.
Никакой H2 и подмены production-бинов: исходящие вызовы идут по реальному HTTP
к подменному эмулятору (`support/ScriptedEmulatorServer`), данные каждого теста
изолированы перечисткой бизнес-таблиц — повторный запуск не требует ручной
очистки.

## Состав набора

| ID | Класс / тест | Требование |
| --- | --- | --- |
| S06-WP06-02-01 | `TaskCreationApiRegressionTest.s06Wp060201_httpCreationIsAtomicAcrossTaskQueueAndHistory` | атомарность «задание + очередь + история» одним коммитом через HTTP (доменные правила п.2–3; П03.3) |
| S06-WP06-02-02 | `…s06Wp060202_parallelHttpCreatesWithSameKeyProduceSingleTask` | параллельные HTTP-создания с одним ключом — одно задание/очередь/история/ключ (П03.2, П14.1) |
| S06-WP06-02-03 | `…s06Wp060203_intentionalIdenticalTasksStaySeparate` | намеренно одинаковые задания с разными ключами не объединяются (П03.9–10) |
| S06-WP06-02-04 | `TemporaryRetryRecoveryRegressionTest.s06Wp060204_temporaryFailuresRetryUnlimitedWithGrowingBackoffUntilAccepted` | временные 503: рост пауз по экспоненте, неограниченные повторы без постоянной ошибки, самовосстановление (П07.2–3, П07.5–6) |
| S06-WP06-02-05 | `RestartRecoveryRegressionTest.s06Wp060205_…` (два упорядоченных метода) | перезапуск приложения между контекстами: задание/история/очередь сохранены, планировщик нового контекста доводит доставку без повторного создания (П04.1–5) |
| S06-WP06-02-06 | `CallbackReportConsistencyRegressionTest.s06Wp060206_…` | фактический успех согласовано виден в карточке инициатора, отчёте, CSV и dashboard (доменные правила п.10; П05.4–6) |
| S06-WP06-02-07 | `…s06Wp060207_lateFailureReplacesActualSuccessRegardlessOfOccurredAt` | поздний результат с более ранним occurredAt становится актуальным; отчёт/dashboard пересчитаны; «Выполнено» не откатывается; retry/close пересчитаны (п.9, п.40, п.52, п.55; П12.4) |
| S06-WP06-02-08 | `…s06Wp060208_duplicateCallbackIsJournaledWithoutUncontrolledSideEffects` | дубль callback хронологируется отдельной записью, актуальный факт и отчёты не разъезжаются (П12.2, П12.5) |
| S06-WP06-02-09 | `…s06Wp060209_lateSuccessAfterManualCloseIsIncludedInReportWithClosurePreserved` | поздний успех после ручного закрытия: фактический успех, отчёт с признаком закрытия, оба события в истории (П11.2–5, п.44) |
| S06-WP06-02-10 | `RetryEndToEndRegressionTest.s06Wp060210_manualRetryIsDeliveredByRealSchedulerWithIdempotentKeys` | ручной retry через реальный планировщик: SCHEDULER/MANUAL_RETRY операции, идемпотентность того же ключа, отдельная операция с новым ключом (П14.3, п.52, п.56–57) |
| S06-WP06-02-11 | `RetryCloseRaceRegressionTest.s06Wp060211_concurrentRetryAndCloseStaySerializableAcrossRounds` | 6 раундов гонки retry/close по HTTP: единое сериализуемое состояние, одно закрытие, нет триггера отправки после закрытия (П14.4–5) |
| S06-WP06-02-12 | `InboundErrorsEndToEndRegressionTest.s06Wp060212_unauthenticatedCallbackIsRecordedAndOnlyResolvableManually` | неаутентифицированный callback фиксируется фильтром до отказа, payload очищен, reprocess запрещён, resolve с причиной и его идемпотентность (П09.1–4, п.63–67) |
| S06-WP06-02-13 | `…s06Wp060213_malformedAndUnknownTaskCallbacksAreRecordedWithoutBusinessEffect` | повреждённое и неизвестное сообщения регистрируются (включая запись без business_task_id), бизнес-состояние неизменно (П09.1–3) |
| S06-WP06-02-14 | `…s06Wp060214_reprocessUsesStoredMessageClosesErrorAndIsIdempotent` | reprocess сохранённого сообщения после устранения причины закрывает ошибку, связывает с заданием, идемпотентен по ключу (П09.5–6) |
| S06-WP06-02-15 | `CriticalRegistryQueryPlansRegressionTest.s06Wp060215_schedulerAndReportQueriesAreServedByExchangeIndexes` | планы захвата планировщика, отчёта и dashboard обслуживаются индексами обмена/результатов без Seq Scan (docs/spec/02 §«Основные данные», main-db §8) |
| S06-WP06-02-16 | `…s06Wp060216_initiatorAndInboundRegistryQueriesAreServedByIndexes` | реестр инициатора, технический реестр и открытые входящие ошибки обслуживаются индексами без Seq Scan |

## Покрытие WP-06-02: что где

- **Создание/ключи/атомарность** — S06-WP06-02-01…03 здесь; сервисные варианты:
  `task/command/domain/TaskCommandService{Atomicity,Concurrency}PostgresTest`,
  `task/command/api/TaskCommandApiPostgresTest` (standalone MockMvc).
- **Серверные роли/владение/прямые запреты** — не дублируются: полный объём
  покрыт `security/AccessMatrixTests`, `security/AnonymousAccessTests`,
  `security/LoginLogoutApiTests`, `task/query/api/TaskQueryDetailsApiPostgresTest`
  (чужое задание → 404), `integration/inbounderrors/InboundErrorsSecurityApiTest`.
- **Очередь/scheduler/operations/restart** — S06-WP06-02-04…05 здесь;
  смежные: `integration/delivery/DeliverySchedulingApplicationTest`,
  `integration/delivery/DeliveryProcessorPostgresTest`,
  `qa/step3/GlobalInvariantsQaPostgresTest`.
- **Callback/сверка/дубли/курсор/поздние результаты** — S06-WP06-02-06…09
  (callback и дубли) и S06-WP06-02-05 здесь; сверка с курсором и позднее
  восстановление каналом RECONCILIATION покрыты
  `integration/reconciliation/ReconciliationApiTest`,
  `integration/reconciliation/ReconciliationSchedulingApplicationTest`,
  `integration/reconciliation/ReconciliationRunnerPostgresTest`,
  `qa/step3/ResultChannelRaceQaPostgresTest`, `qa/step3/ManualTransitionMatrixQaPostgresTest`.
- **Retry/close: ключи и гонки П14** — S06-WP06-02-10…11 здесь; семантика
  действий без доставки: `operator/actions/OperatorTaskActionsApiTest`,
  `operator/actions/OperatorTaskActionsConcurrencyPostgresTest`,
  `qa/step3/RetryCloseRaceQaPostgresTest`.
- **Reprocess/resolve/sanitized payload** — S06-WP06-02-12…14 здесь;
  сервисные варианты: `integration/inbounderrors/InboundError{Reprocess,Resolve}ApiPostgresTest`,
  `integration/inbounderrors/InboundErrorActionsConcurrencyPostgresTest`.
- **Отчёты/CSV/dashboard и актуальный успех** — S06-WP06-02-06…07, 09 здесь;
  сервисные варианты: `report/*`, `dashboard/*`, `report/ActualSuccessQueryPostgresTest`.
- **Read-only прокси UP/DOWN** — не дублируется: `externalservice/ExternalServiceProxyApiTest`,
  `externalservice/ExternalServiceDownApiTest` (полный контекст, реальный HTTP).
- **Индексы/запросы критичных реестров** — наличие индексов:
  `migration/regression/IndexesExistenceTest`; форма планов запросов:
  S06-WP06-02-15…16 здесь. Нагрузочных заявлений нет (П18 вне набора).

## Правила набора

- ID тестов `S06-WP06-02-<nn>` закреплены в именах методов; каждый тест
  ссылается на пункт спецификации/приёмки в javadoc и в таблице выше.
- Скрытые skip/`@Disabled`, retries и ослабленные assertions отсутствуют;
  единственный переопределённый хук — `cleanBusinessTables` в
  `RestartRecoveryRegressionTest` (данные намеренно переживают смену контекстов).
- Классы с быстрыми планировщиками (`TemporaryRetryRecoveryRegressionTest`,
  `RetryEndToEndRegressionTest`, `RestartRecoveryRegressionTest`) закрывают
  контекст `@DirtiesContext` после класса: иначе живые тики чужого контекста
  захватывают записи очереди разделяемой PostgreSQL (`FOR UPDATE SKIP LOCKED`
  не ограничен контекстом) и портят соседние тесты набора.
- Полный П01 и П18 набором не заявляются: демонстрационные данные относятся
  к шагу 7, нагрузочная часть — к П18 (docs/spec/06, п.5–6 шага 6 плана).

## Запуск

```bash
export JAVA_HOME=/usr/lib/jvm/java-21-openjdk-amd64
./mvnw test -Dtest='com.secreate.backend.regression.api.**'
```
