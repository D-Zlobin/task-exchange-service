import { randomUUID } from 'node:crypto'
import { expect, test } from '@playwright/test'
import {
  BACKEND_URL,
  MAIN_SESSION_COOKIE,
  disposeAll,
  expectApiError,
  loginMainContext,
  loginOwnerContext,
  sendJson,
  withExtraHeaders,
} from '../../support/api'
import { ALL_SERVICES, ensureServicesUp } from '../../support/compose'
import {
  countHistoryEvents,
  countTasksByTitle,
  getEmulatorResultDelivery,
  getEmulatorTaskStats,
  getFindingsForTask,
  getOperatorTask,
  getReconciliationCursor,
  listOperatorResults,
  runManualReconciliation,
  setScenario,
  waitFor,
  waitForActualOutcome,
  waitForOperatorTask,
} from '../../support/delivery'
import {
  countActionKeys,
  getActualResultPointer,
  getManualClosureRow,
  manualCloseRaw,
  releaseResults,
  retryRaw,
} from '../../integration/support/corrected-results'
import {
  countActionKeysForTask,
  countRunTasks,
  createTaskWithKey,
  getActualPointerReceiptId,
  getCreationKeyTaskId,
  getMaxOperationSentAtEpoch,
  getQueueRowFull,
  listDuplicateRunTitles,
  listOperationJournal,
  listReceiptsFull,
  waitFreshScheduledRun,
} from './support/concurrency'

/**
 * WP-05-08: независимый высококонкурентный набор П14
 * (docs/spec/06-acceptance-tests.md) на итоговом состоянии шага 5 — реальные
 * HTTP-вызовы запущенных сервисов выделенного Compose-окружения и независимые
 * проверки чтения из обеих PostgreSQL. Никаких заглушек и SQL-изменений
 * бизнес-состояния: гонки создаются только параллельными реальными запросами
 * и штатными фоновыми процессами (планировщик доставки 1 с, сверка 5 с,
 * диспетчер callback 1 с).
 *
 * Карта покрытия шагов П14:
 * - тест 1 — П14.1: волны параллельных одинаковых созданий с одним ключом;
 * - тест 2 — П14.2: автоматический и ручной retry одновременно (гонка за одну
 *   запись очереди в момент созревания next_attempt_at);
 * - тест 3 — П14.3: параллельные ручные retry с одним и с разными ключами;
 * - тест 4 — П14.4–П14.5: одновременные retry и close, отсутствие отправок
 *   после подтверждённого закрытия;
 * - тест 5 — П14.6: одновременные callback (release владельцем) и сверка
 *   (ручной запуск оператора) одного результата;
 * - тест 6 — П14.7: смешанная параллельная нагрузка и глобальные инварианты
 *   всех заданий прогона (lost update, дубли, невозможные состояния, одно
 *   бизнес-исполнение при нескольких операциях).
 *
 * Гонки повторяются сериями итераций внутри тестов; ожидания — инварианты,
 * выполнимые при любом чередовании (порядок фиксируется в журнале прогона),
 * без статистического ослабления и без test.retry. Существующее покрытие не
 * дублируется: одиночная волна создания (api-regression тест 6) и параллельный
 * приём операций эмулятором (api-regression тест 11) доказаны ранее; здесь —
 * новые сквозные связи retry/close/сверки через оба сервиса и обе БД.
 *
 * Окружение: project secreate-s5-h, порты 58080/58081/58000/58432/58433;
 * результаты — e2e/test-results/step5/wp05-08. Повторный запуск не требует
 * ручной очистки: уникальные UUID/ключи прогона, пресет эмулятора
 * восстанавливается в NORMAL после каждого теста.
 */

const RUN = randomUUID().slice(0, 8)
const FRAGMENT = `E2E-WP0508-${RUN}`
const INITIATOR_ID = '00000000-0000-0000-0000-000000000001'

const sleep = (ms: number) => new Promise((resolve) => setTimeout(resolve, ms))

interface TrackedTask {
  taskId: string
  title: string
  creationKey: string
  expected: 'SUCCESS' | 'CLOSED'
}

/** Задания прогона для глобального инвариант-свипа теста 6 (П14.7). */
const trackedTasks: TrackedTask[] = []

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
  // Восстановление пресета после любого исхода: сбой одного теста не должен
  // ломать остальные; сервисы набор не останавливает.
  const owner = await loginOwnerContext()
  try {
    await setScenario(owner, 'NORMAL')
  } finally {
    await owner.dispose()
  }
})

// ---------------------------------------------------------------------------
// 1. П14.1. Параллельные одинаковые создания с одним ключом
// ---------------------------------------------------------------------------

test('1. П14.1: три волны по 12 параллельных созданий с одним ключом — ровно одно задание на ключ', async () => {
  test.setTimeout(180_000)
  const initiator = await loginMainContext('initiator')
  try {
    const cookie = `${MAIN_SESSION_COOKIE}=${initiator.token}`
    for (let wave = 1; wave <= 3; wave++) {
      const title = `${FRAGMENT} p14-1 волна ${wave}`
      const key = randomUUID()
      const body = {
        title,
        description: `волна ${wave}: двенадцать одинаковых запросов с одним ключом`,
        draftId: randomUUID(),
      }
      const results = await Promise.all(
        Array.from({ length: 12 }, () =>
          withExtraHeaders(BACKEND_URL, { Cookie: cookie }, (ctx) =>
            sendJson(ctx, 'POST', '/api/tasks', {
              data: body,
              headers: { 'Idempotency-Key': key },
            }),
          ),
        ),
      )

      const statuses = results.map((r) => r.status).sort((a, b) => a - b)
      expect(
        statuses,
        `волна ${wave}: один 201 и одиннадцать 200 (факт: ${statuses.join(',')})`,
      ).toEqual([...Array(11).fill(200), 201])
      const ids = new Set(results.map((r) => (r.body as { businessTaskId: string }).businessTaskId))
      expect(ids.size, `волна ${wave}: все ответы ссылаются на одно задание`).toBe(1)
      const taskId = [...ids][0]

      // PostgreSQL: одно задание, один ключ, одна очередь, стартовая история.
      expect(
        await countTasksByTitle(title),
        `волна ${wave}: одно задание по уникальному названию`,
      ).toBe(1)
      expect(
        await getCreationKeyTaskId(INITIATOR_ID, key),
        `волна ${wave}: ключ привязан к единственному заданию`,
      ).toBe(taskId)
      expect(
        await countHistoryEvents(taskId, 'TASK_CREATED'),
        `волна ${wave}: одно событие создания`,
      ).toBe(1)
      expect(
        await countHistoryEvents(taskId, 'QUEUED'),
        `волна ${wave}: одна постановка в очередь`,
      ).toBe(1)
      trackedTasks.push({ taskId, title, creationKey: key, expected: 'SUCCESS' })
    }
    expect(await countRunTasks(`${FRAGMENT} p14-1`), 'три волны — три задания').toBe(3)
  } finally {
    await initiator.ctx.dispose()
  }
})

// ---------------------------------------------------------------------------
// 2. П14.2. Автоматический и ручной retry одновременно
// ---------------------------------------------------------------------------

test('2. П14.2: гонка автоматического и ручного retry — отдельные операции, одно исполнение (3 итерации)', async () => {
  test.setTimeout(300_000)
  const owner = await loginOwnerContext()
  const initiator = await loginMainContext('initiator')
  const operator = await loginMainContext('operator')
  try {
    for (let iteration = 1; iteration <= 3; iteration++) {
      await setScenario(owner, 'UNAVAILABLE')
      const title = `${FRAGMENT} p14-2 гонка авто-ручной ${iteration}`
      const { details: task, key: creationKey } = await createTaskWithKey(
        initiator.ctx,
        title,
        'автоматический повтор созревает одновременно с ручным retry оператора',
      )
      const taskId = task.businessTaskId

      // Первая попытка завершилась временной ошибкой; автоматический повтор созрел.
      const pending = await waitFor(
        `итерация ${iteration}: первая попытка — временная ошибка, повтор запланирован`,
        async () => {
          const row = await getQueueRowFull(taskId)
          return row !== null &&
            row.exchangeState === 'PENDING_RETRY' &&
            row.attemptCount === 1 &&
            row.nextAttemptAtEpoch !== null
            ? row
            : null
        },
        { timeoutMs: 30_000 },
      )

      // Ручной retry — в момент созревания автоматического (гонка за одну запись очереди).
      const waitMs = Math.max(0, (pending.nextAttemptAtEpoch! - 0.2) * 1000 - Date.now())
      if (waitMs > 0) await sleep(waitMs)
      const retryKey = randomUUID()
      const retryResult = await retryRaw(operator.ctx, taskId, retryKey)
      expect(
        retryResult.status,
        `итерация ${iteration}: ручной retry в гонке → ${retryResult.status} (${retryResult.raw})`,
      ).toBe(200)

      // Планировщик обязан добавить свою операцию: журнал дорастает до трёх
      // (первая + ручная + плановая) в любом порядке сериализации.
      await waitFor(
        `итерация ${iteration}: автоматический повтор записан (задание ${taskId})`,
        async () => ((await listOperationJournal(taskId)).length >= 3 ? true : null),
        { timeoutMs: 20_000 },
      )
      const journal = await listOperationJournal(taskId)
      expect(
        journal.length,
        `итерация ${iteration}: ровно три операции до восстановления ` +
          `(журнал: ${journal.map((row) => `${row.attemptNo}:${row.trigger}`).join(' → ')})`,
      ).toBe(3)
      expect(journal.map((row) => row.attemptNo), 'нумерация попыток непрерывна').toEqual([1, 2, 3])
      expect(new Set(journal.map((row) => row.operationId)).size, 'operation_id различны').toBe(3)
      expect(new Set(journal.map((row) => row.correlationId)).size, 'correlation_id различны').toBe(3)
      const manual = journal.filter((row) => row.trigger === 'MANUAL_RETRY')
      expect(manual, 'ровно одна ручная операция — от моего retry').toHaveLength(1)
      expect(manual[0].operatorLogin, 'автор ручной операции — оператор').toBe('operator')
      expect(journal.filter((row) => row.trigger === 'SCHEDULER'), 'две плановые операции').toHaveLength(2)
      expect(
        (await getQueueRowFull(taskId))?.attemptCount,
        'счётчик попыток очереди без lost update',
      ).toBe(3)
      console.log(
        `[WP-05-08] П14.2 итерация ${iteration}: порядок сериализации ` +
          journal.map((row) => `${row.attemptNo}:${row.trigger}`).join(' → '),
      )

      // Восстановление после NORMAL: автоматический повтор завершает обмен успехом.
      await setScenario(owner, 'NORMAL')
      const done = await waitForActualOutcome(operator.ctx, taskId, 'SUCCESS', 90_000)
      expect(done.acceptConfirmed, 'приём подтверждён').toBe(true)
      const stats = await getEmulatorTaskStats(taskId)
      expect(stats.executions, `итерация ${iteration}: ровно одно бизнес-исполнение`).toBe(1)
      expect(stats.acceptedOperations, 'успешный приём ровно один').toBe(1)
      const finalJournal = await listOperationJournal(taskId)
      expect(
        stats.operations,
        'каждая операция backend журналирована эмулятором (обе PostgreSQL согласованы)',
      ).toBe(finalJournal.length)
      expect(finalJournal.filter((row) => row.trigger === 'MANUAL_RETRY')).toHaveLength(1)
      expect(await countTasksByTitle(title), 'дублей задания нет').toBe(1)
      trackedTasks.push({ taskId, title, creationKey, expected: 'SUCCESS' })
    }
  } finally {
    await disposeAll([owner, initiator.ctx, operator.ctx])
  }
})

// ---------------------------------------------------------------------------
// 3. П14.3. Параллельные ручные retry с одним и с разными ключами
// ---------------------------------------------------------------------------

test('3. П14.3: восемь параллельных retry с одним ключом — одна операция; четыре с разными — четыре', async () => {
  test.setTimeout(240_000)
  const owner = await loginOwnerContext()
  const initiator = await loginMainContext('initiator')
  const operator = await loginMainContext('operator')
  try {
    await setScenario(owner, 'UNAVAILABLE')
    const title = `${FRAGMENT} p14-3 ключи retry`
    const { details: task, key: creationKey } = await createTaskWithKey(
      initiator.ctx,
      title,
      'параллельные ручные повторы: двойной клик и намеренные отдельные операции',
    )
    const taskId = task.businessTaskId
    await waitFor(
      'первая попытка — временная ошибка, обмен ждёт повтора',
      async () => {
        const row = await getQueueRowFull(taskId)
        return row !== null && row.exchangeState === 'PENDING_RETRY' ? row : null
      },
      { timeoutMs: 30_000 },
    )
    const operatorCookie = `${MAIN_SESSION_COOKIE}=${operator.token}`

    // Волна A: восемь параллельных retry с ОДНИМ ключом (двойной клик).
    const sharedKey = randomUUID()
    const waveA = await Promise.all(
      Array.from({ length: 8 }, () =>
        withExtraHeaders(BACKEND_URL, { Cookie: operatorCookie }, (ctx) =>
          retryRaw(ctx, taskId, sharedKey),
        ),
      ),
    )
    for (const [index, result] of waveA.entries()) {
      expect(result.status, `волна A запрос ${index + 1}/8 → ${result.status} (${result.raw})`).toBe(200)
    }
    let journal = await listOperationJournal(taskId)
    expect(
      journal.filter((row) => row.trigger === 'MANUAL_RETRY'),
      'волна A: двойной клик не создал вторую операцию',
    ).toHaveLength(1)
    expect(await countActionKeys('RETRY', taskId, sharedKey), 'волна A: ключ израсходован один раз').toBe(1)
    expect(await countActionKeysForTask(taskId, 'RETRY'), 'волна A: других ключей нет').toBe(1)

    // Волна B: четыре параллельных retry с РАЗНЫМИ ключами (намеренные операции).
    const distinctKeys = Array.from({ length: 4 }, () => randomUUID())
    const waveB = await Promise.all(
      distinctKeys.map((key) =>
        withExtraHeaders(BACKEND_URL, { Cookie: operatorCookie }, (ctx) =>
          retryRaw(ctx, taskId, key),
        ),
      ),
    )
    for (const [index, result] of waveB.entries()) {
      expect(result.status, `волна B запрос ${index + 1}/4 → ${result.status} (${result.raw})`).toBe(200)
    }
    journal = await listOperationJournal(taskId)
    const manualOps = journal.filter((row) => row.trigger === 'MANUAL_RETRY')
    expect(manualOps, 'волна B: каждый намеренный retry — отдельная операция').toHaveLength(5)
    expect(new Set(manualOps.map((row) => row.operationId)).size, 'operation_id различны').toBe(5)
    expect(new Set(manualOps.map((row) => row.correlationId)).size, 'correlation_id различны').toBe(5)
    expect(await countActionKeysForTask(taskId, 'RETRY'), 'все пять ключей израсходованы').toBe(5)
    expect(
      journal.map((row) => row.attemptNo),
      'сериализация на блокировках: нумерация попыток непрерывна',
    ).toEqual(journal.map((_, index) => index + 1))
    expect(
      (await getQueueRowFull(taskId))?.attemptCount,
      'счётчик попыток равен журналу (без lost update)',
    ).toBe(journal.length)
    expect(
      await countHistoryEvents(taskId, 'RETRY_REQUESTED'),
      'событие истории на каждый применённый retry',
    ).toBe(5)
    console.log(
      `[WP-05-08] П14.3: журнал после волн ${journal.map((row) => `${row.attemptNo}:${row.trigger}`).join(' → ')}`,
    )

    // Восстановление после NORMAL: одно бизнес-исполнение независимо от числа операций.
    await setScenario(owner, 'NORMAL')
    await waitForActualOutcome(operator.ctx, taskId, 'SUCCESS', 90_000)
    const stats = await getEmulatorTaskStats(taskId)
    expect(stats.executions, 'ровно одно бизнес-исполнение при шести операциях').toBe(1)
    const finalJournal = await listOperationJournal(taskId)
    expect(stats.operations, 'операции обеих PostgreSQL согласованы').toBe(finalJournal.length)
    expect(finalJournal.filter((row) => row.trigger === 'MANUAL_RETRY')).toHaveLength(5)
    expect(await countTasksByTitle(title), 'дублей задания нет').toBe(1)
    trackedTasks.push({ taskId, title, creationKey, expected: 'SUCCESS' })
  } finally {
    await disposeAll([owner, initiator.ctx, operator.ctx])
  }
})

// ---------------------------------------------------------------------------
// 4. П14.4–П14.5. Одновременные retry и close; после закрытия отправок нет
// ---------------------------------------------------------------------------

test('4. П14.4–П14.5: гонка retry и close — сериализуемое состояние, после закрытия отправок нет (4 итерации)', async () => {
  test.setTimeout(300_000)
  const owner = await loginOwnerContext()
  const initiator = await loginMainContext('initiator')
  const operator = await loginMainContext('operator')
  try {
    for (let iteration = 1; iteration <= 4; iteration++) {
      await setScenario(owner, 'UNAVAILABLE')
      const title = `${FRAGMENT} p14-4 гонка retry-close ${iteration}`
      const { details: task, key: creationKey } = await createTaskWithKey(
        initiator.ctx,
        title,
        'одновременные ручной повтор и ручное закрытие одного задания',
      )
      const taskId = task.businessTaskId
      await waitFor(
        `итерация ${iteration}: обмен ждёт повтора`,
        async () => {
          const row = await getQueueRowFull(taskId)
          return row !== null && row.exchangeState === 'PENDING_RETRY' ? row : null
        },
        { timeoutMs: 30_000 },
      )

      const retryKey = randomUUID()
      const closeKey = randomUUID()
      const reason = `Гонка retry/close, итерация ${iteration} прогона ${RUN}`
      const [retryResult, closeResult] = await Promise.all([
        retryRaw(operator.ctx, taskId, retryKey),
        manualCloseRaw(operator.ctx, taskId, reason, closeKey),
      ])

      // Закрытие подтверждается в любом порядке; retry либо успел до него,
      // либо отклонён как недопустимый переход закрытого задания.
      expect(
        closeResult.status,
        `итерация ${iteration}: закрытие подтверждено (${closeResult.raw})`,
      ).toBe(200)
      const retryWon = retryResult.status === 200
      if (!retryWon) {
        expectApiError(retryResult, 409, 'INVALID_STATE_TRANSITION')
      }
      console.log(
        `[WP-05-08] П14.4 итерация ${iteration}: retry ${retryWon ? 'успел до закрытия (200)' : 'отклонён (409 INVALID_STATE_TRANSITION)'}`,
      )

      // Единое сериализуемое конечное состояние.
      const card = await getOperatorTask(operator.ctx, taskId)
      expect(card.exchangeState, `итерация ${iteration}: обмен закрыт`).toBe('MANUALLY_CLOSED')
      expect(card.manuallyClosed?.reason).toBe(reason)
      expect(card.manuallyClosed?.closedBy).toBe('operator')
      const queue = await getQueueRowFull(taskId)
      expect(queue?.exchangeState).toBe('MANUALLY_CLOSED')
      expect(queue?.nextAttemptAtEpoch, 'закрытая запись не планируется').toBeNull()
      expect(queue?.pendingTrigger, 'ручной триггер не завис').toBeNull()
      const closure = await getManualClosureRow(taskId)
      expect(closure?.reason, 'причина первого закрытия зафиксирована').toBe(reason)
      expect(await countHistoryEvents(taskId, 'MANUALLY_CLOSED'), 'ровно одно событие закрытия').toBe(1)
      expect(
        await countHistoryEvents(taskId, 'RETRY_REQUESTED'),
        'событие retry — только если он успел',
      ).toBe(retryWon ? 1 : 0)
      const journal = await listOperationJournal(taskId)
      expect(
        journal.filter((row) => row.trigger === 'MANUAL_RETRY'),
        'операция retry — только если он успел',
      ).toHaveLength(retryWon ? 1 : 0)
      expect(await countActionKeys('RETRY', taskId, retryKey)).toBe(retryWon ? 1 : 0)
      expect(await countActionKeys('MANUAL_CLOSE', taskId, closeKey), 'ключ закрытия израсходован').toBe(1)
      if (retryWon) {
        const maxSentAt = await getMaxOperationSentAtEpoch(taskId)
        expect(
          maxSentAt!,
          'отправка выигравшего retry завершилась до подтверждённого закрытия',
        ).toBeLessThanOrEqual(closure!.closedAtEpoch)
      }

      // П14.5: после подтверждённого закрытия ни автоматических, ни ручных отправок.
      const backendOpsAtClose = journal.length
      const emulatorOpsAtClose = (await getEmulatorTaskStats(taskId)).operations
      // Окно длиннее тика планировщика (1 с) и базовой паузы повторов (2 с).
      await sleep(3_500)
      expect(
        (await listOperationJournal(taskId)).length,
        `итерация ${iteration}: новых операций после закрытия нет`,
      ).toBe(backendOpsAtClose)
      expect(
        (await getEmulatorTaskStats(taskId)).operations,
        `итерация ${iteration}: эмулятор не получил отправок после закрытия`,
      ).toBe(emulatorOpsAtClose)
      expectApiError(await retryRaw(operator.ctx, taskId, randomUUID()), 409, 'INVALID_STATE_TRANSITION')

      // Повторное закрытие той же причиной — без нового события и расхода ключа.
      const repeatKey = randomUUID()
      const repeatClose = await manualCloseRaw(operator.ctx, taskId, reason, repeatKey)
      expect(repeatClose.status, 'повторное закрытие той же причиной → 200').toBe(200)
      expect(await countHistoryEvents(taskId, 'MANUALLY_CLOSED'), 'второго события нет').toBe(1)
      expect(
        await countActionKeys('MANUAL_CLOSE', taskId, repeatKey),
        'ключ повторного закрытия не расходован',
      ).toBe(0)
      expect((await getManualClosureRow(taskId))?.closedAtEpoch, 'первое закрытие не переписано').toBe(
        closure?.closedAtEpoch,
      )

      // Другая причина после закрытия — конфликт без переписывания первой записи.
      expectApiError(
        await manualCloseRaw(operator.ctx, taskId, `${reason} — иная причина`, randomUUID()),
        409,
        'CONFLICT',
      )
      expect((await getManualClosureRow(taskId))?.reason).toBe(reason)

      const stats = await getEmulatorTaskStats(taskId)
      expect(stats.executions, 'закрытое без результата задание не исполнялось').toBe(0)
      expect(await countTasksByTitle(title), 'дублей задания нет').toBe(1)
      trackedTasks.push({ taskId, title, creationKey, expected: 'CLOSED' })
    }
  } finally {
    await disposeAll([owner, initiator.ctx, operator.ctx])
  }
})

// ---------------------------------------------------------------------------
// 5. П14.6. Одновременные callback и сверка одного результата
// ---------------------------------------------------------------------------

test('5. П14.6: гонка callback и сверки одного результата — оба канала, единое актуальное состояние (4 итерации)', async () => {
  test.setTimeout(300_000)
  const owner = await loginOwnerContext()
  const initiator = await loginMainContext('initiator')
  const operator = await loginMainContext('operator')
  try {
    await setScenario(owner, 'MANUAL_RESULT_DELIVERY')
    for (let iteration = 1; iteration <= 4; iteration++) {
      // Синхронизация с плановой сверкой: окно до следующего тика (~5 с)
      // отдаёт гонку ручному запуску; инварианты выполнимы при любом исходе.
      await waitFreshScheduledRun()
      const title = `${FRAGMENT} p14-6 гонка callback-сверка ${iteration}`
      const { details: task, key: creationKey } = await createTaskWithKey(
        initiator.ctx,
        title,
        'release владельцем и ручная сверка оператора одновременно обрабатывают один result_id',
      )
      const taskId = task.businessTaskId
      await waitForOperatorTask(
        operator.ctx,
        taskId,
        'приём подтверждён',
        (current) => current.acceptConfirmed,
        30_000,
      )
      const held = await waitFor(
        `итерация ${iteration}: результат сохранён эмулятором и удержан`,
        async () => getEmulatorResultDelivery(taskId),
        { timeoutMs: 15_000 },
      )
      expect(held.deliveryStatus, 'callback ещё не отправлялся').toBe('PENDING')
      expect(held.deliveryAttempts, 'попыток доставки не было').toBe(0)

      // Гонка: release владельцем (callback диспетчером ~1 с) и ручная сверка
      // оператора (немедленное чтение внешнего журнала) — одновременно.
      const [release, manualRun] = await Promise.all([
        releaseResults(owner, [held.resultId]),
        runManualReconciliation(operator.ctx),
      ])
      expect(release.deliveries[0]?.resultId, 'release подтвердил доставку результата').toBe(held.resultId)
      expect(manualRun.status, 'ручной запуск сверки завершён').toBe('COMPLETED')

      // Оба канала доставили один resultId; каждое получение сохранено.
      const racedReceipts = await waitFor(
        `итерация ${iteration}: получения обоих каналов сохранены (задание ${taskId})`,
        async () => {
          const rows = await listReceiptsFull(taskId)
          return rows.some((row) => row.source === 'CALLBACK') &&
            rows.some((row) => row.source === 'RECONCILIATION')
            ? rows
            : null
        },
        { timeoutMs: 30_000 },
      )
      expect(
        new Set(racedReceipts.map((row) => row.resultId)),
        'все получения — один и тот же resultId',
      ).toEqual(new Set([held.resultId]))
      expect(
        racedReceipts.filter((row) => row.source === 'RECONCILIATION'),
        'курсор сериализует запуски: получение сверкой ровно одно',
      ).toHaveLength(1)
      if (manualRun.fetchedResults > 0) {
        expect(
          racedReceipts.some(
            (row) => row.source === 'RECONCILIATION' && row.reconciliationRunId === manualRun.runId,
          ),
          'получение сверки привязано к ручному запуску оператора',
        ).toBe(true)
      }

      // Единое актуальное состояние без lost update: указатель — последнее получение.
      await waitForActualOutcome(operator.ctx, taskId, 'SUCCESS', 30_000)
      expect(await getReconciliationCursor(), 'курсор прошёл результат').toBeGreaterThanOrEqual(held.seq)
      const stats = await getEmulatorTaskStats(taskId)
      expect(stats.executions, 'ровно одно бизнес-исполнение').toBe(1)
      expect(stats.results, 'один сохранённый результат').toBe(1)
      await waitFor(
        'callback-доставка результата завершена',
        async () => {
          const delivery = await getEmulatorResultDelivery(taskId)
          return delivery?.deliveryStatus === 'DELIVERED' ? delivery : null
        },
        { timeoutMs: 30_000 },
      )

      // Квисцентное чтение получений после DELIVERED: новых callback не будет,
      // курсор прошёл результат — состав получений стабилен.
      const receipts = await listReceiptsFull(taskId)
      const last = receipts[receipts.length - 1]
      expect(
        await getActualPointerReceiptId(taskId),
        'указатель актуальности — последнее по порядку получения сообщение',
      ).toBe(last.id)
      expect((await getActualResultPointer(taskId))?.outcome).toBe('SUCCESS')
      const resultEvents =
        (await countHistoryEvents(taskId, 'RESULT_RECEIVED')) +
        (await countHistoryEvents(taskId, 'RESULT_RECOVERED'))
      expect(resultEvents, 'история хранит событие каждого получения').toBe(receipts.length)

      // Порядок каналов и расхождение сверки согласованы между собой.
      const findings = await getFindingsForTask(taskId)
      const missingFindings = findings.filter(
        (finding) => finding.type === 'MISSING_INBOUND_RESULT' && finding.resultId === held.resultId,
      )
      if (receipts[0].source === 'RECONCILIATION') {
        expect(
          missingFindings,
          'сверка восстановила результат раньше callback — расхождение зафиксировано',
        ).toHaveLength(1)
      } else {
        expect(
          missingFindings,
          'callback пришёл первым — сверка увидела дубль без расхождения',
        ).toHaveLength(0)
      }
      console.log(
        `[WP-05-08] П14.6 итерация ${iteration}: каналы ${receipts.map((row) => row.source).join(' → ')}, ` +
          `ручной запуск fetched=${manualRun.fetchedResults}, задание ${taskId}`,
      )

      // Представление оператора согласовано с независимым чтением БД.
      const operatorResults = await listOperatorResults(operator.ctx, taskId)
      expect(operatorResults.length, 'оператор видит каждое получение').toBe(receipts.length)
      expect(
        new Set(operatorResults.map((row) => row.channel)),
        'оператору видны оба канала',
      ).toEqual(new Set(['CALLBACK', 'RECONCILIATION']))
      trackedTasks.push({ taskId, title, creationKey, expected: 'SUCCESS' })
    }
  } finally {
    await disposeAll([owner, initiator.ctx, operator.ctx])
  }
})

// ---------------------------------------------------------------------------
// 6. П14.7. Смешанная параллельная нагрузка и глобальные инварианты прогона
// ---------------------------------------------------------------------------

test('6. П14.7: смешанная нагрузка и глобальные инварианты — без lost update, дублей и невозможных состояний', async () => {
  test.setTimeout(300_000)
  const owner = await loginOwnerContext()
  const initiator = await loginMainContext('initiator')
  const operator = await loginMainContext('operator')
  try {
    // Часть A: шесть заданий созданы параллельно; каждое получает пару
    // одновременных retry с одним ключом; затем все шесть восстанавливаются
    // одновременными retry под NORMAL.
    await setScenario(owner, 'UNAVAILABLE')
    const mixed = await Promise.all(
      Array.from({ length: 6 }, (_, index) =>
        createTaskWithKey(
          initiator.ctx,
          `${FRAGMENT} p14-7 смешанное ${index + 1}`,
          'смешанная параллельная нагрузка: создание, повторы, восстановление',
        ),
      ),
    )
    for (const [index, entry] of mixed.entries()) {
      await waitFor(
        `смешанное задание ${index + 1}: обмен ждёт повтора`,
        async () => {
          const row = await getQueueRowFull(entry.details.businessTaskId)
          return row !== null && row.exchangeState === 'PENDING_RETRY' ? row : null
        },
        { timeoutMs: 30_000 },
      )
    }
    const operatorCookie = `${MAIN_SESSION_COOKIE}=${operator.token}`
    const sharedKeys = mixed.map(() => randomUUID())
    const burst = await Promise.all(
      mixed.flatMap((entry, index) =>
        [0, 1].map(() =>
          withExtraHeaders(BACKEND_URL, { Cookie: operatorCookie }, (ctx) =>
            retryRaw(ctx, entry.details.businessTaskId, sharedKeys[index]),
          ),
        ),
      ),
    )
    for (const [index, result] of burst.entries()) {
      expect(result.status, `смешанный retry ${index + 1}/12 → ${result.status} (${result.raw})`).toBe(200)
    }
    for (const [index, entry] of mixed.entries()) {
      const taskId = entry.details.businessTaskId
      expect(
        (await listOperationJournal(taskId)).filter((row) => row.trigger === 'MANUAL_RETRY'),
        `смешанное задание ${index + 1}: пара same-key retry дала одну операцию`,
      ).toHaveLength(1)
    }

    await setScenario(owner, 'NORMAL')
    const recovery = await Promise.all(
      mixed.map((entry) => retryRaw(operator.ctx, entry.details.businessTaskId, randomUUID())),
    )
    for (const [index, result] of recovery.entries()) {
      expect(result.status, `восстанавливающий retry ${index + 1}/6 → ${result.status} (${result.raw})`).toBe(200)
    }
    for (const [index, entry] of mixed.entries()) {
      const taskId = entry.details.businessTaskId
      await waitForActualOutcome(operator.ctx, taskId, 'SUCCESS', 90_000)
      const stats = await getEmulatorTaskStats(taskId)
      expect(stats.executions, `смешанное задание ${index + 1}: одно исполнение`).toBe(1)
      trackedTasks.push({
        taskId,
        title: `${FRAGMENT} p14-7 смешанное ${index + 1}`,
        creationKey: entry.key,
        expected: 'SUCCESS',
      })
    }
    console.log('[WP-05-08] П14.7: смешанная нагрузка завершена, начат глобальный свип инвариантов')

    // Часть B: глобальные инварианты всех заданий прогона (тесты 1–6).
    expect(await countRunTasks(FRAGMENT), 'всего заданий прогона').toBe(trackedTasks.length)
    expect(await listDuplicateRunTitles(FRAGMENT), 'дублей заданий по названиям нет').toEqual([])
    for (const tracked of trackedTasks) {
      const label = `задание ${tracked.taskId} («${tracked.title}»)`
      // Создание: одно задание, один расходованный ключ.
      expect(await countTasksByTitle(tracked.title), `${label}: одна запись tasks`).toBe(1)
      expect(
        await getCreationKeyTaskId(INITIATOR_ID, tracked.creationKey),
        `${label}: ключ создания привязан к нему`,
      ).toBe(tracked.taskId)

      // Операции: счётчик без lost update, идентификаторы различны, нумерация непрерывна.
      const journal = await listOperationJournal(tracked.taskId)
      const queue = await getQueueRowFull(tracked.taskId)
      expect(queue, `${label}: запись очереди существует`).not.toBeNull()
      expect(queue?.attemptCount, `${label}: счётчик попыток равен журналу операций`).toBe(journal.length)
      expect(new Set(journal.map((row) => row.operationId)).size, `${label}: operation_id различны`).toBe(
        journal.length,
      )
      expect(
        journal.map((row) => row.attemptNo),
        `${label}: нумерация попыток непрерывна`,
      ).toEqual(journal.map((_, index) => index + 1))
      const stats = await getEmulatorTaskStats(tracked.taskId)
      expect(stats.operations, `${label}: операции обеих PostgreSQL совпадают`).toBe(journal.length)

      // Терминальная согласованность без невозможных состояний.
      if (tracked.expected === 'SUCCESS') {
        expect(queue?.exchangeState, `${label}: обмен завершён`).toBe('PROCESSING_COMPLETED')
        expect(queue?.pendingTrigger, `${label}: ручной триггер не завис`).toBeNull()
        expect(stats.executions, `${label}: ровно одно бизнес-исполнение`).toBe(1)
        expect(stats.results, `${label}: один сохранённый результат`).toBe(1)
        const receipts = await listReceiptsFull(tracked.taskId)
        expect(receipts.length, `${label}: результат получен`).toBeGreaterThanOrEqual(1)
        expect(
          await getActualPointerReceiptId(tracked.taskId),
          `${label}: указатель актуальности — последнее получение`,
        ).toBe(receipts[receipts.length - 1].id)
        const resultEvents =
          (await countHistoryEvents(tracked.taskId, 'RESULT_RECEIVED')) +
          (await countHistoryEvents(tracked.taskId, 'RESULT_RECOVERED'))
        expect(resultEvents, `${label}: история хранит каждое получение`).toBe(receipts.length)
        expect(await getManualClosureRow(tracked.taskId), `${label}: закрытия нет`).toBeNull()
      } else {
        expect(queue?.exchangeState, `${label}: обмен закрыт`).toBe('MANUALLY_CLOSED')
        expect(queue?.nextAttemptAtEpoch, `${label}: закрытая запись не планируется`).toBeNull()
        expect(stats.executions, `${label}: закрытое без результата не исполнялось`).toBe(0)
        const closure = await getManualClosureRow(tracked.taskId)
        expect(closure, `${label}: запись закрытия существует`).not.toBeNull()
        const maxSentAt = await getMaxOperationSentAtEpoch(tracked.taskId)
        if (maxSentAt !== null) {
          expect(
            maxSentAt,
            `${label}: все отправки завершились до подтверждённого закрытия`,
          ).toBeLessThanOrEqual(closure!.closedAtEpoch)
        }
        expect(
          (await listReceiptsFull(tracked.taskId)).length,
          `${label}: результатов у закрытого нет`,
        ).toBe(0)
      }
      expect(await countHistoryEvents(tracked.taskId, 'TASK_CREATED'), `${label}: одно создание`).toBe(1)
      expect(await countHistoryEvents(tracked.taskId, 'QUEUED'), `${label}: одна постановка в очередь`).toBe(1)
    }
    console.log(
      `[WP-05-08] П14.7: инварианты подтверждены для ${trackedTasks.length} заданий прогона ${RUN}`,
    )
  } finally {
    await disposeAll([owner, initiator.ctx, operator.ctx])
  }
})
