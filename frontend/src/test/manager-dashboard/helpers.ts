import type { vi } from 'vitest'
import { jsonResponse } from '../fetch-mock'
import type { FetchRoute } from '../auth-helpers'

/** Тело GET /api/dashboard со значениями по умолчанию. */
export function dashboardBody(overrides: Record<string, unknown> = {}) {
  return {
    totalTasks: 41,
    pendingTasks: 7,
    actionRequiredTasks: 3,
    manuallyClosedTasks: 5,
    succeededTasks: 20,
    executionErrorTasks: 6,
    ...overrides,
  }
}

/** GET /api/dashboard со свободным обработчиком ответа. */
export function dashboardRoute(
  respond: (url: string, init?: RequestInit) => Response | Promise<Response> = () =>
    jsonResponse(dashboardBody()),
): FetchRoute {
  return {
    match: (url, init) => (init?.method ?? 'GET') === 'GET' && url === '/api/dashboard',
    respond,
  }
}

export function dashboardUrls(fetchMock: ReturnType<typeof vi.fn>): string[] {
  return fetchMock.mock.calls.map((call) => String(call[0])).filter((url) => url === '/api/dashboard')
}
