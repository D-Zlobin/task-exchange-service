import { ApiError, apiGet, apiPostJson } from '../../api/client'
import type { components } from '../../api/schema'

export type UserInfo = components['schemas']['UserInfo']
export type Role = components['schemas']['Role']

/**
 * Текущий пользователь активной серверной сессии. 401 означает анонимного
 * посетителя и не считается ошибкой; прочие сбои пробрасываются, чтобы UI
 * показал ошибку загрузки вместо пустого состояния.
 */
export async function fetchCurrentUser(): Promise<UserInfo | null> {
  try {
    return await apiGet('/api/me')
  } catch (error) {
    if (error instanceof ApiError && error.status === 401) {
      return null
    }
    throw error
  }
}

/** Вход по логину и паролю; пароль используется только для запроса. */
export async function loginUser(credentials: { login: string; password: string }): Promise<UserInfo> {
  return apiPostJson('/api/auth/login', credentials)
}

/** Завершение серверной сессии; успешный ответ — 204 без тела. */
export async function logoutUser(): Promise<void> {
  await apiPostJson('/api/auth/logout', undefined)
}
