import { afterEach, describe, expect, it, vi } from 'vitest'
import { ApiError, apiGet } from '../api/client'
import { jsonResponse } from './fetch-mock'

afterEach(() => {
  vi.unstubAllGlobals()
})

describe('apiGet: типизированный клиент /api/', () => {
  it('собирает URL с query и возвращает тело ответа', async () => {
    const page = { content: [], page: 0, size: 20, totalElements: 0, totalPages: 0 }
    const fetchMock = vi.fn().mockResolvedValue(jsonResponse(page))
    vi.stubGlobal('fetch', fetchMock)

    const result = await apiGet('/api/tasks', { query: { scope: 'mine', page: 2, archived: undefined } })

    expect(fetchMock).toHaveBeenCalledWith(
      '/api/tasks?scope=mine&page=2',
      expect.objectContaining({ method: 'GET', credentials: 'same-origin' }),
    )
    expect(result).toEqual(page)
  })

  it('подставляет параметры пути в шаблон контракта', async () => {
    const fetchMock = vi.fn().mockResolvedValue(jsonResponse({ content: [], page: 0, size: 20, totalElements: 0, totalPages: 0 }))
    vi.stubGlobal('fetch', fetchMock)

    await apiGet('/api/tasks/{id}/history', { pathParams: { id: '11111111-2222-3333-4444-555555555555' }, query: { page: 0 } })

    expect(fetchMock).toHaveBeenCalledWith(
      '/api/tasks/11111111-2222-3333-4444-555555555555/history?page=0',
      expect.anything(),
    )
  })

  it('отклоняет пути вне /api/ и неподставленные параметры', async () => {
    vi.stubGlobal('fetch', vi.fn())

    await expect(apiGet('/management/api/state' as '/api/me')).rejects.toThrow(/только пути \/api\//)
    await expect(apiGet('/api/tasks/{id}')).rejects.toThrow(/Не заданы параметры пути/)
    expect(vi.mocked(fetch)).not.toHaveBeenCalled()
  })

  it('серверную ошибку превращает в ApiError с полями контракта', async () => {
    const fetchMock = vi.fn().mockResolvedValue(
      jsonResponse(
        {
          timestamp: '2026-12-07T10:00:00Z',
          status: 403,
          code: 'FORBIDDEN',
          message: 'Действие запрещено для роли',
          path: '/api/tasks',
        },
        403,
      ),
    )
    vi.stubGlobal('fetch', fetchMock)

    const failure = apiGet('/api/tasks')

    await expect(failure).rejects.toBeInstanceOf(ApiError)
    await expect(failure).rejects.toMatchObject({
      kind: 'http',
      status: 403,
      code: 'FORBIDDEN',
      message: 'Действие запрещено для роли',
      path: '/api/tasks',
    })
  })

  it('сетевой сбой превращает в ApiError kind=network без подмены данными', async () => {
    vi.stubGlobal('fetch', vi.fn().mockRejectedValue(new TypeError('fetch failed')))

    await expect(apiGet('/api/me')).rejects.toMatchObject({ kind: 'network', status: null })
  })
})
