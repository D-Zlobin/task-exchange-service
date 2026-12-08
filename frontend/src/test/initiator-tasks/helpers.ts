import { vi } from 'vitest'
import { jsonResponse } from '../fetch-mock'
import type { FetchRoute } from '../auth-helpers'

export const INITIATOR = { login: 'initiator', displayName: 'Демо Инициатор', role: 'INITIATOR' as const }

export const TASK_ID_1 = '11111111-2222-4333-8444-555555555551'
export const TASK_ID_2 = '11111111-2222-4333-8444-555555555552'

export function taskListItem(overrides: Record<string, unknown> = {}) {
  return {
    businessTaskId: TASK_ID_1,
    title: 'Выгрузка реестра',
    createdAt: '2026-12-08T10:00:00Z',
    initiatorLogin: INITIATOR.login,
    userStatus: 'SENDING',
    exchangeState: 'PENDING_SEND',
    actualOutcome: 'NOT_CONFIRMED',
    correctedFromTaskId: null,
    ...overrides,
  }
}

export function taskPage(overrides: Record<string, unknown> = {}) {
  return {
    content: [taskListItem()],
    page: 0,
    size: 20,
    totalElements: 1,
    totalPages: 1,
    ...overrides,
  }
}

export function taskDetails(overrides: Record<string, unknown> = {}) {
  return {
    businessTaskId: TASK_ID_1,
    title: 'Выгрузка реестра',
    description: 'Сформировать выгрузку за месяц',
    createdAt: '2026-12-08T10:00:00Z',
    initiatorLogin: INITIATOR.login,
    correctedFromTaskId: null,
    userStatus: 'SENDING',
    acceptance: { confirmed: false, confirmedAt: null },
    requiredAction: { type: 'NONE', message: null },
    actualResult: { outcome: 'NOT_CONFIRMED', payload: null, userMessage: null },
    ...overrides,
  }
}

export function historyEntry(overrides: Record<string, unknown> = {}) {
  return {
    at: '2026-12-08T10:00:00Z',
    type: 'TASK_CREATED',
    author: INITIATOR.login,
    message: 'Задание создано и поставлено в очередь отправки',
    reason: null,
    businessTaskId: TASK_ID_1,
    operationId: null,
    resultId: null,
    ...overrides,
  }
}

export function historyPage(overrides: Record<string, unknown> = {}) {
  return {
    content: [historyEntry()],
    page: 0,
    size: 20,
    totalElements: 1,
    totalPages: 1,
    ...overrides,
  }
}

export function serverError(message = 'Внутренняя ошибка сервера') {
  return jsonResponse(
    {
      timestamp: '2026-12-08T10:00:00Z',
      status: 500,
      code: 'INTERNAL_ERROR',
      message,
      path: '/api/tasks',
    },
    500,
  )
}

function getPath(path: string): (url: string, init?: RequestInit) => boolean {
  return (url, init) => (init?.method ?? 'GET') === 'GET' && url === path
}

function getPathWithQuery(path: string): (url: string, init?: RequestInit) => boolean {
  return (url, init) => (init?.method ?? 'GET') === 'GET' && url.startsWith(`${path}?`)
}

/** GET /api/tasks со свободным обработчиком ответа. */
export function taskListRoute(
  respond: (url: string, init?: RequestInit) => Response | Promise<Response> = () =>
    jsonResponse(taskPage()),
): FetchRoute {
  return { match: getPathWithQuery('/api/tasks'), respond }
}

/** GET /api/tasks/{id} со свободным обработчиком ответа. */
export function taskDetailsRoute(
  id: string,
  respond: (url: string, init?: RequestInit) => Response | Promise<Response> = () =>
    jsonResponse(taskDetails()),
): FetchRoute {
  return { match: getPath(`/api/tasks/${id}`), respond }
}

/** GET /api/tasks/{id}/history со свободным обработчиком ответа. */
export function taskHistoryRoute(
  id: string,
  respond: (url: string, init?: RequestInit) => Response | Promise<Response> = () =>
    jsonResponse(historyPage()),
): FetchRoute {
  return { match: getPathWithQuery(`/api/tasks/${id}/history`), respond }
}

/** Все GET-запросы к карточке задания: detail, history и список. */
export function listRequestUrls(fetchMock: ReturnType<typeof vi.fn>): string[] {
  return fetchMock.mock.calls
    .map((call) => String(call[0]))
    .filter((url) => url.startsWith('/api/tasks'))
}

export function searchParamOf(url: string, name: string): string | null {
  return new URL(url, 'http://localhost').searchParams.get(name)
}

/** Детерминированный UUID для draftId новой исправленной копии. */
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
