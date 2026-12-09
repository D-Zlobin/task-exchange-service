import { randomUUID } from 'node:crypto'
import { expect, test, type APIRequestContext } from '@playwright/test'
import {
  BACKEND_URL,
  EMULATOR_URL,
  MAIN_CREDENTIALS,
  MAIN_SESSION_COOKIE,
  OWNER_CREDENTIALS,
  OWNER_SESSION_COOKIE,
  SERVICE_TOKEN,
  disposeAll,
  expectApiError,
  getJson,
  loginMainContext,
  loginOwnerContext,
  newApiContext,
  readJson,
  sendJson,
  sessionTokenFrom,
  withExtraHeaders,
  type EmulatorStateView,
  type TaskDetails,
  type TaskListItem,
  type UserInfo,
} from '../support/api'
import { queryCount } from '../support/db'
import { getReconciliationRun, setScenario, waitFor } from '../support/delivery'
import { ensureServicesUp } from '../support/compose'
import {
  getActivePresetFromDb,
  listInboundErrors,
  listOwnerAudit,
  type DashboardView,
  type Paged,
} from './support/security'

/**
 * Независимый API-набор WP-04-15: приёмочный сценарий П02
 * (docs/spec/06-acceptance-tests.md) и полная матрица запрещённых действий
 * четырёх ролей (docs/contracts/domain.md §5) против реально запущенных
 * сервисов проектного Compose. Прямые запросы к API доказывают, что скрытие
 * кнопок в UI не является единственной защитой (П02.8).
 *
 * Покрытие: анонимные отказы; разрешённые операции каждой роли (чтобы набор
 * не проходил на одних 403); запреты инициатора на операторский, внешний и
 * управляющий контуры; запреты оператора на создание задания и управление
 * эмулятором; чтение руководителем всех представлений и отказ всех его
 * POST/PUT/PATCH/DELETE кроме logout; запреты владельца на внутренние
 * реестры, отчёты, retry/close и сверку; неизменяемость внешних операций,
 * исполнений, результатов и аудита через любые пользовательские API.
 *
 * Бизнес-состояние меняется только через реальные API (создание задания,
 * ручная сверка, выбор пресета, logout). SQL — только SELECT для проверок
 * отсутствия побочных записей. Повторный запуск не требует ручной очистки:
 * названия, ключи и UUID уникальны на прогон.
 */

const RUN = randomUUID().slice(0, 8)
const FRAGMENT = `E2E-SEC-MATRIX-${RUN}`
const SERVICES_NEEDED = ['main-db', 'emulator-db', 'backend', 'emulator'] as const

let initiator: { ctx: APIRequestContext; login: string; token: string }
let operator: { ctx: APIRequestContext; login: string; token: string }
let manager: { ctx: APIRequestContext; login: string; token: string }
let owner: APIRequestContext

// Задание инициатора, созданное в тесте 2 и читаемое последующими тестами.
let ownTaskId: string

test.beforeAll(async () => {
  await ensureServicesUp([...SERVICES_NEEDED])
  const ownerCtx = await loginOwnerContext()
  try {
    await setScenario(ownerCtx, 'NORMAL')
  } finally {
    await ownerCtx.dispose()
  }
  initiator = await loginMainContext('initiator')
  operator = await loginMainContext('operator')
  manager = await loginMainContext('manager')
  owner = await loginOwnerContext()
})

test.afterAll(async () => {
  await disposeAll([initiator?.ctx, operator?.ctx, manager?.ctx, owner])
})

/** Одноразовый контекст с cookie внутренней сессии против контура эмулятора. */
async function withMainCookieOnEmulator<T>(
  token: string,
  invoke: (ctx: APIRequestContext) => Promise<T>,
): Promise<T> {
  return withExtraHeaders(EMULATOR_URL, { Cookie: `${MAIN_SESSION_COOKIE}=${token}` }, invoke)
}

/** Одноразовый контекст с cookie владельца против основного backend. */
async function withOwnerCookieOnBackend<T>(
  ownerCookie: string,
  invoke: (ctx: APIRequestContext) => Promise<T>,
): Promise<T> {
  return withExtraHeaders(BACKEND_URL, { Cookie: ownerCookie }, invoke)
}

/** Свежий токен сессии владельца (отдельный вход в консоль эмулятора). */
async function freshOwnerToken(): Promise<string> {
  return withExtraHeaders(EMULATOR_URL, {}, async (ctx) => {
    const response = await ctx.post('/management/api/auth/login', {
      headers: { 'Content-Type': 'application/json', Accept: 'application/json' },
      data: JSON.stringify(OWNER_CREDENTIALS),
    })
    expect(response.status(), 'вход владельца').toBe(200)
    return sessionTokenFrom(response.headers()['set-cookie'], OWNER_SESSION_COOKIE)
  })
}

/**
 * Статус ответа без разбора тела: формат тела 405 контуров эмулятора
 * контрактом не специфицирован (как в WP-02-12, тест read-only журналов).
 */
async function rawStatus(
  ctx: APIRequestContext,
  method: 'POST' | 'PUT' | 'PATCH' | 'DELETE',
  path: string,
): Promise<number> {
  const response = await ctx.fetch(path, {
    method,
    headers: { Accept: 'application/json', 'Content-Type': 'application/json' },
    data: JSON.stringify({ probe: FRAGMENT }),
  })
  try {
    return response.status()
  } finally {
    await response.dispose()
  }
}

// ---------------------------------------------------------------------------
// П02.1: анонимный доступ
// ---------------------------------------------------------------------------

test('1. Анонимные запросы ко всем защищённым контурам отклоняются 401 (П02.1)', async () => {
  const anonMain = await newApiContext(BACKEND_URL)
  const anonEmulator = await newApiContext(EMULATOR_URL)
  try {
    const probeId = randomUUID()
    for (const path of [
      '/api/me',
      '/api/tasks',
      `/api/tasks/${probeId}`,
      `/api/tasks/${probeId}/history`,
      '/api/dashboard',
      '/api/reports/executions',
      '/api/operator/tasks',
      '/api/operator/reconciliation/runs',
      '/api/operator/inbound-errors',
      '/api/external-service/state',
      '/api/external-service/audit',
    ]) {
      expectApiError(await sendJson(anonMain, 'GET', path), 401, 'UNAUTHORIZED')
    }
    // CSV-выгрузка анониму также отклоняется единым JSON-отказом.
    expectApiError(await sendJson(anonMain, 'GET', '/api/reports/executions.csv'), 401, 'UNAUTHORIZED')

    const anonCreate = await sendJson(anonMain, 'POST', '/api/tasks', {
      data: { title: `${FRAGMENT} anon`, description: 'не должно создаться', draftId: randomUUID() },
      headers: { 'Idempotency-Key': randomUUID() },
    })
    expectApiError(anonCreate, 401, 'UNAUTHORIZED')
    expectApiError(await sendJson(anonMain, 'POST', '/api/auth/logout'), 401, 'UNAUTHORIZED')
    expectApiError(await sendJson(anonMain, 'POST', '/api/operator/reconciliation/run'), 401, 'UNAUTHORIZED')

    // Управляющий контур эмулятора.
    for (const path of [
      '/management/api/me',
      '/management/api/state',
      '/management/api/tasks',
      '/management/api/operations',
      '/management/api/executions',
      '/management/api/results',
      '/management/api/audit',
    ]) {
      expectApiError(await sendJson(anonEmulator, 'GET', path), 401, 'UNAUTHORIZED')
    }
    expectApiError(
      await sendJson(anonEmulator, 'PUT', '/management/api/scenario', { data: { scenario: 'UNAVAILABLE' } }),
      401,
      'UNAUTHORIZED',
    )
    expectApiError(
      await sendJson(anonEmulator, 'POST', `/management/api/tasks/${probeId}/results`, {
        data: { outcome: 'SUCCESS', payload: { probe: true }, occurredAt: new Date().toISOString() },
        headers: { 'Idempotency-Key': randomUUID() },
      }),
      401,
      'UNAUTHORIZED',
    )
    expectApiError(
      await sendJson(anonEmulator, 'POST', '/management/api/results/release', {
        data: { resultIds: [randomUUID()] },
        headers: { 'Idempotency-Key': randomUUID() },
      }),
      401,
      'UNAUTHORIZED',
    )

    // Технический read-only контур эмулятора без сервисного токена.
    for (const path of ['/external-api/state', '/external-api/results']) {
      expectApiError(await sendJson(anonEmulator, 'GET', path), 401, 'UNAUTHORIZED')
    }

    // Управляющий путь на основном backend не существует и закрыт матрицей.
    expectApiError(await sendJson(anonMain, 'GET', '/management/api/state'), 401, 'UNAUTHORIZED')
  } finally {
    await disposeAll([anonMain, anonEmulator])
  }
})

// ---------------------------------------------------------------------------
// П02.2: инициатор — разрешённые операции
// ---------------------------------------------------------------------------

test('2. Инициатор создаёт задание и читает только свой контур (П02.2)', async () => {
  const created = await sendJson(initiator.ctx, 'POST', '/api/tasks', {
    data: {
      title: `${FRAGMENT} задание инициатора`,
      description: 'создано для матрицы ролей WP-04-15',
      draftId: randomUUID(),
    },
    headers: { 'Idempotency-Key': randomUUID() },
  })
  expect(created.status, `создание → ${created.status} (${created.raw})`).toBe(201)
  ownTaskId = (created.body as TaskDetails).businessTaskId
  expect((created.body as TaskDetails).initiatorLogin).toBe('initiator')

  const me = await getJson<UserInfo>(initiator.ctx, '/api/me')
  expect(me.role).toBe('INITIATOR')

  const ownList = await getJson<Paged<TaskListItem>>(
    initiator.ctx,
    `/api/tasks?query=${encodeURIComponent(FRAGMENT)}&size=100`,
  )
  expect(ownList.totalElements, 'собственное задание в реестре').toBe(1)
  expect(ownList.content[0].businessTaskId).toBe(ownTaskId)

  const card = await getJson<TaskDetails>(initiator.ctx, `/api/tasks/${ownTaskId}`)
  expect(card.businessTaskId).toBe(ownTaskId)
  const history = await getJson<Paged<{ type: string }>>(
    initiator.ctx,
    `/api/tasks/${ownTaskId}/history?size=100`,
  )
  expect(history.content.some((entry) => entry.type === 'TASK_CREATED')).toBe(true)

  // Сервер принудительно применяет scope=mine: общего реестра у инициатора нет.
  const forcedMine = await getJson<Paged<TaskListItem>>(initiator.ctx, '/api/tasks?scope=all&size=100')
  for (const item of forcedMine.content) {
    expect(item.initiatorLogin, 'выдача принудительно ограничена своими заданиями').toBe('initiator')
  }

  // Собственный отчёт и CSV доступны (П02.2, §5.5).
  const report = await getJson<Paged<Record<string, unknown>>>(
    initiator.ctx,
    '/api/reports/executions?size=100',
  )
  expect(Array.isArray(report.content), 'собственный отчёт — страница').toBe(true)
  const csv = await initiator.ctx.get('/api/reports/executions.csv', {
    headers: { Accept: 'text/csv' },
  })
  expect(csv.status(), 'собственный CSV').toBe(200)
  expect(csv.headers()['content-type']).toContain('text/csv')
  const csvBody = await csv.text()
  expect(csvBody.split('\r\n')[0], 'заголовок CSV-отчёта').toContain('businessTaskId,title,')
})

// ---------------------------------------------------------------------------
// П02.3: инициатор — запреты
// ---------------------------------------------------------------------------

test('3. Инициатору запрещены операторский, внешний и управляющий контуры (П02.3)', async () => {
  // Операторский контур: чтение и изменяющие действия.
  for (const path of [
    '/api/operator/tasks',
    `/api/operator/tasks/${ownTaskId}`,
    `/api/operator/tasks/${ownTaskId}/operations`,
    `/api/operator/tasks/${ownTaskId}/results`,
    '/api/operator/reconciliation/runs',
    '/api/operator/inbound-errors',
    `/api/operator/inbound-errors/${randomUUID()}`,
    '/api/dashboard',
  ]) {
    expectApiError(await sendJson(initiator.ctx, 'GET', path), 403, 'FORBIDDEN')
  }
  expectApiError(
    await sendJson(initiator.ctx, 'POST', `/api/operator/tasks/${ownTaskId}/retry`, {
      headers: { 'Idempotency-Key': randomUUID() },
    }),
    403,
    'FORBIDDEN',
  )
  expectApiError(
    await sendJson(initiator.ctx, 'POST', `/api/operator/tasks/${ownTaskId}/manual-close`, {
      data: { reason: `закрытие инициатором ${FRAGMENT}` },
      headers: { 'Idempotency-Key': randomUUID() },
    }),
    403,
    'FORBIDDEN',
  )
  expectApiError(
    await sendJson(initiator.ctx, 'POST', '/api/operator/reconciliation/run'),
    403,
    'FORBIDDEN',
  )
  expectApiError(
    await sendJson(initiator.ctx, 'POST', `/api/operator/inbound-errors/${randomUUID()}/reprocess`, {
      headers: { 'Idempotency-Key': randomUUID() },
    }),
    403,
    'FORBIDDEN',
  )
  expectApiError(
    await sendJson(initiator.ctx, 'POST', `/api/operator/inbound-errors/${randomUUID()}/resolve`, {
      data: { reason: `resolve инициатором ${FRAGMENT}` },
      headers: { 'Idempotency-Key': randomUUID() },
    }),
    403,
    'FORBIDDEN',
  )

  // Read-only прокси внешнего сервиса инициатору не доступен (§5.4).
  for (const path of [
    '/api/external-service/state',
    '/api/external-service/tasks',
    `/api/external-service/tasks/${ownTaskId}`,
    '/api/external-service/operations',
    '/api/external-service/executions',
    '/api/external-service/results',
    '/api/external-service/audit',
  ]) {
    expectApiError(await sendJson(initiator.ctx, 'GET', path), 403, 'FORBIDDEN')
  }

  // Технический callback с браузерной сессией: 403 и без записи в реестре
  // входящих ошибок (запрос аутентифицирован — не «неаутентифицированное сообщение»).
  const unauthBefore = await queryCount('main-db', `inbound_errors WHERE error_class = 'UNAUTHENTICATED'`)
  expectApiError(
    await sendJson(initiator.ctx, 'POST', '/api/integration/results', { data: { probe: FRAGMENT } }),
    403,
    'FORBIDDEN',
  )
  expect(
    await queryCount('main-db', `inbound_errors WHERE error_class = 'UNAUTHENTICATED'`),
    'аутентифицированный запрос не становится записью UNAUTHENTICATED',
  ).toBe(unauthBefore)

  // Управляющий контур эмулятора: внутренняя cookie не аутентифицирует (401).
  const presetBefore = await getActivePresetFromDb()
  for (const [method, path] of [
    ['GET', '/management/api/me'],
    ['GET', '/management/api/state'],
    ['GET', '/management/api/audit'],
    ['PUT', '/management/api/scenario'],
    ['POST', '/management/api/results/release'],
  ] as const) {
    const result = await withMainCookieOnEmulator(initiator.token, (ctx) =>
      sendJson(ctx, method, path, method === 'PUT' ? { data: { scenario: 'UNAVAILABLE' } } : {}),
    )
    expectApiError(result, 401, 'UNAUTHORIZED')
  }
  expect(await getActivePresetFromDb(), 'пресет не изменён запрещёнными попытками').toBe(presetBefore)

  // Управляющий путь на основном backend закрыт матрицей для любой внутренней роли.
  expectApiError(await sendJson(initiator.ctx, 'GET', '/management/api/state'), 403, 'FORBIDDEN')
})

// ---------------------------------------------------------------------------
// П02.4: оператор — разрешённые операции
// ---------------------------------------------------------------------------

test('4. Оператор читает свой контур, внешние журналы и запускает сверку (П02.4)', async () => {
  const me = await getJson<UserInfo>(operator.ctx, '/api/me')
  expect(me.role).toBe('OPERATOR')

  // Технический реестр и карточка задания, созданного тестом 2.
  const registry = await getJson<Paged<Record<string, unknown>>>(
    operator.ctx,
    `/api/operator/tasks?query=${encodeURIComponent(FRAGMENT)}&size=100`,
  )
  expect(registry.totalElements, 'задание видно в техническом реестре').toBe(1)
  const card = await getJson<Record<string, unknown>>(operator.ctx, `/api/operator/tasks/${ownTaskId}`)
  expect(card.businessTaskId).toBe(ownTaskId)
  expect(typeof card.exchangeState, 'техническое состояние обмена').toBe('string')
  await getJson(operator.ctx, `/api/operator/tasks/${ownTaskId}/operations?size=100`)
  await getJson(operator.ctx, `/api/operator/tasks/${ownTaskId}/results?size=100`)

  // Реестр входящих ошибок и история сверок доступны на чтение.
  const errors = await listInboundErrors(operator.ctx, { size: 5 })
  expect(Array.isArray(errors.content), 'реестр входящих ошибок — страница').toBe(true)
  await getJson(operator.ctx, '/api/operator/reconciliation/runs?size=5')

  // Внешние журналы через read-only прокси основного backend (§5.4).
  const state = await getJson<EmulatorStateView>(operator.ctx, '/api/external-service/state')
  expect(state.activeScenario, 'прокси возвращает реальный активный пресет').toBe('NORMAL')
  // Доставка задания теста 2 в эмулятор асинхронна: ждём его появления во
  // внешнем журнале, чтобы проверки по businessTaskId были детерминированы.
  await waitFor(
    `внешнее задание ${ownTaskId} появилось в журнале эмулятора`,
    async () => {
      const result = await sendJson(operator.ctx, 'GET', `/api/external-service/tasks/${ownTaskId}`)
      return result.status === 200 ? result.body : null
    },
    { timeoutMs: 60_000 },
  )
  for (const path of [
    '/api/external-service/tasks?size=5',
    '/api/external-service/operations?size=5',
    '/api/external-service/executions?size=5',
    '/api/external-service/results?size=5',
    '/api/external-service/audit?size=5',
  ]) {
    const page = await getJson<Paged<Record<string, unknown>>>(operator.ctx, path)
    expect(Array.isArray(page.content), `${path} — страница`).toBe(true)
  }

  // Общий отчёт и CSV оператора.
  const report = await getJson<Paged<Record<string, unknown>>>(
    operator.ctx,
    '/api/reports/executions?size=5',
  )
  expect(Array.isArray(report.content)).toBe(true)
  const csv = await operator.ctx.get('/api/reports/executions.csv', { headers: { Accept: 'text/csv' } })
  expect(csv.status(), 'общий CSV оператора').toBe(200)
  expect(csv.headers()['content-type']).toContain('text/csv')
  await csv.text()

  // Реальное разрешённое изменяющее действие: ручной запуск сверки (П02.4).
  // Считаются только MANUAL-запуски: плановые (SCHEDULED, период 5 с) идут
  // фоном и не участвуют в проверке.
  const manualRunsBefore = await queryCount('main-db', `reconciliation_runs WHERE mode = 'MANUAL'`)
  const run = await sendJson(operator.ctx, 'POST', '/api/operator/reconciliation/run')
  expect(run.status, `ручная сверка → ${run.status} (${run.raw})`).toBe(202)
  const runId = (run.body as { runId: string }).runId
  expect(typeof runId).toBe('string')
  const storedRun = await getReconciliationRun(runId)
  expect(storedRun?.mode, 'запуск сверки зафиксирован в БД').toBe('MANUAL')
  expect(
    await queryCount('main-db', `reconciliation_runs WHERE mode = 'MANUAL'`),
    'добавлен ровно один ручной запуск',
  ).toBe(manualRunsBefore + 1)

  // Доказательство, что авторизация оператора пройдена: неизвестное задание
  // даёт 404, а не 403.
  const retryUnknown = await sendJson(
    operator.ctx,
    'POST',
    `/api/operator/tasks/${randomUUID()}/retry`,
    { headers: { 'Idempotency-Key': randomUUID() } },
  )
  expectApiError(retryUnknown, 404, 'NOT_FOUND')
})

// ---------------------------------------------------------------------------
// П02.4: оператор — запреты
// ---------------------------------------------------------------------------

test('5. Оператору запрещены создание задания, путь инициатора и управление эмулятором (П02.4)', async () => {
  const blockedKey = randomUUID()
  const blockedCreate = await sendJson(operator.ctx, 'POST', '/api/tasks', {
    data: { title: `${FRAGMENT} запрет оператора`, description: 'не должно создаться', draftId: randomUUID() },
    headers: { 'Idempotency-Key': blockedKey },
  })
  expectApiError(blockedCreate, 403, 'FORBIDDEN')
  expect(
    await queryCount('main-db', `creation_keys WHERE idempotency_key = '${blockedKey}'`),
    'запрещённый запрос не расходует ключ и не создаёт записей',
  ).toBe(0)
  expect(
    await queryCount('main-db', `tasks WHERE title = '${FRAGMENT} запрет оператора'`),
    'задание не создано',
  ).toBe(0)

  for (const path of [
    '/api/tasks',
    `/api/tasks/${ownTaskId}`,
    `/api/tasks/${ownTaskId}/history`,
    '/api/dashboard',
  ]) {
    expectApiError(await sendJson(operator.ctx, 'GET', path), 403, 'FORBIDDEN')
  }

  // Технический callback с сессией оператора: 403 без записи в реестре ошибок.
  const unauthBefore = await queryCount('main-db', `inbound_errors WHERE error_class = 'UNAUTHENTICATED'`)
  expectApiError(
    await sendJson(operator.ctx, 'POST', '/api/integration/results', { data: { probe: FRAGMENT } }),
    403,
    'FORBIDDEN',
  )
  expect(
    await queryCount('main-db', `inbound_errors WHERE error_class = 'UNAUTHENTICATED'`),
  ).toBe(unauthBefore)

  // Управляющий контур эмулятора закрыт для оператора; пресет не меняется.
  const presetBefore = await getActivePresetFromDb()
  for (const [method, path, data] of [
    ['GET', '/management/api/state', undefined],
    ['GET', '/management/api/results', undefined],
    ['PUT', '/management/api/scenario', { scenario: 'UNAVAILABLE' }],
    ['POST', `/management/api/tasks/${randomUUID()}/results`, { outcome: 'SUCCESS', payload: {}, occurredAt: new Date().toISOString() }],
    ['POST', '/management/api/results/release', { resultIds: [randomUUID()] }],
  ] as const) {
    const result = await withMainCookieOnEmulator(operator.token, (ctx) =>
      sendJson(ctx, method, path, {
        ...(data !== undefined ? { data } : {}),
        headers: { 'Idempotency-Key': randomUUID() },
      }),
    )
    expectApiError(result, 401, 'UNAUTHORIZED')
  }
  expect(await getActivePresetFromDb(), 'пресет не изменён').toBe(presetBefore)

  // Сервисный токен не открывает управляющий контур владельца.
  const serviceOnManagement = await withExtraHeaders(
    EMULATOR_URL,
    { 'X-Service-Token': SERVICE_TOKEN, Accept: 'application/json' },
    (ctx) => sendJson(ctx, 'GET', '/management/api/state'),
  )
  expectApiError(serviceOnManagement, 401, 'UNAUTHORIZED')

  // Управляющий путь на основном backend закрыт матрицей.
  expectApiError(
    await sendJson(operator.ctx, 'PUT', '/management/api/scenario', { data: { scenario: 'UNAVAILABLE' } }),
    403,
    'FORBIDDEN',
  )
})

// ---------------------------------------------------------------------------
// П02.7: руководитель — чтение всех представлений
// ---------------------------------------------------------------------------

test('6. Руководитель читает реестр, карточку, сводку, отчёты и внешние журналы (П02.7)', async () => {
  const me = await getJson<UserInfo>(manager.ctx, '/api/me')
  expect(me.role).toBe('MANAGER')

  // Общий реестр, карточка и полная история задания.
  const registry = await getJson<Paged<TaskListItem>>(
    manager.ctx,
    `/api/tasks?query=${encodeURIComponent(FRAGMENT)}&size=100`,
  )
  expect(registry.totalElements, 'общий реестр содержит задание').toBe(1)
  const card = await getJson<TaskDetails>(manager.ctx, `/api/tasks/${ownTaskId}`)
  expect(card.businessTaskId).toBe(ownTaskId)
  const history = await getJson<Paged<{ type: string }>>(
    manager.ctx,
    `/api/tasks/${ownTaskId}/history?size=100`,
  )
  expect(history.content.some((entry) => entry.type === 'TASK_CREATED')).toBe(true)

  // Сводка согласована с независимым COUNT основной БД.
  const dashboard = await getJson<DashboardView>(manager.ctx, '/api/dashboard')
  for (const [key, value] of Object.entries(dashboard)) {
    expect(Number.isInteger(value) && value >= 0, `счётчик ${key} — неотрицательное целое`).toBe(true)
  }
  expect(dashboard.totalTasks, 'всего заданий = COUNT(tasks)').toBe(
    await queryCount('main-db', 'tasks'),
  )

  // Общий отчёт и CSV (§5.5).
  const report = await getJson<Paged<Record<string, unknown>>>(
    manager.ctx,
    '/api/reports/executions?size=5',
  )
  expect(Array.isArray(report.content)).toBe(true)
  const csv = await manager.ctx.get('/api/reports/executions.csv', { headers: { Accept: 'text/csv' } })
  expect(csv.status(), 'общий CSV руководителя').toBe(200)
  expect(csv.headers()['content-type']).toContain('text/csv')
  await csv.text()

  // История сверок, входящие ошибки и все внешние журналы — чтение.
  await getJson(manager.ctx, '/api/operator/reconciliation/runs?size=5')
  const errors = await listInboundErrors(manager.ctx, { size: 5 })
  expect(Array.isArray(errors.content)).toBe(true)
  const state = await getJson<EmulatorStateView>(manager.ctx, '/api/external-service/state')
  expect(state.activeScenario).toBe('NORMAL')
  for (const path of [
    '/api/external-service/tasks?size=5',
    `/api/external-service/tasks/${ownTaskId}`,
    '/api/external-service/operations?size=5',
    '/api/external-service/executions?size=5',
    '/api/external-service/results?size=5',
    '/api/external-service/audit?size=5',
  ]) {
    const result = await sendJson(manager.ctx, 'GET', path)
    expect(result.status, `GET ${path} руководителем → ${result.status}`).toBe(200)
  }
})

// ---------------------------------------------------------------------------
// П02.7–8: руководитель — все изменяющие методы запрещены, кроме logout
// ---------------------------------------------------------------------------

test('7. Все POST/PUT/PATCH/DELETE руководителя, кроме logout, отклоняются 403 (П02.7–8)', async () => {
  const probeId = randomUUID()
  // Плановые запуски сверки идут фоном; побочный эффект запрещённых действий
  // проверяется по ручным (MANUAL) запускам.
  const manualRunsBefore = await queryCount('main-db', `reconciliation_runs WHERE mode = 'MANUAL'`)
  const forbidden: Array<['POST' | 'PUT' | 'PATCH' | 'DELETE', string, unknown?]> = [
    ['POST', '/api/tasks', { title: `${FRAGMENT} manager`, description: 'запрещено', draftId: randomUUID() }],
    ['POST', `/api/operator/tasks/${ownTaskId}/retry`, undefined],
    ['POST', `/api/operator/tasks/${ownTaskId}/manual-close`, { reason: `manager ${FRAGMENT}` }],
    ['POST', '/api/operator/reconciliation/run', undefined],
    ['POST', `/api/operator/inbound-errors/${probeId}/reprocess`, undefined],
    ['POST', `/api/operator/inbound-errors/${probeId}/resolve`, { reason: `manager ${FRAGMENT}` }],
    ['POST', '/api/integration/results', { probe: FRAGMENT }],
    ['POST', '/api/external-service/audit', { probe: FRAGMENT }],
    ['PUT', `/api/tasks/${ownTaskId}`, { title: 'перезапись запрещена' }],
    ['PATCH', `/api/tasks/${ownTaskId}`, { title: 'перезапись запрещена' }],
    ['DELETE', `/api/tasks/${ownTaskId}`, undefined],
    ['PUT', '/api/dashboard', { totalTasks: 0 }],
    ['PATCH', '/api/reports/executions', { probe: FRAGMENT }],
    ['DELETE', '/api/me', undefined],
    ['PUT', '/api/operator/tasks', { probe: FRAGMENT }],
    ['DELETE', '/api/external-service/state', undefined],
    ['PUT', '/management/api/scenario', { scenario: 'UNAVAILABLE' }],
  ]
  for (const [method, path, data] of forbidden) {
    const result = await sendJson(manager.ctx, method, path, {
      ...(data !== undefined ? { data } : {}),
      headers: { 'Idempotency-Key': randomUUID() },
    })
    expectApiError(result, 403, 'FORBIDDEN')
  }

  // Ни одно запрещённое действие не оставило следов.
  expect(
    await queryCount('main-db', `reconciliation_runs WHERE mode = 'MANUAL'`),
    'ручная сверка не запускалась',
  ).toBe(manualRunsBefore)
  expect(
    await queryCount('main-db', `tasks WHERE title = '${FRAGMENT} manager'`),
    'задание не создано',
  ).toBe(0)
  expect(await getActivePresetFromDb(), 'пресет не изменён').toBe('NORMAL')

  // Операторский путь чтения руководителю тоже закрыт: он читает через /api/tasks.
  expectApiError(await sendJson(manager.ctx, 'GET', '/api/operator/tasks'), 403, 'FORBIDDEN')

  // Управляющий контур эмулятора: cookie руководителя не аутентифицирует,
  // его учётные данные владельцем не являются.
  const managerOnEmulator = await withMainCookieOnEmulator(manager.token, (ctx) =>
    sendJson(ctx, 'GET', '/management/api/me'),
  )
  expectApiError(managerOnEmulator, 401, 'UNAUTHORIZED')
  const managerLoginOnEmulator = await withExtraHeaders(EMULATOR_URL, {}, async (ctx) => {
    const response = await ctx.post('/management/api/auth/login', {
      headers: { 'Content-Type': 'application/json', Accept: 'application/json' },
      data: JSON.stringify(MAIN_CREDENTIALS.manager),
    })
    return readJson(response)
  })
  expect(managerLoginOnEmulator.status, 'учётные данные руководителя не подходят владельцу').toBe(401)

  // Единственное разрешённое изменяющее действие — logout: 204 и реальная
  // инвалидация серверной сессии (отдельная сессия руководителя).
  const freshManager = await loginMainContext('manager')
  try {
    const logout = await freshManager.ctx.post('/api/auth/logout')
    expect(logout.status(), 'logout руководителя разрешён').toBe(204)
    const cleared = logout.headers()['set-cookie'] ?? ''
    expect(cleared).toContain(`${MAIN_SESSION_COOKIE}=`)
    expect(cleared).toContain('Max-Age=0')
    expectApiError(await sendJson(freshManager.ctx, 'GET', '/api/me'), 401, 'UNAUTHORIZED')
  } finally {
    await freshManager.ctx.dispose()
  }

  // Основная сессия руководителя продолжает читать — logout был отдельным.
  await getJson<UserInfo>(manager.ctx, '/api/me')
})

// ---------------------------------------------------------------------------
// П02.5: владелец — разрешённые операции
// ---------------------------------------------------------------------------

test('8. Владелец читает журналы и аудит, меняет пресет; создание результата и release авторизованы (П02.5)', async () => {
  const me = await getJson<{ login: string }>(owner, '/management/api/me')
  expect(me.login).toBe(OWNER_CREDENTIALS.login)

  // Все журналы и аудит доступны на чтение.
  const state = await getJson<EmulatorStateView>(owner, '/management/api/state')
  expect(state.activeScenario).toBe('NORMAL')
  for (const path of [
    '/management/api/tasks?size=5',
    '/management/api/operations?size=5',
    '/management/api/executions?size=5',
    '/management/api/results?size=5',
  ]) {
    const page = await getJson<Paged<Record<string, unknown>>>(owner, path)
    expect(Array.isArray(page.content), `${path} — страница`).toBe(true)
  }
  const audit = await listOwnerAudit(owner, { size: 5 })
  expect(Array.isArray(audit.content), 'внешний аудит — страница').toBe(true)
  for (const entry of audit.content) {
    expect(typeof entry.auditId, 'аудит: идентификатор записи').toBe('number')
    expect(typeof entry.actor, 'аудит: автор действия').toBe('string')
    expect(['USER', 'SYSTEM'], 'аудит: вид автора').toContain(entry.actorKind)
  }

  // Реальное разрешённое изменяющее действие: выбор активного пресета.
  const scenario = await sendJson(owner, 'PUT', '/management/api/scenario', {
    data: { scenario: state.activeScenario },
  })
  expect(scenario.status, `выбор пресета → ${scenario.status} (${scenario.raw})`).toBe(200)
  expect((scenario.body as EmulatorStateView).activeScenario).toBe(state.activeScenario)

  // Авторизация владельца на создании исправленного результата и release:
  // неизвестные идентификаторы дают 404/422, а не отказ в доступе.
  const createUnknown = await sendJson(
    owner,
    'POST',
    `/management/api/tasks/${randomUUID()}/results`,
    {
      data: { outcome: 'SUCCESS', payload: { probe: FRAGMENT }, occurredAt: new Date().toISOString() },
      headers: { 'Idempotency-Key': randomUUID() },
    },
  )
  expectApiError(createUnknown, 404, 'NOT_FOUND')
  const releaseUnknown = await sendJson(owner, 'POST', '/management/api/results/release', {
    data: { resultIds: [randomUUID()] },
    headers: { 'Idempotency-Key': randomUUID() },
  })
  expect(releaseUnknown.status, `release неизвестного результата → ${releaseUnknown.status}`).toBe(422)

  // Технический контур эмулятора не открывается браузерной сессией владельца.
  const realOwnerToken = await freshOwnerToken()
  const ownerOnExternal = await withExtraHeaders(
    EMULATOR_URL,
    { Cookie: `${OWNER_SESSION_COOKIE}=${realOwnerToken}`, Accept: 'application/json' },
    (ctx) => sendJson(ctx, 'GET', '/external-api/state'),
  )
  expectApiError(ownerOnExternal, 401, 'UNAUTHORIZED')
})

// ---------------------------------------------------------------------------
// П02.6: владелец — запреты на внутренние пути
// ---------------------------------------------------------------------------

test('9. Владельцу запрещены внутренний реестр, отчёты, retry/close и сверка (П02.6)', async () => {
  // Настоящая cookie владельца против основного backend: сессии там нет — 401.
  const ownerToken = await freshOwnerToken()

  await withOwnerCookieOnBackend(`${OWNER_SESSION_COOKIE}=${ownerToken}`, async (ctx) => {
    for (const path of [
      '/api/me',
      '/api/tasks',
      `/api/tasks/${ownTaskId}`,
      `/api/tasks/${ownTaskId}/history`,
      '/api/dashboard',
      '/api/reports/executions',
      '/api/reports/executions.csv',
      '/api/operator/tasks',
      '/api/operator/reconciliation/runs',
      '/api/operator/inbound-errors',
      '/api/external-service/state',
    ]) {
      expectApiError(await sendJson(ctx, 'GET', path), 401, 'UNAUTHORIZED')
    }
    const manualRunsBefore = await queryCount('main-db', `reconciliation_runs WHERE mode = 'MANUAL'`)
    for (const [path, data] of [
      ['/api/tasks', { title: `${FRAGMENT} owner`, description: 'запрещено', draftId: randomUUID() }],
      [`/api/operator/tasks/${ownTaskId}/retry`, undefined],
      [`/api/operator/tasks/${ownTaskId}/manual-close`, { reason: `owner ${FRAGMENT}` }],
      ['/api/operator/reconciliation/run', undefined],
    ] as const) {
      expectApiError(
        await sendJson(ctx, 'POST', path, {
          ...(data !== undefined ? { data } : {}),
          headers: { 'Idempotency-Key': randomUUID() },
        }),
        401,
        'UNAUTHORIZED',
      )
    }
    expect(
      await queryCount('main-db', `reconciliation_runs WHERE mode = 'MANUAL'`),
      'ручная сверка не запускалась',
    ).toBe(manualRunsBefore)
    expect(
      await queryCount('main-db', `tasks WHERE title = '${FRAGMENT} owner'`),
      'задание не создано',
    ).toBe(0)
  })

  // Учётные данные владельца не аутентифицируются на основном backend.
  const anon = await newApiContext(BACKEND_URL)
  try {
    const ownerLoginMain = await anon.post('/api/auth/login', {
      headers: { 'Content-Type': 'application/json', Accept: 'application/json' },
      data: JSON.stringify(OWNER_CREDENTIALS),
    })
    expectApiError(await readJson(ownerLoginMain), 401, 'UNAUTHORIZED')
  } finally {
    await anon.dispose()
  }
})

// ---------------------------------------------------------------------------
// П02.8 + §5.4: внешние журналы неизменяемы через любые пользовательские API
// ---------------------------------------------------------------------------

test('10. Внешние операции, исполнения, результаты и аудит неизменяемы через пользовательские API (П02.8)', async () => {
  const journalTables = ['external_task', 'incoming_operation', 'execution', 'result'] as const
  const countsBefore = (
    await Promise.all(journalTables.map((table) => queryCount('emulator-db', table)))
  ).join(',')
  const userAuditBefore = await queryCount('emulator-db', `external_audit WHERE actor_kind = 'USER'`)

  // Read-only прокси основного backend: любые изменяющие методы для оператора
  // и руководителя отклоняются 403.
  for (const ctx of [operator.ctx, manager.ctx]) {
    for (const path of [
      '/api/external-service/operations',
      '/api/external-service/executions',
      '/api/external-service/results',
      '/api/external-service/audit',
    ]) {
      for (const method of ['POST', 'PUT', 'PATCH', 'DELETE'] as const) {
        const result = await sendJson(ctx, method, path, { data: { probe: FRAGMENT } })
        expectApiError(result, 403, 'FORBIDDEN')
      }
    }
  }

  // Консоль владельца: журнальные представления не имеют изменяющих методов (405).
  for (const path of [
    '/management/api/state',
    '/management/api/operations',
    '/management/api/executions',
    '/management/api/results',
    '/management/api/audit',
    `/management/api/tasks/${ownTaskId}`,
  ]) {
    for (const method of ['POST', 'PUT', 'PATCH', 'DELETE'] as const) {
      // PUT /management/api/scenario — единственный разрешённый PUT консоли и
      // здесь не проверяется; журнальные пути обязаны отклонять все методы.
      expect(await rawStatus(owner, method, path), `${method} ${path} запрещён владельцу`).toBe(405)
    }
  }

  // Технический контур с сервисным токеном: журналы только для чтения (405),
  // без токена — 401.
  await withExtraHeaders(
    EMULATOR_URL,
    { 'X-Service-Token': SERVICE_TOKEN, Accept: 'application/json' },
    async (ctx) => {
      for (const [method, path] of [
        ['POST', '/external-api/operations'],
        ['PUT', '/external-api/executions'],
        ['DELETE', '/external-api/results'],
        ['POST', '/external-api/audit'],
        ['PATCH', '/external-api/state'],
      ] as const) {
        expect(await rawStatus(ctx, method, path), `${method} ${path} с сервисным токеном`).toBe(405)
      }
    },
  )
  const anonEmulator = await newApiContext(EMULATOR_URL)
  try {
    expectApiError(
      await sendJson(anonEmulator, 'POST', '/external-api/operations', { data: { probe: FRAGMENT } }),
      401,
      'UNAUTHORIZED',
    )
  } finally {
    await anonEmulator.dispose()
  }

  // Журналы, счётчики и пользовательский аудит не изменились ни одной попыткой.
  const countsAfter = (
    await Promise.all(journalTables.map((table) => queryCount('emulator-db', table)))
  ).join(',')
  expect(countsAfter, 'журналы и счётчики эмулятора не изменены').toBe(countsBefore)
  expect(
    await queryCount('emulator-db', `external_audit WHERE actor_kind = 'USER'`),
    'записей аудита от имени владельца не добавлено',
  ).toBe(userAuditBefore)
  expect(await getActivePresetFromDb(), 'пресет не изменён').toBe('NORMAL')
})
