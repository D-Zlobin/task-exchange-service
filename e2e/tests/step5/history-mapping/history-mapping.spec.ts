import { randomUUID } from 'node:crypto'
import { expect, test } from '@playwright/test'
import {
  disposeAll,
  expectApiError,
  getJson,
  loginMainContext,
  loginOwnerContext,
  sendJson,
  type ExternalTaskDetail,
  type HistoryEntry,
} from '../../support/api'
import {
  CONSOLE_URL,
  INTERNAL_USERS,
  MAIN_UI_URL,
  isConsoleHttpStatus,
  loginInternal,
  loginOwner,
  newTrackedPage,
} from '../../support/browser'
import { ALL_SERVICES, ensureServicesUp } from '../../support/compose'
import {
  getEmulatorTaskStats,
  listEmulatorOperations,
  listEmulatorResults,
  listOperatorOperations,
  listOperatorResults,
  setScenario,
} from '../../support/delivery'
import {
  epochSeconds,
  getManualClosureRow,
  listOperatorExternalAudit,
  listOwnerAudit,
} from '../../integration/support/corrected-results'
import {
  expectNoMutatingControls,
  listExternalResults,
  openOperatorCard,
} from '../../full-journey/support/journey'
import {
  expectAuditConsistent,
  expectHistoryRowsConsistent,
  expectOperationChainConsistent,
  expectResultChainConsistent,
  listAuditRowsSince,
  listEmulatorOperationRows,
  listEmulatorResultRows,
  listHistoryRows,
  listMainOperationRows,
  listMainReceiptRows,
  listProxyOperations,
  rawStatus,
  runP16Scenario,
  countAuditRowsForResult,
  type PageOf,
} from './support/history-mapping'

/**
 * WP-05-02, приёмочный сценарий П16 (docs/spec/06-acceptance-tests.md):
 * история и сопоставление систем на одной цепочке «временные ошибки и
 * автоматические повторы → постоянная ошибка → два ручных retry оператора →
 * приём → ручная доставка результата владельцем → исправленный результат
 * владельца с более ранним occurredAt → ручное закрытие с причиной».
 *
 * Тест 1 (API/PostgreSQL): цепочка задание → каждая операция → каждый
 * результат по businessTaskId/operationId/resultId/correlationId во всех
 * четырёх представлениях (API оператора, консоль владельца, обе БД); авторы,
 * время и причины ручных изменений; соответствие записей владельца, оператора
 * и руководителя; read-only руководителя и неизменность истории; внешний аудит
 * смены пресета, создания и доставки с автором и временем у всех трёх ролей;
 * отказ изменения аудита через любые пользовательские API. Каждое расхождение
 * фиксируется с конкретными ID и значениями обеих систем.
 *
 * Тест 2 (UI): оператор открывает историю задания (журналы операций и
 * результатов) и внешние журналы; руководитель читает историю с авторами,
 * временем и причиной без изменяющих controls; владелец видит внешний аудит
 * сценария в консоли.
 *
 * Переиспользуются доказанные проверки волн 2C–4D (см. отчёт пакета): здесь
 * добавляются только недостающие сквозные связи П16 на единой цепочке с
 * ошибками, повторами и ручными действиями. Реальные HTTP/UI/PostgreSQL,
 * уникальные UUID на запуск, пресет возвращается в NORMAL после каждого
 * теста; SQL — только SELECT для независимой проверки.
 */

const RUN = randomUUID().slice(0, 8)
const FRAGMENT = `E2E-WP0502-${RUN}`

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
  await ensureServicesUp(ALL_SERVICES)
  const owner = await loginOwnerContext()
  try {
    await setScenario(owner, 'NORMAL')
  } finally {
    await disposeAll([owner])
  }
})

// ---------------------------------------------------------------------------
// П16.1–8 (API/PostgreSQL): полная цепочка, сопоставление систем, ручные
// изменения, read-only руководителя, внешний аудит и его неизменяемость
// ---------------------------------------------------------------------------

test('1. П16: цепочка задания, операций и результатов согласована между системами; история и аудит неизменяемы', async () => {
  test.setTimeout(420_000)
  const initiator = await loginMainContext('initiator')
  const operator = await loginMainContext('operator')
  const manager = await loginMainContext('manager')
  const owner = await loginOwnerContext()
  try {
    const chain = await runP16Scenario({
      initiator: initiator.ctx,
      operator: operator.ctx,
      owner,
      title: `${FRAGMENT} p16-chain`,
      temporaryFailures: 2,
    })
    const taskId = chain.businessTaskId
    const windowStartEpoch = epochSeconds(chain.windowStart)

    // --- П16.3: задание → каждая операция по operationId и correlation ID ----
    const mainApiOps = await listOperatorOperations(operator.ctx, taskId)
    const emulatorApiOps = await listEmulatorOperations(owner, taskId)
    const mainDbOps = await listMainOperationRows(taskId)
    const emulatorDbOps = await listEmulatorOperationRows(taskId)
    expectOperationChainConsistent({
      businessTaskId: taskId,
      mainApiOps,
      emulatorApiOps,
      mainDbOps,
      emulatorDbOps,
      expectedTriggers: ['SCHEDULER', 'SCHEDULER', 'SCHEDULER', 'MANUAL_RETRY', 'MANUAL_RETRY'],
    })

    // --- П16.3: каждая операция → каждый результат ---------------------------
    const mainApiResults = await listOperatorResults(operator.ctx, taskId)
    const emulatorApiResults = await listEmulatorResults(owner, taskId)
    const mainDbReceipts = await listMainReceiptRows(taskId)
    const emulatorDbResults = await listEmulatorResultRows(taskId)
    expectResultChainConsistent({
      businessTaskId: taskId,
      expected: [
        {
          resultId: chain.primaryResultId,
          outcome: 'SUCCESS',
          source: 'EXECUTION',
          operationId: chain.acceptedOperationId,
        },
        { resultId: chain.correctedResultId, outcome: 'FAILURE', source: 'CORRECTED', operationId: null },
      ],
      mainApiResults,
      emulatorApiResults,
      mainDbReceipts,
      emulatorDbResults,
      mainDbOps,
    })

    // Сквозная correlation-связь: принятая операция → результат → получение.
    const acceptedOperation = mainDbOps.find((row) => row.operationId === chain.acceptedOperationId)
    expect(acceptedOperation, `принятая операция ${chain.acceptedOperationId} в основной БД`).toBeTruthy()
    const primaryReceipt = mainDbReceipts.find((row) => row.resultId === chain.primaryResultId)
    expect(
      primaryReceipt?.correlationId,
      `correlation получения ${chain.primaryResultId} (${primaryReceipt?.correlationId}) ≠ correlation операции ${chain.acceptedOperationId} (${acceptedOperation?.correlationId})`,
    ).toBe(acceptedOperation!.correlationId)

    // Независимые счётчики эмулятора: пять операций, одно бизнес-исполнение.
    const stats = await getEmulatorTaskStats(taskId)
    expect(stats.operations, 'операций пять: 2 временные, 2 постоянные, 1 принятая').toBe(5)
    expect(stats.temporaryErrors).toBe(2)
    expect(stats.permanentRejections).toBe(2)
    expect(stats.acceptedOperations).toBe(1)
    expect(stats.executions, 'бизнес-исполнение ровно одно при пяти операциях').toBe(1)
    expect(stats.results, 'первичный и исправленный результаты').toBe(2)
    const externalTask = await getJson<ExternalTaskDetail>(owner, `/management/api/tasks/${taskId}`)
    expect(externalTask.operationsTotal).toBe(5)
    expect(externalTask.executionsTotal).toBe(1)

    // --- П16.5: автор, время и причина каждого ручного изменения -------------
    const historyRows = await listHistoryRows(taskId)
    expectHistoryRowsConsistent({
      businessTaskId: taskId,
      rows: historyRows,
      chain,
      operatorLogin: 'operator',
      initiatorLogin: 'initiator',
    })
    const closure = await getManualClosureRow(taskId)
    expect(closure, 'запись ручного закрытия сохранена').not.toBeNull()
    expect(closure!.closedBy, 'автор закрытия').toBe('operator')
    expect(closure!.reason, 'причина закрытия').toBe(chain.closeReason)
    expect(
      closure!.closedAtEpoch,
      `время закрытия ${closure!.closedAtEpoch} внутри окна сценария (с ${windowStartEpoch})`,
    ).toBeGreaterThanOrEqual(windowStartEpoch)

    // --- П16.2/П16.4: история задания глазами руководителя (API) -------------
    const historyPath = `/api/tasks/${taskId}/history?size=100&sort=createdAt,asc`
    const managerHistory = await getJson<PageOf<HistoryEntry>>(manager.ctx, historyPath)
    const entries = managerHistory.content
    const byType = (type: HistoryEntry['type']) => entries.filter((entry) => entry.type === type)
    const firstIndex = (type: HistoryEntry['type'], label: string) => {
      const index = entries.findIndex((entry) => entry.type === type)
      expect(index, `история руководителя: событие ${label} присутствует`).toBeGreaterThanOrEqual(0)
      return index
    }
    expect(byType('TASK_CREATED'), 'одно создание').toHaveLength(1)
    expect(byType('TASK_CREATED')[0].author).toBe('initiator')
    // Постоянная ошибка содержимого видна и у автоматической, и у ручной операции.
    expect(byType('CONTENT_ERROR'), 'две постоянные ошибки содержимого').toHaveLength(2)
    const retries = byType('MANUAL_RETRY')
    expect(retries, 'два ручных повтора оператора').toHaveLength(2)
    for (const retry of retries) {
      expect(retry.author, `автор ручного повтора (${retry.at})`).toBe('operator')
    }
    expect(byType('ACCEPTANCE_CONFIRMED'), 'одно подтверждение приёма').toHaveLength(1)
    // Получения результатов: допустимы дубли сверки, но только этих resultId.
    const receivedEntries = byType('RESULT_RECEIVED')
    expect(receivedEntries.length, 'первичный результат получен').toBeGreaterThanOrEqual(1)
    for (const entry of receivedEntries) {
      expect(entry.resultId, `RESULT_RECEIVED ссылается на первичный результат (${entry.at})`).toBe(
        chain.primaryResultId,
      )
      expect(entry.author).toBe('SYSTEM')
    }
    const executionErrors = byType('EXECUTION_ERROR')
    expect(executionErrors.length, 'исправленная ошибка исполнения видна').toBeGreaterThanOrEqual(1)
    for (const entry of executionErrors) {
      expect(entry.resultId, `EXECUTION_ERROR ссылается на исправленный результат (${entry.at})`).toBe(
        chain.correctedResultId,
      )
      expect(entry.message, 'понятное сообщение исправленной ошибки').toBe(chain.correctedErrorMessage)
    }
    const closes = byType('MANUAL_CLOSE')
    expect(closes, 'одно ручное закрытие').toHaveLength(1)
    expect(closes[0].author).toBe('operator')
    expect(closes[0].reason, 'причина закрытия в пользовательской истории').toBe(chain.closeReason)
    // Никаких неожиданных типов событий.
    const allowedTypes = new Set([
      'TASK_CREATED',
      'CONTENT_ERROR',
      'MANUAL_RETRY',
      'ACCEPTANCE_CONFIRMED',
      'RESULT_RECEIVED',
      'EXECUTION_ERROR',
      'MANUAL_CLOSE',
    ])
    for (const entry of entries) {
      expect(allowedTypes.has(entry.type), `неожиданный тип события ${entry.type} (${entry.at})`).toBe(true)
    }
    // Хребет цепочки в пользовательской истории (первые вхождения).
    const backbone = [
      firstIndex('TASK_CREATED', 'TASK_CREATED'),
      firstIndex('CONTENT_ERROR', 'первая CONTENT_ERROR'),
      firstIndex('MANUAL_RETRY', 'первый MANUAL_RETRY'),
      firstIndex('ACCEPTANCE_CONFIRMED', 'ACCEPTANCE_CONFIRMED'),
      firstIndex('RESULT_RECEIVED', 'RESULT_RECEIVED'),
      firstIndex('EXECUTION_ERROR', 'EXECUTION_ERROR'),
      firstIndex('MANUAL_CLOSE', 'MANUAL_CLOSE'),
    ]
    expect([...backbone].sort((a, b) => a - b), 'хребет истории упорядочен').toEqual(backbone)

    // --- П16.4: внешние журналы владельца, оператора и руководителя совпадают --
    const normalizeOps = (ops: typeof emulatorApiOps) =>
      ops
        .map((entry) => ({
          operationId: entry.operationId,
          correlationId: entry.correlationId,
          outcome: entry.outcome,
        }))
        .sort((a, b) => a.operationId.localeCompare(b.operationId))
    const ownerOpsView = normalizeOps(emulatorApiOps)
    expect(
      normalizeOps(await listProxyOperations(operator.ctx, taskId)),
      `внешние операции глазами оператора совпадают с консолью владельца (задание ${taskId})`,
    ).toEqual(ownerOpsView)
    expect(
      normalizeOps(await listProxyOperations(manager.ctx, taskId)),
      `внешние операции глазами руководителя совпадают с консолью владельца (задание ${taskId})`,
    ).toEqual(ownerOpsView)

    const normalizeResults = (results: Array<{ resultId: string; operationId: string | null; outcome: string }>) =>
      results
        .map((entry) => ({ resultId: entry.resultId, operationId: entry.operationId, outcome: entry.outcome }))
        .sort((a, b) => a.resultId.localeCompare(b.resultId))
    const ownerResultsView = normalizeResults(emulatorApiResults)
    const operatorResultsView = normalizeResults((await listExternalResults(operator.ctx, taskId)).content)
    const managerResultsView = normalizeResults((await listExternalResults(manager.ctx, taskId)).content)
    expect(
      operatorResultsView,
      `внешние результаты глазами оператора совпадают с консолью владельца (задание ${taskId})`,
    ).toEqual(ownerResultsView)
    expect(
      managerResultsView,
      `внешние результаты глазами руководителя совпадают с консолью владельца (задание ${taskId})`,
    ).toEqual(ownerResultsView)

    // --- П16.7: внешний аудит смены пресета, создания и доставки -------------
    const expectedScenarios = ['UNAVAILABLE', 'PERMANENT_CONTENT_REJECTION', 'MANUAL_RESULT_DELIVERY']
    const ownerAudit = await listOwnerAudit(owner, { since: chain.windowStart })
    expectAuditConsistent({
      viewer: 'владелец',
      entries: ownerAudit,
      expectedScenarios,
      chain,
      windowStartEpoch,
    })
    const operatorAudit = await listOperatorExternalAudit(operator.ctx, { since: chain.windowStart })
    expectAuditConsistent({
      viewer: 'оператор (read-only прокси)',
      entries: operatorAudit,
      expectedScenarios,
      chain,
      windowStartEpoch,
    })
    const managerAudit = await listOperatorExternalAudit(manager.ctx, { since: chain.windowStart })
    expectAuditConsistent({
      viewer: 'руководитель (read-only прокси)',
      entries: managerAudit,
      expectedScenarios,
      chain,
      windowStartEpoch,
    })
    const auditIds = (entries: typeof ownerAudit) => entries.map((entry) => entry.auditId).sort((a, b) => a - b)
    // Фоновые SYSTEM-доставки старых результатов на сохранённых томах могут
    // дописывать аудит между чтениями: представления сравниваются в диапазоне
    // auditId первого снимка, новые записи вне диапазона допустимы только SYSTEM.
    const maxAuditId = Math.max(...ownerAudit.map((entry) => entry.auditId))
    const withinAuditRange = (entries: typeof ownerAudit) =>
      entries.filter((entry) => entry.auditId <= maxAuditId)
    expect(
      auditIds(withinAuditRange(operatorAudit)),
      'аудит оператора совпадает с аудитом владельца по auditId',
    ).toEqual(auditIds(withinAuditRange(ownerAudit)))
    expect(
      auditIds(withinAuditRange(managerAudit)),
      'аудит руководителя совпадает с аудитом владельца по auditId',
    ).toEqual(auditIds(withinAuditRange(ownerAudit)))

    // --- П16.6: руководитель читает историю, но не может её изменить ---------
    const dbHistoryBefore = historyRows
    for (const method of ['POST', 'PUT', 'PATCH', 'DELETE'] as const) {
      expectApiError(
        await sendJson(manager.ctx, method, `/api/tasks/${taskId}/history`, {
          data: { probe: `изменение истории ${FRAGMENT}` },
          headers: { 'Idempotency-Key': randomUUID() },
        }),
        403,
        'FORBIDDEN',
      )
    }
    for (const method of ['PUT', 'PATCH', 'DELETE'] as const) {
      expectApiError(
        await sendJson(manager.ctx, method, `/api/tasks/${taskId}`, {
          data: { title: `перезапись запрещена ${FRAGMENT}` },
        }),
        403,
        'FORBIDDEN',
      )
    }
    expectApiError(
      await sendJson(manager.ctx, 'POST', `/api/operator/tasks/${taskId}/retry`, {
        headers: { 'Idempotency-Key': randomUUID() },
      }),
      403,
      'FORBIDDEN',
    )
    expectApiError(
      await sendJson(manager.ctx, 'POST', `/api/operator/tasks/${taskId}/manual-close`, {
        data: { reason: `закрытие руководителем ${FRAGMENT}` },
        headers: { 'Idempotency-Key': randomUUID() },
      }),
      403,
      'FORBIDDEN',
    )
    // История не изменилась ни одной попыткой: ни в API, ни в БД.
    const managerHistoryAfter = await getJson<PageOf<HistoryEntry>>(manager.ctx, historyPath)
    expect(managerHistoryAfter.content, 'история руководителя неизменна после запрещённых попыток').toEqual(entries)
    expect(await listHistoryRows(taskId), 'task_history неизменна после запрещённых попыток').toEqual(dbHistoryBefore)

    // --- П16.8: отказ изменения внешнего аудита через любые пользовательские API
    const auditDbBefore = await listAuditRowsSince(windowStartEpoch)
    for (const method of ['POST', 'PUT', 'PATCH', 'DELETE'] as const) {
      expect(
        await rawStatus(owner, method, '/management/api/audit'),
        `владелец: ${method} /management/api/audit отклонён (405)`,
      ).toBe(405)
    }
    for (const [role, ctx] of [
      ['оператор', operator.ctx],
      ['руководитель', manager.ctx],
      ['инициатор', initiator.ctx],
    ] as const) {
      for (const method of ['POST', 'PUT', 'PATCH', 'DELETE'] as const) {
        expectApiError(
          await sendJson(ctx, method, '/api/external-service/audit', { data: { probe: FRAGMENT } }),
          403,
          'FORBIDDEN',
        )
      }
    }
    // Конкретные записи аудита сценария не изменились ни одной попыткой:
    // сравнение в диапазоне auditId снимка; новые записи вне диапазона —
    // только фоновые SYSTEM-доставки, не результат действий теста.
    const ownerAuditAfter = await listOwnerAudit(owner, { since: chain.windowStart })
    expect(
      withinAuditRange(ownerAuditAfter),
      'записи внешнего аудита сценария неизменны',
    ).toEqual(withinAuditRange(ownerAudit))
    expect(
      ownerAuditAfter.filter((entry) => entry.auditId > maxAuditId).every((entry) => entry.actorKind === 'SYSTEM'),
      'новые записи аудита вне диапазона — только SYSTEM',
    ).toBe(true)
    const auditDbAfter = await listAuditRowsSince(windowStartEpoch)
    expect(
      auditDbAfter.filter((row) => row.auditId <= maxAuditId),
      'external_audit в БД неизменен',
    ).toEqual(auditDbBefore.filter((row) => row.auditId <= maxAuditId))
    expect(
      auditDbAfter.filter((row) => row.auditId > maxAuditId).every((row) => row.actorKind === 'SYSTEM'),
      'новые записи external_audit — только SYSTEM',
    ).toBe(true)
    expect(
      await countAuditRowsForResult(chain.correctedResultId),
      `аудит создания исправленного результата ${chain.correctedResultId} единственный`,
    ).toBe(1)
  } finally {
    await disposeAll([initiator.ctx, operator.ctx, manager.ctx, owner])
  }
})

// ---------------------------------------------------------------------------
// П16.2, П16.4, П16.6, П16.7 (UI): история у оператора, read-only руководитель
// и внешний аудит в обоих интерфейсах
// ---------------------------------------------------------------------------

test('2. П16 UI: оператор, руководитель и владелец сопоставляют историю и внешний аудит в интерфейсах', async ({
  browser,
}) => {
  test.setTimeout(420_000)
  const operatorPage = await newTrackedPage(browser, { ignoreConsoleError: isConsoleHttpStatus(401) })
  const managerPage = await newTrackedPage(browser, { ignoreConsoleError: isConsoleHttpStatus(401) })
  const ownerPage = await newTrackedPage(browser, { ignoreConsoleError: isConsoleHttpStatus(401) })
  const initiator = await loginMainContext('initiator')
  const operatorCtx = await loginMainContext('operator')
  const owner = await loginOwnerContext()
  try {
    const chain = await runP16Scenario({
      initiator: initiator.ctx,
      operator: operatorCtx.ctx,
      owner,
      title: `${FRAGMENT} p16-ui`,
      temporaryFailures: 1,
    })
    const taskId = chain.businessTaskId
    const mainDbOps = await listMainOperationRows(taskId)
    expect(mainDbOps, 'четыре операции цепочки UI-сценария').toHaveLength(4)

    // --- П16.2: оператор открывает историю задания ---------------------------
    await loginInternal(operatorPage, INTERNAL_USERS.operator)
    await openOperatorCard(operatorPage, taskId, chain.title)
    const operationsRegion = operatorPage.page.getByRole('region', { name: 'Операции доставки' })
    await expect(
      operationsRegion.locator('li.operator-journal__item'),
      'журнал операций оператора содержит каждую отправку',
    ).toHaveCount(4, { timeout: 30_000 })
    for (const operation of mainDbOps) {
      await expect(operationsRegion).toContainText(`operation_id: ${operation.operationId}`)
      await expect(operationsRegion).toContainText(`correlation ID: ${operation.correlationId}`)
    }
    const resultsRegion = operatorPage.page.getByRole('region', { name: 'Хронология результатов' })
    await expect(resultsRegion).toContainText(`result_id: ${chain.primaryResultId}`, { timeout: 30_000 })
    await expect(resultsRegion).toContainText(`result_id: ${chain.correctedResultId}`)
    await expect(resultsRegion).toContainText('Актуальный результат')
    // Ручное закрытие с автором, временем и причиной на карточке оператора.
    const closedBlock = operatorPage.page.locator('div.task-block__error', {
      hasText: 'Закрыто оператором',
    })
    await expect(closedBlock).toBeVisible()
    await expect(closedBlock).toContainText('operator,')
    await expect(closedBlock).toContainText(`Причина: ${chain.closeReason}`)

    // --- П16.4: те же идентификаторы во внешних журналах оператора ------------
    await operatorPage.page.goto(
      new URL(`/external-service/operations?businessTaskId=${taskId}`, MAIN_UI_URL).toString(),
    )
    const externalOps = operatorPage.page.getByRole('list', { name: 'Внешние операции' })
    await expect(externalOps).toBeVisible({ timeout: 30_000 })
    for (const operation of mainDbOps) {
      await expect(externalOps).toContainText(operation.operationId)
      await expect(externalOps).toContainText(operation.correlationId)
    }
    await operatorPage.page.goto(
      new URL(`/external-service/results?businessTaskId=${taskId}`, MAIN_UI_URL).toString(),
    )
    const externalResults = operatorPage.page.getByRole('list', { name: 'Внешние результаты' })
    await expect(externalResults).toContainText(chain.primaryResultId, { timeout: 30_000 })
    await expect(externalResults).toContainText(chain.correctedResultId)
    await operatorPage.page.goto(
      new URL('/external-service/audit?action=RESULTS_RELEASED', MAIN_UI_URL).toString(),
    )
    const externalAudit = operatorPage.page.getByRole('list', { name: 'Внешний аудит' })
    await expect(externalAudit).toContainText(chain.primaryResultId, { timeout: 30_000 })
    await expect(externalAudit).toContainText(chain.correctedResultId)
    await expect(externalAudit).toContainText('owner')

    // --- П16.6: руководитель читает ту же историю без изменяющих controls -----
    await loginInternal(managerPage, INTERNAL_USERS.manager)
    await managerPage.page.goto(new URL(`/tasks/${taskId}`, MAIN_UI_URL).toString())
    await expect(managerPage.page.getByRole('heading', { level: 1, name: chain.title })).toBeVisible()
    const historyRegion = managerPage.page.getByRole('region', { name: 'История задания' })
    await expect(historyRegion).toContainText('Задание создано', { timeout: 30_000 })
    await expect(historyRegion).toContainText('Постоянная ошибка содержимого')
    await expect(historyRegion).toContainText('Ручной повтор оператором')
    await expect(historyRegion).toContainText('Приём подтверждён')
    await expect(historyRegion).toContainText('Получен результат')
    await expect(historyRegion).toContainText('Ошибка исполнения')
    await expect(historyRegion).toContainText(chain.correctedErrorMessage)
    await expect(historyRegion).toContainText('Ручное закрытие оператором')
    await expect(historyRegion).toContainText(`Причина: ${chain.closeReason}`)
    await expect(historyRegion).toContainText('Источник: operator')
    await expect(historyRegion).toContainText('Источник: initiator')
    await expectNoMutatingControls(managerPage.page, 'история задания руководителя')
    // Руководитель открывает внешний аудит сценария — тоже без изменяющих controls.
    await managerPage.page.goto(
      new URL('/external-service/audit?action=CORRECTED_RESULT_CREATED', MAIN_UI_URL).toString(),
    )
    const managerAudit = managerPage.page.getByRole('list', { name: 'Внешний аудит' })
    await expect(managerAudit).toContainText(chain.correctedResultId, { timeout: 30_000 })
    await expect(managerAudit).toContainText('owner')
    await expectNoMutatingControls(managerPage.page, 'внешний аудит руководителя')

    // --- П16.7: владелец видит аудит сценария в консоли с автором и временем --
    await loginOwner(ownerPage)
    await ownerPage.page.goto(new URL('/audit?action=SCENARIO_CHANGED', CONSOLE_URL).toString())
    const scenarioRow = ownerPage.page.locator('tbody tr').first()
    await expect(scenarioRow).toContainText('Смена пресета', { timeout: 30_000 })
    await expect(scenarioRow).toContainText('MANUAL_RESULT_DELIVERY')
    await expect(scenarioRow).toContainText('owner')
    await ownerPage.page.goto(new URL('/audit?action=CORRECTED_RESULT_CREATED', CONSOLE_URL).toString())
    const createdRow = ownerPage.page.locator('tbody tr').first()
    await expect(createdRow).toContainText('Создан исправленный результат', { timeout: 30_000 })
    await expect(createdRow).toContainText('owner')
    await expect(createdRow.locator('code', { hasText: chain.correctedResultId })).toBeVisible()
    await ownerPage.page.goto(new URL('/audit?action=RESULTS_RELEASED', CONSOLE_URL).toString())
    const releasedRow = ownerPage.page.locator('tbody tr').first()
    await expect(releasedRow).toContainText('Ручная доставка результатов', { timeout: 30_000 })
    await expect(releasedRow).toContainText('owner')
    await expect(releasedRow.locator('code', { hasText: chain.correctedResultId })).toBeVisible()

    operatorPage.assertClean('оператор: история и внешние журналы')
    managerPage.assertClean('руководитель: read-only история и аудит')
    ownerPage.assertClean('владелец: внешний аудит сценария')
  } finally {
    await Promise.all([
      operatorPage.page.context().close(),
      managerPage.page.context().close(),
      ownerPage.page.context().close(),
      disposeAll([initiator.ctx, operatorCtx.ctx, owner]),
    ])
  }
})
