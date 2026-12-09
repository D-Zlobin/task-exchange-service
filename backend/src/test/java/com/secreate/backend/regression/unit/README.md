# WP-06-01. Модульные проверки бизнес-правил основного backend

Пакет: `com.secreate.backend.regression.unit.**` — быстрые модульные тесты чистых
бизнес-правил основного backend без Spring-контекста, Docker и PostgreSQL.
Записи БД и servlet-окружение подменяются Mockito/spring-test моками, поэтому
весь набор выполняется за секунды и повторяем без сетевых зависимостей.

Профильная команда (из `backend/`, под общей блокировкой шага 6):

```bash
flock /tmp/secreate-step6-service-tests.lock -c \
  'export JAVA_HOME=/usr/lib/jvm/java-21-openjdk-amd64; ./mvnw -Dtest="com.secreate.backend.regression.unit.**" test'
```

Источники требований: `docs/spec/02-domain-rules.md` (§"Раздельные состояния",
§"Повторы и ошибки", §"Ошибки входящих сообщений", §"Основные данные"),
`docs/spec/06-acceptance-tests.md` (П02, П05, П08–П11, П13, П16).

## Карта тестов

| ID | Класс / метод | Проверяемое правило |
| --- | --- | --- |
| S06-WP06-01-01 | `history/HistoryProjectionUnitTest#authorIsUserLoginOrSystem` | Автор истории — логин пользователя либо технический SYSTEM (02 §"Основные данные"; П16.5) |
| S06-WP06-01-02 | `history/HistoryProjectionUnitTest#correctedCopyCarriesOriginTaskLink` | Исправленная копия — новое задание со ссылкой на исходное (02 §"Идентичность и дубли"; П08.5) |
| S06-WP06-01-03 | `history/HistoryProjectionUnitTest#resultMessagesDifferByChannelAndOutcomeIsSanitized` | Результат по callback и сверке даёт разные понятные сообщения; ошибка исполнения — пользовательским текстом без stack trace (02 §"Раздельные состояния"; П05.7, П13) |
| S06-WP06-01-04 | `history/HistoryProjectionUnitTest#internalQueueEventsAreNotProjected` | Внутренние события очереди в пользовательскую историю не проецируются (02 §"Основные данные") |
| S06-WP06-01-05 | `status/TaskDetailsStateMatrixUnitTest#plainQueuedTaskIsSendingWithoutGreenMark` | Раздельные состояния: без приёма/результата/закрытия — «Отправляется», факт не подтверждён (02 §"Раздельные состояния") |
| S06-WP06-01-06 | `status/TaskDetailsStateMatrixUnitTest#acceptedStatusSurvivesPermanentRejectionWithCopyBlock` | Неоткатываемый зелёный приём: постоянная ошибка поверх подтверждённого приёма сохраняет «Выполнено» и добавляет блок исправленной копии (02 §"Раздельные состояния"; П08.10) |
| S06-WP06-01-07 | `status/TaskDetailsStateMatrixUnitTest#permanentRejectionBeforeAcceptanceRequiresAction` | Постоянная ошибка до приёма — «Требуется моё действие» и блок исправленной копии (02 §"Повторы и ошибки"; П08.2–4) |
| S06-WP06-01-08 | `status/TaskDetailsStateMatrixUnitTest#actualSuccessWithoutAcceptanceYieldsDoneWithPayload` | Актуальный успех без подтверждения приёма даёт «Выполнено» с содержимым результата (02 §"Раздельные состояния"; П05) |
| S06-WP06-01-09 | `status/TaskDetailsStateMatrixUnitTest#actualFailureExposesUserMessageOnly` | Ошибка исполнения показывается понятным сообщением без содержимого и технических деталей (02 §"Раздельные состояния"; П05.7) |
| S06-WP06-01-10 | `status/TaskDetailsStateMatrixUnitTest#manualCloseWithoutAcceptanceShowsClosedByOperator` | Ручное закрытие без приёма и результата — «Закрыто оператором» с автором, причиной и временем, без зелёной отметки (02 §"Раздельные состояния"; П10.4, П10.9) |
| S06-WP06-01-11 | `status/TaskDetailsStateMatrixUnitTest#lateSuccessAfterManualCloseTurnsDoneAndKeepsClosure` | Поздний успех после ручного закрытия меняет фактический исход, закрытие сохраняется (02 §"Раздельные состояния"; П11) |
| S06-WP06-01-12 | `query/TaskQueryValidationUnitTest#defaultsApplyPageZeroSizeTwentyDescending` | Пагинация по умолчанию page=0 size=20, сортировка от новых к старым (OpenAPI PageMeta; П19 категория 1) |
| S06-WP06-01-13 | `query/TaskQueryValidationUnitTest#explicitPaginationAndSortAreApplied` | Явные page/size/sort применяются; totalPages из totalElements; границы размера 1..100 (02 §"Основные данные") |
| S06-WP06-01-14 | `query/TaskQueryValidationUnitTest#invalidPaginationParametersAreRejectedBeforeRepositoryAccess` | Невалидные page/size/sort — 400 VALIDATION_ERROR с fieldErrors до обращения к БД, без stack trace (sanitized errors; П02.8) |
| S06-WP06-01-15 | `query/TaskQueryValidationUnitTest#managerPeriodWindowIsValidatedAndInitiatorPeriodIsIgnored` | ISO-8601 окно периода действует только у руководителя; from>to — 400 (UTC/валидация параметров) |
| S06-WP06-01-16 | `query/TaskQueryValidationUnitTest#enumFiltersAreValidatedAndRoleScoped` | Фильтры enum валидируются; фильтры общего реестра инициатору недоступны и игнорируются (П02 границы ролей) |
| S06-WP06-01-17 | `query/TaskQueryValidationUnitTest#foreignTaskDetailsAreNotFoundForInitiatorButVisibleToManager` | Чужая карточка инициатору — 404 без раскрытия чужих данных; руководителю доступна (П02.3) |
| S06-WP06-01-18 | `query/TaskQueryValidationUnitTest#malformedTaskIdIsRejectedBeforeRepositoryAccess` | Невалидный UUID задания — 400 с fieldError id до обращения к БД (sanitized errors) |
| S06-WP06-01-19 | `security/ServiceTokenAuthFilterUnitTest#validTokenAuthenticatesExternalServiceWithoutRecording` | Валидный сервисный токен даёт principal внешнего сервиса и не фиксируется в реестре ошибок (02 §"Ошибки входящих сообщений") |
| S06-WP06-01-20 | `security/ServiceTokenAuthFilterUnitTest#missingOrWrongAnonymousTokenIsRecordedOnceAndNotAuthenticated` | Отсутствующий/неверный токен анонима фиксируется в реестре ровно один раз, доступ не устанавливается, отказ остаётся за цепочкой (02 §"Ошибки входящих сообщений"; П09.4) |
| S06-WP06-01-21 | `security/ServiceTokenAuthFilterUnitTest#wrongTokenWithInternalSessionIsNotRecorded` | Неверный токен при внутренней сессии записью UNAUTHENTICATED не становится (отказ — вопрос роли) (02 §"Ошибки входящих сообщений"; П09) |
| S06-WP06-01-22 | `security/ServiceTokenAuthFilterUnitTest#recorderFailureDoesNotBreakFilterChain` | Сбой записи реестра не прерывает цепочку и не отменяет отказ в доступе (устойчивость контура приёма) |
| S06-WP06-01-23 | `security/ServiceTokenAuthFilterUnitTest#filterAppliesOnlyToResultsCallbackPath` | Сервисная аутентификация затрагивает только POST /api/integration/results (контракт фильтра) |
| S06-WP06-01-24 | `security/ServiceTokenAuthFilterUnitTest#tokenComparisonIsByteExact` | Сравнение токена побайтово точное: регистр и лишние символы не проходят (контракт сервисного токена) |
| S06-WP06-01-25 | `results/ResultMessageUtcUnitTest#offsetLessDateTimeIsUtcAndExplicitOffsetIsPreserved` | occurredAt без смещения трактуется как UTC; явное смещение сохраняет мгновение времени (02 §"Основные данные"; UTC-правило) |
| S06-WP06-01-26 | `reconciliation/ReconciliationPropertiesUnitTest#pageLimitBoundsAreEnforcedAndMaxPagesPerRunIsPositive` | Курсорная выборка сверки: pageLimit 1..1000 и положительный предохранитель страниц (контракт сверки; П13) |

## Соответствие раздела покрытия WP-06-01

- Раздельные состояния приёма/обмена/факта/ручного закрытия — S06-WP06-01-05…11.
- Неоткатываемый зелёный приём и постоянная ошибка — S06-WP06-01-06, S06-WP06-01-07.
- Идентичность задания, черновика на уровне контракта, копии и ключей — серверная
  часть покрыта существующими `task/command/**` (`CanonicalRequestHasherTest`,
  `TaskCreateRequestBodyParserTest`, `TaskCommandServicePostgresTest`: replay ключа,
  конфликт полей, копия только своего задания с постоянной ошибкой); черновик на
  уровне контракта — владение WP-06-04 (frontend).
- Классификация временных/постоянных ошибок и политика паузы — backoff покрыт
  `integration/delivery/DeliveryBackoffPolicyTest`, классификация ответов
  (202/422/5xx/сеть) — `integration/delivery/DeliveryProcessorPostgresTest`;
  модульный уровень здесь не дублируется.
- Разрешения retry/close при актуальном результате — существующие
  `operator/actions/OperatorTaskActionServicePostgresTest` и
  `qa/step3/ManualTransitionMatrixQaPostgresTest` (retry/close запрещены при
  актуальном успехе, разрешены при ошибке исполнения, закрытие не отменяется).
- Последний полученный результат независимо от occurred_at — существующий
  `integration/results/ResultProcessingServicePostgresTest`
  (laterReceivedMessageWithEarlierOccurredAtBecomesActual,
  pointerNeverMovesBackwardsToEarlierReceiveSequence).
- Критерий отчёта и ручного закрытия — существующие `report/*PostgresTest`
  (ActualSuccessQuery, JSON/CSV фактического успеха с признаком ручного закрытия).
- Inbound-error transitions и запрет обхода аутентификации — переходы
  reprocess/resolve покрыты `integration/inbounderrors/*PostgresTest`, запрет
  обхода auth — S06-WP06-01-19…24.
- UTC, пагинация и безопасное представление ошибок — S06-WP06-01-12…15, 18, 25,
  26; UTC-рендер отчёта покрыт `report/ExecutionReportCsvPostgresTest`.

Полный П01 и П18 этим пакетом не заявляются; обязательные интеграционные
проверки с реальной PostgreSQL остаются за WP-06-02 и не подменяются.

## Результаты профильных прогонов

Команда обоих прогонов (cwd `backend/`, общая блокировка шага 6):
`flock /tmp/secreate-step6-service-tests.lock -c 'export JAVA_HOME=/usr/lib/jvm/java-21-openjdk-amd64; ./mvnw -Dtest="com.secreate.backend.regression.unit.**" test'`

| Попытка | Дата, время (UTC+3) | Tests | Failures | Errors | Skipped | Итог |
| --- | --- | --- | --- | --- | --- | --- |
| 1 | 2026-12-09 16:44:59 | 26 | 0 | 0 | 0 | BUILD SUCCESS |
| 2 | 2026-12-09 16:45:39 | 26 | 0 | 0 | 0 | BUILD SUCCESS (идентичные counts) |

Разбивка по классам (одинакова в обоих прогонах): HistoryProjectionUnitTest 4,
TaskDetailsStateMatrixUnitTest 7, TaskQueryValidationUnitTest 7,
ServiceTokenAuthFilterUnitTest 6, ResultMessageUtcUnitTest 1,
ReconciliationPropertiesUnitTest 1.

Предыстория попыток: первые два запуска профиля (16:07 и 16:11) не дошли до
выполнения тестов — общий test-compile дерева backend был временно сломан
файлами параллельного пакета WP-06-02 в его владенческом корне
(`regression/api/**`, промежуточное состояние `@SpringBootTest(properties=...)`
с массивом предка); это зафиксировано в журнале
`/tmp/secreate-wp0601-mvn-runs.log`. После стабилизации соседнего дерева оба
обязательных прогона выполнены подряд без изменений в пакете WP-06-01.
Исходные XML/TXT-отчёты surefire: `backend/target/surefire-reports/` (перезаписаны
вторым прогоном; полный вывод обоих прогонов — в журнале выше).
