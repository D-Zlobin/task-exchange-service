import { vi } from 'vitest'
import { jsonResponse } from '../fetch-mock'
import { methodUrl, type FetchRoute } from '../auth-helpers'

export const OPERATOR = { login: 'operator', displayName: 'Демо Оператор', role: 'OPERATOR' as const }
export const MANAGER = { login: 'manager', displayName: 'Демо Руководитель', role: 'MANAGER' as const }

export const RUN_ID_1 = '55555555-2222-4333-8444-555555555551'
export const RUN_ID_2 = '55555555-2222-4333-8444-555555555552'
export const TASK_ID_1 = '11111111-2222-4333-8444-555555555551'
export const TASK_ID_2 = '11111111-2222-4333-8444-555555555552'
export const RESULT_ID_1 = '33333333-2222-4333-8444-555555555551'
export const RESULT_ID_2 = '33333333-2222-4333-8444-555555555552'

export function discrepancy(overrides: Record<string, unknown> = {}) {
  return {
    type: 'MISSING_INBOUND_RESULT',
    businessTaskId: TASK_ID_1,
    resultId: RESULT_ID_1,
    detail: 'Результат есть в журнале эмулятора, но не записан основным приложением',
    ...overrides,
  }
}

export function reconciliationRun(overrides: Record<string, unknown> = {}) {
  return {
    runId: RUN_ID_1,
    startedAt: '2026-12-08T10:00:00Z',
    finishedAt: '2026-12-08T10:00:05Z',
    status: 'COMPLETED',
    cursor: '120',
    fetchedResults: 7,
    discrepancies: [],
    ...overrides,
  }
}

export function reconciliationRunPage(overrides: Record<string, unknown> = {}) {
  return {
    content: [reconciliationRun()],
    page: 0,
    size: 20,
    totalElements: 1,
    totalPages: 1,
    ...overrides,
  }
}

export function reconciliationServerError(
  message = 'Внутренняя ошибка сервера',
  path = '/api/operator/reconciliation/runs',
) {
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

export function reconciliationActionError(status: number, code: string, message: string) {
  return jsonResponse(
    {
      timestamp: '2026-12-08T10:00:00Z',
      status,
      code,
      message,
      path: '/api/operator/reconciliation/run',
    },
    status,
  )
}

function getRuns(url: string, init?: RequestInit): boolean {
  return (init?.method ?? 'GET') === 'GET' && url.startsWith('/api/operator/reconciliation/runs?')
}

/** GET /api/operator/reconciliation/runs со свободным обработчиком ответа. */
export function reconciliationRunsRoute(
  respond: (url: string, init?: RequestInit) => Response | Promise<Response> = () =>
    jsonResponse(reconciliationRunPage()),
): FetchRoute {
  return { match: getRuns, respond }
}

/** POST /api/operator/reconciliation/run со свободным обработчиком ответа. */
export function reconciliationRunPostRoute(
  respond: (url: string, init?: RequestInit) => Response | Promise<Response> = () =>
    jsonResponse(reconciliationRun(), 202),
): FetchRoute {
  return { match: methodUrl('POST', '/api/operator/reconciliation/run'), respond }
}

/** Все запросы экрана сверки (GET истории и POST запуска). */
export function reconciliationRequestUrls(fetchMock: ReturnType<typeof vi.fn>): string[] {
  return fetchMock.mock.calls
    .map((call) => String(call[0]))
    .filter((url) => url.startsWith('/api/operator/reconciliation'))
}

/** GET-запросы истории сверок (size=20). */
export function historyUrls(fetchMock: ReturnType<typeof vi.fn>): string[] {
  return reconciliationRequestUrls(fetchMock).filter(
    (url) => url.startsWith('/api/operator/reconciliation/runs?') && searchParamOf(url, 'size') === '20',
  )
}

/** GET-запросы последнего запуска (size=1). */
export function lastRunUrls(fetchMock: ReturnType<typeof vi.fn>): string[] {
  return reconciliationRequestUrls(fetchMock).filter(
    (url) => url.startsWith('/api/operator/reconciliation/runs?') && searchParamOf(url, 'size') === '1',
  )
}

/** POST-запросы ручного запуска с заголовками и телом. */
export function manualRunRequests(fetchMock: ReturnType<typeof vi.fn>) {
  return fetchMock.mock.calls
    .filter((call) => {
      const init = call[1] as RequestInit | undefined
      return (init?.method ?? 'GET') === 'POST' && String(call[0]) === '/api/operator/reconciliation/run'
    })
    .map((call) => {
      const init = call[1] as RequestInit
      const headers = (init.headers ?? {}) as Record<string, string>
      return {
        idempotencyKey: headers['Idempotency-Key'] ?? null,
        body: init.body ?? null,
      }
    })
}

export function searchParamOf(url: string, name: string): string | null {
  return new URL(url, 'http://localhost').searchParams.get(name)
}