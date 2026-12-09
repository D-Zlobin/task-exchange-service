import { randomUUID } from 'node:crypto'
import { expect, test } from '@playwright/test'
import {
  disposeAll,
  expectApiError,
  getJson,
  loginMainContext,
  loginOwnerContext,
  type HistoryEntry,
  type ExternalTaskDetail,
  type PageMeta,
  type TaskDetails,
} from '../support/api'
import {
  INTERNAL_USERS,
  MAIN_UI_URL,
  isConsoleHttpStatus,
  loginInternal,
  newTrackedPage,
  type TrackedPage,
} from '../support/browser'
import { ALL_SERVICES, ensureServicesUp } from '../support/compose'
import {
  countHistoryEvents,
  createTask,
  getEmulatorTaskStats,
  getOperatorTask,
  getQueueRow,
  getReceivedResults,
  listEmulatorResults,
  listOperatorOperations,
  listOperatorResults,
  retryTaskAsOperator,
  setScenario,
  waitFor,
  waitForActualOutcome,
  waitForOperatorTask,
} from '../support/delivery'
import {
  auditEntriesForResult,
  countActionKeys,
  countAllHistoryEvents,
  countReceivedResultsByChannel,
  createCorrectedCopy,
  createCorrectedResult,
  csvTaskIds,
  epochSeconds,
  findReportItems,
  getActualResultPointer,
  getExecutionsReportCsv,
  getManualClosureRow,
  getResultReceiptSnapshot,
  listHistoryEvents,
  listOperatorExternalAudit,
  listOwnerAudit,
  listReportTaskIds,
  manualCloseRaw,
  releaseResults,
  retryRaw,
} from './support/corrected-results'

/**
 * Интеграционный набор WP-04-16: оставшиеся серверные и сквозные части
 * П05, П08, П10, П11 и П12 (docs/spec/06-acceptance-tests.md) на реальных
 * backend/emulator/PostgreSQL проектного Compose. UI-сценарии волны 3E
 * (delivery-ui.spec.ts) здесь не дублируются: каждый сценарий связывает
 * исправленные результаты и ручные действия с актуальными JSON/CSV-отчётами
 * фактического успеха (WP-04-02), независимым внешним аудитом (WP-04-05),
 * журналами эмулятора и независимыми проверками чтения из PostgreSQL.
 * UI применяется там, где его требует приёмка: понятная ошибка исполнения
 * при зелёном приёме (П05.7) и одновременные «Выполнено» + «Требуется
 * исправленная копия» (П08.10).
 *
 * Повторный запуск не требует ручной очистки: уникальные UUID/ключи прогона,
 * пресет эмулятора восстанавливается в NORMAL после каждого теста, отчёты и
 * аудит читаются в окне текущего прогона (from/since).
 */

const RUN = randomUUID().slice(0, 8)
const FRAGMENT = `E2E-WP0416-${RUN}`

/** Окно отчётов/аудита прогона: чуть раньше старта теста, UTC ISO. */
function reportWindowStart(): string {
  return new Date(Date.now() - 60_000).toISOString()
}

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
// П05.7: после успеха владелец создаёт ошибку исполнения — зелёный приём
// сохраняется, инициатор видит понятную ошибку, JSON/CSV-отчёты обновляются
// ---------------------------------------------------------------------------

test('1. П05: исправленная ошибка исполнения сохраняет зелёный приём и убирает задание из отчётов', async ({
  browser,
}) => {
  const since = reportWindowStart()
  const owner = await loginOwnerContext()
  const initiator = await loginMainContext('initiator')
  const operator = await loginMainContext('operator')
  const errorMessage = `Исполнение отклонено внешним контролем: контрольная сумма не совпала (${RUN})`
  let page: TrackedPage | null = null
  try {
    await setScenario(owner, 'NORMAL')
    const title = `${FRAGMENT} p05-corrected-failure`
    const task = await createTask(initiator.ctx, title, 'успех, затем исправленная ошибка исполнения')
    const taskId = task.businessTaskId
    await waitForActualOutcome(operator.ctx, taskId, 'SUCCESS', 60_000)

    // Успешное задание — ровно одна строка общего отчёта и собственного отчёта инициатора.
    const generalItems = await findReportItems(operator.ctx, taskId, { from: since })
    expect(generalItems, 'общий JSON-отчёт содержит задание ровно один раз').toHaveLength(1)
    expect(generalItems[0].title).toBe(title)
    expect(generalItems[0].initiatorLogin).toBe('initiator')
    expect(generalItems[0].manualClosePreceded, 'закрытия не было').toBe(false)
    expect(generalItems[0].manualClosedAt).toBeNull()
    expect(generalItems[0].manualCloseReason).toBeNull()
    expect(epochSeconds(generalItems[0].succeededAt)).toBeGreaterThanOrEqual(epochSeconds(since))
    expect(
      await findReportItems(initiator.ctx, taskId, { scope: 'mine', from: since }),
      'собственный отчёт инициатора содержит задание',
    ).toHaveLength(1)

    // CSV — тот же dataset: заголовок контракта и построчное совпадение полей с JSON.
    const csv = await getExecutionsReportCsv(operator.ctx, { from: since })
    expect(csv.split('\r\n')[0], 'заголовок CSV').toBe(
      'businessTaskId,title,initiatorLogin,occurredAt,succeededAt,manualClosePreceded,manualClosedAt,manualCloseReason',
    )
    const csvRow = csv.split('\r\n').find((line) => line.startsWith(taskId))
    expect(csvRow, 'CSV содержит строку задания').toBeTruthy()
    const csvFields = csvRow!.split(',')
    expect(csvFields, 'поля строки без экранирования (запятых в значениях нет)').toHaveLength(8)
    expect(csvFields[0]).toBe(taskId)
    expect(csvFields[1]).toBe(title)
    expect(csvFields[2]).toBe('initiator')
    expect(
      Math.abs(epochSeconds(csvFields[3]) - epochSeconds(generalItems[0].occurredAt)),
      'occurredAt CSV совпадает с JSON',
    ).toBeLessThan(0.001)
    expect(
      Math.abs(epochSeconds(csvFields[4]) - epochSeconds(generalItems[0].succeededAt)),
      'succeededAt CSV совпадает с JSON',
    ).toBeLessThan(0.001)
    expect(csvFields[5], 'признак закрытия в CSV').toBe('false')
    expect(csvFields[6], 'время закрытия пусто').toBe('')
    expect(csvFields[7], 'причина закрытия пуста').toBe('')

    // Множества идентификаторов JSON и CSV совпадают. На сохранённых томах
    // фоновая доставка старого результата может вклиниться между двумя
    // чтениями и сдвинуть succeededAt чужого задания, поэтому при расхождении
    // пара перечитывается один раз — ожидание эквивалентности не ослабляется.
    const sortedUnique = (ids: string[]) => [...new Set(ids)].sort()
    let csvIdsNow = csvTaskIds(await getExecutionsReportCsv(operator.ctx, { from: since }))
    let jsonIdsNow = await listReportTaskIds(operator.ctx, { from: since })
    if (sortedUnique(csvIdsNow).join('\n') !== sortedUnique(jsonIdsNow).join('\n')) {
      csvIdsNow = csvTaskIds(await getExecutionsReportCsv(operator.ctx, { from: since }))
      jsonIdsNow = await listReportTaskIds(operator.ctx, { from: since })
    }
    expect(sortedUnique(csvIdsNow), 'множества идентификаторов JSON и CSV совпадают').toEqual(
      sortedUnique(jsonIdsNow),
    )

    // Владелец создаёт исправленный результат с ошибкой исполнения; повтор ключа — без второй записи.
    const statsBefore = await getEmulatorTaskStats(taskId)
    expect(statsBefore.executions, 'до исправления ровно одно бизнес-исполнение').toBe(1)
    const createKey = randomUUID()
    const createBody = { outcome: 'FAILURE' as const, errorMessage, occurredAt: new Date().toISOString() }
    const { view: corrected } = await createCorrectedResult(owner, taskId, createBody, createKey)
    expect(corrected.source).toBe('CORRECTED')
    expect(corrected.outcome).toBe('FAILURE')
    const replay = await createCorrectedResult(owner, taskId, createBody, createKey)
    expect(replay.view.resultId, 'идемпотентный повтор возвращает прежний resultId').toBe(corrected.resultId)
    const emulatorResults = await listEmulatorResults(owner, taskId)
    expect(emulatorResults, 'в журнале два результата: первичный и исправленный').toHaveLength(2)
    expect(emulatorResults.filter((entry) => entry.source === 'EXECUTION')).toHaveLength(1)
    expect(
      emulatorResults.find((entry) => entry.source === 'CORRECTED')?.resultId,
      'исправленный результат — новая запись с новым resultId',
    ).toBe(corrected.resultId)

    // Автодоставка NORMAL: актуальный исход стал ошибкой, приём остался подтверждённым.
    const failedCard = await waitForActualOutcome(operator.ctx, taskId, 'FAILURE', 60_000)
    expect(failedCard.acceptConfirmed, 'подтверждение приёма сохранено').toBe(true)

    // Карточка инициатора (API): зелёный статус и понятное сообщение без внутренних деталей.
    const details = await getJson<TaskDetails>(
      initiator.ctx,
      `/api/tasks/${taskId}`,
    )
    expect(details.userStatus, 'зелёный статус приёма сохранён').toBe('DONE')
    expect(details.acceptance.confirmed).toBe(true)
    expect(details.actualResult.outcome).toBe('FAILURE')
    expect(details.actualResult.userMessage, 'понятное сообщение об ошибке').toBe(errorMessage)
    expect(details.actualResult.payload).toBeNull()

    // Карточка инициатора (UI, П05.7): «Выполнено» и блок ошибки одновременно.
    page = await newTrackedPage(browser, { ignoreConsoleError: isConsoleHttpStatus(401) })
    await loginInternal(page, INTERNAL_USERS.initiator)
    await page.page.goto(new URL(`/tasks/${taskId}`, MAIN_UI_URL).toString())
    await expect(page.page.locator('article.task-card')).toBeVisible()
    await expect(page.page.locator('.task-status--done')).toHaveText('Выполнено')
    await expect(page.page.getByRole('region', { name: 'Приём задания' })).toContainText(
      'Приём подтверждён',
    )
    const actualBlock = page.page.getByRole('region', { name: 'Фактический результат' })
    await expect(actualBlock).toContainText('Исполнение завершилось ошибкой')
    await expect(actualBlock).toContainText(errorMessage)
    expect(await actualBlock.textContent(), 'без stack trace и внутренних деталей').not.toMatch(
      /Exception|stackTrace|Caused by|at com\.secreate/,
    )
    page.assertClean('П05: исправленная ошибка при зелёном приёме')

    // Актуальные отчёты обновились: задания нет ни в общем, ни в CSV, ни в собственном.
    expect(
      await findReportItems(operator.ctx, taskId, { from: since }),
      'общий JSON-отчёт больше не содержит задание',
    ).toHaveLength(0)
    expect(
      csvTaskIds(await getExecutionsReportCsv(operator.ctx, { from: since })),
      'CSV больше не содержит задание',
    ).not.toContain(taskId)
    expect(await findReportItems(initiator.ctx, taskId, { scope: 'mine', from: since })).toHaveLength(0)

    // Независимые журналы: указатель актуальности на ошибку, оба получения и события сохранены.
    expect(await getActualResultPointer(taskId)).toEqual({
      resultId: corrected.resultId,
      outcome: 'FAILURE',
    })
    const receipts = await getReceivedResults(taskId)
    expect(receipts.length, 'оба получения сохранены').toBeGreaterThanOrEqual(2)
    expect(new Set(receipts.map((entry) => entry.resultId))).toEqual(
      new Set(emulatorResults.map((entry) => entry.resultId)),
    )
    expect(
      await countHistoryEvents(taskId, 'RESULT_RECEIVED'),
      'история хранит оба получения и допустимые дубли сверки',
    ).toBeGreaterThanOrEqual(2)

    // Внешний аудит: создание (владелец) и автоматическая доставка (SYSTEM) с автором и временем.
    const createdEntries = auditEntriesForResult(
      await listOwnerAudit(owner, { action: 'CORRECTED_RESULT_CREATED', since }),
      corrected.resultId,
    )
    expect(createdEntries, 'создание исправленного результата в аудите').toHaveLength(1)
    expect(createdEntries[0].actor).toBe('owner')
    expect(createdEntries[0].actorKind).toBe('USER')
    expect(epochSeconds(createdEntries[0].occurredAt)).toBeGreaterThanOrEqual(epochSeconds(since))
    const deliveredEntries = auditEntriesForResult(
      await listOwnerAudit(owner, { action: 'RESULT_DELIVERED', since }),
      corrected.resultId,
    )
    expect(deliveredEntries, 'автоматическая доставка исправленного результата в аудите').toHaveLength(1)
    expect(deliveredEntries[0].actor).toBe('SYSTEM')
    expect(deliveredEntries[0].actorKind).toBe('SYSTEM')

    // Оператор видит создание через read-only прокси основного backend.
    const proxyCreated = auditEntriesForResult(
      await listOperatorExternalAudit(operator.ctx, { action: 'CORRECTED_RESULT_CREATED', since }),
      corrected.resultId,
    )
    expect(proxyCreated, 'создание видно оператору через прокси').toHaveLength(1)
    expect(proxyCreated[0].actor).toBe('owner')

    // Счётчик бизнес-исполнений не изменился.
    expect((await getEmulatorTaskStats(taskId)).executions, 'исполнение по-прежнему одно').toBe(1)
    const externalTask = await getJson<ExternalTaskDetail>(owner, `/management/api/tasks/${taskId}`)
    expect(externalTask.executionsTotal).toBe(1)
  } finally {
    if (page) await page.page.context().close()
    await disposeAll([owner, initiator.ctx, operator.ctx])
  }
})

// ---------------------------------------------------------------------------
// П08.4–6: постоянно отклонённое задание получает успешно доставленную
// исправленную копию; оригинал неизменен и вне отчёта
// ---------------------------------------------------------------------------

test('2. П08: исправленная копия постоянно отклонённого задания успешно доставляется', async () => {
  const since = reportWindowStart()
  const owner = await loginOwnerContext()
  const initiator = await loginMainContext('initiator')
  const operator = await loginMainContext('operator')
  try {
    await setScenario(owner, 'PERMANENT_CONTENT_REJECTION')
    const originalTitle = `${FRAGMENT} p08-original`
    const original = await createTask(
      initiator.ctx,
      originalTitle,
      'оригинал с постоянным отказом содержимого',
    )
    const originalId = original.businessTaskId
    await waitForOperatorTask(
      operator.ctx,
      originalId,
      'постоянная ошибка содержимого, автоматические повторы прекращены',
      (task) => task.exchangeState === 'ACTION_REQUIRED' && task.lastErrorClass === 'PERMANENT_CONTENT',
      60_000,
    )
    const originalDetails = await getJson<TaskDetails>(
      initiator.ctx,
      `/api/tasks/${originalId}`,
    )
    expect(originalDetails.userStatus).toBe('ACTION_REQUIRED')
    expect(originalDetails.requiredAction.type).toBe('CORRECTED_COPY_REQUIRED')
    expect(originalDetails.acceptance.confirmed).toBe(false)
    const originalHistoryBefore = await countAllHistoryEvents(originalId)

    // NORMAL выбирается до создания копии (шаг П08.6): планировщик доставляет
    // новые задания примерно раз в секунду, поэтому создание копии под пресетом
    // постоянного отказа давало бы недетерминированную гонку с переключением.
    await setScenario(owner, 'NORMAL')

    // Инициатор создаёт исправленную копию: новый идентификатор и ссылка на оригинал.
    const copyTitle = `${FRAGMENT} p08-corrected-copy`
    const copy = await createCorrectedCopy(
      initiator.ctx,
      originalId,
      copyTitle,
      'исправленное содержимое копии',
    )
    expect(copy.businessTaskId, 'копия — новое самостоятельное задание').not.toBe(originalId)
    expect(copy.correctedFromTaskId, 'копия ссылается на оригинал').toBe(originalId)
    expect(copy.title).toBe(copyTitle)

    // Оригинал не изменился: состояние, постоянная ошибка и история прежние.
    const originalAfter = await getOperatorTask(operator.ctx, originalId)
    expect(originalAfter.title).toBe(originalTitle)
    expect(originalAfter.exchangeState).toBe('ACTION_REQUIRED')
    expect(originalAfter.lastErrorClass).toBe('PERMANENT_CONTENT')
    expect(
      await countAllHistoryEvents(originalId),
      'создание копии не пополняет историю оригинала',
    ).toBe(originalHistoryBefore)

    // Копия успешно доставляется под NORMAL с первой операции.
    await waitForActualOutcome(operator.ctx, copy.businessTaskId, 'SUCCESS', 60_000)

    // Отчёты: копия присутствует одной строкой, оригинал отсутствует.
    const copyItems = await findReportItems(operator.ctx, copy.businessTaskId, { from: since })
    expect(copyItems, 'копия в общем отчёте ровно один раз').toHaveLength(1)
    expect(copyItems[0].title).toBe(copyTitle)
    expect(copyItems[0].manualClosePreceded).toBe(false)
    expect(
      await findReportItems(operator.ctx, originalId, { from: since }),
      'оригинал без фактического успеха вне отчёта',
    ).toHaveLength(0)
    const csvIds = csvTaskIds(await getExecutionsReportCsv(operator.ctx, { from: since }))
    expect(csvIds).toContain(copy.businessTaskId)
    expect(csvIds).not.toContain(originalId)

    // Независимые журналы эмулятора: у оригинала один постоянный отказ без исполнения,
    // у копии — одна принятая операция, одно исполнение и один результат.
    const originalStats = await getEmulatorTaskStats(originalId)
    expect(originalStats.operations).toBe(1)
    expect(originalStats.permanentRejections).toBe(1)
    expect(originalStats.executions).toBe(0)
    expect(originalStats.results).toBe(0)
    const copyStats = await getEmulatorTaskStats(copy.businessTaskId)
    expect(copyStats.operations).toBe(1)
    expect(copyStats.acceptedOperations).toBe(1)
    expect(copyStats.executions).toBe(1)
    expect(copyStats.results).toBe(1)

    // Автоматическая доставка результата копии зафиксирована во внешнем аудите (SYSTEM).
    const copyResults = await listEmulatorResults(owner, copy.businessTaskId)
    expect(copyResults).toHaveLength(1)
    const deliveredEntries = auditEntriesForResult(
      await listOwnerAudit(owner, { action: 'RESULT_DELIVERED', since }),
      copyResults[0].resultId,
    )
    expect(deliveredEntries, 'доставка результата копии в аудите').toHaveLength(1)
    expect(deliveredEntries[0].actor).toBe('SYSTEM')
    expect(deliveredEntries[0].actorKind).toBe('SYSTEM')
  } finally {
    await disposeAll([owner, initiator.ctx, operator.ctx])
  }
})

// ---------------------------------------------------------------------------
// П08.8–10: зелёный приём оригинала сочетается с блоком «Требуется
// исправленная копия» после ручного retry оператора в permanent preset
// ---------------------------------------------------------------------------

test('3. П08: зелёный приём оригинала сочетается с блоком исправленной копии после ручного retry', async ({
  browser,
}) => {
  const owner = await loginOwnerContext()
  const initiator = await loginMainContext('initiator')
  const operator = await loginMainContext('operator')
  let page: TrackedPage | null = null
  try {
    await setScenario(owner, 'MANUAL_RESULT_DELIVERY')
    const title = `${FRAGMENT} p08-accepted-manual-retry`
    const task = await createTask(
      initiator.ctx,
      title,
      'приём подтверждён, результат удержан ручным пресетом',
    )
    const taskId = task.businessTaskId
    await waitForOperatorTask(
      operator.ctx,
      taskId,
      'приём подтверждён, фактический результат ожидается',
      (current) => current.acceptConfirmed && current.exchangeState === 'PENDING_RESULT',
      60_000,
    )
    const held = await listEmulatorResults(owner, taskId)
    expect(held, 'результат сохранён эмулятором и удержан до release').toHaveLength(1)
    expect(held[0].delivery.status, 'результат ещё не доставлен').not.toBe('DELIVERED')

    // Ручной retry оператора в пресете постоянного отказа: новая операция отклонена.
    await setScenario(owner, 'PERMANENT_CONTENT_REJECTION')
    await retryTaskAsOperator(operator.ctx, taskId)
    const card = await waitForOperatorTask(
      operator.ctx,
      taskId,
      'постоянная ошибка содержимого после ручного retry',
      (current) =>
        current.exchangeState === 'ACTION_REQUIRED' && current.lastErrorClass === 'PERMANENT_CONTENT',
      30_000,
    )
    expect(card.attemptCount, 'две операции доставки: автоматическая и ручная').toBe(2)
    expect(card.acceptConfirmed, 'приём остался подтверждённым').toBe(true)

    // API инициатора: одновременно зелёный приём и требование исправленной копии.
    const details = await getJson<TaskDetails>(
      initiator.ctx,
      `/api/tasks/${taskId}`,
    )
    expect(details.userStatus, 'зелёный статус приёма сохранён').toBe('DONE')
    expect(details.acceptance.confirmed).toBe(true)
    expect(details.requiredAction.type).toBe('CORRECTED_COPY_REQUIRED')
    expect(details.actualResult.outcome, 'фактический результат ещё не получен').toBe('NOT_CONFIRMED')

    // UI инициатора (П08.10): «Выполнено» и «Требуется исправленная копия» одновременно.
    page = await newTrackedPage(browser, { ignoreConsoleError: isConsoleHttpStatus(401) })
    await loginInternal(page, INTERNAL_USERS.initiator)
    await page.page.goto(new URL(`/tasks/${taskId}`, MAIN_UI_URL).toString())
    await expect(page.page.locator('article.task-card')).toBeVisible()
    await expect(page.page.locator('.task-status--done')).toHaveText('Выполнено')
    await expect(page.page.getByRole('region', { name: 'Приём задания' })).toContainText(
      'Приём подтверждён',
    )
    await expect(page.page.getByRole('region', { name: 'Требуемое действие' })).toContainText(
      'Требуется исправленная копия',
    )
    page.assertClean('П08: зелёный приём и требование исправленной копии')

    // Журнал операций: первая принята, вторая отклонена постоянной ошибкой содержимого.
    const operations = await listOperatorOperations(operator.ctx, taskId)
    expect(operations).toHaveLength(2)
    const byStart = [...operations].sort((a, b) => a.startedAt.localeCompare(b.startedAt))
    expect(byStart.map((operation) => operation.outcome)).toEqual(['ACCEPTED', 'PERMANENT_REJECTION'])

    // Независимые журналы эмулятора: одно исполнение, отказ его не переписал.
    const stats = await getEmulatorTaskStats(taskId)
    expect(stats.operations).toBe(2)
    expect(stats.acceptedOperations).toBe(1)
    expect(stats.permanentRejections).toBe(1)
    expect(stats.executions, 'бизнес-исполнение одно').toBe(1)
    const externalTask = await getJson<ExternalTaskDetail>(owner, `/management/api/tasks/${taskId}`)
    expect(externalTask.status, 'сохранённое исполнение не переписано отказом').toBe(
      'EXECUTION_SUCCEEDED',
    )
    expect(externalTask.executionsTotal).toBe(1)
  } finally {
    if (page) await page.page.context().close()
    await disposeAll([owner, initiator.ctx, operator.ctx])
  }
})

// ---------------------------------------------------------------------------
// П10.8/П10.10: ручное закрытие без факта не входит в отчёт; актуальный
// успех запрещает retry и close
// ---------------------------------------------------------------------------

test('4. П10: закрытие без факта вне отчёта; актуальный успех запрещает retry и close', async () => {
  const since = reportWindowStart()
  const owner = await loginOwnerContext()
  const initiator = await loginMainContext('initiator')
  const operator = await loginMainContext('operator')
  try {
    await setScenario(owner, 'UNAVAILABLE')
    const closedTitle = `${FRAGMENT} p10-manual-close`
    const closed = await createTask(
      initiator.ctx,
      closedTitle,
      'задание недоступного сервиса, закрывается оператором без факта',
    )
    const closedId = closed.businessTaskId
    await waitForOperatorTask(
      operator.ctx,
      closedId,
      'временные повторы при недоступном сервисе',
      (task) => task.exchangeState === 'PENDING_RETRY' && task.attemptCount >= 1,
      60_000,
    )
    const reason = `Внешний сервис недоступен, ожидание прекращено (${RUN})`
    const closeRaw = await manualCloseRaw(operator.ctx, closedId, reason)
    expect(closeRaw.status, `ручное закрытие → ${closeRaw.status} (${closeRaw.raw})`).toBe(200)

    expect((await getQueueRow(closedId))?.exchangeState).toBe('MANUALLY_CLOSED')
    const closure = await getManualClosureRow(closedId)
    expect(closure?.closedBy, 'автор закрытия — оператор').toBe('operator')
    expect(closure?.reason).toBe(reason)
    const closedCard = await getOperatorTask(operator.ctx, closedId)
    expect(closedCard.actualOutcome, 'закрытие не подделывает факт исполнения').toBe('NOT_CONFIRMED')

    // Закрытое без факта отсутствует во всех актуальных отчётах.
    expect(
      await findReportItems(operator.ctx, closedId, { from: since }),
      'общий JSON-отчёт не содержит закрытое без факта',
    ).toHaveLength(0)
    expect(csvTaskIds(await getExecutionsReportCsv(operator.ctx, { from: since }))).not.toContain(
      closedId,
    )
    expect(await findReportItems(initiator.ctx, closedId, { scope: 'mine', from: since })).toHaveLength(
      0,
    )

    // П10.10: на другом задании актуальный успех запрещает оба действия.
    await setScenario(owner, 'NORMAL')
    const successTitle = `${FRAGMENT} p10-actual-success`
    const success = await createTask(
      initiator.ctx,
      successTitle,
      'успешное задание с актуальным фактическим успехом',
    )
    const successId = success.businessTaskId
    await waitForActualOutcome(operator.ctx, successId, 'SUCCESS', 60_000)
    expect(
      await findReportItems(operator.ctx, successId, { from: since }),
      'успешное задание в отчёте',
    ).toHaveLength(1)

    const retryKey = randomUUID()
    expectApiError(await retryRaw(operator.ctx, successId, retryKey), 409, 'INVALID_STATE_TRANSITION')
    const closeDeniedKey = randomUUID()
    expectApiError(
      await manualCloseRaw(operator.ctx, successId, `Попытка закрытия успешного (${RUN})`, closeDeniedKey),
      409,
      'INVALID_STATE_TRANSITION',
    )

    // Отказавшие ключи не расходованы, события не созданы, состояние и отчёт не изменились.
    expect(await countActionKeys('RETRY', successId, retryKey), 'ключ retry не расходован').toBe(0)
    expect(await countActionKeys('MANUAL_CLOSE', successId, closeDeniedKey), 'ключ close не расходован').toBe(0)
    expect(await countHistoryEvents(successId, 'RETRY_REQUESTED')).toBe(0)
    expect(await countHistoryEvents(successId, 'MANUALLY_CLOSED')).toBe(0)
    expect((await getOperatorTask(operator.ctx, successId)).actualOutcome).toBe('SUCCESS')
    expect(await findReportItems(operator.ctx, successId, { from: since })).toHaveLength(1)
  } finally {
    await disposeAll([owner, initiator.ctx, operator.ctx])
  }
})

// ---------------------------------------------------------------------------
// П11: поздний успех после ручного закрытия входит в отчёт с признаком
// закрытия; история сохраняет обе записи
// ---------------------------------------------------------------------------

test('5. П11: поздний успех после закрытия входит в отчёт с признаком закрытия', async () => {
  const since = reportWindowStart()
  const owner = await loginOwnerContext()
  const initiator = await loginMainContext('initiator')
  const operator = await loginMainContext('operator')
  try {
    await setScenario(owner, 'MANUAL_RESULT_DELIVERY')
    const title = `${FRAGMENT} p11-late-success`
    const task = await createTask(initiator.ctx, title, 'результат удержан до ручного закрытия')
    const taskId = task.businessTaskId
    await waitForOperatorTask(
      operator.ctx,
      taskId,
      'приём подтверждён, результат удержан владельцем',
      (current) => current.acceptConfirmed && current.exchangeState === 'PENDING_RESULT',
      60_000,
    )
    const held = await listEmulatorResults(owner, taskId)
    expect(held).toHaveLength(1)
    const heldResult = held[0]
    expect(heldResult.outcome).toBe('SUCCESS')
    expect(heldResult.delivery.status, 'результат ещё не доставлен').not.toBe('DELIVERED')

    // Оператор закрывает задание без полученного результата.
    const reason = `Ожидание внешнего результата прекращено (${RUN})`
    const closeRaw = await manualCloseRaw(operator.ctx, taskId, reason)
    expect(closeRaw.status, `ручное закрытие → ${closeRaw.status} (${closeRaw.raw})`).toBe(200)
    const closure = await getManualClosureRow(taskId)
    expect(closure, 'запись закрытия сохранена').not.toBeNull()

    // Владелец доставляет отложенный успешный результат после закрытия.
    const release = await releaseResults(owner, [heldResult.resultId])
    expect(release.deliveries).toHaveLength(1)
    expect(release.deliveries[0].resultId).toBe(heldResult.resultId)
    expect(release.deliveries[0].deliveredAt, 'время доставки зафиксировано').toBeTruthy()

    // Поздний результат принят: фактический исход успешен, закрытие не переписано.
    const lateCard = await waitForOperatorTask(
      operator.ctx,
      taskId,
      'поздний успех после ручного закрытия',
      (current) => current.actualOutcome === 'SUCCESS',
      60_000,
    )
    expect(lateCard.exchangeState, 'ручное закрытие не отменяется результатом').toBe('MANUALLY_CLOSED')
    expect(lateCard.manuallyClosed?.reason).toBe(reason)

    // Отчёт: задание включено с признаком и данными предшествующего закрытия.
    const items = await findReportItems(operator.ctx, taskId, { from: since })
    expect(items, 'поздний успех входит в отчёт одной строкой').toHaveLength(1)
    expect(items[0].manualClosePreceded, 'признак предшествующего закрытия').toBe(true)
    expect(items[0].manualCloseReason).toBe(reason)
    expect(items[0].manualClosedAt).not.toBeNull()
    expect(
      Math.abs(epochSeconds(items[0].manualClosedAt!) - closure!.closedAtEpoch),
      'время закрытия в отчёте совпадает с записью',
    ).toBeLessThan(1)
    expect(
      epochSeconds(items[0].succeededAt),
      'успех получен после закрытия',
    ).toBeGreaterThanOrEqual(closure!.closedAtEpoch)
    expect(
      Math.abs(epochSeconds(items[0].occurredAt) - epochSeconds(heldResult.occurredAt)),
      'occurredAt отчёта — от доставленного результата',
    ).toBeLessThan(1)

    // CSV содержит ту же строку с признаком закрытия и причиной.
    const csv = await getExecutionsReportCsv(operator.ctx, { from: since })
    const csvRow = csv.split('\r\n').find((line) => line.startsWith(taskId))
    expect(csvRow, 'CSV содержит строку позднего успеха').toBeTruthy()
    expect(csvRow!).toContain(',true,')
    expect(csvRow!).toContain(reason)

    // История хранит обе записи в исходном порядке и не переписывает прошлое.
    const closeEvents = await listHistoryEvents(taskId, 'MANUALLY_CLOSED')
    const receiptEvents = await listHistoryEvents(taskId, 'RESULT_RECEIVED')
    expect(closeEvents, 'одна запись закрытия').toHaveLength(1)
    expect(closeEvents[0].actor).toBe('operator')
    expect(
      receiptEvents.length,
      'получение результата сохранено; дубли плановой сверки допустимы',
    ).toBeGreaterThanOrEqual(1)
    expect(
      closeEvents[0].atEpoch,
      'закрытие предшествует позднему результату',
    ).toBeLessThanOrEqual(receiptEvents[0].atEpoch)
    const history = await getJson<PageMeta & { content: HistoryEntry[] }>(
      initiator.ctx,
      `/api/tasks/${taskId}/history?size=100`,
    )
    const historyTypes = history.content.map((entry) => entry.type)
    expect(historyTypes, 'история инициатора содержит оба события').toEqual(
      expect.arrayContaining(['MANUAL_CLOSE', 'RESULT_RECEIVED']),
    )

    // Внешний аудит: ручная доставка владельца с автором, временем и ссылкой на результат.
    const releasedEntries = auditEntriesForResult(
      await listOwnerAudit(owner, { action: 'RESULTS_RELEASED', since }),
      heldResult.resultId,
    )
    expect(releasedEntries, 'доставка отложенного результата в аудите').toHaveLength(1)
    expect(releasedEntries[0].actor).toBe('owner')
    expect(releasedEntries[0].actorKind).toBe('USER')
    expect(releasedEntries[0].resultIds).toEqual([heldResult.resultId])
    expect(epochSeconds(releasedEntries[0].occurredAt)).toBeGreaterThanOrEqual(epochSeconds(since))
  } finally {
    await disposeAll([owner, initiator.ctx, operator.ctx])
  }
})

// ---------------------------------------------------------------------------
// П12: повторный result_id, исправленный результат с более ранним
// occurred_at, актуальность последнего полученного, отчёт и неизменный
// счётчик исполнений; создание и каждая доставка — во внешнем аудите
// ---------------------------------------------------------------------------

test('6. П12: дубль result_id и исправленный результат с ранним occurred_at; актуален последний полученный', async () => {
  const since = reportWindowStart()
  const owner = await loginOwnerContext()
  const initiator = await loginMainContext('initiator')
  const operator = await loginMainContext('operator')
  try {
    await setScenario(owner, 'MANUAL_RESULT_DELIVERY')
    const title = `${FRAGMENT} p12-result-order`
    const task = await createTask(initiator.ctx, title, 'дубли и обратный порядок результатов')
    const taskId = task.businessTaskId
    await waitForOperatorTask(
      operator.ctx,
      taskId,
      'результат сохранён эмулятором и ожидает доставки',
      (current) => current.acceptConfirmed && current.exchangeState === 'PENDING_RESULT',
      60_000,
    )
    const held = await listEmulatorResults(owner, taskId)
    expect(held).toHaveLength(1)
    const first = held[0]
    expect(first.source).toBe('EXECUTION')
    expect(first.outcome).toBe('SUCCESS')

    // Первая доставка: актуальный успех и одна строка отчёта.
    const firstRelease = await releaseResults(owner, [first.resultId])
    expect(firstRelease.deliveries[0]?.resultId).toBe(first.resultId)
    await waitForActualOutcome(operator.ctx, taskId, 'SUCCESS', 60_000)
    expect(await findReportItems(operator.ctx, taskId, { from: since })).toHaveLength(1)

    // Намеренный дубль той же копии отдельной командой: новая запись получения
    // без неконтролируемых побочных эффектов.
    const duplicateRelease = await releaseResults(owner, [first.resultId])
    expect(duplicateRelease.deliveries).toHaveLength(1)
    await waitFor(
      'дубль результата сохранён основным приложением',
      async () => ((await countReceivedResultsByChannel(taskId, 'CALLBACK')) === 2 ? true : null),
      { timeoutMs: 30_000 },
    )
    const afterDuplicate = await getOperatorTask(operator.ctx, taskId)
    expect(afterDuplicate.actualOutcome).toBe('SUCCESS')
    expect(afterDuplicate.exchangeState).toBe('PROCESSING_COMPLETED')
    expect(
      await findReportItems(operator.ctx, taskId, { from: since }),
      'дубль не плодит строки отчёта',
    ).toHaveLength(1)

    // Исправленный результат: новый result_id, иной исход, более ранний occurred_at.
    const earlierOccurredAt = new Date(Date.parse(first.occurredAt) - 3_600_000).toISOString()
    const correctedMessage = `Исправленный исход: обработка отклонена контролем качества (${RUN})`
    const { view: corrected } = await createCorrectedResult(owner, taskId, {
      outcome: 'FAILURE',
      errorMessage: correctedMessage,
      occurredAt: earlierOccurredAt,
    })
    expect(corrected.resultId, 'новый result_id').not.toBe(first.resultId)
    const journal = await listEmulatorResults(owner, taskId)
    expect(journal.map((entry) => entry.source).sort()).toEqual(['CORRECTED', 'EXECUTION'])
    const correctedEntry = journal.find((entry) => entry.resultId === corrected.resultId)
    expect(correctedEntry, 'исправленный результат в журнале владельца').toBeTruthy()
    expect(
      epochSeconds(correctedEntry!.occurredAt),
      'occurred_at исправленного раньше первичного',
    ).toBeLessThan(epochSeconds(first.occurredAt))

    // Доставка исправленного: актуален последний полученный, а не поздний по occurred_at.
    const correctedRelease = await releaseResults(owner, [corrected.resultId])
    expect(correctedRelease.deliveries[0]?.resultId).toBe(corrected.resultId)
    await waitForActualOutcome(operator.ctx, taskId, 'FAILURE', 60_000)
    const inbound = await listOperatorResults(operator.ctx, taskId)
    const callbackInbound = inbound.filter((entry) => entry.channel === 'CALLBACK')
    expect(callbackInbound, 'все три callback-получения видны оператору').toHaveLength(3)
    const byReceiveSeq = [...callbackInbound].sort((a, b) => a.receiveSeq - b.receiveSeq)
    expect(byReceiveSeq.map((entry) => entry.resultId)).toEqual([
      first.resultId,
      first.resultId,
      corrected.resultId,
    ])
    expect(byReceiveSeq.map((entry) => entry.outcome)).toEqual(['SUCCESS', 'SUCCESS', 'FAILURE'])
    const actualEntry = byReceiveSeq[byReceiveSeq.length - 1]
    expect(actualEntry.resultId, 'актуален последний полученный результат').toBe(corrected.resultId)
    expect(
      epochSeconds(actualEntry.occurredAt),
      'актуальный результат имеет более ранний occurred_at, чем первый',
    ).toBeLessThan(epochSeconds(byReceiveSeq[0].occurredAt))
    expect(await getActualResultPointer(taskId)).toEqual({
      resultId: corrected.resultId,
      outcome: 'FAILURE',
    })

    // Карточка инициатора: понятная ошибка исправленного результата при зелёном приёме.
    const details = await getJson<TaskDetails>(
      initiator.ctx,
      `/api/tasks/${taskId}`,
    )
    expect(details.userStatus).toBe('DONE')
    expect(details.acceptance.confirmed).toBe(true)
    expect(details.actualResult.outcome).toBe('FAILURE')
    expect(details.actualResult.userMessage).toBe(correctedMessage)

    // Отчёт обновлён без удаления истории; число бизнес-исполнений не изменилось.
    expect(
      await findReportItems(operator.ctx, taskId, { from: since }),
      'актуальная ошибка исключает задание из отчёта',
    ).toHaveLength(0)
    const receiptSnapshot = await getResultReceiptSnapshot(taskId)
    expect(receiptSnapshot.callbackIds).toEqual([first.resultId, first.resultId, corrected.resultId])
    expect(
      receiptSnapshot.reconciliationIds.length,
      'не более одной копии сверки на результат',
    ).toBeLessThanOrEqual(2)
    expect(
      receiptSnapshot.reconciliationIds.every(
        (resultId) => resultId === first.resultId || resultId === corrected.resultId,
      ),
      'сверка копирует только известные результаты',
    ).toBe(true)
    expect(receiptSnapshot.totalReceipts, 'только три callback и допустимые копии сверки').toBe(
      3 + receiptSnapshot.reconciliationIds.length,
    )
    expect(receiptSnapshot.callbackHistoryEvents, 'история трёх callback не переписана').toBe(3)
    expect(receiptSnapshot.resultHistoryEvents, 'каждое получение имеет событие истории').toBe(
      receiptSnapshot.totalReceipts,
    )
    const stats = await getEmulatorTaskStats(taskId)
    expect(stats.executions, 'число бизнес-исполнений осталось равным одному').toBe(1)
    const externalTask = await getJson<ExternalTaskDetail>(owner, `/management/api/tasks/${taskId}`)
    expect(externalTask.executionsTotal).toBe(1)
    expect(externalTask.operationsTotal, 'доставка задания была одной операцией').toBe(1)

    // Внешний аудит: создание исправленного результата и каждая из трёх команд
    // доставки — отдельные записи с автором и временем.
    const createdEntries = auditEntriesForResult(
      await listOwnerAudit(owner, { action: 'CORRECTED_RESULT_CREATED', since }),
      corrected.resultId,
    )
    expect(createdEntries, 'создание исправленного результата в аудите').toHaveLength(1)
    expect(createdEntries[0].actor).toBe('owner')
    expect(createdEntries[0].actorKind).toBe('USER')

    const releasedEntries = (
      await listOwnerAudit(owner, { action: 'RESULTS_RELEASED', since })
    ).filter((entry) =>
      (entry.resultIds ?? []).some((id) => id === first.resultId || id === corrected.resultId),
    )
    expect(releasedEntries, 'три отдельные команды доставки в аудите').toHaveLength(3)
    expect(releasedEntries.map((entry) => entry.resultIds)).toEqual([
      [first.resultId],
      [first.resultId],
      [corrected.resultId],
    ])
    for (const entry of releasedEntries) {
      expect(entry.actor, 'автор каждой доставки — владелец').toBe('owner')
      expect(entry.actorKind).toBe('USER')
      expect(epochSeconds(entry.occurredAt)).toBeGreaterThanOrEqual(epochSeconds(since))
    }

    // Ручной пресет: автоматических доставок (SYSTEM) этих результатов нет.
    const automaticDeliveries = await listOwnerAudit(owner, { action: 'RESULT_DELIVERED', since })
    expect(auditEntriesForResult(automaticDeliveries, first.resultId)).toHaveLength(0)
    expect(auditEntriesForResult(automaticDeliveries, corrected.resultId)).toHaveLength(0)
  } finally {
    await disposeAll([owner, initiator.ctx, operator.ctx])
  }
})
