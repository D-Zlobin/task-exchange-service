import { randomUUID } from 'node:crypto'
import { expect, test } from '@playwright/test'
import {
  BACKEND_URL,
  disposeAll,
  getJson,
  loginMainContext,
  loginOwnerContext,
  type EmulatorStateView,
  type ExecutionEntry,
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
import {
  ALL_SERVICES,
  compose,
  containerStartedAt,
  ensureServicesUp,
  waitHealthy,
  waitHttpGone,
} from '../../support/compose'
import { queryCount, queryScalar } from '../../support/db'
import {
  createTask,
  expectEmulatorJournalsPreserved,
  getEmulatorCoreCounts,
  getEmulatorTaskStats,
  listEmulatorOperations,
  listEmulatorResults,
  setScenario,
  snapshotEmulatorJournals,
  waitFor,
  waitForActualOutcome,
} from '../../support/delivery'
import {
  openConsoleResultsFiltered,
  selectPresetThroughConsoleUi,
  waitConsoleResultRow,
} from '../../full-journey/support/journey'
import {
  expectContainerRunning,
  listOwnerAuditEntries,
  mutationAttemptStatus,
  openConsoleJournalFiltered,
} from './support/independence'

/**
 * WP-05-01: полный автоматический сценарий П15 (независимость эмулятора и
 * владельца, docs/spec/06-acceptance-tests.md §П15) против выделенного
 * Docker Compose проекта (COMPOSE_PROJECT, порты и каталог результатов
 * назначает координатор; для этого пакета — project secreate-s5-a, порты
 * 51080/51081/51000/51432/51433, результаты e2e/test-results/step5/wp05-01).
 *
 * Это единая цепочка из пяти последовательных тестов на одном состоянии
 * (workers: 1 в playwright.config.ts): задание, созданное в тесте 1, проходит
 * через смену пресета при остановленном основном приложении, перезапуск
 * эмулятора и возврат основных сервисов. Разрыв цепочки недопустим, поэтому
 * сервисы между тестами 3–5 намеренно не восстанавливаются; восстановление —
 * в finally теста 5 и страховочном afterAll (сервисы подняты, пресет NORMAL),
 * чтобы сбой цепочки не ломал соседние spec-файлы.
 *
 * Покрытие шагов П15 и новые сквозные связи (ранее не проверенные):
 * - тест 1 (П15.1–3): несколько повторных доставок одного задания реальным
 *   контуром (UNAVAILABLE → NORMAL, а не прямые вызовы external-api) —
 *   журнал операций владельца сравнивается с независимым счётчиком
 *   исполнений в UI консоли, прямом API и БД эмулятора одновременно;
 * - тест 2 (П15.4): попытки изменить журналы и счётчик с подставными телами
 *   через прямой API владельца и из аутентифицированной браузерной сессии
 *   консоли; контроль, что ни одна попытка не записалась;
 * - тест 3 (П15.5): остановка frontend+backend, повторный вход владельца в
 *   консоль, чтение журналов и СМЕНА ПРЕСЕТА при остановленном основном
 *   приложении (ранее смена пресета без основного приложения не проверялась);
 * - тест 4 (П15.6): перезапуск эмулятора при остановленном основном
 *   приложении (в WP-03-14 тест 10 основное приложение работало) — пресет,
 *   операции, исполнения, результаты и аудит сохранены (дайджесты журналов,
 *   API и UI после повторного входа);
 * - тест 5 (П15.7): возврат основных сервисов — backend читает реальные
 *   внешние данные без подставленных ответов: пресет, изменённый во время
 *   его простоя, счётчики, равные независимой БД, журналы задания через
 *   прокси и живой обмен новым заданием после восстановления.
 *
 * Состояния контейнеров проверяются на каждой границе цепочки (запущенные и
 * остановленные). Уникальные названия/UUID на запуск — повторный прогон не
 * требует ручной очистки. SQL — только SELECT для независимой проверки.
 *
 * Существующие проверки, которые этот пакет сознательно не дублирует
 * (ссылки для матрицы WP-05-09):
 * - api-regression.spec.ts тест 11 (П15.1–3): восемь параллельных операций
 *   одного businessTaskId через external-api → одно исполнение;
 * - api-regression.spec.ts тест 13 (П15.2–4): сводка владельца = COUNT БД,
 *   read-пути консоли отклоняют изменяющие методы;
 * - user-journey.spec.ts тест 6: журналы консоли в UI без edit controls;
 * - user-journey.spec.ts тест 7 и infrastructure.spec.ts тест 4: консоль при
 *   остановленных основных сервисах и БД;
 * - delivery-resilience.spec.ts тест 2 (П06): повторные операции реального
 *   задания с одним исполнением; тест 10: сохранность журналов эмулятора
 *   после restart (основное приложение запущено);
 * - security/role-matrix.spec.ts тест 10: неизменяемость внешних журналов
 *   через все пользовательские API (матрица 403/405);
 * - full-journey.spec.ts тест 5: реальные внешние данные и явная ошибка
 *   чтения после восстановления эмулятора.
 */

const RUN = randomUUID().slice(0, 8)
const FRAGMENT = `E2E-WP0501-${RUN}`

/** Пресет, выбираемый владельцем при остановленном основном приложении (П15.5). */
const CHANGED_PRESET = 'MANUAL_RESULT_DELIVERY'

// Состояние цепочки: заполняется в тесте 1 и читается последующими тестами.
let taskId = ''
let taskTitle = ''
let operationIds: string[] = []
let operationsTotal = 0
let resultId = ''
let scenarioAuditId = -1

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

test.afterAll(async () => {
  // Страховочное восстановление независимо от исхода цепочки: все сервисы
  // подняты, пресет NORMAL — соседние spec-файлы получают исходную среду.
  await ensureServicesUp(ALL_SERVICES)
  const owner = await loginOwnerContext()
  try {
    await setScenario(owner, 'NORMAL')
  } finally {
    await owner.dispose()
  }
})

// ---------------------------------------------------------------------------
// 1. П15.1–3. Повторные доставки одного задания: операций больше, исполнение одно
// ---------------------------------------------------------------------------

test('1. П15.1–3: повторные доставки одного задания — разные operation_id и ровно одно исполнение в журналах владельца', async ({
  browser,
}) => {
  test.setTimeout(300_000)
  const owner = await loginOwnerContext()
  const initiator = await loginMainContext('initiator')
  const operator = await loginMainContext('operator')
  const ownerUi = await newTrackedPage(browser, { ignoreConsoleError: isConsoleHttpStatus(401) })
  taskTitle = `${FRAGMENT} П15 независимость`
  try {
    // Несколько повторных доставок одного задания реальным контуром: пресет
    // UNAVAILABLE журналирует каждую попытку как отдельную операцию, затем
    // NORMAL завершает обмен успешным приёмом и исполнением.
    await setScenario(owner, 'UNAVAILABLE')
    const task = await createTask(initiator.ctx, taskTitle, `${taskTitle} — описание`)
    taskId = task.businessTaskId
    await waitFor(
      'эмулятор записал не меньше трёх операций одного задания',
      async () => {
        const stats = await getEmulatorTaskStats(taskId)
        return stats.operations >= 3 ? stats : null
      },
      { timeoutMs: 90_000, intervalMs: 500 },
    )
    await setScenario(owner, 'NORMAL')
    await waitForActualOutcome(operator.ctx, taskId, 'SUCCESS', 180_000)

    // Независимые счётчики БД эмулятора: операций больше, исполнение ровно одно.
    const stats = await getEmulatorTaskStats(taskId)
    expect(stats.operations, 'несколько повторных доставок одного задания')
      .toBeGreaterThanOrEqual(4)
    expect(stats.executions, 'бизнес-исполнение ровно одно').toBe(1)
    expect(stats.acceptedOperations, 'успешный приём ровно один').toBe(1)
    expect(stats.temporaryErrors).toBe(stats.operations - 1)
    expect(stats.results, 'один первичный результат').toBe(1)
    operationsTotal = stats.operations

    // Журнал операций владельца: каждая доставка — отдельный operation_id.
    const operations = await listEmulatorOperations(owner, taskId)
    expect(operations.length).toBe(operationsTotal)
    operationIds = operations.map((entry) => entry.operationId)
    expect(new Set(operationIds).size, 'operation_id повторных доставок различны')
      .toBe(operationsTotal)
    expect(operations.every((entry) => entry.businessTaskId === taskId)).toBe(true)

    // Независимый счётчик исполнений через прямой API владельца.
    const executions = await getJson<{ totalElements: number; content: ExecutionEntry[] }>(
      owner,
      `/management/api/executions?businessTaskId=${taskId}&size=100`,
    )
    expect(executions.totalElements, 'API владельца: исполнение ровно одно').toBe(1)
    expect(executions.content[0].businessTaskId).toBe(taskId)
    expect(executions.content[0].outcome).toBe('SUCCESS')

    // Доставка ждётся явно: фактический успех мог прийти и опередившей
    // сверкой, тогда callback-доставка завершается чуть позже (как в WP-03-14).
    const delivered = await waitFor(
      'единственный результат задания доставлен эмулятором',
      async () => {
        const entries = await listEmulatorResults(owner, taskId)
        return entries.length === 1 && entries[0].delivery.status === 'DELIVERED'
          ? entries[0]
          : null
      },
      { timeoutMs: 30_000, intervalMs: 500 },
    )
    resultId = delivered.resultId

    // Вход владельца в независимую консоль: журнал операций сравнивается с
    // независимым счётчиком исполнений (П15.2–3) — UI против БД и API выше.
    await loginOwner(ownerUi)
    await openConsoleJournalFiltered(ownerUi, 'operations', taskId)
    await expect(
      ownerUi.page.locator('tbody tr'),
      'UI: строк журнала операций равно числу повторных доставок',
    ).toHaveCount(operationsTotal)
    await openConsoleJournalFiltered(ownerUi, 'executions', taskId)
    await expect(ownerUi.page.locator('tbody tr'), 'UI: ровно одно исполнение').toHaveCount(1)
    await expect(ownerUi.page.locator('tbody')).toContainText('Успешное исполнение')

    ownerUi.assertClean('консоль: журналы повторных доставок')
  } finally {
    await Promise.all([
      ownerUi.page.context().close(),
      disposeAll([owner, initiator.ctx, operator.ctx]),
    ])
  }
})

// ---------------------------------------------------------------------------
// 2. П15.4. Журналы и счётчик неизменяемы через UI и прямые API
// ---------------------------------------------------------------------------

test('2. П15.4: журналы и счётчик исполнений неизменяемы через UI консоли и прямые API владельца', async ({
  browser,
}) => {
  test.setTimeout(180_000)
  const owner = await loginOwnerContext()
  const ownerUi = await newTrackedPage(browser, {
    // Попытка изменения из браузерной сессии законно логирует 405 как ресурс.
    ignoreConsoleError: isConsoleHttpStatus(401, 405),
  })
  try {
    const countsBefore = await getEmulatorCoreCounts()
    const statsBefore = await getEmulatorTaskStats(taskId)
    // USER-записи аудита добавляют только действия владельца; фоновые SYSTEM-
    // записи доставки на изолированном окружении отсутствуют, но на них
    // проверка не опирается — считаются только пользовательские действия.
    const userAuditBefore = await queryCount(
      'emulator-db',
      `external_audit WHERE actor_kind = 'USER'`,
    )

    // Прямые API владельца: попытки изменить журналы и счётчик с подставными
    // телами отклоняются (405). Матрица 403/405 всех пользовательских API уже
    // доказана в role-matrix.spec.ts тест 10; здесь — связь с заданием цепочки.
    const attempts: Array<{
      method: 'POST' | 'PUT' | 'PATCH' | 'DELETE'
      path: string
      data?: Record<string, unknown>
    }> = [
      {
        method: 'POST',
        path: '/management/api/operations',
        data: {
          businessTaskId: taskId,
          operationId: randomUUID(),
          outcome: 'ACCEPTED',
          probe: FRAGMENT,
        },
      },
      {
        method: 'POST',
        path: '/management/api/executions',
        data: { businessTaskId: taskId, outcome: 'SUCCESS', probe: FRAGMENT },
      },
      {
        method: 'PUT',
        path: `/management/api/tasks/${taskId}`,
        data: { title: `${FRAGMENT} forged`, probe: FRAGMENT },
      },
      { method: 'DELETE', path: `/management/api/tasks/${taskId}` },
      {
        method: 'PATCH',
        path: '/management/api/state',
        data: { activeScenario: 'NORMAL', executionsCompleted: 0, probe: FRAGMENT },
      },
      {
        method: 'POST',
        path: '/management/api/audit',
        data: { action: 'SCENARIO_CHANGED', actor: 'owner', probe: FRAGMENT },
      },
      { method: 'DELETE', path: '/management/api/results' },
    ]
    for (const { method, path, data } of attempts) {
      expect(
        await mutationAttemptStatus(owner, method, path, data),
        `${method} ${path} запрещён владельцу`,
      ).toBe(405)
    }

    // Ни одна попытка не изменила журналы, счётчики, пресет и пользовательский аудит.
    expect(await getEmulatorCoreCounts(), 'счётчики и пресет не изменены').toEqual(countsBefore)
    expect(await getEmulatorTaskStats(taskId), 'журналы задания не изменены').toEqual(statsBefore)
    expect(
      await queryCount('emulator-db', `external_audit WHERE actor_kind = 'USER'`),
      'пользовательский аудит не пополнен',
    ).toBe(userAuditBefore)

    // UI консоли: журналы и карточки независимых счётчиков не имеют
    // изменяющих controls (счётчик исполнений — только отображение).
    await loginOwner(ownerUi)
    await openConsoleJournalFiltered(ownerUi, 'operations', taskId)
    await expect(ownerUi.page.locator('tbody tr')).toHaveCount(operationsTotal)
    await expect(
      ownerUi.page.locator('.data-table tbody').getByRole('button'),
      'журнал операций без кнопок в записях',
    ).toHaveCount(0)
    await expect(
      ownerUi.page.locator('.data-table tbody').getByRole('checkbox'),
      'журнал операций без флажков в записях',
    ).toHaveCount(0)
    await openConsoleJournalFiltered(ownerUi, 'executions', taskId)
    await expect(ownerUi.page.locator('tbody tr')).toHaveCount(1)
    await expect(
      ownerUi.page.locator('.data-table tbody').getByRole('button'),
      'журнал исполнений без кнопок в записях',
    ).toHaveCount(0)
    await ownerUi.page.goto(CONSOLE_URL)
    await expect(ownerUi.page.locator('.stat-card__value--preset')).toHaveText('NORMAL')
    await expect(
      ownerUi.page.locator('.stat-grid').getByRole('button'),
      'карточки независимых счётчиков без кнопок',
    ).toHaveCount(0)
    await expect(
      ownerUi.page.locator('.stat-grid').getByRole('textbox'),
      'карточки независимых счётчиков без полей ввода',
    ).toHaveCount(0)

    // Попытка изменения журнала прямо из аутентифицированной браузерной
    // сессии консоли (та же cookie владельца) также отклоняется.
    const browserAttempt = await ownerUi.page.evaluate(async () => {
      const response = await fetch('/management/api/executions', {
        method: 'PUT',
        headers: { 'Content-Type': 'application/json', Accept: 'application/json' },
        body: JSON.stringify({ probe: 'forged-execution-from-ui-session' }),
      })
      return response.status
    })
    expect(browserAttempt, 'PUT /management/api/executions из сессии владельца').toBe(405)

    ownerUi.assertClean('консоль: неизменность журналов и счётчика')
  } finally {
    await Promise.all([ownerUi.page.context().close(), disposeAll([owner])])
  }
})

// ---------------------------------------------------------------------------
// 3. П15.5. Остановка frontend+backend: вход владельца, журналы, смена пресета
// ---------------------------------------------------------------------------

test('3. П15.5: при остановленных frontend+backend владелец повторно входит в консоль, читает журналы и меняет пресет', async ({
  browser,
}) => {
  test.setTimeout(300_000)
  const ownerUi = await newTrackedPage(browser, { ignoreConsoleError: isConsoleHttpStatus(401) })
  const auditSince = new Date()
  try {
    // Исходное состояние контейнеров зафиксировано: все сервисы запущены.
    for (const service of ALL_SERVICES) {
      await expectContainerRunning(service, true)
    }

    await compose(['stop', 'frontend', 'backend'])
    await waitHttpGone(`${BACKEND_URL}/actuator/health`)
    await waitHttpGone(MAIN_UI_URL)
    await expectContainerRunning('frontend', false)
    await expectContainerRunning('backend', false)
    await expectContainerRunning('emulator', true)
    await expectContainerRunning('emulator-db', true)
    await expectContainerRunning('main-db', true)

    // Повторный вход владельца в независимую консоль при остановленном
    // основном приложении: сводка и журналы обслуживаются только эмулятором.
    await loginOwner(ownerUi)
    await expect(ownerUi.page.locator('.stat-card__value--preset')).toHaveText('NORMAL')
    await openConsoleJournalFiltered(ownerUi, 'operations', taskId)
    await expect(
      ownerUi.page.locator('tbody tr'),
      'журнал операций читается без основных сервисов',
    ).toHaveCount(operationsTotal)
    await openConsoleJournalFiltered(ownerUi, 'executions', taskId)
    await expect(
      ownerUi.page.locator('tbody tr'),
      'исполнение читается без основных сервисов',
    ).toHaveCount(1)

    // Прямое API владельца также работает без основного приложения.
    const owner = await loginOwnerContext()
    try {
      const operations = await listEmulatorOperations(owner, taskId)
      expect(operations.length, 'API владельца: журнал операций доступен').toBe(operationsTotal)
    } finally {
      await owner.dispose()
    }

    // Смена пресета через реальный UI консоли при остановленном основном
    // приложении — новая связь П15.5 (ранее не проверялась).
    await selectPresetThroughConsoleUi(ownerUi, CHANGED_PRESET)

    // Пресет подтверждён независимо: прямой API консоли и БД эмулятора;
    // смена записана во внешний аудит с автором (проверка сохранности — тест 4).
    const ownerAfter = await loginOwnerContext()
    try {
      const state = await getJson<EmulatorStateView>(ownerAfter, '/management/api/state')
      expect(state.activeScenario, 'пресет изменён при остановленном основном приложении')
        .toBe(CHANGED_PRESET)
      const audit = await listOwnerAuditEntries(ownerAfter, 'SCENARIO_CHANGED')
      const entry = audit.content
        .filter((item) => item.scenario === CHANGED_PRESET && item.actor === 'owner')
        .sort((a, b) => b.auditId - a.auditId)[0]
      expect(entry, 'смена пресета записана во внешний аудит').toBeTruthy()
      expect(
        new Date(entry.occurredAt).getTime(),
        'запись аудита принадлежит этой смене пресета',
      ).toBeGreaterThanOrEqual(auditSince.getTime() - 5_000)
      scenarioAuditId = entry.auditId
    } finally {
      await ownerAfter.dispose()
    }
    expect(
      await queryScalar('emulator-db', 'SELECT active_preset FROM scenario_state WHERE id = 1'),
      'БД эмулятора: пресет изменён',
    ).toBe(CHANGED_PRESET)

    ownerUi.assertClean('консоль при остановленных основных сервисах')
  } finally {
    await ownerUi.page.context().close()
    // Основные сервисы намеренно остаются остановленными: тест 4 проверяет
    // перезапуск эмулятора без основного приложения. Восстановление — в
    // finally теста 5 и страховочном afterAll.
  }
})

// ---------------------------------------------------------------------------
// 4. П15.6. Перезапуск эмулятора при остановленном основном приложении
// ---------------------------------------------------------------------------

test('4. П15.6: перезапуск эмулятора без основного приложения — пресет, операции, исполнения, результаты и аудит сохранены', async ({
  browser,
}) => {
  test.setTimeout(300_000)
  const ownerUi = await newTrackedPage(browser, { ignoreConsoleError: isConsoleHttpStatus(401) })
  try {
    // Основное приложение остаётся остановленным (самодостаточное предусловие:
    // stop идемпотентен, если тест 3 уже остановил сервисы).
    await compose(['stop', 'frontend', 'backend'])
    await expectContainerRunning('frontend', false)
    await expectContainerRunning('backend', false)
    await expectContainerRunning('emulator', true)

    // Дайджест-снапшот независимых журналов до перезапуска (устойчив к
    // append-only фону сохранённых томов — как в WP-03-14 тест 10).
    const journalsBefore = await snapshotEmulatorJournals()
    const startedBefore = await containerStartedAt('emulator')

    await compose(['restart', 'emulator'])
    await waitHealthy(['emulator'])

    // Эмулятор реально перезапущен; основное приложение всё ещё остановлено.
    const startedAfter = await containerStartedAt('emulator')
    expect(startedAfter, 'контейнер эмулятора перезапущен').not.toBe(startedBefore)
    await expectContainerRunning('frontend', false)
    await expectContainerRunning('backend', false)
    await expectContainerRunning('emulator-db', true)
    await expectContainerRunning('main-db', true)

    // Повторный вход владельца после перезапуска (сессии контейнерные).
    const owner = await loginOwnerContext()
    try {
      const state = await getJson<EmulatorStateView>(owner, '/management/api/state')
      expect(state.activeScenario, 'пресет пережил перезапуск без основного приложения')
        .toBe(CHANGED_PRESET)

      // Операции, исполнения, результаты, команды/попытки доставки и аудит:
      // каждая запись до перезапуска существует и не изменена.
      await expectEmulatorJournalsPreserved(journalsBefore)

      // Журналы задания доступны и неизменны через прямой API владельца.
      const operations = await listEmulatorOperations(owner, taskId)
      expect(operations.length, 'операции сохранены').toBe(operationsTotal)
      expect(new Set(operations.map((entry) => entry.operationId)).size)
        .toBe(operationsTotal)
      const executions = await getJson<{ totalElements: number }>(
        owner,
        `/management/api/executions?businessTaskId=${taskId}&size=100`,
      )
      expect(executions.totalElements, 'исполнение по-прежнему ровно одно').toBe(1)
      const results = await listEmulatorResults(owner, taskId)
      expect(results.length, 'результат сохранён').toBe(1)
      expect(results[0].resultId).toBe(resultId)
      expect(results[0].delivery.status).toBe('DELIVERED')

      // Аудит сохранён: запись о смене пресета из теста 3 на месте.
      const audit = await listOwnerAuditEntries(owner, 'SCENARIO_CHANGED')
      expect(
        audit.content.some((entry) => entry.auditId === scenarioAuditId),
        `запись аудита ${scenarioAuditId} сохранена после перезапуска`,
      ).toBe(true)
    } finally {
      await owner.dispose()
    }

    // Повторный вход в консоль через UI: пресет, операции, исполнения,
    // результаты и аудит читаются после перезапуска.
    await loginOwner(ownerUi)
    await expect(ownerUi.page.locator('.stat-card__value--preset'), 'UI: пресет сохранён')
      .toHaveText(CHANGED_PRESET)
    await openConsoleJournalFiltered(ownerUi, 'operations', taskId)
    await expect(ownerUi.page.locator('tbody tr'), 'UI: операции сохранены')
      .toHaveCount(operationsTotal)
    await openConsoleJournalFiltered(ownerUi, 'executions', taskId)
    await expect(ownerUi.page.locator('tbody tr'), 'UI: исполнение сохранено').toHaveCount(1)
    await openConsoleResultsFiltered(ownerUi, taskId)
    await waitConsoleResultRow(ownerUi, resultId)
    await ownerUi.page.goto(new URL('/audit?action=SCENARIO_CHANGED', CONSOLE_URL).toString())
    await expect(
      ownerUi.page.getByRole('heading', { level: 1, name: 'Внешний аудит действий' }),
    ).toBeVisible()
    await expect(ownerUi.page.locator('tbody'), 'UI: аудит смены пресета сохранён')
      .toContainText(CHANGED_PRESET)
    await expect(ownerUi.page.locator('tbody')).toContainText('owner')

    ownerUi.assertClean('консоль после перезапуска эмулятора без основного приложения')
  } finally {
    await ownerUi.page.context().close()
    // Основные сервисы остаются остановленными до теста 5 (П15.7); полное
    // восстановление — в finally теста 5 и страховочном afterAll.
  }
})

// ---------------------------------------------------------------------------
// 5. П15.7. Возврат основных сервисов: реальные внешние данные без fallback
// ---------------------------------------------------------------------------

test('5. П15.7: возвращённое основное приложение читает реальные внешние данные без подставленных ответов', async ({
  browser,
}) => {
  test.setTimeout(300_000)
  const operatorUi = await newTrackedPage(browser, { ignoreConsoleError: isConsoleHttpStatus(401) })
  await ensureServicesUp(ALL_SERVICES)
  const owner = await loginOwnerContext()
  const initiator = await loginMainContext('initiator')
  const operator = await loginMainContext('operator')
  try {
    for (const service of ALL_SERVICES) {
      await expectContainerRunning(service, true)
    }

    // Прокси основного backend читает текущее состояние эмулятора: пресет,
    // изменённый во время простоя backend (закэшированный NORMAL исключён),
    // и счётчики, равные прямому чтению эмулятора и независимой БД.
    await waitFor(
      'прокси /api/external-service/state отражает реальное состояние эмулятора',
      async () => {
        const proxy = await getJson<EmulatorStateView>(operator.ctx, '/api/external-service/state')
        const direct = await getJson<EmulatorStateView>(owner, '/management/api/state')
        const db = await getEmulatorCoreCounts()
        const matches =
          proxy.activeScenario === CHANGED_PRESET &&
          proxy.activeScenario === direct.activeScenario &&
          proxy.tasksReceived === direct.tasksReceived &&
          proxy.operationsReceived === direct.operationsReceived &&
          proxy.executionsCompleted === direct.executionsCompleted &&
          proxy.resultsPendingDelivery === direct.resultsPendingDelivery &&
          proxy.tasksReceived === db.externalTasks &&
          proxy.operationsReceived === db.operations &&
          proxy.executionsCompleted === db.executions
        return matches ? proxy : null
      },
      { timeoutMs: 60_000, intervalMs: 1_000 },
    )

    // Журналы задания через прокси совпадают с независимыми журналами эмулятора.
    const proxyOperations = await getJson<{
      totalElements: number
      content: Array<{ operationId: string }>
    }>(operator.ctx, `/api/external-service/operations?businessTaskId=${taskId}&size=100`)
    expect(proxyOperations.totalElements, 'прокси: все повторные доставки видны').toBe(
      operationsTotal,
    )
    expect(new Set(proxyOperations.content.map((entry) => entry.operationId))).toEqual(
      new Set(operationIds),
    )
    const proxyExecutions = await getJson<{ totalElements: number }>(
      operator.ctx,
      `/api/external-service/executions?businessTaskId=${taskId}&size=100`,
    )
    expect(proxyExecutions.totalElements, 'прокси: одно исполнение').toBe(1)
    const proxyResults = await getJson<{
      totalElements: number
      content: Array<{ resultId: string; delivery: { status: string } }>
    }>(operator.ctx, `/api/external-service/results?businessTaskId=${taskId}&size=100`)
    expect(proxyResults.totalElements).toBe(1)
    expect(proxyResults.content[0].resultId).toBe(resultId)
    expect(proxyResults.content[0].delivery.status).toBe('DELIVERED')

    // UI оператора показывает реальный пресет, изменённый во время простоя
    // backend, — отображение не подставляет заранее заданные ответы.
    await loginInternal(operatorUi, INTERNAL_USERS.operator)
    await operatorUi.page.goto(new URL('/external-service', MAIN_UI_URL).toString())
    await expect(
      operatorUi.page.getByRole('heading', { level: 1, name: 'Внешний сервис' }),
    ).toBeVisible()
    await expect(operatorUi.page.getByRole('region', { name: 'Активный пресет' }))
      .toContainText(CHANGED_PRESET)
    await expect(operatorUi.page.getByRole('region', { name: 'Независимые счётчики' }))
      .toBeVisible()
    operatorUi.assertClean('оператор: реальные внешние данные после восстановления')

    // Живой обмен после восстановления: новое задание проходит полный цикл, и
    // его данные читаются через прокси — внешние данные не заранее заданные.
    await setScenario(owner, 'NORMAL')
    const followUp = await createTask(
      initiator.ctx,
      `${FRAGMENT} П15 после восстановления`,
      'живой обмен после возврата основных сервисов',
    )
    await waitForActualOutcome(operator.ctx, followUp.businessTaskId, 'SUCCESS', 120_000)
    const followUpOperations = await getJson<{
      totalElements: number
      content: Array<{ outcome: string }>
    }>(
      operator.ctx,
      `/api/external-service/operations?businessTaskId=${followUp.businessTaskId}&size=100`,
    )
    expect(followUpOperations.totalElements, 'прокси: одна операция нового задания').toBe(1)
    expect(followUpOperations.content[0].outcome).toBe('ACCEPTED')
    const followUpExecutions = await getJson<{ totalElements: number }>(
      operator.ctx,
      `/api/external-service/executions?businessTaskId=${followUp.businessTaskId}&size=100`,
    )
    expect(followUpExecutions.totalElements, 'прокси: одно исполнение нового задания').toBe(1)
  } finally {
    // Восстановление среды в finally: сервисы подняты, пресет NORMAL.
    await ensureServicesUp(ALL_SERVICES)
    await setScenario(owner, 'NORMAL')
    await Promise.all([
      operatorUi.page.context().close(),
      disposeAll([owner, initiator.ctx, operator.ctx]),
    ])
  }
})
