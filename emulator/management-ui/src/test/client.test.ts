import { describe, expect, it, vi } from 'vitest'
import {
  MANAGEMENT_API_PREFIX,
  ManagementApiError,
  ManagementNetworkError,
  managementApi,
  managementUrl,
} from '../api/client'

function jsonResponse(body: unknown, status = 200): Response {
  return new Response(JSON.stringify(body), {
    status,
    headers: { 'Content-Type': 'application/json' },
  })
}

function stubFetch(impl: (input: RequestInfo | URL, init?: RequestInit) => Promise<Response>) {
  const fetchMock = vi.fn(impl)
  vi.stubGlobal('fetch', fetchMock)
  return fetchMock
}

function requestedUrls(fetchMock: ReturnType<typeof vi.fn>): string[] {
  return fetchMock.mock.calls.map((call) => String(call[0]))
}

const TASK_ID = '11111111-2222-3333-4444-555555555555'
const EMPTY_PAGE = { content: [], page: 0, size: 20, totalElements: 0, totalPages: 0 }

describe('managementUrl', () => {
  it('всегда ставит префикс /management/api/ независимо от ведущих слэшей', () => {
    expect(managementUrl('state')).toBe('/management/api/state')
    expect(managementUrl('/state')).toBe('/management/api/state')
    expect(managementUrl('//state')).toBe('/management/api/state')
  })

  it('не позволяет уйти за пределы управляющего префикса', () => {
    const url = managementUrl('/tasks')
    expect(url.startsWith(`${MANAGEMENT_API_PREFIX}/`)).toBe(true)
    expect(url.startsWith('/api/')).toBe(false)
  })

  it('сериализует параметры: пропускает null/undefined, сохраняет 0', () => {
    const url = managementUrl('/tasks', {
      page: 0,
      size: 20,
      query: 'a b',
      status: undefined,
      outcome: null,
    })
    expect(url).toBe('/management/api/tasks?page=0&size=20&query=a+b')
  })
})

describe('клиент управляющего API', () => {
  it('getState читает /management/api/state и возвращает тело ответа', async () => {
    const fetchMock = stubFetch(async () =>
      jsonResponse({
        activeScenario: 'NORMAL',
        tasksReceived: 3,
        operationsReceived: 4,
        executionsCompleted: 2,
        resultsPendingDelivery: 1,
      }),
    )

    const state = await managementApi.getState()

    expect(state.activeScenario).toBe('NORMAL')
    expect(state.tasksReceived).toBe(3)
    expect(requestedUrls(fetchMock)).toEqual(['/management/api/state'])
  })

  it.each<[string, (api: typeof managementApi) => Promise<unknown>, string]>([
    ['listTasks', (api) => api.listTasks({ page: 1, size: 20 }), '/management/api/tasks?page=1&size=20'],
    ['listTasks без параметров', (api) => api.listTasks(), '/management/api/tasks'],
    ['getTask', (api) => api.getTask(TASK_ID), `/management/api/tasks/${TASK_ID}`],
    [
      'listOperations с фильтрами',
      (api) => api.listOperations({ businessTaskId: TASK_ID, outcome: 'ACCEPTED' }),
      `/management/api/operations?businessTaskId=${TASK_ID}&outcome=ACCEPTED`,
    ],
    [
      'listExecutions с фильтром',
      (api) => api.listExecutions({ outcome: 'SUCCESS' }),
      '/management/api/executions?outcome=SUCCESS',
    ],
    [
      'listResults с фильтрами',
      (api) => api.listResults({ source: 'CORRECTED', deliveryStatus: 'PENDING' }),
      '/management/api/results?source=CORRECTED&deliveryStatus=PENDING',
    ],
    [
      'listAudit с фильтром',
      (api) => api.listAudit({ action: 'SCENARIO_CHANGED' }),
      '/management/api/audit?action=SCENARIO_CHANGED',
    ],
    [
      'listAudit с фильтром, сортировкой и пагинацией',
      (api) => api.listAudit({ action: 'RESULT_DELIVERED', page: 2, size: 10, sort: 'auditId,asc' }),
      '/management/api/audit?action=RESULT_DELIVERED&page=2&size=10&sort=auditId%2Casc',
    ],
  ])('%s обращается к %s', async (_name, invoke, expectedUrl) => {
    const fetchMock = stubFetch(async () => jsonResponse(EMPTY_PAGE))

    await invoke(managementApi)

    expect(requestedUrls(fetchMock)).toEqual([expectedUrl])
  })

  it('кодирует параметр пути карточки задания', async () => {
    const fetchMock = stubFetch(async () => jsonResponse(EMPTY_PAGE))

    await managementApi.getTask('id with spaces/..')

    expect(requestedUrls(fetchMock)).toEqual(['/management/api/tasks/id%20with%20spaces%2F..'])
  })

  it('ни при каких вызовах не обращается к /api/ основного приложения', async () => {
    const fetchMock = stubFetch(async () => jsonResponse(EMPTY_PAGE))

    await managementApi.getMe()
    await managementApi.login({ login: 'owner', password: 'owner-password' })
    await managementApi.logout()
    await managementApi.getState()
    await managementApi.listTasks()
    await managementApi.getTask(TASK_ID)
    await managementApi.listOperations()
    await managementApi.listExecutions()
    await managementApi.listResults()
    await managementApi.listAudit()

    const urls = requestedUrls(fetchMock)
    expect(urls).toHaveLength(10)
    for (const url of urls) {
      expect(url.startsWith(`${MANAGEMENT_API_PREFIX}/`)).toBe(true)
      expect(url.startsWith('/api/')).toBe(false)
    }
  })

  it('сетевой сбой превращается в ManagementNetworkError', async () => {
    stubFetch(async () => {
      throw new TypeError('fetch failed')
    })

    const error = await managementApi.getState().then(
      () => null,
      (caught: unknown) => caught,
    )

    expect(error).toBeInstanceOf(ManagementNetworkError)
    expect((error as Error).message).toContain('Сетевой сбой')
  })

  it('разбирает ErrorResponse со стабильным кодом и полями', async () => {
    stubFetch(async () =>
      jsonResponse(
        {
          timestamp: '2026-12-07T00:00:00Z',
          status: 400,
          code: 'VALIDATION_ERROR',
          message: 'Тело запроса не соответствует схеме',
          path: '/management/api/state',
          fieldErrors: [{ field: 'page', message: 'должно быть >= 0' }],
        },
        400,
      ),
    )

    const error = await managementApi.getState().catch((caught: unknown) => caught)

    expect(error).toBeInstanceOf(ManagementApiError)
    const apiError = error as ManagementApiError
    expect(apiError.status).toBe(400)
    expect(apiError.code).toBe('VALIDATION_ERROR')
    expect(apiError.message).toContain('не соответствует схеме')
    expect(apiError.path).toBe('/management/api/state')
    expect(apiError.fieldErrors).toEqual([{ field: 'page', message: 'должно быть >= 0' }])
  })

  it('не-JSON тело ошибки не приводит к падению парсера', async () => {
    stubFetch(
      async () =>
        new Response('<html>Bad Gateway</html>', {
          status: 502,
          headers: { 'Content-Type': 'text/html' },
        }),
    )

    const error = await managementApi.getState().catch((caught: unknown) => caught)

    expect(error).toBeInstanceOf(ManagementApiError)
    expect((error as ManagementApiError).status).toBe(502)
    expect((error as ManagementApiError).code).toBe('UNKNOWN')
  })

  it('ответ 204 возвращает undefined без чтения тела', async () => {
    stubFetch(async () => new Response(null, { status: 204 }))

    await expect(managementApi.getState()).resolves.toBeUndefined()
  })
})

describe('аутентификация владельца', () => {
  it('getMe читает GET /management/api/me', async () => {
    const fetchMock = stubFetch(async () => jsonResponse({ login: 'owner' }))

    const owner = await managementApi.getMe()

    expect(owner.login).toBe('owner')
    expect(requestedUrls(fetchMock)).toEqual(['/management/api/me'])
    expect((fetchMock.mock.calls[0][1] as RequestInit | undefined)?.method ?? 'GET').toBe('GET')
  })

  it('login отправляет JSON в POST /management/api/auth/login с same-origin credentials', async () => {
    const fetchMock = stubFetch(async () => jsonResponse({ login: 'owner' }))

    const owner = await managementApi.login({ login: 'owner', password: 'owner-password' })

    expect(owner.login).toBe('owner')
    expect(requestedUrls(fetchMock)).toEqual(['/management/api/auth/login'])
    const init = fetchMock.mock.calls[0][1] as RequestInit
    expect(init.method).toBe('POST')
    expect(init.credentials).toBe('same-origin')
    expect(init.headers).toMatchObject({ 'Content-Type': 'application/json' })
    expect(JSON.parse(String(init.body))).toEqual({ login: 'owner', password: 'owner-password' })
  })

  it('logout выполняет POST /management/api/auth/logout и принимает 204', async () => {
    const fetchMock = stubFetch(async () => new Response(null, { status: 204 }))

    await expect(managementApi.logout()).resolves.toBeUndefined()

    expect(requestedUrls(fetchMock)).toEqual(['/management/api/auth/logout'])
    const init = fetchMock.mock.calls[0][1] as RequestInit
    expect(init.method).toBe('POST')
    expect(init.credentials).toBe('same-origin')
    expect(init.body).toBeUndefined()
  })

  it('неверные данные входа дают ManagementApiError со статусом 401', async () => {
    stubFetch(async () =>
      jsonResponse(
        {
          timestamp: '2026-12-08T00:00:00Z',
          status: 401,
          code: 'BAD_CREDENTIALS',
          message: 'Неверный логин или пароль владельца',
          path: '/management/api/auth/login',
        },
        401,
      ),
    )

    const error = await managementApi
      .login({ login: 'owner', password: 'wrong-password' })
      .catch((caught: unknown) => caught)

    expect(error).toBeInstanceOf(ManagementApiError)
    expect((error as ManagementApiError).status).toBe(401)
    expect((error as ManagementApiError).code).toBe('BAD_CREDENTIALS')
  })
})
