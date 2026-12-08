import { vi } from 'vitest'
import { jsonResponse } from '../fetch-mock'

export const INITIATOR = { login: 'initiator', displayName: 'Демо Инициатор', role: 'INITIATOR' as const }

export const DRAFT_ID_1 = '11111111-2222-4333-8444-555555555551'
export const DRAFT_ID_2 = '11111111-2222-4333-8444-555555555552'
export const TASK_ID = '99999999-8888-4777-a666-555555555555'

export function taskDetails(overrides: Record<string, unknown> = {}) {
  return {
    businessTaskId: TASK_ID,
    title: 'Тестовое задание',
    description: 'Описание задания',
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

export function errorBody(code: string, message: string, fieldErrors: unknown[] = []) {
  return {
    timestamp: '2026-12-08T10:00:00Z',
    status: 400,
    code,
    message,
    path: '/api/tasks',
    fieldErrors,
  }
}

/**
 * Мок fetch только для тестов: GET /api/me отвечает текущим инициатором,
 * POST /api/tasks передаётся обработчику. Возвращает mock для断言 заголовков
 * и тел запросов.
 */
export function installFetchMock(
  postTasks: (init: RequestInit) => Promise<Response> | Response = () => jsonResponse(taskDetails(), 201),
) {
  const fetchMock = vi.fn((input: RequestInfo | URL, init?: RequestInit) => {
    const url = typeof input === 'string' ? input : input instanceof URL ? input.href : input.url
    if (url === '/api/me') {
      return Promise.resolve(jsonResponse(INITIATOR))
    }
    if (url === '/api/tasks' && init?.method === 'POST') {
      return Promise.resolve(postTasks(init))
    }
    return Promise.resolve(jsonResponse(errorBody('NOT_FOUND', 'Не найдено'), 404))
  })
  vi.stubGlobal('fetch', fetchMock)
  return fetchMock
}

export function postCalls(fetchMock: ReturnType<typeof vi.fn>) {
  return fetchMock.mock.calls
    .filter((call) => {
      const input = call[0] as RequestInfo | URL
      const url = typeof input === 'string' ? input : input instanceof URL ? input.href : input.url
      return url === '/api/tasks'
    })
    .map((call) => call[1] as RequestInit)
}

export function idempotencyKeyOf(init: RequestInit): string {
  return (init.headers as Record<string, string>)['Idempotency-Key']
}

export function postBodyOf(init: RequestInit): Record<string, unknown> {
  return JSON.parse(init.body as string) as Record<string, unknown>
}

/** Детерминированная последовательность UUID для draftId и ключей идемпотентности. */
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
