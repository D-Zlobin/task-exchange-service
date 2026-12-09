import { randomUUID } from 'node:crypto'
import { expect, test } from '@playwright/test'
import {
  disposeAll,
  expectApiError,
  getJson,
  loginMainContext,
  loginOwnerContext,
  type HistoryEntry,
  type PageMeta,
  type TaskDetails,
  type TaskListItem,
} from '../../support/api'
import {
  BACKEND_URL,
  EMULATOR_URL,
  INTERNAL_USERS,
  MAIN_UI_URL,
  isConsoleHttpStatus,
  loginInternal,
  loginOwner,
  newTrackedPage,
} from '../../support/browser'
import { ALL_SERVICES, ensureServicesUp } from '../../support/compose'
import { queryCount } from '../../support/db'
import {
  countHistoryEvents,
  createTask,
  getLastRunFinishedAt,
  getOperatorTask,
  getQueueRow,
  listEmulatorResults,
  listOperatorOperations,
  setScenario,
  waitFor,
  waitForActualOutcome,
  waitForOperatorTask,
  type OperatorTaskDetails,
} from '../../support/delivery'
import {
  countActionKeys,
  csvTaskIds,
  findReportItems,
  getActualResultPointer,
  getExecutionsReportCsv,
  getExecutionsReportPage,
  getManualClosureRow,
  listHistoryEvents,
  manualCloseRaw,
  releaseResults,
  retryRaw,
} from '../../integration/support/corrected-results'
import { getActivePresetFromDb, type DashboardView } from '../../security/support/security'
import { createTaskThroughUi } from '../../full-journey/support/journey'
import {
  browserSendJson,
  getDashboardCountsFromDb,
  type DashboardDbCounts,
} from './support/role-outcomes'

/**
 * WP-05-04: объединённый регресс П02/П03/П05/П08/П10/П11 на итоговом
 * объединённом состоянии (docs/plan/steps/05-end-to-end-integration-and-independence.md,
 * docs/spec/06-acceptance-tests.md) против реальных сервисов и PostgreSQL
 * изолированного Compose-окружения пакета.
 *
 * Файл добавляет только недостающие интеграционные связи — проверки, которые
 * существующие наборы (api-regression, user-journey, delivery-ui,
 * delivery-resilience, security, integration, full-journey) ещё не доказали:
 *
 * - тест 1 (П02.8, связь UI↔API): разрешения и запреты всех четырёх ролей
 *   действуют для реальной браузерной сессии, установленной настоящим UI-входом
 *   (включая путь SPA → nginx → backend и кросс-контурные пробы к эмулятору),
 *   а не только для специально собранных API-контекстов role-matrix. Полная
 *   API-матрица ролей — security/role-matrix.spec.ts; UI-меню и запрещённые
 *   маршруты — user-journey.spec.ts тест 1; здесь они не дублируются.
 * - тест 2 (П05.4–6, связь доставка↔отчёт): задание с подтверждённым приёмом,
 *   но без фактического результата, отсутствует в JSON/CSV-отчётах обеих ролей;
 *   доставка удержанного результата возвращает его ровно одной строкой.
 *   Приём/результат/отчёт после успеха и последующая исправленная ошибка —
 *   integration/corrected-results-reports.spec.ts тест 1 и delivery-ui П05.
 * - тест 3 (П10.2–7, серверная идемпотентность close): валидация пустой
 *   причины, повтор тем же Idempotency-Key, новый ключ с той же причиной,
 *   конфликты другой причины без переписывания первой записи, запрет retry
 *   после закрытия и прекращение отправок — через API и независимые SELECT.
 *   UI-путь закрытия — delivery-ui П10; запрет retry/close при актуальном
 *   успехе и отсутствие закрытого в отчёте — integration тест 4.
 * - тест 4 (совместимость объединённого состояния): данные всех сценариев
 *   файла сосуществуют на одном состоянии — реестры инициатора, оператора и
 *   руководителя, dashboard (сверка с независимыми счётчиками PostgreSQL и с
 *   отчётом), JSON/CSV-отчёт и история согласованы между собой.
 *
 * П03 (параллельный повтор ключа, конфликт полей, восстановление черновика,
 * намеренные одинаковые задания), П08 (постоянная ошибка, исправленная копия,
 * одновременный зелёный приём и требуемое действие) и П11 (поздний успех с
 * manualClosePreceded и историей) полностью покрыты существующими наборами и
 * переиспользуются без дублирования: api-regression тесты 6–9, user-journey
 * тесты 2–4, integration тесты 2–3 и 5, delivery-ui П08 и П11/П12,
 * delivery-resilience тест 6, full-journey тесты 1–2.
 *
 * Правила пакета: бизнес-состояние меняется только через реальные API/UI;
 * SQL — только SELECT для независимой верификации; уникальные UUID/названия
 * на запуск — повторный прогон не требует ручной очистки; глобальный пресет
 * эмулятора возвращается в NORMAL после каждого теста.
 */

const RUN = randomUUID().slice(0, 8)
const FRAGMENT = `E2E-WP0504-${RUN}`

/** Окно отчётов прогона: чуть раньше старта файла, UTC ISO. */
const REPORT_SINCE = new Date(Date.now() - 60_000).toISOString()

// Данные объединённого состояния файла: сценарии последовательны (workers: 1)
// и накапливают задания, финальный тест сверяет их совместимость.
const successfulTaskIds: string[] = []
let closedTaskId: string

test.beforeAll(async () => {
  await ensureServicesUp(ALL_SERVICES)
  const owner = await loginOwnerContext()
  try {
    await setScenario(owner, 'NORMAL')
  } finally {
    await owner.dispose()
  }
})

test.afterEach(async () => {
  // Восстановление среды после любого исхода: сервисы подняты, пресет NORMAL.
  await ensureServicesUp(ALL_SERVICES)
  const owner = await loginOwnerContext()
  try {
    await setScenario(owner, 'NORMAL')
  } finally {
    await disposeAll([owner])
  }
})

// ---------------------------------------------------------------------------
// 1. П02.8: запреты действуют для реальных браузерных сессий всех ролей
// ---------------------------------------------------------------------------

test('1. П02: разрешения и запреты ролей действуют для реальных браузерных сессий (UI-вход + прямые API)', async ({
  browser,
}) => {
  const probeId = randomUUID()
  // Плановые запуски сверки идут фоном; побочные эффекты запрещённых действий
  // проверяются по ручным (MANUAL) запускам.
  const manualRunsBefore = await queryCount('main-db', `reconciliation_runs WHERE mode = 'MANUAL'`)

  // Инициатор: реальный UI-вход, создание задания через UI (данные объединённого
  // состояния) и прямые запросы той же сессии.
  const initiator = await newTrackedPage(browser, { ignoreConsoleError: isConsoleHttpStatus(401) })
  try {
    await loginInternal(initiator, INTERNAL_USERS.initiator)
    const taskId = await createTaskThroughUi(initiator, `${FRAGMENT} p02-ui-session`)
    successfulTaskIds.push(taskId)

    const session = initiator.page.context()
    const allowed = await browserSendJson(session, 'GET', `${MAIN_UI_URL}/api/tasks?size=1`)
    expect(allowed.status, 'разрешённое чтение своего реестра той же сессией').toBe(200)

    for (const url of [
      `${MAIN_UI_URL}/api/operator/tasks`,
      `${MAIN_UI_URL}/api/external-service/state`,
      `${MAIN_UI_URL}/api/dashboard`,
    ]) {
      expectApiError(await browserSendJson(session, 'GET', url), 403, 'FORBIDDEN')
    }
    expectApiError(
      await browserSendJson(session, 'POST', `${MAIN_UI_URL}/api/operator/tasks/${probeId}/retry`, {
        headers: { 'Idempotency-Key': randomUUID() },
      }),
      403,
      'FORBIDDEN',
    )
    // Внутренняя браузерная сессия не открывает управляющий контур эмулятора.
    expectApiError(
      await browserSendJson(session, 'GET', `${EMULATOR_URL}/management/api/state`),
      401,
      'UNAUTHORIZED',
    )
    initiator.assertClean('П02: сессия инициатора')
  } finally {
    await initiator.page.context().close()
  }

  // Оператор: разрешённый технический реестр; создание задания и путь
  // инициатора запрещены той же сессией, ключ не расходуется.
  const operator = await newTrackedPage(browser, { ignoreConsoleError: isConsoleHttpStatus(401) })
  try {
    await loginInternal(operator, INTERNAL_USERS.operator)
    const session = operator.page.context()
    const allowed = await browserSendJson(session, 'GET', `${MAIN_UI_URL}/api/operator/tasks?size=1`)
    expect(allowed.status, 'разрешённое чтение технического реестра').toBe(200)

    const blockedKey = randomUUID()
    const blockedTitle = `${FRAGMENT} p02-operator-blocked`
    expectApiError(
      await browserSendJson(session, 'POST', `${MAIN_UI_URL}/api/tasks`, {
        data: {
          title: blockedTitle,
          description: 'создание задания оператором запрещено',
          draftId: randomUUID(),
        },
        headers: { 'Idempotency-Key': blockedKey },
      }),
      403,
      'FORBIDDEN',
    )
    expect(
      await queryCount('main-db', `tasks WHERE title = '${blockedTitle}'`),
      'запрещённое создание не сохранило задание',
    ).toBe(0)
    expect(
      await queryCount('main-db', `creation_keys WHERE idempotency_key = '${blockedKey}'`),
      'запрещённый запрос не расходует ключ',
    ).toBe(0)
    expectApiError(await browserSendJson(session, 'GET', `${MAIN_UI_URL}/api/tasks`), 403, 'FORBIDDEN')
    expectApiError(
      await browserSendJson(session, 'GET', `${EMULATOR_URL}/management/api/state`),
      401,
      'UNAUTHORIZED',
    )
    operator.assertClean('П02: сессия оператора')
  } finally {
    await operator.page.context().close()
  }

  // Руководитель: чтение сводки разрешено; все изменяющие действия той же
  // сессии запрещены, включая управляющий путь на основном backend.
  const manager = await newTrackedPage(browser, { ignoreConsoleError: isConsoleHttpStatus(401) })
  try {
    await loginInternal(manager, INTERNAL_USERS.manager)
    const session = manager.page.context()
    const allowed = await browserSendJson(session, 'GET', `${MAIN_UI_URL}/api/dashboard`)
    expect(allowed.status, 'разрешённое чтение сводки руководителя').toBe(200)

    expectApiError(
      await browserSendJson(session, 'POST', `${MAIN_UI_URL}/api/tasks`, {
        data: {
          title: `${FRAGMENT} p02-manager-blocked`,
          description: 'создание задания руководителем запрещено',
          draftId: randomUUID(),
        },
        headers: { 'Idempotency-Key': randomUUID() },
      }),
      403,
      'FORBIDDEN',
    )
    expectApiError(
      await browserSendJson(session, 'POST', `${MAIN_UI_URL}/api/operator/reconciliation/run`),
      403,
      'FORBIDDEN',
    )
    expectApiError(
      await browserSendJson(session, 'PUT', `${BACKEND_URL}/management/api/scenario`, {
        data: { scenario: 'UNAVAILABLE' },
      }),
      403,
      'FORBIDDEN',
    )
    expectApiError(
      await browserSendJson(session, 'GET', `${EMULATOR_URL}/management/api/me`),
      401,
      'UNAUTHORIZED',
    )
    expect(await getActivePresetFromDb(), 'пресет не изменён запрещённой попыткой').toBe('NORMAL')
    manager.assertClean('П02: сессия руководителя')
  } finally {
    await manager.page.context().close()
  }

  // Владелец: реальный вход в консоль; его сессия не аутентифицирует ни один
  // внутренний путь — ни через прокси SPA, ни напрямую.
  const owner = await newTrackedPage(browser, { ignoreConsoleError: isConsoleHttpStatus(401) })
  try {
    await loginOwner(owner)
    const session = owner.page.context()
    const allowed = await browserSendJson(session, 'GET', `${EMULATOR_URL}/management/api/me`)
    expect(allowed.status, 'разрешённое чтение профиля владельца').toBe(200)

    expectApiError(await browserSendJson(session, 'GET', `${MAIN_UI_URL}/api/tasks`), 401, 'UNAUTHORIZED')
    expectApiError(await browserSendJson(session, 'GET', `${BACKEND_URL}/api/me`), 401, 'UNAUTHORIZED')
    expectApiError(
      await browserSendJson(session, 'POST', `${MAIN_UI_URL}/api/operator/reconciliation/run`),
      401,
      'UNAUTHORIZED',
    )
    owner.assertClean('П02: сессия владельца')
  } finally {
    await owner.page.context().close()
  }

  expect(
    await queryCount('main-db', `reconciliation_runs WHERE mode = 'MANUAL'`),
    'ручная сверка не запускалась запрещёнными попытками',
  ).toBe(manualRunsBefore)
})

// ---------------------------------------------------------------------------
// 2. П05.4–6: приём без фактического результата вне отчёта; доставка
//    возвращает задание в JSON и CSV ровно одной строкой
// ---------------------------------------------------------------------------

test('2. П05: принятое задание отсутствует в отчёте до фактического результата; release возвращает его в JSON и CSV', async () => {
  const owner = await loginOwnerContext()
  const initiator = await loginMainContext('initiator')
  const operator = await loginMainContext('operator')
  try {
    await setScenario(owner, 'MANUAL_RESULT_DELIVERY')

    // Детерминированное окно «приём подтверждён, результата ещё нет»: результат
    // ручного пресета доступен плановой сверке сразу, поэтому создание
    // синхронизируется со свежим завершённым запуском сверки — до следующего
    // тика (~5 с) сверка результат не заберёт. Если окно всё же упущено
    // (медленный планировщик), сценарий повторяется на новом задании; все
    // созданные задания учитываются в финальной сверке совместимости.
    let acceptedTaskId: string | null = null
    for (let attempt = 0; attempt < 3 && acceptedTaskId === null; attempt++) {
      const previousRun = await getLastRunFinishedAt('SCHEDULED')
      await waitFor(
        'свежий плановый запуск сверки',
        async () => {
          const latest = await getLastRunFinishedAt('SCHEDULED')
          return latest !== null && (previousRun === null || latest > previousRun) ? latest : null
        },
        { timeoutMs: 20_000, intervalMs: 200 },
      )
      const title = `${FRAGMENT} p05-accepted-report-${attempt}`
      const task = await createTask(initiator.ctx, title, 'принятое задание вне отчёта до результата')
      const taskId = task.businessTaskId
      successfulTaskIds.push(taskId)
      const windowState = await waitFor<'OPEN' | 'MISSED'>(
        `окно «принято без фактического результата» для ${taskId}`,
        async () => {
          const card = await getOperatorTask(operator.ctx, taskId)
          if (card.actualOutcome !== 'NOT_CONFIRMED') return 'MISSED'
          return card.acceptConfirmed ? 'OPEN' : null
        },
        { timeoutMs: 10_000, intervalMs: 250 },
      ).catch(() => 'MISSED' as const)
      if (windowState === 'OPEN') acceptedTaskId = taskId
    }
    expect(acceptedTaskId, 'окно «принято без результата» поймано за три попытки').not.toBeNull()

    // П05.4: зелёный приём сам по себе не попадает в отчёт фактического успеха.
    expect(
      await findReportItems(operator.ctx, acceptedTaskId!, { from: REPORT_SINCE }),
      'общий JSON-отчёт не содержит принятое без результата задание',
    ).toHaveLength(0)
    expect(
      csvTaskIds(await getExecutionsReportCsv(operator.ctx, { from: REPORT_SINCE })),
      'CSV не содержит принятое без результата задание',
    ).not.toContain(acceptedTaskId)
    expect(
      await findReportItems(initiator.ctx, acceptedTaskId!, { scope: 'mine', from: REPORT_SINCE }),
      'собственный отчёт инициатора не содержит принятое без результата задание',
    ).toHaveLength(0)

    // П05.5–6: доставка удержанного результата переводит задание в отчёт.
    const held = await listEmulatorResults(owner, acceptedTaskId!)
    expect(held, 'результат сохранён эмулятором и удержан ручным пресетом').toHaveLength(1)
    const release = await releaseResults(owner, [held[0].resultId])
    expect(release.deliveries[0]?.resultId).toBe(held[0].resultId)
    await waitForActualOutcome(operator.ctx, acceptedTaskId!, 'SUCCESS', 60_000)

    const items = await findReportItems(operator.ctx, acceptedTaskId!, { from: REPORT_SINCE })
    expect(items, 'после результата задание в общем отчёте ровно один раз').toHaveLength(1)
    expect(items[0].manualClosePreceded, 'закрытия не было').toBe(false)
    expect(
      csvTaskIds(await getExecutionsReportCsv(operator.ctx, { from: REPORT_SINCE })),
      'CSV содержит задание после результата',
    ).toContain(acceptedTaskId)
    expect(
      await findReportItems(initiator.ctx, acceptedTaskId!, { scope: 'mine', from: REPORT_SINCE }),
      'собственный отчёт инициатора содержит задание',
    ).toHaveLength(1)
    expect(
      await getActualResultPointer(acceptedTaskId!),
      'указатель актуальности — доставленный результат',
    ).toEqual({ resultId: held[0].resultId, outcome: 'SUCCESS' })
  } finally {
    await disposeAll([owner, initiator.ctx, operator.ctx])
  }
})

// ---------------------------------------------------------------------------
// 3. П10.2–7: серверная идемпотентность ручного закрытия и запрет retry
// ---------------------------------------------------------------------------

test('3. П10: идемпотентность close по ключу и причине без подмены факта; retry после закрытия отклонён', async () => {
  const owner = await loginOwnerContext()
  const initiator = await loginMainContext('initiator')
  const operator = await loginMainContext('operator')
  try {
    await setScenario(owner, 'UNAVAILABLE')
    const title = `${FRAGMENT} p10-close-keys`
    const task = await createTask(initiator.ctx, title, 'закрытие без факта с проверкой ключей')
    const taskId = task.businessTaskId
    closedTaskId = taskId
    await waitForOperatorTask(
      operator.ctx,
      taskId,
      'временные повторы при недоступном сервисе',
      (current) => current.exchangeState === 'PENDING_RETRY' && current.attemptCount >= 1,
      60_000,
    )

    // П10.2 (серверная сторона): пустая причина отклоняется валидацией, ключ не расходуется.
    const emptyReasonKey = randomUUID()
    expectApiError(
      await manualCloseRaw(operator.ctx, taskId, '   ', emptyReasonKey),
      400,
      'VALIDATION_ERROR',
    )
    expect(await getManualClosureRow(taskId), 'закрытие без причины не записано').toBeNull()
    expect(
      await countActionKeys('MANUAL_CLOSE', taskId, emptyReasonKey),
      'ключ отклонённого закрытия не расходован',
    ).toBe(0)

    // П10.3–4: закрытие с причиной фиксирует автора, время и причину без подмены факта.
    const reason = `Ожидание недоступного сервиса прекращено оператором (${RUN})`
    const firstKey = randomUUID()
    const first = await manualCloseRaw(operator.ctx, taskId, reason, firstKey)
    expect(first.status, `первое закрытие → ${first.status} (${first.raw})`).toBe(200)
    const firstCard = first.body as OperatorTaskDetails
    expect(firstCard.exchangeState).toBe('MANUALLY_CLOSED')
    expect(firstCard.actualOutcome, 'закрытие не подделывает факт исполнения').toBe('NOT_CONFIRMED')
    expect(firstCard.manuallyClosed?.closedBy).toBe('operator')
    expect(firstCard.manuallyClosed?.reason).toBe(reason)
    const closure = await getManualClosureRow(taskId)
    expect(closure?.closedBy, 'автор закрытия в БД').toBe('operator')
    expect(closure?.reason, 'причина закрытия в БД').toBe(reason)
    const closeEvents = await listHistoryEvents(taskId, 'MANUALLY_CLOSED')
    expect(closeEvents, 'одно событие закрытия в истории').toHaveLength(1)
    expect(closeEvents[0].actor, 'автор события закрытия').toBe('operator')

    // П10.5: повтор с тем же ключом и причиной возвращает исходное состояние без нового события.
    const replay = await manualCloseRaw(operator.ctx, taskId, reason, firstKey)
    expect(replay.status, `повтор того же ключа → ${replay.status} (${replay.raw})`).toBe(200)
    expect(
      (replay.body as OperatorTaskDetails).manuallyClosed?.closedAt,
      'повтор ключа возвращает исходное время закрытия',
    ).toBe(firstCard.manuallyClosed?.closedAt)
    expect(await countHistoryEvents(taskId, 'MANUALLY_CLOSED'), 'новых событий нет').toBe(1)

    // Тот же ключ с другой причиной — конфликт содержимого; первая запись не переписана.
    expectApiError(
      await manualCloseRaw(operator.ctx, taskId, `Иная причина с тем же ключом (${RUN})`, firstKey),
      409,
      'IDEMPOTENCY_CONFLICT',
    )
    expect((await getManualClosureRow(taskId))?.reason, 'причина не переписана').toBe(reason)

    // П10.5: новый ключ с той же причиной — текущее состояние без нового события.
    const secondKey = randomUUID()
    const sameReason = await manualCloseRaw(operator.ctx, taskId, reason, secondKey)
    expect(
      sameReason.status,
      `новый ключ с той же причиной → ${sameReason.status} (${sameReason.raw})`,
    ).toBe(200)
    expect(
      (sameReason.body as OperatorTaskDetails).manuallyClosed?.closedAt,
      'время первого закрытия сохранено',
    ).toBe(firstCard.manuallyClosed?.closedAt)
    expect(await countHistoryEvents(taskId, 'MANUALLY_CLOSED'), 'новых событий нет').toBe(1)
    expect(
      await countActionKeys('MANUAL_CLOSE', taskId, secondKey),
      'ключ повторного закрытия с той же причиной не расходован',
    ).toBe(0)

    // П10.6: новый ключ с другой причиной — конфликт; первая запись не переписана.
    expectApiError(
      await manualCloseRaw(operator.ctx, taskId, `Переписать закрытие (${RUN})`, randomUUID()),
      409,
      'CONFLICT',
    )
    const closureAfter = await getManualClosureRow(taskId)
    expect(closureAfter?.reason, 'первая причина сохранена').toBe(reason)
    expect(closureAfter?.closedAtEpoch, 'время первого закрытия сохранено').toBe(closure!.closedAtEpoch)
    expect(closureAfter?.closedBy, 'автор первого закрытия сохранён').toBe('operator')
    expect(await countHistoryEvents(taskId, 'MANUALLY_CLOSED')).toBe(1)

    // П10.7: retry после закрытия отклонён без новой операции и без расхода ключа.
    const attemptsAtClose = (await getQueueRow(taskId))?.attemptCount
    const operationsAtClose = (await listOperatorOperations(operator.ctx, taskId)).length
    const retryKey = randomUUID()
    expectApiError(await retryRaw(operator.ctx, taskId, retryKey), 409, 'INVALID_STATE_TRANSITION')
    expect(await countActionKeys('RETRY', taskId, retryKey), 'ключ retry не расходован').toBe(0)
    expect(await countHistoryEvents(taskId, 'RETRY_REQUESTED'), 'событие retry не создано').toBe(0)

    // П10.4: отправки прекращены — очередь и журнал операций стабильны.
    await new Promise((resolve) => setTimeout(resolve, 3_000))
    const queueAfter = await getQueueRow(taskId)
    expect(queueAfter?.exchangeState, 'очередь остаётся закрытой').toBe('MANUALLY_CLOSED')
    expect(queueAfter?.attemptCount, 'новых попыток после закрытия нет').toBe(attemptsAtClose)
    expect(
      (await listOperatorOperations(operator.ctx, taskId)).length,
      'новых операций доставки после закрытия нет',
    ).toBe(operationsAtClose)

    // П10.9: инициатор видит «Закрыто оператором» без подтверждения приёма и без факта.
    const details = await getJson<TaskDetails>(initiator.ctx, `/api/tasks/${taskId}`)
    expect(details.userStatus).toBe('CLOSED_BY_OPERATOR')
    expect(details.acceptance.confirmed, 'приём не подтверждался').toBe(false)
    expect(details.actualResult.outcome, 'фактический исход не подтверждён').toBe('NOT_CONFIRMED')
    expect(details.manualClose?.reason).toBe(reason)
    expect(details.manualClose?.closedBy).toBe('operator')
  } finally {
    await disposeAll([owner, initiator.ctx, operator.ctx])
  }
})

// ---------------------------------------------------------------------------
// 4. Совместимость объединённого состояния: представления всех ролей согласованы
// ---------------------------------------------------------------------------

test('4. Совместимость объединённого состояния: реестры ролей, dashboard, отчёт и история согласованы', async () => {
  const initiator = await loginMainContext('initiator')
  const operator = await loginMainContext('operator')
  const manager = await loginMainContext('manager')
  try {
    // Все задания прогона в терминальных состояниях: успешные — с фактическим
    // успехом, закрытое — без факта.
    for (const taskId of successfulTaskIds) {
      await waitForActualOutcome(operator.ctx, taskId, 'SUCCESS', 90_000)
    }
    const expectedIds = new Set([...successfulTaskIds, closedTaskId])
    expect(expectedIds.size, 'сценарии файла создали разные задания').toBe(successfulTaskIds.length + 1)

    // Один и тот же набор заданий виден всем ролям через их представления.
    const managerRegistry = await getJson<PageMeta & { content: TaskListItem[] }>(
      manager.ctx,
      `/api/tasks?query=${encodeURIComponent(FRAGMENT)}&size=100`,
    )
    expect(
      managerRegistry.totalElements,
      'общий реестр руководителя содержит все задания прогона',
    ).toBe(expectedIds.size)
    expect(new Set(managerRegistry.content.map((item) => item.businessTaskId))).toEqual(expectedIds)

    const initiatorRegistry = await getJson<PageMeta & { content: TaskListItem[] }>(
      initiator.ctx,
      `/api/tasks?query=${encodeURIComponent(FRAGMENT)}&size=100`,
    )
    expect(
      new Set(initiatorRegistry.content.map((item) => item.businessTaskId)),
      'реестр инициатора содержит те же задания',
    ).toEqual(expectedIds)

    const operatorRegistry = await getJson<PageMeta & { content: Array<{ businessTaskId: string }> }>(
      operator.ctx,
      `/api/operator/tasks?query=${encodeURIComponent(FRAGMENT)}&size=100`,
    )
    expect(
      operatorRegistry.totalElements,
      'технический реестр оператора содержит те же задания',
    ).toBe(expectedIds.size)

    // Dashboard руководителя согласован с независимыми счётчиками PostgreSQL и
    // с отчётом фактического успеха. Опрос снимает переходные состояния заданий
    // прерванных прошлых прогонов на сохранённых томах; сравнивается пойманный
    // согласованный снимок, поэтому итоговые равенства точные и без гонок.
    const consistent = await waitFor<{
      api: DashboardView
      db: DashboardDbCounts
      reportTotal: number
    }>(
      'dashboard согласован с независимыми счётчиками БД и отчётом',
      async () => {
        const api = await getJson<DashboardView>(manager.ctx, '/api/dashboard')
        const db = await getDashboardCountsFromDb()
        const reportTotal = (await getExecutionsReportPage(manager.ctx, {}, 0)).totalElements
        return api.totalTasks === db.totalTasks &&
          api.pendingTasks === db.pendingTasks &&
          api.actionRequiredTasks === db.actionRequiredTasks &&
          api.manuallyClosedTasks === db.manuallyClosedTasks &&
          api.executionErrorTasks === db.executionErrorTasks &&
          api.succeededTasks === reportTotal
          ? { api, db, reportTotal }
          : null
      },
      { timeoutMs: 30_000, intervalMs: 1_000 },
    )
    expect(consistent.api.totalTasks, 'всего заданий = COUNT(tasks)').toBe(consistent.db.totalTasks)
    expect(consistent.api.pendingTasks, 'ожидающие = очередь в PENDING_*').toBe(
      consistent.db.pendingTasks,
    )
    expect(consistent.api.actionRequiredTasks, 'требующие действия = ACTION_REQUIRED').toBe(
      consistent.db.actionRequiredTasks,
    )
    expect(consistent.api.manuallyClosedTasks, 'закрытые оператором = manual_closures').toBe(
      consistent.db.manuallyClosedTasks,
    )
    expect(consistent.api.executionErrorTasks, 'ошибки исполнения = актуальный FAILURE').toBe(
      consistent.db.executionErrorTasks,
    )
    expect(
      consistent.api.succeededTasks,
      'фактически успешные = размер отчёта фактического успеха',
    ).toBe(consistent.reportTotal)

    // Отчёт объединённого состояния: каждое успешное задание ровно одной
    // строкой, закрытое без факта отсутствует — в JSON и CSV.
    for (const taskId of successfulTaskIds) {
      expect(
        await findReportItems(operator.ctx, taskId, { from: REPORT_SINCE }),
        `успешное задание ${taskId} в общем отчёте ровно один раз`,
      ).toHaveLength(1)
    }
    expect(
      await findReportItems(operator.ctx, closedTaskId, { from: REPORT_SINCE }),
      'закрытое без факта отсутствует в общем отчёте',
    ).toHaveLength(0)
    const csvIds = csvTaskIds(await getExecutionsReportCsv(operator.ctx, { from: REPORT_SINCE }))
    for (const taskId of successfulTaskIds) {
      expect(csvIds, `CSV содержит успешное задание ${taskId}`).toContain(taskId)
    }
    expect(csvIds, 'CSV не содержит закрытое без факта').not.toContain(closedTaskId)

    // История и карточка закрытого задания глазами руководителя: закрытие без
    // подмены факта, одно событие, получений результата не было.
    const closedCard = await getJson<TaskDetails>(manager.ctx, `/api/tasks/${closedTaskId}`)
    expect(closedCard.userStatus).toBe('CLOSED_BY_OPERATOR')
    expect(closedCard.actualResult.outcome, 'факт не подменён').toBe('NOT_CONFIRMED')
    expect(closedCard.manualClose?.closedBy).toBe('operator')
    const closedHistory = await getJson<PageMeta & { content: HistoryEntry[] }>(
      manager.ctx,
      `/api/tasks/${closedTaskId}/history?size=100`,
    )
    expect(
      closedHistory.content.filter((entry) => entry.type === 'MANUAL_CLOSE'),
      'ровно одно событие закрытия в истории',
    ).toHaveLength(1)
    expect(
      closedHistory.content.some((entry) => entry.type === 'RESULT_RECEIVED'),
      'получений результата закрытого задания не было',
    ).toBe(false)
  } finally {
    await disposeAll([initiator.ctx, operator.ctx, manager.ctx])
  }
})