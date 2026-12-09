# WP-06-03. Полный регресс эмулятора и его БД — manifest покрытия

Владение пакета: только `emulator/src/test/java/com/secreate/emulator/regression/`.
Все проверки используют собственную PostgreSQL 16 Testcontainers и не
обращаются к основной БД, основному приложению и платным внешним сервисам.

Новые тесты пакета (ID `S06-WP06-03-<nn>`, общие помощники и Spring-контекст
— `EmulatorRegressionApiTestBase`; контейнер PostgreSQL и источники свойств
объявлены в каждом тестовом классе):

| ID | Тест | Правило спецификации / приёмка |
| --- | --- | --- |
| S06-WP06-03-01 | `ParallelDuplicateOperationRegressionTest.parallelIdenticalRequestsAreReplayedAsOneRecordedAcceptance` | 04-emulator-contract §«Правила контракта»: повтор `operation_id` воспроизводит записанный исход; одно исполнение `business_task_id`; параллельность П14 |
| S06-WP06-03-02 | `ParallelDuplicateOperationRegressionTest.parallelIdenticalTemporaryRejectionsLeaveSingleOperationAndOneCounterStep` | Граница `THREE_TEMPORARY_FAILURES`: гонка одинаковых запросов — одна операция и один шаг счётчика |
| S06-WP06-03-03 | `NormalAutomaticDeliverySingleAttemptRegressionTest.normalAutomaticDeliveryNeverRepeatsAfterSuccessAcrossDispatcherCycles` | Граница `NORMAL`: автоматическая доставка «без дублей» в последующих циклах диспетчера |
| S06-WP06-03-04 | `UnavailableUnboundedTemporaryFailuresRegressionTest.unavailableKeepsRejectingWithoutFailureCapAndStaysOperable` | Граница `UNAVAILABLE`: 503 без потолка отказов, консоль доступна (П07, эмуляторская сторона) |
| S06-WP06-03-05 | `UnavailableUnboundedTemporaryFailuresRegressionTest.normalRecoveryPreservesFailureCounterAndExecutesOnce` | Восстановление после `NORMAL`: счётчик сохранён, одно исполнение (П07) |
| S06-WP06-03-06 | `PermanentRejectionRepeatBoundaryRegressionTest.everyNewDeliveryUnderPermanentRejectionIsJournaledAndRejected` | Граница `PERMANENT_CONTENT_REJECTION`: 422 до исполнения, каждая доставка — отдельная операция, бизнес-поля неизменны |
| S06-WP06-03-07 | `PermanentRejectionRepeatBoundaryRegressionTest.parallelIdenticalPermanentRejectionsReplaySingleRecordedRejection` | Повтор `operation_id` под постоянным отказом при параллельной гонке |

## Сопоставление требований WP-06-03 с существующим покрытием

Пакет консолидирует уже существующие проверки модуля; дублирование ради
количества не выполнялось. Ниже — фактические носители каждого требования.

1. **Чистые/повторные миграции и отдельная PostgreSQL** —
   `migration/regression/FullChainCleanApplyTest`,
   `migration/regression/RepeatedMigrationValidateTest`,
   `migration/core/V1CleanApplyAndIdempotenceTest`,
   `migration/results/V2CleanApplyAndIdempotenceTest`,
   `infrastructure/EmulatorStartupInfraTest`,
   `infrastructure/EmulatorRestartTest`; собственная БД —
   `infrastructure/EmulatorConfigIsolationTest`,
   `infrastructure/EmulatorStartupInfraTest`,
   `EmulatorApplicationTests`.
2. **Новая операция на доставку и одно исполнение `business_task_id`,
   включая параллельность** — `api/ExternalTaskSubmissionApiTest`,
   `api/readonly/ExternalOperationsApiTest`,
   `migration/regression/SingleExecutionPerTaskTest`; плюс новые
   S06-WP06-03-01/02/07 (параллельный повтор одного `operation_id`).
3. **Точные границы восьми пресетов** —
   `execution/ScenarioPresetBehaviorApiTest`,
   `management/scenario/ScenarioManagementApiTest`,
   `migration/results/V2ScenarioStateTest`,
   `migration/core/V1ConstraintsAndTypesTest`; плюс новые граничные
   проверки NORMAL/UNAVAILABLE/PERMANENT (S06-WP06-03-03…07).
4. **Потеря ответа, задержка, ручной release, восстановление после NORMAL** —
   `execution/ScenarioPresetBehaviorApiTest`,
   `callback/AutomaticCallbackDispatchTest`,
   `callback/CallbackDispatchRestartTest`,
   `management/release/ResultsReleaseApiTest`.
5. **Callback attempts, курсор сверки, повторная доставка** —
   `callback/AutomaticCallbackDispatchTest`,
   `api/reconciliation/ReconciliationResultsApiTest`,
   `migration/regression/CorrectedResultAndRedeliveryTest`,
   `migration/results/V2DeliveryRulesTest`,
   `api/readonly/ExternalResultsJournalApiTest`.
6. **Ключи создания результата и release** —
   `management/correctedresult/CorrectedResultApiTest`,
   `management/release/ResultsReleaseApiTest`,
   `migration/results/V2IdempotencyKeyTest`,
   `callback/CallbackDispatchRestartTest`.
7. **Исправленный результат без перезаписи прошлого и счётчика исполнений** —
   `management/correctedresult/CorrectedResultApiTest`,
   `management/correctedresult/CorrectedResultRestartTest`,
   `migration/regression/CorrectedResultAndRedeliveryTest`,
   `migration/results/V2ResultRulesTest`,
   `management/audit/ExternalAuditTrailTest`.
8. **Владелец, сервисная аутентификация, запреты внутренних сессий** —
   `management/auth/OwnerLoginLogoutMeTest`,
   `management/security/ManagementApiAnonymousAccessTest`,
   `api/readonly/ExternalReadOnlySecurityTest`,
   `api/readonly/ExternalReadOnlyImmutabilityTest`,
   `api/reconciliation/ReconciliationResultsSecurityTest`,
   `management/read/ManagementReadSecurityAndImmutabilityTest`.
9. **Read-only API, внешний аудит, сохранение после перезапуска** —
   `api/readonly/*`, `management/read/*`,
   `management/audit/ExternalAuditTrailTest`,
   `migration/results/V2ExternalAuditTest`,
   `execution/ScenarioPresetRestartTest`, `execution/ExternalExecutionRestartTest`,
   `callback/CallbackDispatchRestartTest`,
   `management/correctedresult/CorrectedResultRestartTest`,
   `infrastructure/EmulatorRestartTest`.

## Явные не-заявления

Полный П01 (демонстрационные данные) и П18 (нагрузка и 5000 заданий) этим
пакетом не заявляются — они остаются pending-элементами шагов 7 и ограничений
шага 6. Доступный регрессионный профиль — не полный П19.
