import { render, screen } from '@testing-library/react'
import { MemoryRouter } from 'react-router-dom'
import { describe, expect, it, vi } from 'vitest'
import { AppRoutes } from '../App'
import { AuthProvider } from '../features/auth/OwnerAuthContext'

function jsonResponse(body: unknown, status = 200): Response {
  return new Response(JSON.stringify(body), {
    status,
    headers: { 'Content-Type': 'application/json' },
  })
}

function meErrorResponse(): Response {
  return jsonResponse(
    {
      timestamp: '2026-12-08T00:00:00Z',
      status: 401,
      code: 'UNAUTHENTICATED',
      message: 'Сессия владельца отсутствует',
      path: '/management/api/me',
    },
    401,
  )
}

type MeStub = { kind: 'owner'; login?: string } | { kind: 'anonymous' } | { kind: 'pending' }

function renderAt(path: string, me: MeStub = { kind: 'owner', login: 'owner' }) {
  const fetchMock = vi.fn((_input: RequestInfo | URL): Promise<Response> => {
    if (me.kind === 'pending') {
      return new Promise<Response>(() => {})
    }
    return Promise.resolve(me.kind === 'owner' ? jsonResponse({ login: me.login }) : meErrorResponse())
  })
  vi.stubGlobal('fetch', fetchMock)
  render(
    <MemoryRouter initialEntries={[path]}>
      <AuthProvider>
        <AppRoutes />
      </AuthProvider>
    </MemoryRouter>,
  )
  return fetchMock
}

function requestedUrls(fetchMock: ReturnType<typeof vi.fn>): string[] {
  return fetchMock.mock.calls.map((call) => String(call[0]))
}

const TASK_ID = '11111111-2222-3333-4444-555555555555'

describe('маршруты-заглушки консоли владельца', () => {
  it.each<[string, string, string]>([
    ['/', 'Сводная панель эмулятора', 'GET /management/api/state'],
    ['/tasks', 'Внешние задания', 'GET /management/api/tasks'],
    ['/tasks/' + TASK_ID, 'Карточка внешнего задания', 'GET /management/api/tasks/{businessTaskId}'],
    ['/operations', 'Журнал входящих операций', 'GET /management/api/operations'],
    ['/executions', 'Журнал бизнес-исполнений', 'GET /management/api/executions'],
    ['/results', 'Журнал результатов и доставок', 'GET /management/api/results'],
    ['/audit', 'Внешний аудит действий', 'GET /management/api/audit'],
  ])('маршрут %s показывает заглушку «%s» со связанным endpoint', async (path, heading, endpoint) => {
    renderAt(path)

    await screen.findByRole('button', { name: 'Выйти' })
    expect(screen.getByRole('heading', { name: heading })).toBeInTheDocument()
    expect(screen.getByText(endpoint, { selector: 'code' })).toBeInTheDocument()
    expect(screen.getByText(/Маршрут-заглушка шага 1/)).toBeInTheDocument()
  })

  it.each<[string]>([
    ['/'],
    ['/tasks'],
    ['/tasks/' + TASK_ID],
    ['/operations'],
    ['/executions'],
    ['/results'],
    ['/audit'],
  ])(
    'открытие маршрута %s выполняет только начальное чтение сессии и запросов данных не отправляет',
    (path) => {
      const fetchMock = renderAt(path)

      expect(requestedUrls(fetchMock)).toEqual(['/management/api/me'])
      expect(screen.queryByRole('table')).not.toBeInTheDocument()
    },
  )

  it('карточка задания показывает UUID из адреса и ничего не запрашивает кроме сессии', async () => {
    const fetchMock = renderAt(`/tasks/${TASK_ID}`)

    await screen.findByRole('button', { name: 'Выйти' })
    expect(screen.getByText(TASK_ID, { selector: 'code' })).toBeInTheDocument()
    expect(requestedUrls(fetchMock)).toEqual(['/management/api/me'])
  })

  it('пока сессия проверяется, защищённые маршруты показывают загрузку', () => {
    renderAt('/tasks', { kind: 'pending' })

    expect(screen.getByRole('status')).toHaveTextContent('Проверка сессии владельца')
    expect(screen.queryByRole('navigation')).not.toBeInTheDocument()
  })

  it('анонимный посетитель защищённого маршрута перенаправляется на страницу входа', async () => {
    const fetchMock = renderAt('/tasks', { kind: 'anonymous' })

    expect(await screen.findByRole('heading', { name: 'Вход владельца' })).toBeInTheDocument()
    expect(screen.getByLabelText(/логин владельца/i)).toBeInTheDocument()
    expect(screen.getByLabelText(/^пароль$/i)).toBeInTheDocument()
    expect(requestedUrls(fetchMock)).toEqual(['/management/api/me'])
    expect(screen.queryByRole('navigation')).not.toBeInTheDocument()
  })

  it('вошедший владелец видит логин в шапке и кнопку выхода', async () => {
    renderAt('/')

    expect(await screen.findByText('owner')).toBeInTheDocument()
    expect(screen.getByRole('button', { name: 'Выйти' })).toBeInTheDocument()
    expect(screen.getByRole('navigation')).toBeInTheDocument()
  })

  it('неизвестный маршрут показывает страницу 404', async () => {
    renderAt('/no-such-route')

    expect(await screen.findByRole('heading', { name: 'Страница не найдена' })).toBeInTheDocument()
  })

  it('навигация содержит только разделы консоли владельца без внутренних меню основного приложения', async () => {
    renderAt('/')

    const nav = await screen.findByRole('navigation')
    const links = Array.from(nav.querySelectorAll('a')).map((link) => [
      link.textContent,
      link.getAttribute('href'),
    ])
    expect(links).toEqual([
      ['Сводка', '/'],
      ['Внешние задания', '/tasks'],
      ['Операции', '/operations'],
      ['Исполнения', '/executions'],
      ['Результаты', '/results'],
      ['Аудит', '/audit'],
    ])
  })
})
