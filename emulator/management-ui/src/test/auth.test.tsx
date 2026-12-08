import { fireEvent, render, screen } from '@testing-library/react'
import { MemoryRouter, useLocation } from 'react-router-dom'
import { describe, expect, it, vi } from 'vitest'
import { AppRoutes } from '../App'
import { AuthProvider } from '../features/auth/OwnerAuthContext'

function jsonResponse(body: unknown, status = 200): Response {
  return new Response(JSON.stringify(body), {
    status,
    headers: { 'Content-Type': 'application/json' },
  })
}

function unauthorizedResponse(path: string): Response {
  return jsonResponse(
    {
      timestamp: '2026-12-08T00:00:00Z',
      status: 401,
      code: 'UNAUTHENTICATED',
      message: 'Сессия владельца отсутствует',
      path,
    },
    401,
  )
}

interface RecordedCall {
  url: string
  init?: RequestInit
}

function stubFetch(handler: (url: string, init?: RequestInit) => Promise<Response>) {
  const calls: RecordedCall[] = []
  const fetchMock = vi.fn((input: RequestInfo | URL, init?: RequestInit) => {
    calls.push({ url: String(input), init })
    return handler(String(input), init)
  })
  vi.stubGlobal('fetch', fetchMock)
  return calls
}

function LocationProbe() {
  const location = useLocation()
  return <output data-testid="location">{location.pathname}</output>
}

function renderConsole(initialPath: string) {
  return render(
    <MemoryRouter initialEntries={[initialPath]}>
      <LocationProbe />
      <AuthProvider>
        <AppRoutes />
      </AuthProvider>
    </MemoryRouter>,
  )
}

function locationPath(): string {
  return screen.getByTestId('location').textContent ?? ''
}

function ownerMeHandler(login = 'owner') {
  return async (url: string): Promise<Response> => {
    if (url === '/management/api/me') {
      return jsonResponse({ login })
    }
    return unauthorizedResponse(url)
  }
}

describe('аутентификация владельца консоли', () => {
  it('при действующей сессии показывает имя владельца в шапке', async () => {
    const calls = stubFetch(ownerMeHandler('owner-demo'))
    renderConsole('/')

    expect(await screen.findByText('owner-demo')).toBeInTheDocument()
    expect(locationPath()).toBe('/')
    expect(calls.map((call) => call.url)).toEqual([
      '/management/api/me',
      '/management/api/state',
    ])
  })

  it('сессия 401 переводит на публичный /login с формой входа', async () => {
    const calls = stubFetch(async (url) => unauthorizedResponse(url))
    renderConsole('/executions')

    expect(await screen.findByRole('heading', { name: 'Вход владельца' })).toBeInTheDocument()
    expect(locationPath()).toBe('/login')
    expect(screen.getByLabelText(/логин владельца/i)).toBeInTheDocument()
    expect(screen.getByLabelText(/^пароль$/i)).toBeInTheDocument()
    expect(calls.map((call) => call.url)).toEqual(['/management/api/me'])
  })

  it('сбой начального чтения показывается с кнопкой повтора, повтор восстанавливает сессию', async () => {
    let meAttempts = 0
    const calls = stubFetch(async (url) => {
      if (url === '/management/api/me') {
        meAttempts += 1
        if (meAttempts === 1) {
          throw new TypeError('fetch failed')
        }
        return jsonResponse({ login: 'owner' })
      }
      return unauthorizedResponse(url)
    })
    renderConsole('/')

    const alert = await screen.findByRole('alert')
    expect(alert).toHaveTextContent('Сетевой сбой')
    expect(locationPath()).toBe('/')

    fireEvent.click(screen.getByRole('button', { name: 'Повторить' }))

    expect(await screen.findByText('owner')).toBeInTheDocument()
    expect(meAttempts).toBe(2)
    expect(calls.filter((call) => call.url === '/management/api/me')).toHaveLength(2)
  })

  it('успешный вход отправляет JSON-учётные данные и возвращает на сводку', async () => {
    const calls = stubFetch(async (url) => {
      if (url === '/management/api/me') return unauthorizedResponse(url)
      if (url === '/management/api/auth/login') return jsonResponse({ login: 'owner' })
      return unauthorizedResponse(url)
    })
    renderConsole('/login')

    const loginInput = await screen.findByLabelText(/логин владельца/i)
    const passwordInput = await screen.findByLabelText(/^пароль$/i)
    fireEvent.change(loginInput, { target: { value: 'owner' } })
    fireEvent.change(passwordInput, { target: { value: 'owner-password' } })
    fireEvent.click(screen.getByRole('button', { name: 'Войти' }))

    expect(await screen.findByText('owner')).toBeInTheDocument()
    expect(locationPath()).toBe('/')

    const loginCall = calls.find((call) => call.url === '/management/api/auth/login')
    expect(loginCall).toBeDefined()
    expect(loginCall?.init?.method).toBe('POST')
    expect(loginCall?.init?.credentials).toBe('same-origin')
    expect(loginCall?.init?.headers).toMatchObject({ 'Content-Type': 'application/json' })
    expect(JSON.parse(String(loginCall?.init?.body))).toEqual({
      login: 'owner',
      password: 'owner-password',
    })
  })

  it('пока вход выполняется, кнопка заблокирована и показывает загрузку', async () => {
    let resolveLogin: ((response: Response) => void) | undefined
    const loginPromise = new Promise<Response>((resolve) => {
      resolveLogin = resolve
    })
    stubFetch(async (url) => {
      if (url === '/management/api/me') return unauthorizedResponse(url)
      if (url === '/management/api/auth/login') return loginPromise
      return unauthorizedResponse(url)
    })
    renderConsole('/login')

    const loginInput = await screen.findByLabelText(/логин владельца/i)
    const passwordInput = await screen.findByLabelText(/^пароль$/i)
    fireEvent.change(loginInput, { target: { value: 'owner' } })
    fireEvent.change(passwordInput, { target: { value: 'owner-password' } })
    fireEvent.click(screen.getByRole('button', { name: 'Войти' }))

    const pendingButton = screen.getByRole('button', { name: 'Вход…' })
    expect(pendingButton).toBeDisabled()
    expect(screen.queryByRole('button', { name: 'Войти' })).not.toBeInTheDocument()

    resolveLogin?.(jsonResponse({ login: 'owner' }))

    expect(await screen.findByText('owner')).toBeInTheDocument()
  })

  it('неверные данные дают понятную ошибку, очищают пароль и не сохраняют его нигде', async () => {
    stubFetch(async (url) => {
      if (url === '/management/api/me') return unauthorizedResponse(url)
      if (url === '/management/api/auth/login') {
        return jsonResponse(
          {
            timestamp: '2026-12-08T00:00:00Z',
            status: 401,
            code: 'BAD_CREDENTIALS',
            message: 'Неверный логин или пароль владельца',
            path: '/management/api/auth/login',
          },
          401,
        )
      }
      return unauthorizedResponse(url)
    })
    renderConsole('/login')

    const loginInput = await screen.findByLabelText(/логин владельца/i)
    const passwordInput = await screen.findByLabelText(/^пароль$/i)
    fireEvent.change(loginInput, { target: { value: 'owner' } })
    fireEvent.change(passwordInput, { target: { value: 'wrong-password' } })
    fireEvent.click(screen.getByRole('button', { name: 'Войти' }))

    const alert = await screen.findByRole('alert')
    expect(alert).toHaveTextContent('Неверный логин или пароль')
    expect(locationPath()).toBe('/login')
    expect(screen.getByLabelText(/^пароль$/i)).toHaveValue('')
    expect(localStorage.length).toBe(0)
    expect(sessionStorage.length).toBe(0)
  })

  it('выход завершает серверную сессию и возвращает на страницу входа', async () => {
    const calls = stubFetch(async (url) => {
      if (url === '/management/api/me') return jsonResponse({ login: 'owner' })
      if (url === '/management/api/auth/logout') return new Response(null, { status: 204 })
      return unauthorizedResponse(url)
    })
    renderConsole('/')

    fireEvent.click(await screen.findByRole('button', { name: 'Выйти' }))

    expect(await screen.findByRole('heading', { name: 'Вход владельца' })).toBeInTheDocument()
    expect(locationPath()).toBe('/login')

    const logoutCall = calls.find((call) => call.url === '/management/api/auth/logout')
    expect(logoutCall).toBeDefined()
    expect(logoutCall?.init?.method).toBe('POST')
  })

  it('все запросы идут только под /management/api/, к /api/auth/ основного приложения обращений нет', async () => {
    const calls = stubFetch(async (url) => {
      if (url === '/management/api/me') return unauthorizedResponse(url)
      if (url === '/management/api/auth/login') return jsonResponse({ login: 'owner' })
      return unauthorizedResponse(url)
    })
    renderConsole('/login')

    const loginInput = await screen.findByLabelText(/логин владельца/i)
    const passwordInput = await screen.findByLabelText(/^пароль$/i)
    fireEvent.change(loginInput, { target: { value: 'owner' } })
    fireEvent.change(passwordInput, { target: { value: 'owner-password' } })
    fireEvent.click(screen.getByRole('button', { name: 'Войти' }))

    expect(await screen.findByText('owner')).toBeInTheDocument()
    expect(calls.length).toBeGreaterThan(0)
    for (const call of calls) {
      expect(call.url.startsWith('/management/api/')).toBe(true)
      expect(call.url.startsWith('/api/')).toBe(false)
    }
  })
})
