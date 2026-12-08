import { vi } from 'vitest'
import { jsonResponse } from '../fetch-mock'
import type { FetchRoute } from '../auth-helpers'

export const OPERATOR = { login: 'operator', displayName: 'Демо Оператор', role: 'OPERATOR' as const }

export const TASK_ID_1 = '11111111-2222-4333-8444-555555555551'
export const TASK_ID_2 = '11111111-2222-4333-8444-555555555552'

export const OPERATION_ID_1 = '22222222-2222-4333-8444-555555555551'
export const OPERATION_ID_2 = '22222222-2222-4333-8444-555555555552'
export const RESULT_ID_1 = '33333333-2222-4333-8444-555555555551'
export const RESULT_ID_2 = '33333333-2222-4333-8444-555555555552'

export function operatorTaskListItem(overrides: Record<string, unknown> = {}) {
  return {
    businessTaskId: TASK_ID_1,
    title: 'Выгрузка реестра',
    createdAt: '2026-12-08T10:00:00Z',
    initiatorLogin: 'initiator',
    exchangeState: 'PENDING_SEND',
    actualOutcome: 'NOT_CONFIRMED',
    errorClass: undefined,
    attemptCount: 0,
    nextAttemptAt: null,
    manuallyClosed: false,
    ...overrides,
  }
}

export function operatorTaskPage(overrides: Record<string, unknown> = {}) {
  return {
    content: [operatorTaskListItem()],
    page: 0,
    size: 20,
    totalElements: 1,
    totalPages: 1,
    ...overrides,
  }
}

export function operatorTaskDetails(overrides: Record<string, unknown> = {}) {
  return {
    businessTaskId: TASK_ID_1,
    title: 'Выгрузка реестра',
    description: 'Сформировать выгрузку за месяц',
    initiatorLogin: 'initiator',
    createdAt: '2026-12-08T10:00:00Z',
    correctedFromTaskId: null,
    exchangeState: 'PENDING_SEND',
    actualOutcome: 'NOT_CONFIRMED',
    lastErrorClass: undefined,
    lastErrorMessage: null,
    attemptCount: 0,
    nextAttemptAt: null,
    acceptConfirmed: false,
    acceptConfirmedAt: null,
    manuallyClosed: null,
    ...overrides,
  }
}

export function deliveryOperation(overrides: Record<string, unknown> = {}) {
  return {
    operationId: OPERATION_ID_1,
    businessTaskId: TASK_ID_1,
    startedAt: '2026-12-08T10:00:10Z',
    finishedAt: '2026-12-08T10:00:11Z',
    durationMs: 850,
    outcome: 'ACCEPTED',
    requestPayload: { title: 'Выгрузка реестра', description: 'Сформировать выгрузку за месяц' },
    responsePayload: { status: 'accepted' },
    errorMessage: null,
    correlationId: '44444444-2222-4333-8444-555555555551',
    ...overrides,
  }
}

export function deliveryOperationPage(overrides: Record<string, unknown> = {}) {
  return {
    content: [deliveryOperation()],
    page: 0,
    size: 20,
    totalElements: 1,
    totalPages: 1,
    ...overrides,
  }
}

export function inboundResult(overrides: Record<string, unknown> = {}) {
  return {
    resultId: RESULT_ID_1,
    businessTaskId: TASK_ID_1,
    operationId: OPERATION_ID_1,
    outcome: 'SUCCESS',
    payload: { total: 42 },
    occurredAt: '2026-12-08T10:01:00Z',
    receivedAt: '2026-12-08T10:01:05Z',
    receiveSeq: 1,
    channel: 'CALLBACK',
    ...overrides,
  }
}

export function inboundResultPage(overrides: Record<string, unknown> = {}) {
  return {
    content: [inboundResult()],
    page: 0,
    size: 20,
    totalElements: 1,
    totalPages: 1,
    ...overrides,
  }
}

export function operatorServerError(message = 'Внутренняя ошибка сервера', path = '/api/operator/tasks') {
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

function getPathWithQuery(path: string): (url: string, init?: RequestInit) => boolean {
  return (url, init) => (init?.method ?? 'GET') === 'GET' && url.startsWith(`${path}?`)
}

function getPath(path: string): (url: string, init?: RequestInit) => boolean {
  return (url, init) => (init?.method ?? 'GET') === 'GET' && url === path
}

/** GET /api/operator/tasks со свободным обработчиком ответа. */
export function operatorTaskListRoute(
  respond: (url: string, init?: RequestInit) => Response | Promise<Response> = () =>
    jsonResponse(operatorTaskPage()),
): FetchRoute {
  return { match: getPathWithQuery('/api/operator/tasks'), respond }
}

/** GET /api/operator/tasks/{id} со свободным обработчиком ответа. */
export function operatorTaskDetailsRoute(
  id: string,
  respond: (url: string, init?: RequestInit) => Response | Promise<Response> = () =>
    jsonResponse(operatorTaskDetails()),
): FetchRoute {
  return { match: getPath(`/api/operator/tasks/${id}`), respond }
}

/** GET /api/operator/tasks/{id}/operations со свободным обработчиком ответа. */
export function operatorTaskOperationsRoute(
  id: string,
  respond: (url: string, init?: RequestInit) => Response | Promise<Response> = () =>
    jsonResponse(deliveryOperationPage()),
): FetchRoute {
  return { match: getPathWithQuery(`/api/operator/tasks/${id}/operations`), respond }
}

/** GET /api/operator/tasks/{id}/results со свободным обработчиком ответа. */
export function operatorTaskResultsRoute(
  id: string,
  respond: (url: string, init?: RequestInit) => Response | Promise<Response> = () =>
    jsonResponse(inboundResultPage()),
): FetchRoute {
  return { match: getPathWithQuery(`/api/operator/tasks/${id}/results`), respond }
}

/** Все GET-запросы технического реестра оператора. */
export function operatorRequestUrls(fetchMock: ReturnType<typeof vi.fn>): string[] {
  return fetchMock.mock.calls
    .map((call) => String(call[0]))
    .filter((url) => url.startsWith('/api/operator/tasks'))
}

export function searchParamOf(url: string, name: string): string | null {
  return new URL(url, 'http://localhost').searchParams.get(name)
}
