import { apiGet, ApiError } from '../../api/client'
import type { components } from '../../api/schema'

export type CurrentUser = components['schemas']['UserInfo']
export type TaskCreateRequest = components['schemas']['TaskCreateRequest']
export type CreatedTask = components['schemas']['TaskDetails']

/**
 * Текущий внутренний пользователь по контракту GET /api/me. Нужен, чтобы
 * привязать локальный черновик к логину инициатора; сессия передаётся
 * сервером в cookie, клиент роль не выбирает.
 */
export function fetchMe(): Promise<CurrentUser> {
  return apiGet('/api/me')
}

/**
 * Создание задания с ключом идемпотентности черновика. Успех — только
 * подтверждённые 200/201: 200 возвращает ранее созданное задание при повторе
 * того же ключа и содержимого. Прочие статусы (400/401/403/409/5xx) превращаются
 * в ApiError с телом ErrorResponse; сетевой сбой — в ApiError kind='network'.
 */
export async function createTask(
  idempotencyKey: string,
  request: TaskCreateRequest,
): Promise<CreatedTask> {
  let response: Response
  try {
    response = await fetch('/api/tasks', {
      method: 'POST',
      headers: {
        Accept: 'application/json',
        'Content-Type': 'application/json',
        'Idempotency-Key': idempotencyKey,
      },
      credentials: 'same-origin',
      body: JSON.stringify(request),
    })
  } catch (cause) {
    throw ApiError.network(cause)
  }
  if (response.status !== 200 && response.status !== 201) {
    let body: unknown = null
    try {
      body = await response.json()
    } catch {
      body = null
    }
    throw ApiError.http(response.status, body)
  }
  return (await response.json()) as CreatedTask
}
