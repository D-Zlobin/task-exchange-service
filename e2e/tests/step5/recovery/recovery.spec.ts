import { randomUUID } from 'node:crypto'
import { expect, test, type APIRequestContext } from '@playwright/test'
import {
  BACKEND_URL,
  EMULATOR_URL,
  disposeAll,
  getJson,
  loginMainContext,
  loginOwnerContext,
  type EmulatorStateView,
  type OwnerView,
  type TaskDetails,
  type UserInfo,
} from '../../support/api'
import { MAIN_UI_URL, httpGet } from '../../support/browser'
import { ALL_SERVICES, compose, ensureServicesUp, waitHealthy } from '../../support/compose'
import {
  countHistoryEvents,
  countTasksByTitle,
  createTask,
  getEmulatorResultDelivery,
  getEmulatorTaskStats,
  getQueueRow,
  listOperatorOperations,
  setScenario,
  waitFor,
  waitForActualOutcome,
  waitForOperatorTask,
  type QueueRow,
} from '../../support/delivery'
import {
  EMULATOR_DB_MIGRATIONS,
  MAIN_DB_MIGRATIONS,
  expectHealthUp,
  expectMigrationsApplied,
  listAppliedMigrations,
} from './support/recovery'

/**
 * WP-05-05 (волна 5A, QA-engineer): перезапуски, временные сбои и восстановление —
 * только недостающие связи П01 (доступная инфраструктурная часть), П04, П06 и П07
 * поверх существующих наборов. Выделенное окружение: Compose project
 * `secreate-s5-e`, порты 55080/55081/55000/55432/55433, результаты прогона —
 * `e2e/test-results/step5/wp05-05`. Все взаимодействия — реальные HTTP и
 * PostgreSQL выделенного Compose, без заглушек.
 *
 * Уже доказано существующими спеками и здесь сознательно НЕ дублируется
 * (точные test IDs для матрицы трассируемости WP-05-09):
 * - delivery-resilience.spec.ts тест 1 — П04 (шаги 1–5): остановка backend после
 *   принятия задания до внешней отправки, сохранение задания/истории/очереди,
 *   автоматическая доставка после перезапуска без повторного создания;
 * - delivery-resilience.spec.ts тест 2 — П06 целиком:
 *   LOST_RESPONSE_AFTER_EXECUTION — несколько разных operation_id при одном
 *   business_task_id, ровно одно исполнение, восстановление после NORMAL;
 * - delivery-resilience.spec.ts тесты 3 и 4 — П07: UNAVAILABLE (попытки выше
 *   демонстрационного порога, рост пауз, перезапуск backend в период сбоя, успех
 *   после NORMAL) против физической остановки контейнера эмулятора;
 * - delivery-resilience.spec.ts тест 10 — перезапуск эмулятора на сохранённых
 *   томах: пресет и ранее записанные журналы неизменны, обмен продолжается;
 * - infrastructure.spec.ts тесты 1 и 5 — health/readiness сервисов и отсутствие
 *   повторного применения миграций после restart эмулятора.
 *
 * Новые связи этого файла:
 * - тест 1 — П01, доступная инфраструктурная часть: чистый запуск выделенного
 *   Compose (выполняется scripts/e2e/run.sh проекта secreate-s5-e), применённые
 *   миграции обеих PostgreSQL, health checks всех сервисов и вход всех
 *   демонстрационных пользователей основного приложения и владельца консоли.
 *   Полный П01 (подготовленные демонстрационные задания в реестре и повторная
 *   подготовка без дублей) — объём шага 7 и здесь не заявляется;
 * - тест 2 — П04 (шаг 6): перезапуск эмулятора между приёмом задания и доставкой
 *   результата — операции и число исполнений сохранены, отложенная доставка
 *   восстанавливается автоматически после restart;
 * - тест 3 — П07 (шаги 3–6) и П04: экспоненциальные паузы переживают перезапуск
 *   backend и продолжают расти после него (расписание не сбрасывается), история
 *   попыток полна, принятое задание не потеряно и не продублировано.
 *
 * Набор работает строго последовательно (workers: 1 в playwright.config.ts):
 * тесты управляют общим Compose выделенного проекта и глобальным пресетом
 * эмулятора. Каждый тест использует уникальные названия/UUID прогона, поэтому
 * повторный запуск не требует ручной очистки. afterEach возвращает среду в
 * исходное состояние (все сервисы подняты, пресет NORMAL), чтобы сбой одного
 * теста не ломал остальные и соседние spec-файлы.
 */

const RUN = randomUUID().slice(0, 8)
const FRAGMENT = `E2E-WP0505-${RUN}`

/** Демонстрационный порог попыток П07 (тот же, что в delivery-resilience). */
const UNAVAILABLE_ATTEMPT_THRESHOLD = 4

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
// 1. П01 (доступная инфраструктурная часть): чистый выделенный Compose,
//    миграции, health checks, вход всех демонстрационных пользователей
// ---------------------------------------------------------------------------

test('1. П01 (инфраструктурная часть): чистый Compose — миграции, health, вход демонстрационных пользователей', async () => {
  // Чистый запуск выделенного Compose и ожидание готовности выполнены
  // scripts/e2e/run.sh (down + up -d --build проекта secreate-s5-e) и
  // ensureServicesUp в beforeAll; здесь проверяется наблюдаемый результат.

  // Health checks всех сервисов (П01.3): оба backend'а, readiness эмулятора
  // (включает его БД) и основной SPA через nginx.
  await expectHealthUp(BACKEND_URL)
  await expectHealthUp(EMULATOR_URL)
  const readiness = await httpGet(`${EMULATOR_URL}/actuator/health/readiness`)
  expect(readiness.status, 'HTTP readiness эмулятора').toBe(200)
  expect(JSON.parse(readiness.body).status, 'readiness эмулятора включает проверку БД').toBe('UP')
  const spa = await httpGet(MAIN_UI_URL)
  expect(spa.status, 'основной SPA отвечает через nginx').toBe(200)

  // Миграции применены к обеим PostgreSQL выделенного проекта (П01.3).
  expectMigrationsApplied(await listAppliedMigrations('main-db'), MAIN_DB_MIGRATIONS)
  expectMigrationsApplied(await listAppliedMigrations('emulator-db'), EMULATOR_DB_MIGRATIONS)

  // Вход каждым демонстрационным пользователем основного приложения (П01.4):
  // реальный логин с серверной сессией и чтение собственной учётной записи.
  const sessions: APIRequestContext[] = []
  try {
    for (const role of ['initiator', 'operator', 'manager'] as const) {
      const { ctx, login } = await loginMainContext(role)
      sessions.push(ctx)
      const me = await getJson<UserInfo>(ctx, '/api/me')
      expect(me.login, `вход демонстрационного пользователя ${login}`).toBe(login)
      expect(me.role, `роль демонстрационного пользователя ${login}`).toBe(role.toUpperCase())
    }

    // Основной реестр доступен после чистого запуска. Наличие подготовленных
    // демонстрационных заданий и повторная подготовка без дублей (П01.5/П01.6) —
    // объём шага 7 и здесь сознательно не проверяются.
    const registry = await getJson<{ totalElements: number; content: unknown[] }>(
      sessions[0],
      '/api/tasks?size=1',
    )
    expect(typeof registry.totalElements, 'реестр заданий отвечает страницей').toBe('number')
    expect(Array.isArray(registry.content), 'страница реестра содержит content').toBe(true)
  } finally {
    await disposeAll(sessions)
  }

  // Отдельный вход владельца в консоль эмулятора (П01.4) и активный пресет
  // NORMAL после чистого запуска (П01.5).
  const owner = await loginOwnerContext()
  try {
    const me = await getJson<OwnerView>(owner, '/management/api/me')
    expect(me.login, 'вход владельца консоли').toBe('owner')
    const state = await getJson<EmulatorStateView>(owner, '/management/api/state')
    expect(state.activeScenario, 'после чистого запуска активен пресет NORMAL').toBe('NORMAL')
  } finally {
    await owner.dispose()
  }
})

// ---------------------------------------------------------------------------
// 2. П04 (шаг 6). Перезапуск эмулятора с заданием в полёте: операции и число
//    исполнений сохранены, доставка восстанавливается автоматически
// ---------------------------------------------------------------------------

test('2. П04.6: перезапуск эмулятора между приёмом и доставкой — операции и исполнение сохранены', async () => {
  test.setTimeout(300_000)
  const owner = await loginOwnerContext()
  const initiator = await loginMainContext('initiator')
  const operator = await loginMainContext('operator')
  const title = `${FRAGMENT} П04.6 restart эмулятора в полёте`
  try {
    await setScenario(owner, 'DELAYED_RESULT_10S')
    const task = await createTask(
      initiator.ctx,
      title,
      'принято эмулятором; результат отложен на 10 секунд — restart в окне задержки',
    )

    // Приём подтверждён; операция, исполнение и отложенный результат записаны,
    // доставка ещё не начиналась — restart выполняется строго «в полёте».
    await waitForOperatorTask(
      operator.ctx,
      task.businessTaskId,
      'приём подтверждён',
      (t) => t.acceptConfirmed,
      30_000,
    )
    const scheduled = await waitFor(
      'результат сохранён эмулятором с отложенной доставкой',
      async () => {
        const delivery = await getEmulatorResultDelivery(task.businessTaskId)
        return delivery !== null && delivery.deliveryStatus === 'SCHEDULED_DELAY' ? delivery : null
      },
      { timeoutMs: 15_000 },
    )
    expect(scheduled.deliveredAtEpoch, 'доставка ещё не выполнялась').toBeNull()
    const statsBefore = await getEmulatorTaskStats(task.businessTaskId)
    expect(statsBefore.operations).toBe(1)
    expect(statsBefore.executions).toBe(1)
    expect(statsBefore.results).toBe(1)

    // Перезапуск эмулятора между приёмом и доставкой результата.
    await compose(['restart', 'emulator'])
    await waitHealthy(['emulator'])

    // Консоль владельца снова доступна, пресет и журналы пережили restart:
    // операции и число исполнений не изменились.
    const ownerAfter = await loginOwnerContext()
    try {
      const state = await getJson<EmulatorStateView>(ownerAfter, '/management/api/state')
      expect(state.activeScenario, 'пресет пережил перезапуск').toBe('DELAYED_RESULT_10S')
    } finally {
      await ownerAfter.dispose()
    }
    const statsAfter = await getEmulatorTaskStats(task.businessTaskId)
    expect(statsAfter.operations, 'операции сохранены').toBe(statsBefore.operations)
    expect(statsAfter.executions, 'число исполнений сохранено').toBe(statsBefore.executions)
    expect(statsAfter.results, 'сохранённый результат не потерян').toBe(statsBefore.results)

    // Автоматическая доставка восстанавливается без действий пользователя;
    // отложенная пауза соблюдена и после перезапуска.
    const delivered = await waitFor(
      'отложенный результат доставлен автоматически после restart',
      async () => {
        const current = await getEmulatorResultDelivery(task.businessTaskId)
        return current?.deliveryStatus === 'DELIVERED' ? current : null
      },
      { timeoutMs: 60_000, intervalMs: 500 },
    )
    expect(delivered.deliveredAtEpoch!).toBeGreaterThanOrEqual(
      delivered.scheduledDeliveryAtEpoch! - 0.5,
    )
    expect(delivered.successfulDeliveryAttempts).toBeGreaterThanOrEqual(1)

    // Фактическое состояние основного приложения сходится (канал — callback или
    // опередившая сверка, оба допустимы); дублей и повторного исполнения нет.
    const done = await waitForActualOutcome(operator.ctx, task.businessTaskId, 'SUCCESS', 60_000)
    expect(done.acceptConfirmed).toBe(true)
    expect(await countTasksByTitle(title), 'задание не продублировано').toBe(1)
    const finalStats = await getEmulatorTaskStats(task.businessTaskId)
    expect(finalStats.operations, 'повторных операций после restart нет').toBe(1)
    expect(finalStats.executions, 'бизнес-исполнение ровно одно').toBe(1)

    const card = await getJson<TaskDetails>(initiator.ctx, `/api/tasks/${task.businessTaskId}`)
    expect(card.userStatus).toBe('DONE')
    expect(card.actualResult.outcome).toBe('SUCCESS')
  } finally {
    await disposeAll([owner, initiator.ctx, operator.ctx])
  }
})

// ---------------------------------------------------------------------------
// 3. П07 (шаги 3–6) и П04. Паузы переживают перезапуск backend и продолжают
//    расти; история попыток полна; принятое задание не потеряно
// ---------------------------------------------------------------------------

test('3. П07: паузы продолжают расти после перезапуска backend; история полна, задание не потеряно', async () => {
  test.setTimeout(420_000)
  const owner = await loginOwnerContext()
  const initiator = await loginMainContext('initiator')
  const operator = await loginMainContext('operator')
  const title = `${FRAGMENT} П07 паузы после restart`
  try {
    await setScenario(owner, 'UNAVAILABLE')
    const task = await createTask(
      initiator.ctx,
      title,
      'временные отказы 503; расписание пауз переживает перезапуск backend',
    )

    // Паузы между попытками собираются из сохранённой строки очереди основной
    // БД (опрос каждые 250 мс; main-db при restart backend не останавливается).
    const gaps = new Map<number, number>()
    const statesSeen = new Set<string>()
    const collect = (row: QueueRow | null): QueueRow | null => {
      if (row === null) return null
      statesSeen.add(row.exchangeState)
      if (row.nextAttemptAtEpoch !== null && row.lastErrorAtEpoch !== null) {
        gaps.set(row.attemptCount, row.nextAttemptAtEpoch - row.lastErrorAtEpoch)
      }
      return row
    }

    // Число попыток выше демонстрационного порога; паузы растут экспоненциально
    // (2с → 4с → 8с → 16с → 32с ± jitter 20%), окончательной ошибки нет.
    const beforeRestart = await waitFor(
      `число попыток выше демонстрационного порога (${UNAVAILABLE_ATTEMPT_THRESHOLD})`,
      async () => {
        const row = collect(await getQueueRow(task.businessTaskId))
        return row !== null && row.attemptCount > UNAVAILABLE_ATTEMPT_THRESHOLD ? row : null
      },
      { timeoutMs: 120_000, intervalMs: 250 },
    )
    for (const n of [1, 2, 3, 4]) {
      expect(gaps.has(n), `замер паузы после попытки ${n}`).toBe(true)
    }
    expect(gaps.get(2)!).toBeGreaterThan(gaps.get(1)!)
    expect(gaps.get(3)!).toBeGreaterThan(gaps.get(2)!)
    expect(gaps.get(4)!).toBeGreaterThan(gaps.get(3)!)
    const attemptAtRestart = beforeRestart.attemptCount
    const gapAtRestart = gaps.get(attemptAtRestart)
    expect(gapAtRestart, 'замер паузы последней попытки перед restart').toBeDefined()

    // Перезапуск backend в период сбоя: счётчик попыток и запланированная пауза
    // сохранены — расписание повторов не сбрасывается на базовую паузу.
    await compose(['restart', 'backend'])
    await waitHealthy(['backend'])
    const firstAfter = await getQueueRow(task.businessTaskId)
    expect(firstAfter, 'запись очереди пережила перезапуск').not.toBeNull()
    expect(firstAfter!.attemptCount, 'счётчик попыток не сброшен').toBeGreaterThanOrEqual(
      attemptAtRestart,
    )
    if (firstAfter!.attemptCount === attemptAtRestart) {
      expect(
        firstAfter!.nextAttemptAtEpoch,
        'запланированная пауза пережила restart без сдвига',
      ).toBe(beforeRestart.nextAttemptAtEpoch)
    }

    // Повторы продолжаются автоматически; пауза после restart продолжает расти
    // от сохранённого счётчика, а не от базовой.
    await waitFor(
      'следующая попытка после перезапуска backend',
      async () => {
        const row = collect(await getQueueRow(task.businessTaskId))
        return row !== null && row.attemptCount > attemptAtRestart ? row : null
      },
      { timeoutMs: 120_000, intervalMs: 250 },
    )
    const gapAfterRestart = gaps.get(attemptAtRestart + 1)
    expect(gapAfterRestart, 'замер паузы попытки после restart').toBeDefined()
    expect(
      gapAfterRestart!,
      'экспоненциальный рост пауз продолжается после restart',
    ).toBeGreaterThan(gapAtRestart!)

    // За весь сбой не было перевода в окончательную ошибку.
    expect(statesSeen.has('ACTION_REQUIRED')).toBe(false)

    // Владелец выбирает NORMAL: успешная обработка без потерь и одно исполнение.
    await setScenario(owner, 'NORMAL')
    const done = await waitForActualOutcome(operator.ctx, task.businessTaskId, 'SUCCESS', 180_000)
    expect(done.acceptConfirmed).toBe(true)

    // История сохранена полностью: создание, постановка в очередь и каждая
    // физическая попытка с временным отказом на месте, без пропусков и дублей.
    expect(await countHistoryEvents(task.businessTaskId, 'TASK_CREATED')).toBe(1)
    expect(await countHistoryEvents(task.businessTaskId, 'QUEUED')).toBe(1)
    expect(await countHistoryEvents(task.businessTaskId, 'OPERATION_SENT')).toBe(done.attemptCount)
    expect(await countHistoryEvents(task.businessTaskId, 'TEMPORARY_FAILURE')).toBe(
      done.attemptCount - 1,
    )
    expect(await countHistoryEvents(task.businessTaskId, 'RESULT_RECEIVED'))
      .toBeGreaterThanOrEqual(1)
    const operations = await listOperatorOperations(operator.ctx, task.businessTaskId)
    expect(operations.length, 'каждая попытка журналирована').toBe(done.attemptCount)
    expect(new Set(operations.map((o) => o.operationId)).size).toBe(operations.length)
    expect(operations.filter((o) => o.outcome === 'TEMPORARY_ERROR').length).toBe(
      done.attemptCount - 1,
    )
    expect(operations.filter((o) => o.outcome === 'ACCEPTED').length).toBe(1)

    // Принятое задание не потеряно и не продублировано; бизнес-исполнение одно.
    expect(await countTasksByTitle(title)).toBe(1)
    const stats = await getEmulatorTaskStats(task.businessTaskId)
    expect(stats.executions, 'бизнес-исполнение ровно одно').toBe(1)
    expect(stats.acceptedOperations).toBe(1)
    expect(stats.temporaryErrors).toBe(stats.operations - 1)

    const card = await getJson<TaskDetails>(initiator.ctx, `/api/tasks/${task.businessTaskId}`)
    expect(card.userStatus).toBe('DONE')
    expect(card.actualResult.outcome).toBe('SUCCESS')
  } finally {
    await disposeAll([owner, initiator.ctx, operator.ctx])
  }
})
