import { fireEvent, screen } from '@testing-library/react'
import { afterEach, describe, expect, it, vi } from 'vitest'
import { jsonResponse } from './fetch-mock'
import {
  DEMO_USERS,
  errorBody,
  logoutFails,
  logoutSucceeds,
  meAuthenticated,
  methodUrl,
  stubFetchRoutes,
} from './auth-helpers'
import { renderAppAt } from './render-app'

afterEach(() => {
  vi.unstubAllGlobals()
})

describe('сессия: загрузка текущего пользователя', () => {
  it('ошибка чтения /api/me показывается явно, повтор восстанавливает сессию', async () => {
    let meBroken = true
    const fetchMock = vi.fn((input: unknown, init?: RequestInit) => {
      const url = String(input)
      if (methodUrl('GET', '/api/me')(url, init) && meBroken) {
        return Promise.resolve(
          jsonResponse(errorBody(500, 'INTERNAL_ERROR', 'Внутренняя ошибка сервера', '/api/me'), 500),
        )
      }
      if (methodUrl('GET', '/api/me')(url, init)) {
        return Promise.resolve(jsonResponse(DEMO_USERS.OPERATOR))
      }
      return Promise.reject(new Error(`Неожиданный запрос: ${init?.method ?? 'GET'} ${url}`))
    })
    vi.stubGlobal('fetch', fetchMock)
    renderAppAt('/tasks')

    expect(await screen.findByText('Не удалось загрузить данные')).toBeInTheDocument()
    expect(screen.getByText('Внутренняя ошибка сервера')).toBeInTheDocument()
    expect(screen.getByText('Код ошибки: INTERNAL_ERROR')).toBeInTheDocument()
    expect(screen.queryByRole('heading', { name: 'Реестр заданий' })).not.toBeInTheDocument()

    meBroken = false
    fireEvent.click(screen.getByRole('button', { name: 'Повторить проверку' }))

    expect(await screen.findByRole('heading', { name: 'Реестр заданий' })).toBeInTheDocument()
    expect(screen.getByText(DEMO_USERS.OPERATOR.displayName!)).toBeInTheDocument()
  })

  it('анонимный посетитель защищённого маршрута перенаправляется на вход', async () => {
    const fetchMock = vi.fn((input: unknown, init?: RequestInit) => {
      const url = String(input)
      if (methodUrl('GET', '/api/me')(url, init)) {
        return Promise.resolve(
          jsonResponse(errorBody(401, 'UNAUTHORIZED', 'Требуется вход в систему', '/api/me'), 401),
        )
      }
      return Promise.reject(new Error(`Неожиданный запрос: ${init?.method ?? 'GET'} ${url}`))
    })
    vi.stubGlobal('fetch', fetchMock)
    renderAppAt('/tasks')

    expect(await screen.findByRole('heading', { name: 'Вход в систему' })).toBeInTheDocument()
    expect(screen.queryByRole('heading', { name: 'Реестр заданий' })).not.toBeInTheDocument()
  })
})

describe('выход из системы', () => {
  it('успешный выход завершает сессию и возвращает на страницу входа', async () => {
    const fetchMock = stubFetchRoutes(meAuthenticated(DEMO_USERS.MANAGER), logoutSucceeds())
    renderAppAt('/tasks')
    await screen.findByRole('heading', { name: 'Реестр заданий' })

    fireEvent.click(screen.getByRole('button', { name: 'Выйти' }))

    expect(fetchMock).toHaveBeenCalledWith(
      '/api/auth/logout',
      expect.objectContaining({ method: 'POST', credentials: 'same-origin' }),
    )
    expect(await screen.findByRole('heading', { name: 'Вход в систему' })).toBeInTheDocument()
    expect(screen.queryByText(DEMO_USERS.MANAGER.displayName!)).not.toBeInTheDocument()
  })

  it('сбой выхода показывает ошибку и сохраняет сессию', async () => {
    stubFetchRoutes(meAuthenticated(DEMO_USERS.OPERATOR), logoutFails())
    renderAppAt('/tasks')
    await screen.findByRole('heading', { name: 'Реестр заданий' })

    fireEvent.click(screen.getByRole('button', { name: 'Выйти' }))

    expect(await screen.findByRole('alert')).toHaveTextContent('Не удалось выйти')
    expect(screen.getByText(DEMO_USERS.OPERATOR.displayName!)).toBeInTheDocument()
    expect(screen.getByRole('heading', { name: 'Реестр заданий' })).toBeInTheDocument()
  })
})
