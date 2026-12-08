import type { vi } from 'vitest'
import { jsonResponse } from '../fetch-mock'
import type { FetchRoute } from '../auth-helpers'

export const OPERATOR = { login: 'operator', displayName: 'Демо Оператор', role: 'OPERATOR' as const }
export const MANAGER = { login: 'manager', displayName: 'Демо Руководитель', role: 'MANAGER' as const }

export const TASK_ID_1 = '11111111-2222-4333-8444-555555555551'
export const TASK_ID_2 = '11111111-2222-4333-8444-555555555552'
export const OPERATION_ID_1 = '22222222-2222-4333-8444-555555555551'
export const OPERATION_ID_2 = '22222222-2222-4333-8444-555555555552'
export const RESULT_ID_1 = '33333333-2222-4333-8444-555555555551'
export const RESULT_ID_2 = '33333333-2222-4333-8444-555555555552'
export const CORRELATION_ID_1 = '44444444-2222-4333-8444-555555555551'

export function externalServiceState(overrides: Record<string, unknown> = {}) {
  return {
    activeScenario: 'NORMAL',
    tasksReceived: 12,
    operationsReceived: 30,
    executionsCompleted: 10,
    resultsPendingDelivery: 2,
    ...overrides,
  }
}

export function externalTaskListItem(overrides: Record<string, unknown> = {}) {
  return {
    businessTaskId: TASK_ID_1,
    title: 'Выгрузка реестра контрагентов',
    createdAt: '2026-12-08T10:00:00Z',
    status: 'EXECUTION_SUCCEEDED',
    operationsTotal: 3,
    executionsTotal: 1,
    ...overrides,
  }
}

export function externalTaskPage(overrides: Record<string, unknown> = {}) {
  return {
    content: [externalTaskListItem()],
    page: 0,
    size: 20,
    totalElements: 1,
    totalPages: 1,
    ...overrides,
  }
}

export function externalTaskDetails(overrides: Record<string, unknown> = {}) {
  return {
    ...externalTaskListItem(),
    description: 'Ежедневная выгрузка реестра контрагентов во внешнюю систему',
    execution: {
      executionId: 41,
      outcome: 'SUCCESS',
      occurredAt: '2026-12-08T10:01:00Z',
    },
    ...overrides,
  }
}

export function externalOperation(overrides: Record<string, unknown> = {}) {
  return {
    operationId: OPERATION_ID_1,
    businessTaskId: TASK_ID_1,
    receivedAt: '2026-12-08T10:00:05Z',
    correlationId: CORRELATION_ID_1,
    outcome: 'ACCEPTED',
    rejectionReason: null,
    ...overrides,
  }
}

export function externalOperationPage(overrides: Record<string, unknown> = {}) {
  return {
    content: [externalOperation()],
    page: 0,
    size: 20,
    totalElements: 1,
    totalPages: 1,
    ...overrides,
  }
}

export function externalExecution(overrides: Record<string, unknown> = {}) {
  return {
    executionId: 41,
    businessTaskId: TASK_ID_1,
    outcome: 'SUCCESS',
    occurredAt: '2026-12-08T10:01:00Z',
    ...overrides,
  }
}

export function externalExecutionPage(overrides: Record<string, unknown> = {}) {
  return {
    content: [externalExecution()],
    page: 0,
    size: 20,
    totalElements: 1,
    totalPages: 1,
    ...overrides,
  }
}

export function externalResultEntry(overrides: Record<string, unknown> = {}) {
  return {
    sequence: 7,
    resultId: RESULT_ID_1,
    businessTaskId: TASK_ID_1,
    operationId: OPERATION_ID_1,
    outcome: 'SUCCESS',
    source: 'EXECUTION',
    occurredAt: '2026-12-08T10:01:00Z',
    delivery: {
      status: 'DELIVERED',
      attempts: 1,
      lastAttemptAt: '2026-12-08T10:01:05Z',
      deliveredAt: '2026-12-08T10:01:05Z',
    },
    ...overrides,
  }
}

export function externalResultsPage(overrides: Record<string, unknown> = {}) {
  return {
    content: [externalResultEntry()],
    page: 0,
    size: 20,
    totalElements: 1,
    totalPages: 1,
    ...overrides,
  }
}

export function externalAuditEntry(overrides: Record<string, unknown> = {}) {
  return {
    auditId: 15,
    occurredAt: '2026-12-08T10:02:00Z',
    actor: 'owner',
    actorKind: 'USER',
    action: 'SCENARIO_CHANGED',
    scenario: 'DELAYED_RESULT_10S',
    resultIds: [],
    ...overrides,
  }
}

export function externalAuditPage(overrides: Record<string, unknown> = {}) {
  return {
    content: [externalAuditEntry()],
    page: 0,
    size: 20,
    totalElements: 1,
    totalPages: 1,
    ...overrides,
  }
}

/** Контрактная 502 EXTERNAL_READ_ERROR с временем последнего успешного чтения (или null). */
export function externalReadError(
  message = 'Эмулятор недоступен: превышено время ожидания ответа',
  lastSuccessfulReadAt: string | null = '2026-12-08T09:55:00Z',
  path = '/api/external-service/state',
) {
  return jsonResponse(
    {
      timestamp: '2026-12-08T10:00:00Z',
      status: 502,
      code: 'EXTERNAL_READ_ERROR',
      message,
      path,
      lastSuccessfulReadAt,
    },
    502,
  )
}

/** Прочая серверная ошибка чтения (не 502): показывается общим блоком ошибки. */
export function externalServerError(message = 'Внутренняя ошибка сервера', path = '/api/external-service/state') {
  return jsonResponse(
    {
      timestamp: '2026-12-08T10:00:00Z',
      status: 500,
      code: 'INTERNAL_ERROR',
      message,
      path,
    },
    500,
  )
}

function getWithQuery(path: string): (url: string, init?: RequestInit) => boolean {
  return (url, init) => (init?.method ?? 'GET') === 'GET' && url.startsWith(`${path}?`)
}

function getExact(path: string): (url: string, init?: RequestInit) => boolean {
  return (url, init) => (init?.method ?? 'GET') === 'GET' && url === path
}

export function externalStateRoute(
  respond: (url: string, init?: RequestInit) => Response | Promise<Response> = () =>
    jsonResponse(externalServiceState()),
): FetchRoute {
  return { match: getExact('/api/external-service/state'), respond }
}

export function externalTaskListRoute(
  respond: (url: string, init?: RequestInit) => Response | Promise<Response> = () =>
    jsonResponse(externalTaskPage()),
): FetchRoute {
  return { match: getWithQuery('/api/external-service/tasks'), respond }
}

export function externalTaskDetailsRoute(
  businessTaskId: string,
  respond: (url: string, init?: RequestInit) => Response | Promise<Response> = () =>
    jsonResponse(externalTaskDetails()),
): FetchRoute {
  return { match: getExact(`/api/external-service/tasks/${businessTaskId}`), respond }
}

export function externalOperationsRoute(
  respond: (url: string, init?: RequestInit) => Response | Promise<Response> = () =>
    jsonResponse(externalOperationPage()),
): FetchRoute {
  return { match: getWithQuery('/api/external-service/operations'), respond }
}

export function externalExecutionsRoute(
  respond: (url: string, init?: RequestInit) => Response | Promise<Response> = () =>
    jsonResponse(externalExecutionPage()),
): FetchRoute {
  return { match: getWithQuery('/api/external-service/executions'), respond }
}

export function externalResultsRoute(
  respond: (url: string, init?: RequestInit) => Response | Promise<Response> = () =>
    jsonResponse(externalResultsPage()),
): FetchRoute {
  return { match: getWithQuery('/api/external-service/results'), respond }
}

export function externalAuditRoute(
  respond: (url: string, init?: RequestInit) => Response | Promise<Response> = () =>
    jsonResponse(externalAuditPage()),
): FetchRoute {
  return { match: getWithQuery('/api/external-service/audit'), respond }
}

/** Все запросы к read-only прокси внешнего сервиса. */
export function externalRequestUrls(fetchMock: ReturnType<typeof vi.fn>): string[] {
  return fetchMock.mock.calls
    .map((call) => String(call[0]))
    .filter((url) => url.startsWith('/api/external-service'))
}

/** Запросы журнала с query-строкой (списки и журналы, без карточки и state). */
export function externalJournalUrls(
  fetchMock: ReturnType<typeof vi.fn>,
  path: string,
): string[] {
  return externalRequestUrls(fetchMock).filter((url) => url.startsWith(`${path}?`))
}

/** Изменяющие запросы к прокси: их не должно быть ни на одном экране. */
export function externalMutationRequests(fetchMock: ReturnType<typeof vi.fn>): string[] {
  return fetchMock.mock.calls
    .filter((call) => {
      const init = call[1] as RequestInit | undefined
      return (init?.method ?? 'GET') !== 'GET' && String(call[0]).startsWith('/api/external-service')
    })
    .map((call) => `${(call[1] as RequestInit).method} ${String(call[0])}`)
}

export function searchParamOf(url: string, name: string): string | null {
  return new URL(url, 'http://localhost').searchParams.get(name)
}
