import { randomUUID } from 'node:crypto'
import { expect, request, test } from '@playwright/test'
import { waitHealthy } from './support/compose'
import {
  installHistoryInsertBlockTrigger,
  psql,
  queryCount,
  queryScalar,
  removeHistoryInsertBlockTrigger,
} from './support/db'
import { setScenario } from './support/delivery'
import {
  BACKEND_URL,
  EMULATOR_URL,
  MAIN_CREDENTIALS,
  MAIN_SESSION_COOKIE,
  OWNER_CREDENTIALS,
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
  type ExecutionEntry,
  type ExternalOperationEntry,
  type ExternalTaskDetail,
  type ExternalTaskSummary,
  type HistoryEntry,
  type PageMeta,
  type SubmitExternalTaskResponse,
  type TaskDetails,
  type TaskListItem,
  type UserInfo,
} from './support/api'

/**
 * Независимый API/PostgreSQL-регрессионный набор WP-02-12 (П02, серверные П03,
 * серверные П15) против реально запущенных сервисов проектного Compose.
 *
 * Ограничения набора: проверяются только реализованные на шаге 2 endpoint
 * (внутренний auth + реестр/карточка/история заданий, внешний приём, read-only
 * журналы консоли владельца). Retry/close, сверка, отчёты, входящие ошибки,
 * пресеты и исправленные результаты владельца сознательно не покрываются —
 * они отложены последующими шагами и здесь не имитируются.
 *
 * Повторный запуск не требует ручной очистки: все названия, ключи и UUID
 * уникальны для прогона; временный триггер БД снимается в finally и
 * дополнительно очищается в beforeAll/afterAll. Глобальный пресет эмулятора
 * восстанавливается в NORMAL, чтобы прерванный сбойный прогон не влиял на П15.
 */

const RUN = randomUUID().slice(0, 8)
const FRAGMENT = `E2E-API-${RUN}`
const INITIATOR_ID = '00000000-0000-0000-0000-000000000001'

type Paged<T> = PageMeta & { content: T[] }

const SERVICES_NEEDED = ['main-db', 'emulator-db', 'backend', 'emulator']

test.beforeAll(async () => {
  await waitHealthy(SERVICES_NEEDED)
  // Очистка возможных остатков прерванного прогона — до любых проверок.
  await removeHistoryInsertBlockTrigger()
  const owner = await loginOwnerContext()
  try {
    await setScenario(owner, 'NORMAL')
  } finally {
    await owner.dispose()
  }
})

test.afterAll(async () => {
  await removeHistoryInsertBlockTrigger()
})

function taskBody(title: string, description: string) {
  return { title, description, draftId: randomUUID() }
}

/** Число строк по условию с литеральным значением (только UUID/строки прогона). */
function sqlLiteral(value: string): string {
  return `'${value.replaceAll("'", "''")}'`
}

// ---------------------------------------------------------------------------
// 1. Анонимный доступ
// ---------------------------------------------------------------------------

test('1. Анонимные запросы отклоняются 401 по контракту ErrorResponse (П02.1)', async () => {
  const main = await newApiContext(BACKEND_URL)
  const emulator = await newApiContext(EMULATOR_URL)
  try {
    const mainPaths = [
      '/api/me',
      '/api/tasks',
      `/api/tasks/${randomUUID()}`,
      `/api/tasks/${randomUUID()}/history`,
    ]
    for (const path of mainPaths) {
      const result = await sendJson(main, 'GET', path)
      expectApiError(result, 401, 'UNAUTHORIZED')
    }
    const anonCreate = await sendJson(main, 'POST', '/api/tasks', {
      data: taskBody(`${FRAGMENT} anon`, 'не должен создаться'),
      headers: { 'Idempotency-Key': randomUUID() },
    })
    expectApiError(anonCreate, 401, 'UNAUTHORIZED')
    const anonLogout = await sendJson(main, 'POST', '/api/auth/logout')
    expectApiError(anonLogout, 401, 'UNAUTHORIZED')

    for (const path of [
      '/management/api/me',
      '/management/api/state',
      '/management/api/tasks',
      '/management/api/operations',
      '/management/api/executions',
    ]) {
      const result = await sendJson(emulator, 'GET', path)
      expectApiError(result, 401, 'UNAUTHORIZED')
    }

    // Внешний приём без сервисного токена: 401 и ни одной записи в журналах.
    const probeTaskId = randomUUID()
    const probeOperationId = randomUUID()
    const external = await sendJson(emulator, 'POST', '/external-api/tasks', {
      data: {
        businessTaskId: probeTaskId,
        operationId: probeOperationId,
        title: `${FRAGMENT} без токена`,
        description: 'анонимный внешний запрос',
      },
    })
    expectApiError(external, 401, 'UNAUTHORIZED')
    expect(
      await queryCount(
        'emulator-db',
        `incoming_operation io JOIN external_task t ON t.id = io.task_id
         WHERE t.business_task_id = ${sqlLiteral(probeTaskId)}`,
      ),
      'операций без токена не записано',
    ).toBe(0)
    expect(
      await queryCount(
        'emulator-db',
        `external_task WHERE business_task_id = ${sqlLiteral(probeTaskId)}`,
      ),
      'внешних заданий без токена не записано',
    ).toBe(0)
  } finally {
    await disposeAll([main, emulator])
  }
})

// ---------------------------------------------------------------------------
// 2. Вход/выход внутренних ролей и изоляция владельца
// ---------------------------------------------------------------------------

test('2. Внутренние роли входят и выходят; владелец основным API не аутентифицируется', async () => {
  const anon = await newApiContext(BACKEND_URL)
  const contexts = []
  try {
    for (const role of ['initiator', 'operator', 'manager'] as const) {
      const { ctx, login } = await loginMainContext(role)
      contexts.push(ctx)
      const me = await getJson<UserInfo>(ctx, '/api/me')
      expect(me.login, `/api_me после входа ${role}`).toBe(login)
      expect(me.role, `роль ${role}`).toBe(role.toUpperCase())

      // Выход — единственное изменяющее действие руководителя, 204 и инвалидация.
      const logout = await ctx.post('/api/auth/logout')
      expect(logout.status(), `logout ${role}`).toBe(204)
      const clearedCookie = logout.headers()['set-cookie'] ?? ''
      expect(clearedCookie, 'logout очищает cookie').toContain(`${MAIN_SESSION_COOKIE}=`)
      expect(clearedCookie, 'cookie аннулирован').toContain('Max-Age=0')
      const meAfterLogout = await sendJson(ctx, 'GET', '/api/me')
      expectApiError(meAfterLogout, 401, 'UNAUTHORIZED')
      const logoutAgain = await sendJson(ctx, 'POST', '/api/auth/logout')
      expectApiError(logoutAgain, 401, 'UNAUTHORIZED')
    }

    // Неверный пароль и учётные данные владельца: одинаковый 401 без различий.
    for (const credentials of [
      { login: MAIN_CREDENTIALS.initiator.login, password: 'not-a-password' },
      { login: 'no-such-login', password: 'whatever' },
      OWNER_CREDENTIALS,
    ]) {
      const response = await anon.post('/api/auth/login', {
        headers: { 'Content-Type': 'application/json', Accept: 'application/json' },
        data: JSON.stringify(credentials),
      })
      expectApiError(await readJson(response), 401, 'UNAUTHORIZED')
    }
  } finally {
    await disposeAll([anon, ...contexts])
  }
})

// ---------------------------------------------------------------------------
// 3. Матрица ролей на прямых запросах
// ---------------------------------------------------------------------------

test('3. Матрица ролей: прямые запрещённые запросы отклоняются 403 без записей (П02.8)', async () => {
  const operator = await loginMainContext('operator')
  const manager = await loginMainContext('manager')
  const initiator = await loginMainContext('initiator')
  const blockedKey = `${FRAGMENT}-operator-blocked`
  const blockedTitle = `${FRAGMENT} запрет создания оператором`
  const foreignId = randomUUID()
  try {
    // Оператор не создаёт задания и не читает путь инициатора.
    const operatorCreate = await sendJson(operator.ctx, 'POST', '/api/tasks', {
      data: taskBody(blockedTitle, 'оператор не инициатор'),
      headers: { 'Idempotency-Key': blockedKey },
    })
    expectApiError(operatorCreate, 403, 'FORBIDDEN')
    expectApiError(await sendJson(operator.ctx, 'GET', '/api/tasks'), 403, 'FORBIDDEN')
    expectApiError(await sendJson(operator.ctx, 'GET', `/api/tasks/${foreignId}`), 403, 'FORBIDDEN')

    // Руководитель: только чтение и logout, любые изменяющие действия — 403.
    expectApiError(await sendJson(manager.ctx, 'POST', '/api/tasks', {
      data: taskBody(`${FRAGMENT} manager create`, 'запрещено'),
      headers: { 'Idempotency-Key': randomUUID() },
    }), 403, 'FORBIDDEN')
    for (const path of [
      `/api/operator/tasks/${foreignId}/retry`,
      `/api/operator/tasks/${foreignId}/manual-close`,
      '/api/operator/reconciliation/run',
      `/api/operator/inbound-errors/${foreignId}/reprocess`,
      `/api/operator/inbound-errors/${foreignId}/resolve`,
      '/api/integration/results',
    ]) {
      expectApiError(await sendJson(manager.ctx, 'POST', path), 403, 'FORBIDDEN')
    }
    expectApiError(await sendJson(manager.ctx, 'GET', '/api/operator/tasks'), 403, 'FORBIDDEN')

    // Инициатор не получает операторский контур и сводку руководителя.
    expectApiError(await sendJson(initiator.ctx, 'GET', '/api/operator/tasks'), 403, 'FORBIDDEN')
    expectApiError(await sendJson(initiator.ctx, 'POST', `/api/operator/tasks/${foreignId}/retry`), 403, 'FORBIDDEN')
    expectApiError(await sendJson(initiator.ctx, 'GET', '/api/dashboard'), 403, 'FORBIDDEN')

    // Разрешённое чтение руководителя проходит авторизацию (общий реестр).
    const managerList = await getJson<Paged<TaskListItem>>(manager.ctx, '/api/tasks?size=100')
    expect(Array.isArray(managerList.content), 'реестр руководителя — страница').toBe(true)

    // Ключ оператора не расходован: записей в реестре ключей нет.
    expect(
      await queryCount(
        'main-db',
        `creation_keys WHERE idempotency_key = ${sqlLiteral(blockedKey)}`,
      ),
      'ключ запрещённого запроса не сохранён',
    ).toBe(0)
  } finally {
    await disposeAll([operator.ctx, manager.ctx, initiator.ctx])
  }
})

// ---------------------------------------------------------------------------
// 4. Внутренняя сессия не открывает консоль владельца
// ---------------------------------------------------------------------------

test('4. SECREATE_SESSION не открывает /management/api; владелец входит отдельно', async () => {
  const manager = await loginMainContext('manager')
  try {
    // Внутренняя сессия на контуре эмулятора — тот же отказ, что и анонимная.
    const internalCookie = `${MAIN_SESSION_COOKIE}=${manager.token}`
    for (const path of ['/management/api/me', '/management/api/state']) {
      const result = await withExtraHeaders(EMULATOR_URL, { Cookie: internalCookie }, (ctx) =>
        sendJson(ctx, 'GET', path),
      )
      expectApiError(result, 401, 'UNAUTHORIZED')
    }

    // Владелец входит в свой контур даже при наличии посторонней внутренней cookie.
    const loginResponse = await withExtraHeaders(
      EMULATOR_URL,
      { Cookie: internalCookie },
      async (ctx) => {
        const response = await ctx.post('/management/api/auth/login', {
          headers: { 'Content-Type': 'application/json', Accept: 'application/json' },
          data: JSON.stringify(OWNER_CREDENTIALS),
        })
        return { status: response.status(), headers: response.headers() }
      },
    )
    expect(loginResponse.status, 'логин владельца при чужой cookie').toBe(200)
    const ownerToken = sessionTokenFrom(
      loginResponse.headers['set-cookie'],
      'EMULATOR_OWNER_SESSION',
    )

    const owner = await request.newContext({
      baseURL: EMULATOR_URL,
      extraHTTPHeaders: { Cookie: `EMULATOR_OWNER_SESSION=${ownerToken}` },
    })
    try {
      const me = await getJson<{ login: string }>(owner, '/management/api/me')
      expect(me.login, 'текущий владелец').toBe(OWNER_CREDENTIALS.login)
    } finally {
      await owner.dispose()
    }
  } finally {
    await manager.ctx.dispose()
  }
})

// ---------------------------------------------------------------------------
// 5. Разделение данных инициатора: чужое задание и история не раскрываются
// ---------------------------------------------------------------------------

test('5. Чужое задание и история: 404 без UUID и данных; руководитель читает (П02.3)', async () => {
  const foreignUserId = randomUUID()
  const foreignTaskId = randomUUID()
  const foreignTitle = `${FRAGMENT} чужое задание`
  const foreignLogin = `e2e-foreign-${RUN}`
  await psql(
    'main-db',
    `INSERT INTO users (id, login, password_hash, role, display_name, active, created_at)
     VALUES (${sqlLiteral(foreignUserId)}, ${sqlLiteral(foreignLogin)}, 'e2e-not-a-real-hash',
             'INITIATOR', 'E2E чужой инициатор', true, now())`,
  )
  await psql(
    'main-db',
    `INSERT INTO tasks (business_task_id, initiator_id, title, description, created_at)
     VALUES (${sqlLiteral(foreignTaskId)}, ${sqlLiteral(foreignUserId)},
             ${sqlLiteral(foreignTitle)}, 'чужое описание не раскрывается', now())`,
  )

  const initiator = await loginMainContext('initiator')
  const manager = await loginMainContext('manager')
  try {
    // Проверка нераскрытия: поле path лишь повторяет путь самого запроса,
    // поэтому UUID исключается из него; данные чужой записи — из всего тела.
    const assertNoDisclosure = (result: { raw: string }, context: string) => {
      const error = result.raw
      expect(error.includes(foreignTitle), `${context}: название чужого задания`).toBe(false)
      expect(error.includes(foreignLogin), `${context}: логин чужого инициатора`).toBe(false)
    }

    const foreignCard = await sendJson(initiator.ctx, 'GET', `/api/tasks/${foreignTaskId}`)
    const foreignCardError = expectApiError(foreignCard, 404, 'NOT_FOUND')
    assertNoDisclosure(foreignCard, 'карточка чужого задания')

    const foreignHistory = await sendJson(initiator.ctx, 'GET', `/api/tasks/${foreignTaskId}/history`)
    const foreignHistoryError = expectApiError(foreignHistory, 404, 'NOT_FOUND')
    assertNoDisclosure(foreignHistory, 'история чужого задания')

    // Чужой идентификатор неотличим от случайного: тот же код и сообщение.
    const unknownId = randomUUID()
    const unknownCard = await sendJson(initiator.ctx, 'GET', `/api/tasks/${unknownId}`)
    const unknownCardError = expectApiError(unknownCard, 404, 'NOT_FOUND')
    expect(unknownCardError.message, 'чужое и неизвестное задание неотличимы').toBe(
      foreignCardError.message,
    )
    const unknownHistory = await sendJson(initiator.ctx, 'GET', `/api/tasks/${unknownId}/history`)
    const unknownHistoryError = expectApiError(unknownHistory, 404, 'NOT_FOUND')
    expect(unknownHistoryError.message, 'чужая и неизвестная история неотличимы').toBe(
      foreignHistoryError.message,
    )
    expectApiError(await sendJson(manager.ctx, 'GET', `/api/tasks/${unknownId}`), 404, 'NOT_FOUND')

    // Руководитель читает то же задание: запись существует, инициатор — нет.
    const managerCard = await getJson<TaskDetails>(manager.ctx, `/api/tasks/${foreignTaskId}`)
    expect(managerCard.title, 'руководитель видит чужое задание').toBe(foreignTitle)

    // Поиск: инициатор не находит чужое, руководитель находит ровно одно.
    const query = encodeURIComponent(foreignTitle)
    const initiatorSearch = await getJson<Paged<TaskListItem>>(
      initiator.ctx,
      `/api/tasks?query=${query}&size=100`,
    )
    expect(initiatorSearch.totalElements, 'поиск инициатора по чужому названию').toBe(0)

    const managerSearch = await getJson<Paged<TaskListItem>>(
      manager.ctx,
      `/api/tasks?query=${query}&size=100`,
    )
    expect(managerSearch.totalElements, 'поиск руководителя по чужому названию').toBe(1)
    expect(managerSearch.content[0].businessTaskId).toBe(foreignTaskId)

    // Реестр инициатора содержит только собственные задания (на чистом томе пуст).
    const initiatorList = await getJson<Paged<TaskListItem>>(initiator.ctx, '/api/tasks?size=100')
    for (const item of initiatorList.content) {
      expect(item.initiatorLogin, 'только собственные задания инициатора').toBe('initiator')
    }
  } finally {
    await disposeAll([initiator.ctx, manager.ctx])
  }
})

// ---------------------------------------------------------------------------
// 6–9. Создание задания и идемпотентность
// ---------------------------------------------------------------------------

const parallelTitle = `${FRAGMENT} параллельное создание`
const parallelDescription = 'один ключ, одинаковые поля, восемь запросов'
const parallelKey = randomUUID()

test('6. Восемь параллельных повторов одного ключа: одно задание, очередь и ключ (П03.2–3)', async () => {
  const initiator = await loginMainContext('initiator')
  try {
    const body = taskBody(parallelTitle, parallelDescription)
    const cookie = `${MAIN_SESSION_COOKIE}=${initiator.token}`
    const results = await Promise.all(
      Array.from({ length: 8 }, () =>
        withExtraHeaders(BACKEND_URL, { Cookie: cookie }, (ctx) =>
          sendJson(ctx, 'POST', '/api/tasks', {
            data: body,
            headers: { 'Idempotency-Key': parallelKey },
          }),
        ),
      ),
    )

    const statuses = results.map((r) => r.status).sort((a, b) => a - b)
    expect(statuses, 'один 201 и семь 200').toEqual([200, 200, 200, 200, 200, 200, 200, 201])
    const details = results.map((r) => r.body as TaskDetails)
    const businessTaskId = details[0].businessTaskId
    for (const detail of details) {
      expect(detail.businessTaskId, 'все вызовы получили одно задание').toBe(businessTaskId)
      expect(detail.title).toBe(parallelTitle)
      expect(detail.initiatorLogin).toBe('initiator')
      // Scheduler может уже получить реальный ACCEPTED; DONE без приёма или фактического SUCCESS запрещён.
      expect(['SENDING', 'DONE'], 'состояние соответствует реальной доставке').toContain(
        detail.userStatus,
      )
      if (detail.userStatus === 'DONE') {
        expect(
          detail.acceptance.confirmed || detail.actualResult.outcome === 'SUCCESS',
          'DONE имеет подтверждение приёма или фактический успех',
        ).toBe(true)
      }
      expect(detail.requiredAction.type).toBe('NONE')
    }

    // PostgreSQL: ровно одно задание, один элемент очереди, один ключ.
    expect(
      await queryCount('main-db', `tasks WHERE title = ${sqlLiteral(parallelTitle)}`),
      'одно задание по уникальному названию',
    ).toBe(1)
    const queueState = await queryScalar(
      'main-db',
      `SELECT q.exchange_state || ' ' || q.attempt_count
       FROM delivery_queue q JOIN tasks t ON t.business_task_id = q.business_task_id
       WHERE t.title = ${sqlLiteral(parallelTitle)}`,
    )
    expect(
      queueState,
      'одна очередь: ещё не отправлена либо ровно одна NORMAL-доставка уже принята или завершена',
    ).toMatch(/^(?:PENDING_SEND 0|PENDING_RESULT 1|PROCESSING_COMPLETED 1)$/)
    if (queueState !== 'PENDING_SEND 0') {
      expect(
        await queryCount(
          'main-db',
          `delivery_operations d JOIN tasks t ON t.business_task_id = d.business_task_id
           WHERE t.title = ${sqlLiteral(parallelTitle)}`,
        ),
        'подтверждённому приёму соответствует ровно одна операция',
      ).toBe(1)
    }
    expect(
      await queryScalar(
        'main-db',
        `SELECT business_task_id FROM creation_keys
         WHERE initiator_id = ${sqlLiteral(INITIATOR_ID)} AND idempotency_key = ${sqlLiteral(parallelKey)}`,
      ),
      'ключ создания привязан к единственному заданию',
    ).toBe(businessTaskId)
    expect(
      await queryCount(
        'main-db',
        `task_history h JOIN tasks t ON t.business_task_id = h.business_task_id
         WHERE t.title = ${sqlLiteral(parallelTitle)} AND h.event_type = 'TASK_CREATED'`,
      ),
      'стартовое событие истории',
    ).toBe(1)
    expect(
      await queryCount(
        'main-db',
        `task_history h JOIN tasks t ON t.business_task_id = h.business_task_id
         WHERE t.title = ${sqlLiteral(parallelTitle)} AND h.event_type = 'QUEUED'`,
      ),
      'событие постановки в очередь',
    ).toBe(1)

    // Карточка и история доступны владельцу задания.
    const card = await getJson<TaskDetails>(initiator.ctx, `/api/tasks/${businessTaskId}`)
    expect(card.businessTaskId).toBe(businessTaskId)
    const history = await getJson<Paged<HistoryEntry>>(
      initiator.ctx,
      `/api/tasks/${businessTaskId}/history?size=100`,
    )
    expect(
      history.content.some((entry) => entry.type === 'TASK_CREATED'),
      'пользовательская история содержит создание задания',
    ).toBe(true)

    // Собственное задание находится в реестре по уникальному названию.
    const ownSearch = await getJson<Paged<TaskListItem>>(
      initiator.ctx,
      `/api/tasks?query=${encodeURIComponent(parallelTitle)}&size=100`,
    )
    expect(ownSearch.totalElements, 'собственное задание видно в своём реестре').toBe(1)
    expect(ownSearch.content[0].businessTaskId).toBe(businessTaskId)
    expect(ownSearch.content[0].initiatorLogin).toBe('initiator')
  } finally {
    await initiator.ctx.dispose()
  }
})

test('7. Повтор ключа с изменёнными полями отклоняется 409 и ничего не создаёт (П03.4)', async () => {
  const initiator = await loginMainContext('initiator')
  try {
    const conflict = await sendJson(initiator.ctx, 'POST', '/api/tasks', {
      data: taskBody(`${FRAGMENT} изменённые поля`, 'конфликт содержимого'),
      headers: { 'Idempotency-Key': parallelKey },
    })
    const error = expectApiError(conflict, 409)
    expect(error.code, 'код конфликта идемпотентности').toBe('IDEMPOTENCY_CONFLICT')

    // Записей не добавилось: задание одно, ключ по-прежнему привязан к нему.
    expect(
      await queryCount('main-db', `tasks WHERE title = ${sqlLiteral(parallelTitle)}`),
    ).toBe(1)
    expect(
      await queryScalar(
        'main-db',
        `SELECT count(*) FROM creation_keys
         WHERE initiator_id = ${sqlLiteral(INITIATOR_ID)} AND idempotency_key = ${sqlLiteral(parallelKey)}`,
      ),
    ).toBe('1')
  } finally {
    await initiator.ctx.dispose()
  }
})

const validationKey = randomUUID()
const validationTitle = `${FRAGMENT} после исправления валидации`

test('8. Ошибка валидации до создания не расходует ключ; исправленный повтор даёт 201 (П03.7)', async () => {
  const initiator = await loginMainContext('initiator')
  try {
    const invalid = await sendJson(initiator.ctx, 'POST', '/api/tasks', {
      data: { title: '', description: 'исправим название', draftId: randomUUID() },
      headers: { 'Idempotency-Key': validationKey },
    })
    const error = expectApiError(invalid, 400)
    expect(error.code, 'код ошибки валидации').toBe('VALIDATION_ERROR')
    expect(
      error.fieldErrors?.some((field) => field.field === 'title'),
      'ошибка привязана к полю title',
    ).toBe(true)

    // Ключ не расходован и задание не создано.
    expect(
      await queryScalar(
        'main-db',
        `SELECT count(*) FROM creation_keys
         WHERE initiator_id = ${sqlLiteral(INITIATOR_ID)} AND idempotency_key = ${sqlLiteral(validationKey)}`,
      ),
    ).toBe('0')

    // Тот же ключ с исправленными полями успешно создаёт задание.
    const fixedBody = taskBody(validationTitle, 'валидация исправлена, ключ прежний')
    const fixed = await sendJson(initiator.ctx, 'POST', '/api/tasks', {
      data: fixedBody,
      headers: { 'Idempotency-Key': validationKey },
    })
    expect(fixed.status, 'исправленный запрос с тем же ключом').toBe(201)
    const fixedDetails = fixed.body as TaskDetails
    expect(fixedDetails.title).toBe(validationTitle)

    // Повтор исправленного запроса возвращает сохранённое задание без дубля.
    const replay = await sendJson(initiator.ctx, 'POST', '/api/tasks', {
      data: fixedBody,
      headers: { 'Idempotency-Key': validationKey },
    })
    expect(replay.status, 'повтор исправленного запроса').toBe(200)
    expect((replay.body as TaskDetails).businessTaskId).toBe(fixedDetails.businessTaskId)
    expect(
      await queryCount('main-db', `tasks WHERE title = ${sqlLiteral(validationTitle)}`),
    ).toBe(1)
  } finally {
    await initiator.ctx.dispose()
  }
})

const secondCopyKey = randomUUID()

test('9. Новый ключ с теми же полями намеренно создаёт второе самостоятельное задание (П03.9–10)', async () => {
  const initiator = await loginMainContext('initiator')
  try {
    const duplicate = await sendJson(initiator.ctx, 'POST', '/api/tasks', {
      data: taskBody(parallelTitle, parallelDescription),
      headers: { 'Idempotency-Key': secondCopyKey },
    })
    expect(duplicate.status, 'намеренное второе задание').toBe(201)
    const secondId = (duplicate.body as TaskDetails).businessTaskId

    // Два самостоятельных задания с одинаковыми бизнес-полями.
    const query = encodeURIComponent(parallelTitle)
    const list = await getJson<Paged<TaskListItem>>(
      initiator.ctx,
      `/api/tasks?query=${query}&size=100`,
    )
    expect(list.totalElements, 'ровно два намеренных дубля в реестре').toBe(2)
    const ids = list.content.map((item) => item.businessTaskId).sort()
    expect(ids[0]).not.toBe(ids[1])
    expect(ids).toContain(secondId)
    expect(
      await queryCount('main-db', `tasks WHERE title = ${sqlLiteral(parallelTitle)}`),
      'две записи tasks с одинаковым названием',
    ).toBe(2)
    expect(
      await queryScalar(
        'main-db',
        `SELECT count(*) FROM creation_keys
         WHERE initiator_id = ${sqlLiteral(INITIATOR_ID)} AND idempotency_key = ${sqlLiteral(secondCopyKey)}`,
      ),
      'второй ключ создания сохранён',
    ).toBe('1')
  } finally {
    await initiator.ctx.dispose()
  }
})

// ---------------------------------------------------------------------------
// 10. Атомарность создания через временный триггер PostgreSQL
// ---------------------------------------------------------------------------

const atomicKey = randomUUID()
const atomicTitle = `${FRAGMENT} атомарность при сбое истории`

test('10. Сбой вставки истории откатывает задание, очередь и ключ', async () => {
  const initiator = await loginMainContext('initiator')
  try {
    await installHistoryInsertBlockTrigger()

    const failing = await sendJson(initiator.ctx, 'POST', '/api/tasks', {
      data: taskBody(atomicTitle, 'транзакция обязана откатиться полностью'),
      headers: { 'Idempotency-Key': atomicKey },
    })
    expectApiError(failing, 500, 'INTERNAL_ERROR')

    // Ни одной записи по уникальным названию и ключу.
    expect(
      await queryCount('main-db', `tasks WHERE title = ${sqlLiteral(atomicTitle)}`),
      'задание не сохранено',
    ).toBe(0)
    expect(
      await queryCount(
        'main-db',
        `delivery_queue q JOIN tasks t ON t.business_task_id = q.business_task_id
         WHERE t.title = ${sqlLiteral(atomicTitle)}`,
      ),
      'элемент очереди не сохранён',
    ).toBe(0)
    expect(
      await queryCount(
        'main-db',
        `creation_keys WHERE initiator_id = ${sqlLiteral(INITIATOR_ID)}
         AND idempotency_key = ${sqlLiteral(atomicKey)}`,
      ),
      'ключ не расходован',
    ).toBe(0)
    expect(
      await queryCount(
        'main-db',
        `task_history h JOIN tasks t ON t.business_task_id = h.business_task_id
         WHERE t.title = ${sqlLiteral(atomicTitle)}`,
      ),
      'история не содержит событий откатившейся транзакции',
    ).toBe(0)
  } finally {
    // Гарантированное удаление временных объектов до любых дальнейших проверок.
    await removeHistoryInsertBlockTrigger()
    await initiator.ctx.dispose()
  }

  // После снятия триггера тот же ключ не был расходован: создание проходит.
  const initiatorRetry = await loginMainContext('initiator')
  try {
    const retried = await sendJson(initiatorRetry.ctx, 'POST', '/api/tasks', {
      data: taskBody(atomicTitle, 'транзакция обязана откатиться полностью'),
      headers: { 'Idempotency-Key': atomicKey },
    })
    expect(retried.status, 'повтор после снятия блокировки создаёт задание').toBe(201)
    const details = retried.body as TaskDetails
    expect(details.businessTaskId).toBeTruthy()
    expect(
      await queryCount('main-db', `tasks WHERE title = ${sqlLiteral(atomicTitle)}`),
      'задание создано после снятия блокировки',
    ).toBe(1)
  } finally {
    await initiatorRetry.ctx.dispose()
  }
})

// ---------------------------------------------------------------------------
// 11–12. Внешний приём и сервисная аутентификация
// ---------------------------------------------------------------------------

const externalBusinessTaskId = randomUUID()
const externalTitle = `${FRAGMENT} внешнее задание`
const externalDescription = 'восемь операций при одном бизнес-исполнении'
const externalOperationIds = Array.from({ length: 8 }, () => randomUUID())

test('11. Восемь параллельных операций одного businessTaskId: все 202 и ровно одно исполнение (П15.1–3)', async () => {
  const results = await Promise.all(
    externalOperationIds.map((operationId) =>
      withExtraHeaders(
        EMULATOR_URL,
        { 'X-Service-Token': SERVICE_TOKEN, Accept: 'application/json' },
        (ctx) =>
          sendJson(ctx, 'POST', '/external-api/tasks', {
            data: {
              businessTaskId: externalBusinessTaskId,
              operationId,
              title: externalTitle,
              description: externalDescription,
              correlationId: randomUUID(),
            },
          }),
      ),
    ),
  )

  const respondedIds = new Set<string>()
  for (const result of results) {
    expect(result.status, 'приём каждой операции').toBe(202)
    const body = result.body as SubmitExternalTaskResponse
    expect(body.status, 'подтверждение приёма').toBe('ACCEPTED')
    expect(body.businessTaskId).toBe(externalBusinessTaskId)
    respondedIds.add(body.operationId)
  }
  expect(respondedIds.size, 'каждая операция получила свой operationId').toBe(8)

  // PostgreSQL эмулятора: одно задание, восемь операций, одно исполнение, один результат.
  expect(
    await queryCount(
      'emulator-db',
      `external_task WHERE business_task_id = ${sqlLiteral(externalBusinessTaskId)}`,
    ),
    'одно внешнее задание',
  ).toBe(1)
  expect(
    await queryScalar(
      'emulator-db',
      `SELECT status FROM external_task WHERE business_task_id = ${sqlLiteral(externalBusinessTaskId)}`,
    ),
    'внешнее задание исполнено успешно',
  ).toBe('EXECUTION_SUCCEEDED')
  expect(
    await queryCount(
      'emulator-db',
      `incoming_operation io JOIN external_task t ON t.id = io.task_id
       WHERE t.business_task_id = ${sqlLiteral(externalBusinessTaskId)}`,
    ),
    'восемь записанных операций',
  ).toBe(8)
  expect(
    await queryCount(
      'emulator-db',
      `incoming_operation io JOIN external_task t ON t.id = io.task_id
       WHERE t.business_task_id = ${sqlLiteral(externalBusinessTaskId)} AND io.outcome = 'ACCEPTED'`,
    ),
    'все операции приняты',
  ).toBe(8)
  expect(
    await queryCount(
      'emulator-db',
      `execution e JOIN external_task t ON t.id = e.task_id
       WHERE t.business_task_id = ${sqlLiteral(externalBusinessTaskId)}`,
    ),
    'ровно одно бизнес-исполнение',
  ).toBe(1)
  expect(
    await queryScalar(
      'emulator-db',
      `SELECT e.outcome FROM execution e JOIN external_task t ON t.id = e.task_id
       WHERE t.business_task_id = ${sqlLiteral(externalBusinessTaskId)}`,
    ),
    'исполнение успешно',
  ).toBe('SUCCESS')
  expect(
    await queryCount(
      'emulator-db',
      `result r JOIN external_task t ON t.id = r.task_id
       WHERE t.business_task_id = ${sqlLiteral(externalBusinessTaskId)}`,
    ),
    'один первичный результат',
  ).toBe(1)
  expect(
    await queryScalar(
      'emulator-db',
      `SELECT r.source || ' ' || r.outcome || ' ' || r.delivery_mode
       FROM result r JOIN external_task t ON t.id = r.task_id
       WHERE t.business_task_id = ${sqlLiteral(externalBusinessTaskId)}`,
    ),
    'результат первичный, успешный и предназначен для автоматической доставки',
  ).toBe('EXECUTION SUCCESS AUTOMATIC')
  expect(
    await queryScalar(
      'emulator-db',
      `SELECT r.delivery_status
       FROM result r JOIN external_task t ON t.id = r.task_id
       WHERE t.business_task_id = ${sqlLiteral(externalBusinessTaskId)}`,
    ),
    'callback может законно завершиться до проверки сохранённого результата',
  ).toMatch(/^(PENDING|DELIVERED)$/)
  expect(
    await queryScalar(
      'emulator-db',
      `SELECT r.payload ->> 'processed'
       FROM result r JOIN external_task t ON t.id = r.task_id
       WHERE t.business_task_id = ${sqlLiteral(externalBusinessTaskId)}`,
    ),
    'сохранённое содержимое результата',
  ).toBe('true')
})

test('12. Неверный сервисный токен отклоняется 401 без записей во внешних журналах', async () => {
  const probeBusinessTaskId = randomUUID()
  const result = await withExtraHeaders(
    EMULATOR_URL,
    { 'X-Service-Token': `wrong-${RUN}`, Accept: 'application/json' },
    (ctx) =>
      sendJson(ctx, 'POST', '/external-api/tasks', {
        data: {
          businessTaskId: probeBusinessTaskId,
          operationId: randomUUID(),
          title: `${FRAGMENT} неверный токен`,
          description: 'запись не должна появиться',
        },
      }),
  )
  expectApiError(result, 401, 'UNAUTHORIZED')
  expect(
    await queryCount(
      'emulator-db',
      `incoming_operation io JOIN external_task t ON t.id = io.task_id
       WHERE t.business_task_id = ${sqlLiteral(probeBusinessTaskId)}`,
    ),
    'операция с неверным токеном не записана',
  ).toBe(0)
  expect(
    await queryCount(
      'emulator-db',
      `external_task WHERE business_task_id = ${sqlLiteral(probeBusinessTaskId)}`,
    ),
    'задание с неверным токеном не записано',
  ).toBe(0)
})

// ---------------------------------------------------------------------------
// 13. Независимые счётчики и read-only журналы владельца
// ---------------------------------------------------------------------------

test('13. Сводка владельца согласована с COUNT; read-пути неизменяемы (П15.2–4)', async () => {
  const owner = await loginOwnerContext()
  try {
    // Счётчики сводки равны независимым COUNT обеих БД.
    const state = await getJson<EmulatorStateView>(owner, '/management/api/state')
    expect(state.activeScenario, 'активный пресет').toBe(
      await queryScalar('emulator-db', 'SELECT active_preset FROM scenario_state WHERE id = 1'),
    )
    expect(state.tasksReceived, 'принято заданий = COUNT(external_task)').toBe(
      await queryCount('emulator-db', 'external_task'),
    )
    expect(state.operationsReceived, 'получено операций = COUNT(incoming_operation)').toBe(
      await queryCount('emulator-db', 'incoming_operation'),
    )
    expect(state.executionsCompleted, 'исполнено = COUNT(execution)').toBe(
      await queryCount('emulator-db', 'execution'),
    )
    expect(state.resultsPendingDelivery, 'ожидают доставки = COUNT(result) без доставленных').toBe(
      await queryCount('emulator-db', "result WHERE delivery_status <> 'DELIVERED'"),
    )

    // Реестр внешних заданий по businessTaskId — одна запись, 8 операций, 1 исполнение.
    const tasks = await getJson<Paged<ExternalTaskSummary>>(
      owner,
      `/management/api/tasks?query=${externalBusinessTaskId}&size=100`,
    )
    expect(tasks.totalElements, 'поиск по businessTaskId').toBe(1)
    expect(tasks.content[0].businessTaskId).toBe(externalBusinessTaskId)
    expect(tasks.content[0].title).toBe(externalTitle)
    expect(tasks.content[0].operationsTotal, 'счётчик операций у задания').toBe(8)
    expect(tasks.content[0].executionsTotal, 'не более одного исполнения').toBe(1)

    const detail = await getJson<ExternalTaskDetail>(
      owner,
      `/management/api/tasks/${externalBusinessTaskId}`,
    )
    expect(detail.description).toBe(externalDescription)
    expect(detail.operationsTotal).toBe(8)
    expect(detail.executionsTotal).toBe(1)
    expect(detail.execution?.outcome, 'факт исполнения у карточки').toBe('SUCCESS')
    expect(typeof detail.execution?.occurredAt).toBe('string')

    const operations = await getJson<Paged<ExternalOperationEntry>>(
      owner,
      `/management/api/operations?businessTaskId=${externalBusinessTaskId}&size=100`,
    )
    expect(operations.totalElements, 'восемь операций одного задания').toBe(8)
    const operationIds = new Set(operations.content.map((entry) => entry.operationId))
    expect(operationIds.size, 'каждая операция имеет свой operationId').toBe(8)
    for (const entry of operations.content) {
      expect(entry.businessTaskId).toBe(externalBusinessTaskId)
      expect(entry.outcome).toBe('ACCEPTED')
    }

    const executions = await getJson<Paged<ExecutionEntry>>(
      owner,
      `/management/api/executions?businessTaskId=${externalBusinessTaskId}`,
    )
    expect(executions.totalElements, 'несколько операций → одно исполнение').toBe(1)
    expect(executions.content[0].businessTaskId).toBe(externalBusinessTaskId)
    expect(executions.content[0].outcome).toBe('SUCCESS')

    // Read API неизменяем: изменяющие методы → 405, снапшоты и COUNT не двигаются.
    const stateSnapshot = JSON.stringify(await getJson(owner, '/management/api/state'))
    const journalTables = 'external_task, incoming_operation, execution, result'
    const countsBefore = (
      await Promise.all(
        journalTables.split(', ').map((table) => queryCount('emulator-db', table)),
      )
    ).join(',')

    const readPaths = [
      '/management/api/state',
      '/management/api/tasks',
      `/management/api/tasks/${externalBusinessTaskId}`,
      '/management/api/operations',
      '/management/api/executions',
    ]
    for (const path of readPaths) {
      for (const method of ['POST', 'PUT', 'PATCH', 'DELETE'] as const) {
        const response = await owner.fetch(path, { method })
        expect(response.status(), `${method} ${path} запрещён`).toBe(405)
        await response.dispose()
      }
    }

    expect(JSON.stringify(await getJson(owner, '/management/api/state'))).toBe(stateSnapshot)
    const countsAfter = (
      await Promise.all(
        journalTables.split(', ').map((table) => queryCount('emulator-db', table)),
      )
    ).join(',')
    expect(countsAfter, 'журналы и счётчики не изменены').toBe(countsBefore)
  } finally {
    await owner.dispose()
  }
})
