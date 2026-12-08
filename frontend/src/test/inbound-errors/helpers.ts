import { vi } from 'vitest'
import { jsonResponse } from '../fetch-mock'
import { methodUrl, type FetchRoute } from '../auth-helpers'

export const OPERATOR = { login: 'operator', displayName: 'Демо Оператор', role: 'OPERATOR' as const }
export const MANAGER = { login: 'manager', displayName: 'Демо Руководитель', role: 'MANAGER' as const }

export const ERROR_ID_1 = '55555555-2222-4333-8444-555555555551'
export const ERROR_ID_2 = '55555555-2222-4333-8444-555555555552'
export const TASK_ID_1 = '11111111-2222-4333-8444-555555555551'
export const TASK_ID_2 = '11111111-2222-4333-8444-555555555552'
export const OPERATION_ID_1 = '22222222-2222-4333-8444-555555555551'
export const RESULT_ID_1 = '33333333-2222-4333-8444-555555555551'

export function inboundErrorListItem(overrides: Record<string, unknown> = {}) {
  return {
    id: ERROR_ID_1,
    receivedAt: '2026-12-08T10:00:00Z',
    status: 'OPEN',
    errorClass: 'MALFORMED_PAYLOAD',
    businessTaskId: TASK_ID_1,
    operationId: OPERATION_ID_1,
    resultId: null,
    message: 'Сообщение не прошло валидацию схемы результата',
    reprocessable: true,
    ...overrides,
  }
}

export function inboundErrorPage(overrides: Record<string, unknown> = {}) {
  return {
    content: [inboundErrorListItem()],
    page: 0,
    size: 20,
    totalElements: 1,
    totalPages: 1,
    ...overrides,
  }
}

export function inboundErrorDetails(overrides: Record<string, unknown> = {}) {
  return {
    ...inboundErrorListItem(),
    sanitizedPayload: {
      businessTaskId: TASK_ID_1,
      operationId: OPERATION_ID_1,
      outcome: 'SUCCESS',
    },
    diagnostics: 'Поле payload.resultId отсутствует или имеет неверный тип',
    linkedBusinessTaskId: null,
    processingHistory: [
      {
        at: '2026-12-08T10:00:00Z',
        actor: 'SYSTEM',
        action: 'RECEIVED',
        message: 'Сообщение сохранено как входящая ошибка',
        reason: null,
      },
    ],
    ...overrides,
  }
}

export function inboundErrorServerError(message = 'Внутренняя ошибка сервера', path = '/api/operator/inbound-errors') {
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

/** Контрактная ошибка действия оператора (400/401/403/404/409/5xx). */
export function inboundErrorActionError(status: number, code: string, message: string, path: string) {
  return jsonResponse(
    {
      timestamp: '2026-12-08T10:00:00Z',
      status,
      code,
      message,
      path,
    },
    status,
  )
}

function getPathWithQuery(path: string): (url: string, init?: RequestInit) => boolean {
  return (url, init) => (init?.method ?? 'GET') === 'GET' && url.startsWith(`${path}?`)
}

function getPath(path: string): (url: string, init?: RequestInit) => boolean {
  return (url, init) => (init?.method ?? 'GET') === 'GET' && url === path
}

/** GET /api/operator/inbound-errors со свободным обработчиком ответа. */
export function inboundErrorListRoute(
  respond: (url: string, init?: RequestInit) => Response | Promise<Response> = () =>
    jsonResponse(inboundErrorPage()),
): FetchRoute {
  return { match: getPathWithQuery('/api/operator/inbound-errors'), respond }
}

/** GET /api/operator/inbound-errors/{id} со свободным обработчиком ответа. */
export function inboundErrorDetailsRoute(
  id: string,
  respond: (url: string, init?: RequestInit) => Response | Promise<Response> = () =>
    jsonResponse(inboundErrorDetails()),
): FetchRoute {
  return { match: getPath(`/api/operator/inbound-errors/${id}`), respond }
}

/** POST /api/operator/inbound-errors/{id}/reprocess со свободным обработчиком ответа. */
export function inboundErrorReprocessRoute(
  id: string,
  respond: (url: string, init?: RequestInit) => Response | Promise<Response> = () =>
    jsonResponse(inboundErrorDetails({ status: 'RESOLVED', linkedBusinessTaskId: TASK_ID_1 })),
): FetchRoute {
  return { match: methodUrl('POST', `/api/operator/inbound-errors/${id}/reprocess`), respond }
}

/** POST /api/operator/inbound-errors/{id}/resolve со свободным обработчиком ответа. */
export function inboundErrorResolveRoute(
  id: string,
  respond: (url: string, init?: RequestInit) => Response | Promise<Response> = () =>
    jsonResponse(inboundErrorDetails({ status: 'RESOLVED' })),
): FetchRoute {
  return { match: methodUrl('POST', `/api/operator/inbound-errors/${id}/resolve`), respond }
}

export interface InboundErrorActionRequest {
  key: string | null
  body: Record<string, unknown> | null
}

/** Заголовки Idempotency-Key и тела POST-запросов действия (reprocess|resolve). */
export function inboundErrorActionRequests(
  fetchMock: ReturnType<typeof vi.fn>,
  action: 'reprocess' | 'resolve',
): InboundErrorActionRequest[] {
  return fetchMock.mock.calls
    .filter((call) => {
      const init = call[1] as RequestInit | undefined
      return (init?.method ?? 'GET') === 'POST' && String(call[0]).endsWith(`/${action}`)
    })
    .map((call) => {
      const init = call[1] as RequestInit
      const headers = init.headers as Record<string, string>
      return {
        key: headers['Idempotency-Key'] ?? null,
        body: init.body ? (JSON.parse(String(init.body)) as Record<string, unknown>) : null,
      }
    })
}

/** Все POST-запросы к API входящих ошибок (изменяющие действия). */
export function inboundErrorMutationRequests(fetchMock: ReturnType<typeof vi.fn>): string[] {
  return fetchMock.mock.calls
    .filter((call) => {
      const init = call[1] as RequestInit | undefined
      return (init?.method ?? 'GET') !== 'GET' && String(call[0]).startsWith('/api/operator/inbound-errors')
    })
    .map((call) => String(call[0]))
}

/** Все GET-запросы реестра и карточек входящих ошибок. */
export function inboundErrorRequestUrls(fetchMock: ReturnType<typeof vi.fn>): string[] {
  return fetchMock.mock.calls
    .map((call) => String(call[0]))
    .filter((url) => url.startsWith('/api/operator/inbound-errors'))
}

/** Детерминированная последовательность UUID для ключей идемпотентности. */
export function stubRandomUUID(values: string[]) {
  let index = 0
  vi.stubGlobal('crypto', {
    randomUUID: vi.fn(() => {
      const value = values[index] ?? values[values.length - 1] ?? '00000000-0000-4000-8000-000000000000'
      index += 1
      return value
    }),
  })
}

export function searchParamOf(url: string, name: string): string | null {
  return new URL(url, 'http://localhost').searchParams.get(name)
}
