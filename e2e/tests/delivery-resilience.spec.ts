import { randomUUID } from 'node:crypto'
import { expect, test } from '@playwright/test'
import {
  BACKEND_URL,
  EMULATOR_URL,
  disposeAll,
  getJson,
  loginMainContext,
  loginOwnerContext,
  type EmulatorStateView,
  type TaskDetails,
} from './support/api'
import { ALL_SERVICES, compose, ensureServicesUp, waitHealthy, waitHttpGone } from './support/compose'
import {
  countHistoryEvents,
  countTasksByTitle,
  createTask,
  expectEmulatorJournalsPreserved,
  getEmulatorCoreCounts,
  getEmulatorResultDelivery,
  getEmulatorTaskStats,
  getFindingsForTask,
  getLastRunFinishedAt,
  getOperatorTask,
  getQueueRow,
  getReceivedResults,
  getReconciliationCursor,
  getReconciliationRun,
  listEmulatorOperations,
  listEmulatorResults,
  listOperatorOperations,
  listOperatorResults,
  retryTaskAsOperator,
  runManualReconciliation,
  setScenario,
  snapshotEmulatorJournals,
  waitFor,
  waitForActualOutcome,
  waitForOperatorTask,
} from './support/delivery'

/**
 * WP-03-14: реальные Compose/Playwright-сбои и восстановление (Integration-engineer).
 *
 * Покрытие против реально запущенных сервисов проектного Compose (без заглушек,
 * все взаимодействия — реальные HTTP-вызовы и docker compose):
 * - тест 1 — П04 (docs/spec/06-acceptance-tests.md): перезапуск основного backend
 *   после принятия задания до внешней отправки; очередь, история и счётчики
 *   переживают restart, доставка автоматическая. Чтобы остановка backend до
 *   отправки была детерминированной, эмулятор заранее остановлен физически —
 *   успешной внешней отправки до перезапуска backend не происходит.
 * - тест 2 — П06: LOST_RESPONSE_AFTER_EXECUTION — несколько операций с разными
 *   operation_id, ровно одно бизнес-исполнение, восстановление после NORMAL.
 *   Плановая сверка видит удержанный результат сразу и может восстановить его
 *   до автоматического повтора (специфицировано в П06.5), поэтому вторая
 *   операция детерминированно получается автоматическим повтором после
 *   перезапуска backend, а не гонкой с тиком сверки.
 * - тест 3 — П07: UNAVAILABLE — число попыток выше демонстрационного порога (4),
 *   рост экспоненциальных пауз, перезапуск backend в период сбоя, восстановление
 *   без потерь и с одним исполнением.
 * - тест 4 — физическая остановка контейнера эмулятора: сетевая недоступность
 *   (запросы не журналируются, консоль недоступна) в отличие от пресета
 *   UNAVAILABLE (HTTP 503 с записью операций и живой консолью — тест 3).
 * - тест 5 — THREE_TEMPORARY_FAILURES: ровно три временных отказа, четвёртая
 *   операция успешна.
 * - тест 6 — PERMANENT_CONTENT_REJECTION (422): автоматические повторы
 *   прекращены; ручной retry оператора после NORMAL восстанавливает обмен.
 * - тест 7 — EXECUTION_FAILURE: одно исполнение с ошибкой, понятное сообщение
 *   без технических деталей при зелёном приёме.
 * - тест 8 — DELAYED_RESULT_10S: реальная ~10-секундная задержка автоматической
 *   доставки по журналу эмулятора; приём подтверждён до начала доставки.
 *   Канал получения результата не фиксируется: отложенный результат по
 *   контракту доступен сверке сразу и может быть восстановлен ею раньше
 *   callback (см. тест 9).
 * - тест 9 — П13: MANUAL_RESULT_DELIVERY — результат восстанавливается
 *   автоматической (плановой) и отдельно ручной сверкой без release владельцем;
 *   курсор, запуски и расхождения фиксируются; повторная сверка безопасна.
 *   Полный UI разрешения расхождений — шаг 4; здесь проверяется фиксация
 *   расхождения MISSING_INBOUND_RESULT и факт восстановления.
 * - тест 10 — перезапуск эмулятора: пресет сохраняется, все ранее сохранённые
 *   записи журналов неизменны (md5-дайджесты диапазонов, устойчивые к
 *   append-only фону сохранённых томов); после restart повторяются
 *   NORMAL-цикл и временные сбои.
 *
 * Набор работает строго последовательно (workers: 1 в playwright.config.ts):
 * тесты управляют общим Compose и глобальным пресетом эмулятора. Каждый тест
 * использует уникальные названия/UUID прогона, поэтому повторный запуск не
 * требует ручной очистки. afterEach возвращает среду в исходное состояние
 * (все сервисы подняты, пресет NORMAL), чтобы сбой одного теста не ломал
 * остальные и соседние spec-файлы. Браузерные пользовательские пути — объём
 * WP-03-15; здесь — API/Compose/PostgreSQL-уровень приёмочных проверок.
 */

const RUN = randomUUID().slice(0, 8)
const FRAGMENT = `E2E-WP0314-${RUN}`

/** Демонстрационный порог попыток П07: ожидаем строго больше (>= 5). */
const UNAVAILABLE_ATTEMPT_THRESHOLD = 4

const sleep = (ms: number) => new Promise((resolve) => setTimeout(resolve, ms))

test.beforeAll(async () => {
  await ensureServicesUp(ALL_SERVICES)
  // На случай прерванного предыдущего прогона пресет мог остаться аварийным.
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
    await owner.dispose()
  }
})

// ---------------------------------------------------------------------------
// 1. П04. Сохранение после перезапуска основного backend
// ---------------------------------------------------------------------------

test('1. П04: перезапуск backend после принятия до отправки — очередь и история сохраняются', async () => {
  test.setTimeout(420_000)
  const owner = await loginOwnerContext()
  const initiator = await loginMainContext('initiator')
  const operator = await loginMainContext('operator')
  const title = `${FRAGMENT} П04 перезапуск backend`
  try {
    await setScenario(owner, 'NORMAL')
    // Эмулятор остановлен физически: успешная внешняя отправка невозможна,
    // задание детерминированно остаётся в сохранённой очереди.
    await compose(['stop', 'emulator'])
    await waitHttpGone(`${EMULATOR_URL}/actuator/health`)

    const task = await createTask(initiator.ctx, title, 'принято основным API до внешней отправки')
    await waitForOperatorTask(
      operator.ctx,
      task.businessTaskId,
      'первая попытка доставки зафиксирована временной ошибкой',
      (t) => t.attemptCount >= 1 && t.exchangeState === 'PENDING_RETRY' && t.lastErrorClass === 'TEMPORARY',
      60_000,
    )

    // Останавливаем основной backend после принятия и до внешней отправки.
    await compose(['stop', 'backend'])
    await waitHttpGone(`${BACKEND_URL}/actuator/health`)

    // Пока backend остановлен: задание, история и запись очереди сохранились.
    const queueWhileDown = await getQueueRow(task.businessTaskId)
    expect(queueWhileDown, 'запись очереди сохранилась при остановленном backend').not.toBeNull()
    const attemptsAtStop = queueWhileDown!.attemptCount
    expect(attemptsAtStop).toBeGreaterThanOrEqual(1)
    expect(await countTasksByTitle(title), 'задание не продублировано').toBe(1)
    expect(await countHistoryEvents(task.businessTaskId, 'TASK_CREATED')).toBe(1)
    expect(await countHistoryEvents(task.businessTaskId, 'QUEUED')).toBe(1)
    expect(await countHistoryEvents(task.businessTaskId, 'OPERATION_SENT')).toBe(attemptsAtStop)

    // Перезапуск backend: состояние и счётчик попыток не потеряны и не сброшены.
    await compose(['start', 'backend'])
    await waitHealthy(['backend'])
    const afterRestart = await getOperatorTask(operator.ctx, task.businessTaskId)
    expect(afterRestart.title).toBe(title)
    expect(afterRestart.attemptCount).toBeGreaterThanOrEqual(attemptsAtStop)
    expect(afterRestart.exchangeState).toBe('PENDING_RETRY')

    // Эмулятор возвращается: автоматическая доставка без повторного создания задания.
    await compose(['start', 'emulator'])
    await waitHealthy(['emulator'])
    const done = await waitForActualOutcome(operator.ctx, task.businessTaskId, 'SUCCESS', 180_000)
    expect(done.acceptConfirmed).toBe(true)
    expect(await countHistoryEvents(task.businessTaskId, 'OPERATION_SENT')).toBe(done.attemptCount)
    expect(await countHistoryEvents(task.businessTaskId, 'RESULT_RECEIVED'))
      .toBeGreaterThanOrEqual(1)

    // Инициатор видит зелёное «Выполнено» и фактический успех.
    const card = await getJson<TaskDetails>(initiator.ctx, `/api/tasks/${task.businessTaskId}`)
    expect(card.userStatus).toBe('DONE')
    expect(card.actualResult.outcome).toBe('SUCCESS')

    // Без дублей: одно задание, одно исполнение; сетевые попытки эмулятором не журналировались.
    expect(await countTasksByTitle(title)).toBe(1)
    const stats = await getEmulatorTaskStats(task.businessTaskId)
    expect(stats.executions).toBe(1)
    expect(stats.operations).toBe(stats.acceptedOperations)
    // Результат доставлен (фактический успех мог прийти и опередившей сверкой —
    // автоматическая доставка всё равно обязана состояться).
    await waitFor(
      'результат доставлен эмулятором',
      async () => {
        const current = await getEmulatorResultDelivery(task.businessTaskId)
        return current?.deliveryStatus === 'DELIVERED' ? current : null
      },
      { timeoutMs: 30_000 },
    )
  } finally {
    await disposeAll([owner, initiator.ctx, operator.ctx])
  }
})

// ---------------------------------------------------------------------------
// 2. П06. LOST_RESPONSE_AFTER_EXECUTION
// ---------------------------------------------------------------------------

test('2. П06: потерянный ответ — несколько операций, одно исполнение, восстановление после NORMAL', async () => {
  test.setTimeout(300_000)
  const owner = await loginOwnerContext()
  const initiator = await loginMainContext('initiator')
  const operator = await loginMainContext('operator')
  try {
    await setScenario(owner, 'LOST_RESPONSE_AFTER_EXECUTION')
    const task = await createTask(
      initiator.ctx,
      `${FRAGMENT} П06 потерянный ответ`,
      'синхронный ответ удерживается эмулятором после сохранения исполнения',
    )

    // Первая операция журналируется эмулятором сразу, ответ удерживается.
    // Плановая сверка (каждые ~5 с) видит удержанный результат и восстановила бы
    // его до автоматического повтора (специфицированное поведение П06.5), поэтому
    // для детерминированного получения нескольких операций backend перезапускается
    // между попытками: транзакция первой попытки откатывается, запись эмулятора
    // остаётся, а после restart планировщик автоматически отправляет следующую.
    await waitFor(
      'первая операция записана эмулятором',
      async () => {
        const stats = await getEmulatorTaskStats(task.businessTaskId)
        return stats.operations >= 1 ? stats : null
      },
      { timeoutMs: 60_000, intervalMs: 500 },
    )
    await compose(['restart', 'backend'])
    await waitHealthy(['backend'])

    // Автоматический повтор после перезапуска: вторая операция с новым operation_id.
    const stats = await waitFor(
      'в эмуляторе не меньше двух операций одного задания',
      async () => {
        const current = await getEmulatorTaskStats(task.businessTaskId)
        return current.operations >= 2 ? current : null
      },
      { timeoutMs: 90_000, intervalMs: 500 },
    )
    expect(stats.executions, 'ровно одно бизнес-исполнение').toBe(1)
    expect(stats.acceptedOperations, 'все операции приняты, ответы потеряны').toBe(stats.operations)
    const held = await getEmulatorResultDelivery(task.businessTaskId)
    expect(held?.deliveryStatus).toBe('HELD')
    expect(held?.deliveryAttempts, 'callback удержан пресетом').toBe(0)

    // Независимый журнал владельца: несколько разных operation_id при одном
    // business_task_id, все операции приняты без синхронного ответа.
    const emulatorOperations = await listEmulatorOperations(owner, task.businessTaskId)
    expect(emulatorOperations.length).toBeGreaterThanOrEqual(2)
    expect(new Set(emulatorOperations.map((o) => o.operationId)).size)
      .toBe(emulatorOperations.length)
    expect(emulatorOperations.every((o) => o.businessTaskId === task.businessTaskId)).toBe(true)
    expect(emulatorOperations.every((o) => o.outcome === 'ACCEPTED')).toBe(true)

    // Журнал backend: подтверждённых приёмов нет, все зафиксированные операции —
    // временные ошибки (таймаут синхронного ответа), идентификаторы различны.
    // Ждём коммита второй попытки: журнал эмулятора фиксирует приём раньше,
    // чем backend завершает попытку по таймауту.
    const pending = await waitForOperatorTask(
      operator.ctx,
      task.businessTaskId,
      'повторная попытка зафиксирована в журнале backend',
      (t) => t.attemptCount >= 1,
      60_000,
    )
    expect(pending.acceptConfirmed, 'приём не подтверждён: ответы теряются').toBe(false)
    const operations = await listOperatorOperations(operator.ctx, task.businessTaskId)
    expect(operations.length).toBeGreaterThanOrEqual(1)
    expect(new Set(operations.map((o) => o.operationId)).size).toBe(operations.length)
    expect(new Set(operations.map((o) => o.correlationId)).size).toBe(operations.length)
    expect(operations.every((o) => o.outcome === 'TEMPORARY_ERROR')).toBe(true)

    // Возврат к NORMAL: отложенный callback доставляется автоматически; результат
    // мог уже быть восстановлен сверкой — оба канала допустимы (П06.5).
    await setScenario(owner, 'NORMAL')
    const done = await waitForActualOutcome(operator.ctx, task.businessTaskId, 'SUCCESS', 120_000)
    expect(done.actualOutcome).toBe('SUCCESS')

    // Итог: одно исполнение, отложенный callback доставлен, журналы согласованы.
    const finalStats = await getEmulatorTaskStats(task.businessTaskId)
    expect(finalStats.executions).toBe(1)
    expect(finalStats.operations).toBeGreaterThanOrEqual(2)
    const delivered = await waitFor(
      'удержанный callback доставлен после выбора NORMAL',
      async () => {
        const current = await getEmulatorResultDelivery(task.businessTaskId)
        return current?.deliveryStatus === 'DELIVERED' ? current : null
      },
      { timeoutMs: 30_000 },
    )
    expect(delivered.successfulDeliveryAttempts).toBeGreaterThanOrEqual(1)
    const received = await getReceivedResults(task.businessTaskId)
    expect(received.length).toBeGreaterThanOrEqual(1)

    // Фактический успех даёт инициатору зелёное «Выполнено» даже без подтверждения приёма.
    const card = await getJson<TaskDetails>(initiator.ctx, `/api/tasks/${task.businessTaskId}`)
    expect(card.userStatus, 'фактический успех даёт зелёное «Выполнено»').toBe('DONE')
    expect(card.actualResult.outcome).toBe('SUCCESS')
  } finally {
    await disposeAll([owner, initiator.ctx, operator.ctx])
  }
})

// ---------------------------------------------------------------------------
// 3. П07. UNAVAILABLE: неограниченные временные повторы и перезапуск backend
// ---------------------------------------------------------------------------

test('3. П07: попытки выше порога, рост пауз, перезапуск backend, восстановление без потерь', async () => {
  test.setTimeout(420_000)
  const owner = await loginOwnerContext()
  const initiator = await loginMainContext('initiator')
  const operator = await loginMainContext('operator')
  try {
    await setScenario(owner, 'UNAVAILABLE')
    // Консоль владельца остаётся доступной при пресете UNAVAILABLE.
    const state = await getJson<EmulatorStateView>(owner, '/management/api/state')
    expect(state.activeScenario).toBe('UNAVAILABLE')

    const task = await createTask(
      initiator.ctx,
      `${FRAGMENT} П07 недоступность`,
      'временные отказы 503 без ограничения числа повторов',
    )

    // Собираем паузы между попытками: состояние очереди опрашивается каждые 250 мс.
    const gaps = new Map<number, number>()
    const statesSeen = new Set<string>()
    const row = await waitFor(
      `число попыток выше демонстрационного порога (${UNAVAILABLE_ATTEMPT_THRESHOLD})`,
      async () => {
        const current = await getQueueRow(task.businessTaskId)
        if (current === null) return null
        statesSeen.add(current.exchangeState)
        if (current.nextAttemptAtEpoch !== null && current.lastErrorAtEpoch !== null) {
          gaps.set(current.attemptCount, current.nextAttemptAtEpoch - current.lastErrorAtEpoch)
        }
        return current.attemptCount > UNAVAILABLE_ATTEMPT_THRESHOLD ? current : null
      },
      { timeoutMs: 120_000, intervalMs: 250 },
    )
    // Нет перевода в окончательную ошибку: только ожидание повтора с временным классом.
    expect(statesSeen.has('ACTION_REQUIRED')).toBe(false)
    expect(row.exchangeState).toBe('PENDING_RETRY')
    expect(row.lastErrorClass).toBe('TEMPORARY')
    // Экспоненциальный рост пауз (2с → 4с → 8с → 16с ± jitter 20%).
    for (const n of [1, 2, 3, 4]) {
      expect(gaps.has(n), `замер паузы после попытки ${n}`).toBe(true)
    }
    expect(gaps.get(2)!).toBeGreaterThan(gaps.get(1)!)
    expect(gaps.get(3)!).toBeGreaterThan(gaps.get(2)!)
    expect(gaps.get(4)!).toBeGreaterThan(gaps.get(3)!)

    // Перезапуск основного backend в период сбоя: счётчик попыток не сбрасывается.
    await compose(['restart', 'backend'])
    await waitHealthy(['backend'])
    const afterRestart = await getOperatorTask(operator.ctx, task.businessTaskId)
    expect(afterRestart.attemptCount).toBeGreaterThanOrEqual(row.attemptCount)
    // Повторы продолжаются автоматически.
    await waitForOperatorTask(
      operator.ctx,
      task.businessTaskId,
      'повторы продолжаются после перезапуска',
      (t) => t.attemptCount > afterRestart.attemptCount,
      120_000,
    )

    // Владелец выбирает NORMAL: задание не потеряно, исполнение одно.
    await setScenario(owner, 'NORMAL')
    const done = await waitForActualOutcome(operator.ctx, task.businessTaskId, 'SUCCESS', 180_000)
    expect(done.acceptConfirmed).toBe(true)
    const stats = await getEmulatorTaskStats(task.businessTaskId)
    expect(stats.executions, 'бизнес-исполнение ровно одно').toBe(1)
    expect(stats.operations).toBeGreaterThan(UNAVAILABLE_ATTEMPT_THRESHOLD)
    expect(stats.acceptedOperations).toBe(1)
    expect(stats.temporaryErrors).toBe(stats.operations - 1)
    // Все попытки backend дошли до эмулятора (503 — реальный HTTP-ответ).
    expect(done.attemptCount).toBeLessThanOrEqual(stats.operations)

    const card = await getJson<TaskDetails>(initiator.ctx, `/api/tasks/${task.businessTaskId}`)
    expect(card.userStatus).toBe('DONE')
    expect(card.actualResult.outcome).toBe('SUCCESS')
  } finally {
    await disposeAll([owner, initiator.ctx, operator.ctx])
  }
})

// ---------------------------------------------------------------------------
// 4. Физическая остановка контейнера эмулятора (в отличие от пресета UNAVAILABLE)
// ---------------------------------------------------------------------------

test('4. Физическая остановка эмулятора: сетевая недоступность, журналы не пополняются', async () => {
  test.setTimeout(300_000)
  const owner = await loginOwnerContext()
  const initiator = await loginMainContext('initiator')
  const operator = await loginMainContext('operator')
  try {
    await setScenario(owner, 'NORMAL')
    const journalsBefore = await getEmulatorCoreCounts()

    await compose(['stop', 'emulator'])
    await waitHttpGone(`${EMULATOR_URL}/actuator/health`)
    // Консоль владельца недоступна на сетевом уровне — принципиальное отличие от
    // пресета UNAVAILABLE, при котором консоль отвечает (проверено в тесте 3).
    let consoleFailure: unknown = null
    try {
      await fetch(`${EMULATOR_URL}/management/api/state`, { signal: AbortSignal.timeout(5_000) })
    } catch (error) {
      consoleFailure = error
    }
    expect(consoleFailure, 'консоль при остановленном контейнере недоступна сетево').not.toBeNull()

    // Основное API работает: задание принимается и копится в очереди.
    const task = await createTask(
      initiator.ctx,
      `${FRAGMENT} физическая остановка эмулятора`,
      'запросы не доходят до внешней системы',
    )
    const retrying = await waitForOperatorTask(
      operator.ctx,
      task.businessTaskId,
      'временные сетевые ошибки доставки',
      (t) => t.attemptCount >= 2 && t.exchangeState === 'PENDING_RETRY',
      60_000,
    )
    expect(retrying.lastErrorClass).toBe('TEMPORARY')

    // Эмулятор не записал ни одной операции: запросы физически не дошли.
    const stats = await getEmulatorTaskStats(task.businessTaskId)
    expect(stats.operations).toBe(0)
    expect(stats.executions).toBe(0)
    const journalsDuring = await getEmulatorCoreCounts()
    expect(journalsDuring.operations, 'журналы не пополняются недошедшими запросами')
      .toBe(journalsBefore.operations)

    // Возврат контейнера: доставка восстанавливается автоматически.
    await compose(['start', 'emulator'])
    await waitHealthy(['emulator'])
    const done = await waitForActualOutcome(operator.ctx, task.businessTaskId, 'SUCCESS', 180_000)

    // Дошла только успешная доставка: сетевые попытки эмулятором не журналировались —
    // в этом отличие от пресета UNAVAILABLE, где каждая попытка записана (тест 3).
    const finalStats = await getEmulatorTaskStats(task.businessTaskId)
    expect(finalStats.operations).toBe(1)
    expect(finalStats.executions).toBe(1)
    expect(done.attemptCount).toBeGreaterThan(finalStats.operations)

    const card = await getJson<TaskDetails>(initiator.ctx, `/api/tasks/${task.businessTaskId}`)
    expect(card.userStatus).toBe('DONE')
    expect(card.actualResult.outcome).toBe('SUCCESS')
  } finally {
    await disposeAll([owner, initiator.ctx, operator.ctx])
  }
})

// ---------------------------------------------------------------------------
// 5. THREE_TEMPORARY_FAILURES
// ---------------------------------------------------------------------------

test('5. THREE_TEMPORARY_FAILURES: ровно три временных отказа, четвёртая операция успешна', async () => {
  const owner = await loginOwnerContext()
  const initiator = await loginMainContext('initiator')
  const operator = await loginMainContext('operator')
  try {
    await setScenario(owner, 'THREE_TEMPORARY_FAILURES')
    const task = await createTask(
      initiator.ctx,
      `${FRAGMENT} три временных отказа`,
      'первые три операции получают 503, четвёртая обрабатывается по NORMAL',
    )
    const done = await waitForActualOutcome(operator.ctx, task.businessTaskId, 'SUCCESS', 120_000)
    expect(done.attemptCount).toBe(4)

    // Независимый журнал: ровно три временных отказа по сохраняемому счётчику.
    const stats = await getEmulatorTaskStats(task.businessTaskId)
    expect(stats.temporaryErrors).toBe(3)
    expect(stats.temporaryFailureCount).toBe(3)
    expect(stats.acceptedOperations).toBe(1)
    expect(stats.executions).toBe(1)
    expect(stats.results).toBe(1)

    // Журнал backend согласован: 3 временные ошибки и 1 подтверждение приёма.
    const operations = await listOperatorOperations(operator.ctx, task.businessTaskId)
    expect(operations.length).toBe(4)
    expect(operations.filter((o) => o.outcome === 'TEMPORARY_ERROR').length).toBe(3)
    expect(operations.filter((o) => o.outcome === 'ACCEPTED').length).toBe(1)
    expect(await countHistoryEvents(task.businessTaskId, 'TEMPORARY_FAILURE')).toBe(3)

    const card = await getJson<TaskDetails>(initiator.ctx, `/api/tasks/${task.businessTaskId}`)
    expect(card.userStatus).toBe('DONE')
    expect(card.actualResult.outcome).toBe('SUCCESS')
  } finally {
    await disposeAll([owner, initiator.ctx, operator.ctx])
  }
})

// ---------------------------------------------------------------------------
// 6. PERMANENT_CONTENT_REJECTION (422) и ручной retry оператора
// ---------------------------------------------------------------------------

test('6. Постоянный 422: автоматические повторы прекращены, ручной retry восстанавливает обмен', async () => {
  const owner = await loginOwnerContext()
  const initiator = await loginMainContext('initiator')
  const operator = await loginMainContext('operator')
  try {
    await setScenario(owner, 'PERMANENT_CONTENT_REJECTION')
    const task = await createTask(
      initiator.ctx,
      `${FRAGMENT} постоянный отказ 422`,
      'содержимое отклоняется внешней валидацией до исполнения',
    )
    const rejected = await waitForOperatorTask(
      operator.ctx,
      task.businessTaskId,
      'обмен переведён в «Требует действия»',
      (t) => t.exchangeState === 'ACTION_REQUIRED',
      60_000,
    )
    expect(rejected.attemptCount).toBe(1)
    expect(rejected.lastErrorClass).toBe('PERMANENT_CONTENT')

    // Инициатор: «Требуется моё действие» и блок исправленной копии до приёма.
    const cardRejected = await getJson<TaskDetails>(initiator.ctx, `/api/tasks/${task.businessTaskId}`)
    expect(cardRejected.userStatus).toBe('ACTION_REQUIRED')
    expect(cardRejected.acceptance.confirmed).toBe(false)
    expect(cardRejected.requiredAction.type).toBe('CORRECTED_COPY_REQUIRED')

    // Автоматические повторы прекращены: окно наблюдения длиннее цикла
    // планировщика (1 с) и базовой паузы (2 с) не даёт новых попыток.
    await sleep(6_000)
    const afterWait = await getOperatorTask(operator.ctx, task.businessTaskId)
    expect(afterWait.attemptCount, 'автоматические отправки остановлены').toBe(1)
    const rejectedOps = await listOperatorOperations(operator.ctx, task.businessTaskId)
    expect(rejectedOps.length).toBe(1)
    expect(rejectedOps[0].outcome).toBe('PERMANENT_REJECTION')

    // Оператор повторяет неизменное задание после смены пресета на NORMAL.
    await setScenario(owner, 'NORMAL')
    await retryTaskAsOperator(operator.ctx, task.businessTaskId)
    const done = await waitForActualOutcome(operator.ctx, task.businessTaskId, 'SUCCESS', 60_000)
    expect(done.attemptCount).toBe(2)
    expect(done.acceptConfirmed).toBe(true)

    const stats = await getEmulatorTaskStats(task.businessTaskId)
    expect(stats.permanentRejections).toBe(1)
    expect(stats.acceptedOperations).toBe(1)
    expect(stats.executions).toBe(1)

    const card = await getJson<TaskDetails>(initiator.ctx, `/api/tasks/${task.businessTaskId}`)
    expect(card.userStatus).toBe('DONE')
    expect(card.actualResult.outcome).toBe('SUCCESS')
  } finally {
    await disposeAll([owner, initiator.ctx, operator.ctx])
  }
})

// ---------------------------------------------------------------------------
// 7. EXECUTION_FAILURE
// ---------------------------------------------------------------------------

test('7. EXECUTION_FAILURE: одно исполнение с ошибкой, понятное сообщение при зелёном приёме', async () => {
  const owner = await loginOwnerContext()
  const initiator = await loginMainContext('initiator')
  const operator = await loginMainContext('operator')
  try {
    await setScenario(owner, 'EXECUTION_FAILURE')
    const task = await createTask(
      initiator.ctx,
      `${FRAGMENT} ошибка исполнения`,
      'бизнес-исполнение завершается фактической ошибкой',
    )
    const done = await waitForActualOutcome(operator.ctx, task.businessTaskId, 'FAILURE', 60_000)
    expect(done.attemptCount).toBe(1)
    expect(done.acceptConfirmed, 'приём подтверждён до фактической ошибки').toBe(true)

    // Инициатор: приём остаётся зелёным, ошибка — понятным сообщением без
    // stack trace, секретов и внутренних деталей обмена.
    const card = await getJson<TaskDetails>(initiator.ctx, `/api/tasks/${task.businessTaskId}`)
    expect(card.userStatus).toBe('DONE')
    expect(card.acceptance.confirmed).toBe(true)
    expect(card.actualResult.outcome).toBe('FAILURE')
    expect(card.actualResult.userMessage).toBeTruthy()
    expect(card.actualResult.userMessage).not.toMatch(/Exception|stackTrace|\bat (com|java|org)\./)

    // Эмулятор: ровно одно исполнение с ошибкой, результат FAILURE доставлен
    // (доставку ждём явно: фактический исход мог прийти и опередившей сверкой).
    const stats = await getEmulatorTaskStats(task.businessTaskId)
    expect(stats.executions).toBe(1)
    expect(stats.results).toBe(1)
    const delivery = await waitFor(
      'результат FAILURE доставлен автоматически',
      async () => {
        const current = await getEmulatorResultDelivery(task.businessTaskId)
        return current?.deliveryStatus === 'DELIVERED' ? current : null
      },
      { timeoutMs: 30_000 },
    )
    expect(delivery.outcome).toBe('FAILURE')

    // Оператор видит полученные результаты: все — тот же resultId с исходом
    // FAILURE. Первым может быть и callback, и опередившая его плановая сверка
    // (оба канала допустимы); callback-доставка при этом обязана состояться.
    const results = await listOperatorResults(operator.ctx, task.businessTaskId)
    expect(results.length).toBeGreaterThanOrEqual(1)
    expect(results.every((r) => r.outcome === 'FAILURE')).toBe(true)
    expect(results.every((r) => r.resultId === results[0].resultId)).toBe(true)
    await waitFor(
      'callback-доставка результата зафиксирована у оператора',
      async () => {
        const current = await listOperatorResults(operator.ctx, task.businessTaskId)
        return current.some((r) => r.channel === 'CALLBACK') ? current : null
      },
      { timeoutMs: 30_000 },
    )
  } finally {
    await disposeAll([owner, initiator.ctx, operator.ctx])
  }
})

// ---------------------------------------------------------------------------
// 8. DELAYED_RESULT_10S — реальные 10 секунд задержки результата
// ---------------------------------------------------------------------------

test('8. DELAYED_RESULT_10S: приём раньше доставки, реальная задержка результата ~10 секунд', async () => {
  const owner = await loginOwnerContext()
  const initiator = await loginMainContext('initiator')
  const operator = await loginMainContext('operator')
  try {
    await setScenario(owner, 'DELAYED_RESULT_10S')
    const task = await createTask(
      initiator.ctx,
      `${FRAGMENT} отложенный результат`,
      'результат сохраняется сразу и доставляется через 10 секунд',
    )

    // Подтверждение приёма приходит быстро и не откатывается.
    const accepted = await waitForOperatorTask(
      operator.ctx,
      task.businessTaskId,
      'приём подтверждён',
      (t) => t.acceptConfirmed,
      30_000,
    )
    expect(accepted.acceptConfirmedAt).not.toBeNull()
    const cardAccepted = await getJson<TaskDetails>(initiator.ctx, `/api/tasks/${task.businessTaskId}`)
    expect(cardAccepted.userStatus, 'зелёное «Выполнено» по приёму').toBe('DONE')

    // Результат сохранён сразу с планом доставки created_at + 10 с; в момент
    // подтверждённого приёма доставка ещё не начиналась — приём раньше результата.
    const scheduled = await waitFor(
      'результат эмулятора сохранён с отложенной доставкой',
      async () => getEmulatorResultDelivery(task.businessTaskId),
      { timeoutMs: 15_000 },
    )
    expect(scheduled.deliveryStatus).toBe('SCHEDULED_DELAY')
    expect(scheduled.deliveredAtEpoch).toBeNull()
    expect(scheduled.deliveryAttempts).toBe(0)
    expect(scheduled.scheduledDeliveryAtEpoch).not.toBeNull()
    const plannedDelay = scheduled.scheduledDeliveryAtEpoch! - scheduled.createdAtEpoch
    expect(plannedDelay).toBeGreaterThanOrEqual(9.5)
    expect(plannedDelay).toBeLessThanOrEqual(10.5)

    // В середине окна задержки доставка всё ещё не выполнялась. Канал получения
    // результата основным приложением сознательно не фиксируется: по контракту
    // эмулятора отложенный результат доступен сверке сразу, поэтому плановая
    // сверка может легально восстановить его раньше callback (как в П13).
    await sleep(3_500)
    const middle = await getEmulatorResultDelivery(task.businessTaskId)
    expect(middle?.deliveryStatus, 'в середине окна доставка ещё не выполнена').toBe('SCHEDULED_DELAY')
    expect(middle?.deliveredAtEpoch).toBeNull()
    expect(middle?.deliveryAttempts).toBe(0)

    // Реальная задержка автоматической доставки: ~10 секунд после сохранения.
    const delivered = await waitFor(
      'отложенный результат доставлен автоматически',
      async () => {
        const current = await getEmulatorResultDelivery(task.businessTaskId)
        return current?.deliveryStatus === 'DELIVERED' ? current : null
      },
      { timeoutMs: 45_000, intervalMs: 500 },
    )
    const actualDelay = delivered.deliveredAtEpoch! - delivered.createdAtEpoch
    expect(actualDelay, 'реальная задержка не меньше ~10 секунд').toBeGreaterThanOrEqual(9)
    expect(actualDelay).toBeLessThan(60)
    expect(delivered.deliveredAtEpoch!).toBeGreaterThanOrEqual(
      delivered.scheduledDeliveryAtEpoch! - 0.5,
    )
    expect(delivered.successfulDeliveryAttempts).toBeGreaterThanOrEqual(1)

    // Фактическое состояние основного приложения сходится независимо от канала.
    await waitForActualOutcome(operator.ctx, task.businessTaskId, 'SUCCESS', 30_000)
    expect((await getReceivedResults(task.businessTaskId)).length).toBeGreaterThanOrEqual(1)
    const card = await getJson<TaskDetails>(initiator.ctx, `/api/tasks/${task.businessTaskId}`)
    expect(card.userStatus).toBe('DONE')
    expect(card.actualResult.outcome).toBe('SUCCESS')
    expect(card.actualResult.payload?.processed).toBe(true)
  } finally {
    await disposeAll([owner, initiator.ctx, operator.ctx])
  }
})

// ---------------------------------------------------------------------------
// 9. П13. MANUAL_RESULT_DELIVERY: восстановление автоматической и ручной сверкой
// ---------------------------------------------------------------------------

test('9. П13: сверка восстанавливает результаты без release — автоматическая и отдельно ручная', async () => {
  test.setTimeout(300_000)
  const owner = await loginOwnerContext()
  const initiator = await loginMainContext('initiator')
  const operator = await loginMainContext('operator')
  try {
    await setScenario(owner, 'MANUAL_RESULT_DELIVERY')

    // --- Задание A: восстановление автоматической (плановой) сверкой ---
    const taskA = await createTask(
      initiator.ctx,
      `${FRAGMENT} П13 автоматическая сверка`,
      'callback не отправляется, результат доступен сверке',
    )
    // Ожидание только подтверждения приёма: мгновение «принято, результата ещё
    // нет» короткое и недетерминированное — плановая сверка (каждые ~5 с)
    // восстанавливает результат в произвольной фазе, поэтому «основное
    // приложение временно не получило результат» доказывается структурно:
    // попыток callback нет вовсе, а получение имеет канал RECONCILIATION.
    await waitForOperatorTask(
      operator.ctx,
      taskA.businessTaskId,
      'приём подтверждён',
      (t) => t.acceptConfirmed,
      30_000,
    )
    const pendingA = await waitFor(
      'результат A сохранён в эмуляторе',
      async () => getEmulatorResultDelivery(taskA.businessTaskId),
      { timeoutMs: 15_000 },
    )
    expect(pendingA.deliveryMode).toBe('MANUAL')
    expect(pendingA.deliveryStatus).toBe('PENDING')
    // Callback не отправлялся: диспетчер не трогает результаты ручной доставки.
    expect(pendingA.deliveryAttempts).toBe(0)

    // Автоматическая сверка (без ручного запуска и без release владельца).
    await waitForActualOutcome(operator.ctx, taskA.businessTaskId, 'SUCCESS', 90_000)
    const receivedA = await getReceivedResults(taskA.businessTaskId)
    expect(receivedA.length).toBe(1)
    expect(receivedA[0].source).toBe('RECONCILIATION')
    expect(receivedA[0].reconciliationRunId).not.toBeNull()
    const runA = await getReconciliationRun(receivedA[0].reconciliationRunId!)
    expect(runA?.mode, 'восстановление выполнено плановым запуском').toBe('SCHEDULED')
    expect(runA?.status).toBe('COMPLETED')
    // Расхождение зафиксировано и разрешено фактом восстановления.
    const findingsA = await getFindingsForTask(taskA.businessTaskId)
    expect(
      findingsA.some(
        (f) => f.type === 'MISSING_INBOUND_RESULT' && f.resultId === receivedA[0].resultId,
      ),
      'расхождение MISSING_INBOUND_RESULT записано',
    ).toBe(true)
    // Курсор продвинут за результат A и переживает перезапуск (проверка — тест 10).
    expect(await getReconciliationCursor()).toBeGreaterThanOrEqual(pendingA.seq)
    // Результат восстановлен сверкой, а callback так и не отправлялся.
    const restoredDeliveryA = await getEmulatorResultDelivery(taskA.businessTaskId)
    expect(restoredDeliveryA?.deliveryStatus).toBe('PENDING')
    expect(restoredDeliveryA?.deliveryAttempts).toBe(0)

    // П13.5: повторная сверка не создаёт неконтролируемых побочных эффектов.
    const emptyRun = await runManualReconciliation(operator.ctx)
    expect(emptyRun.status).toBe('COMPLETED')
    expect(emptyRun.fetchedResults, 'курсор не перечитывает учтённые результаты').toBe(0)
    expect((await getReceivedResults(taskA.businessTaskId)).length).toBe(1)
    expect((await getOperatorTask(operator.ctx, taskA.businessTaskId)).actualOutcome).toBe('SUCCESS')

    // --- Задание B: восстановление отдельно ручной сверкой ---
    // Синхронизация сразу после завершения планового запуска: до следующего
    // тика (~5 с) ручной запуск гарантированно первым увидит результат.
    let manualRunId: string | null = null
    let taskB: TaskDetails | null = null
    for (let attempt = 0; attempt < 3 && manualRunId === null; attempt++) {
      const previousScheduled = await getLastRunFinishedAt('SCHEDULED')
      await waitFor(
        'свежий плановый запуск сверки',
        async () => {
          const latest = await getLastRunFinishedAt('SCHEDULED')
          return latest !== null && (previousScheduled === null || latest > previousScheduled)
            ? latest
            : null
        },
        { timeoutMs: 20_000, intervalMs: 200 },
      )
      taskB = await createTask(
        initiator.ctx,
        `${FRAGMENT} П13 ручная сверка ${attempt}`,
        'восстановление ручным запуском оператора без release владельца',
      )
      await waitForOperatorTask(
        operator.ctx,
        taskB.businessTaskId,
        'приём подтверждён',
        (t) => t.acceptConfirmed,
        30_000,
      )
      await waitFor(
        'результат B сохранён в эмуляторе',
        async () => getEmulatorResultDelivery(taskB!.businessTaskId),
        { timeoutMs: 15_000 },
      )
      const manualRun = await runManualReconciliation(operator.ctx)
      expect(manualRun.status).toBe('COMPLETED')
      if (
        manualRun.discrepancies.some(
          (d) => d.type === 'MISSING_INBOUND_RESULT' && d.businessTaskId === taskB!.businessTaskId,
        )
      ) {
        manualRunId = manualRun.runId
      }
    }
    expect(manualRunId, 'ручной запуск сверки восстановил результат').not.toBeNull()

    const receivedB = await getReceivedResults(taskB!.businessTaskId)
    expect(receivedB.length).toBeGreaterThanOrEqual(1)
    expect(receivedB[0].source).toBe('RECONCILIATION')
    const runB = await getReconciliationRun(receivedB[0].reconciliationRunId!)
    expect(runB?.mode, 'восстановление выполнено ручным запуском').toBe('MANUAL')
    expect(receivedB[0].reconciliationRunId).toBe(manualRunId)
    await waitForActualOutcome(operator.ctx, taskB!.businessTaskId, 'SUCCESS', 30_000)
    const findingsB = await getFindingsForTask(taskB!.businessTaskId)
    expect(
      findingsB.some((f) => f.type === 'MISSING_INBOUND_RESULT' && f.runId === manualRunId),
      'расхождение ручного запуска записано',
    ).toBe(true)

    // Владелец ничего не доставлял: оба результата остались PENDING без попыток
    // callback — восстановление выполнено только сверкой (консоль и БД согласованы).
    for (const id of [taskA.businessTaskId, taskB!.businessTaskId]) {
      const delivery = await getEmulatorResultDelivery(id)
      expect(delivery?.deliveryStatus).toBe('PENDING')
      expect(delivery?.deliveryAttempts).toBe(0)
      const consoleResults = await listEmulatorResults(owner, id)
      expect(consoleResults.length).toBe(1)
      expect(consoleResults[0].delivery.status).toBe('PENDING')
      expect(consoleResults[0].delivery.attempts).toBe(0)
    }

    // Инициатор видит оба задания выполненными с фактическим успехом.
    for (const id of [taskA.businessTaskId, taskB!.businessTaskId]) {
      const card = await getJson<TaskDetails>(initiator.ctx, `/api/tasks/${id}`)
      expect(card.userStatus).toBe('DONE')
      expect(card.actualResult.outcome).toBe('SUCCESS')
    }
  } finally {
    await disposeAll([owner, initiator.ctx, operator.ctx])
  }
})

// ---------------------------------------------------------------------------
// 10. Перезапуск эмулятора: сохранность журналов и повторный обмен
// ---------------------------------------------------------------------------

test('10. Перезапуск эмулятора: пресет и ранее сохранённые журналы неизменны, обмен продолжается', async () => {
  test.setTimeout(300_000)
  const owner = await loginOwnerContext()
  const initiator = await loginMainContext('initiator')
  const operator = await loginMainContext('operator')
  try {
    // Нетривиальный пресет, чтобы доказать его сохранность после restart.
    await setScenario(owner, 'MANUAL_RESULT_DELIVERY')
    const beforeCounts = await getEmulatorCoreCounts()
    expect(beforeCounts.activePreset).toBe('MANUAL_RESULT_DELIVERY')
    // Сохранённые тома несут фоновый обмен прошлых прогонов: диспетчер продолжает
    // повторять недоставимые результаты и дописывает delivery_command,
    // delivery_attempt и аудит. Поэтому сохранность доказывается не глобальными
    // счётчиками, а дайджестами ранее сохранённых записей: после restart каждая
    // из них обязана существовать и быть неизменной, а новые append-only записи
    // фонового обмена допустимы.
    const journalsBefore = await snapshotEmulatorJournals()

    await compose(['restart', 'emulator'])
    await waitHealthy(['emulator'])

    // Серверная сессия владельца контейнерная: после restart выполняется реальный вход.
    const ownerAfter = await loginOwnerContext()
    try {
      const state = await getJson<EmulatorStateView>(ownerAfter, '/management/api/state')
      expect(state.activeScenario, 'пресет пережил перезапуск').toBe('MANUAL_RESULT_DELIVERY')

      // Ни одна ранее сохранённая запись не потеряна и не изменена: внешние
      // задания, операции, исполнения, результаты, команды и попытки доставки,
      // аудит. Основные таблицы не получили и новых строк — обмена не было.
      await expectEmulatorJournalsPreserved(journalsBefore)

      // Повторный обмен после restart: полный NORMAL-цикл end-to-end.
      await setScenario(ownerAfter, 'NORMAL')
      const task = await createTask(
        initiator.ctx,
        `${FRAGMENT} после restart эмулятора`,
        'нормальный цикл после перезапуска внешней системы',
      )
      const done = await waitForActualOutcome(operator.ctx, task.businessTaskId, 'SUCCESS', 90_000)
      expect(done.acceptConfirmed).toBe(true)
      const stats = await getEmulatorTaskStats(task.businessTaskId)
      expect(stats.operations).toBe(1)
      expect(stats.executions).toBe(1)

      // Основные журналы выросли ровно на одно задание.
      const grown = await getEmulatorCoreCounts()
      expect(grown.externalTasks).toBe(beforeCounts.externalTasks + 1)
      expect(grown.operations).toBe(beforeCounts.operations + 1)
      expect(grown.executions).toBe(beforeCounts.executions + 1)
      expect(grown.results).toBe(beforeCounts.results + 1)

      // Повторяем временные сбои после restart: THREE_TEMPORARY_FAILURES работает.
      await setScenario(ownerAfter, 'THREE_TEMPORARY_FAILURES')
      const taskAfter = await createTask(
        initiator.ctx,
        `${FRAGMENT} сбои после restart`,
        'повторение сценария временных отказов на перезапущенном эмуляторе',
      )
      const doneAfter = await waitForActualOutcome(operator.ctx, taskAfter.businessTaskId, 'SUCCESS', 120_000)
      expect(doneAfter.attemptCount).toBe(4)
      const statsAfter = await getEmulatorTaskStats(taskAfter.businessTaskId)
      expect(statsAfter.temporaryErrors).toBe(3)
      expect(statsAfter.executions).toBe(1)
    } finally {
      await ownerAfter.dispose()
    }
  } finally {
    await disposeAll([owner, initiator.ctx, operator.ctx])
  }
})
