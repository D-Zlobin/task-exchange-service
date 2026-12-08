import { vi } from 'vitest'
import { jsonResponse } from './fetch-mock'

export type StubRole = 'INITIATOR' | 'OPERATOR' | 'MANAGER'

export interface StubUser {
  login: string
  displayName: string | null
  role: StubRole
}

export interface FetchRoute {
  match: (url: string, init?: RequestInit) => boolean
  respond: (url: string, init?: RequestInit) => Response | Promise<Response>
}

/** Подстановка fetch по маршрутам; неожиданный запрос роняет тест явно. */
export function stubFetchRoutes(...routes: FetchRoute[]): ReturnType<typeof vi.fn> {
  const fetchMock = vi.fn((input: unknown, init?: RequestInit) => {
    const url = String(input)
    const route = routes.find((candidate) => candidate.match(url, init))
    if (!route) {
      return Promise.reject(new Error(`Неожиданный запрос: ${init?.method ?? 'GET'} ${url}`))
    }
    return Promise.resolve(route.respond(url, init))
  })
  vi.stubGlobal('fetch', fetchMock)
  return fetchMock
}

export function methodUrl(method: string, url: string): (actualUrl: string, init?: RequestInit) => boolean {
  return (actualUrl, init) => (init?.method ?? 'GET') === method && actualUrl === url
}

export function errorBody(status: number, code: string, message: string, path: string) {
  return { timestamp: '2026-12-08T10:00:00Z', status, code, message, path }
}

export function unauthorized(path: string): Response {
  return jsonResponse(errorBody(401, 'UNAUTHORIZED', 'Требуется вход в систему', path), 401)
}

/** GET /api/me: анонимная сессия (401). */
export function meAnonymous(): FetchRoute {
  return { match: methodUrl('GET', '/api/me'), respond: () => unauthorized('/api/me') }
}

/** GET /api/me: активная сессия пользователя. */
export function meAuthenticated(user: StubUser): FetchRoute {
  return { match: methodUrl('GET', '/api/me'), respond: () => jsonResponse(user) }
}

/** POST /api/auth/login: входит известным пользователем, иначе 401. */
export function loginSucceedsFor(users: Record<string, StubUser>): FetchRoute {
  return {
    match: methodUrl('POST', '/api/auth/login'),
    respond: (_url, init) => {
      const credentials = JSON.parse(String(init?.body)) as { login: string; password: string }
      const user = users[credentials.login]
      if (!user) {
        return jsonResponse(errorBody(401, 'UNAUTHORIZED', 'Неверный логин или пароль', '/api/auth/login'), 401)
      }
      return jsonResponse(user)
    },
  }
}

/** POST /api/auth/login: всегда 401 с контрактным сообщением. */
export function loginAlwaysFails(): FetchRoute {
  return {
    match: methodUrl('POST', '/api/auth/login'),
    respond: () => jsonResponse(errorBody(401, 'UNAUTHORIZED', 'Неверный логин или пароль', '/api/auth/login'), 401),
  }
}

/** POST /api/auth/login: сетевой сбой. */
export function loginNetworkFails(): FetchRoute {
  return {
    match: methodUrl('POST', '/api/auth/login'),
    respond: () => Promise.reject(new TypeError('fetch failed')),
  }
}

/** POST /api/auth/logout: успешный выход (204 без тела). */
export function logoutSucceeds(): FetchRoute {
  return { match: methodUrl('POST', '/api/auth/logout'), respond: () => jsonResponse(null, 204) }
}

/** POST /api/auth/logout: серверная ошибка. */
export function logoutFails(): FetchRoute {
  return {
    match: methodUrl('POST', '/api/auth/logout'),
    respond: () => jsonResponse(errorBody(500, 'INTERNAL_ERROR', 'Внутренняя ошибка сервера', '/api/auth/logout'), 500),
  }
}

export const DEMO_USERS: Record<StubRole, StubUser> = {
  INITIATOR: { login: 'initiator', displayName: 'Иван Инициатор', role: 'INITIATOR' },
  OPERATOR: { login: 'operator', displayName: 'Ольга Оператор', role: 'OPERATOR' },
  MANAGER: { login: 'manager', displayName: 'Мария Руководитель', role: 'MANAGER' },
}

export const DEMO_CREDENTIALS: Record<StubRole, { login: string; password: string }> = {
  INITIATOR: { login: 'initiator', password: 'initiator-password' },
  OPERATOR: { login: 'operator', password: 'operator-password' },
  MANAGER: { login: 'manager', password: 'manager-password' },
}
