import { fireEvent, render, screen } from '@testing-library/react'
import { MemoryRouter } from 'react-router-dom'
import { describe, expect, it } from 'vitest'
import { AppRoutes } from '../App'
import { AuthProvider } from '../features/auth/OwnerAuthContext'
import {
  apiErrorResponse,
  consoleDataHandler,
  jsonResponse,
  pageOf,
  requestedUrls,
  stubFetch,
  TASK_ID_A,
  taskDetail,
} from './console-harness'

function renderAt(path: string, handler = consoleDataHandler()) {
  const calls = stubFetch(handler)
  render(
    <MemoryRouter initialEntries={[path]}>
      <AuthProvider>
        <AppRoutes />
      </AuthProvider>
    </MemoryRouter>,
  )
  return calls
}

describe('маршруты консоли владельца после WP-02-11', () => {
  it.each<[string, string, string]>([
    ['/', 'Сводная панель эмулятора', '/management/api/state'],
    ['/tasks', 'Внешние задания', '/management/api/tasks'],
    [`/tasks/${TASK_ID_A}`, 'Карточка внешнего задания', `/management/api/tasks/${TASK_ID_A}`],
    ['/operations', 'Журнал входящих операций', '/management/api/operations'],
    ['/executions', 'Журнал бизнес-исполнений', '/management/api/executions'],
    ['/results', 'Журнал результатов и доставок', '/management/api/results'],
  ])(
    'маршрут %s показывает экран «%s» и выполняет чтение данных %s после проверки сессии',
    async (path, heading, dataUrl) => {
      const calls = renderAt(path)

      expect(await screen.findByRole('heading', { name: heading })).toBeInTheDocument()
      expect(await screen.findByRole('button', { name: 'Выйти' })).toBeInTheDocument()
      expect(requestedUrls(calls)).toContain('/management/api/me')
      expect(requestedUrls(calls).some((url) => url.startsWith(dataUrl))).toBe(true)
    },
  )

  it.each<[string, string]>([
    ['/audit', 'Внешний аудит действий'],
  ])(
    'маршрут %s остаётся заглушкой шага 1 «%s» и данных не запрашивает',
    async (path, heading) => {
      const calls = renderAt(path)

      expect(await screen.findByRole('heading', { name: heading })).toBeInTheDocument()
      expect(screen.getByText(/Маршрут-заглушка шага 1/)).toBeInTheDocument()
      expect(screen.queryByRole('table')).not.toBeInTheDocument()
      expect(requestedUrls(calls)).toEqual(['/management/api/me'])
    },
  )

  it('все запросы консоли идут только под /management/api/, обращений к /api/ основного приложения нет', async () => {
    const calls = renderAt('/')

    await screen.findByRole('button', { name: 'Выйти' })
    expect(requestedUrls(calls).length).toBeGreaterThan(0)
    for (const url of requestedUrls(calls)) {
      expect(url.startsWith('/management/api/')).toBe(true)
    }
    expect(requestedUrls(calls).some((url) => url.startsWith('/api/'))).toBe(false)
  })

  it('сводка показывает счётчики из GET /management/api/state без заранее заданных значений', async () => {
    const calls = renderAt(
      '/',
      consoleDataHandler({
        state: {
          activeScenario: 'NORMAL',
          tasksReceived: 0,
          operationsReceived: 0,
          executionsCompleted: 0,
          resultsPendingDelivery: 0,
        },
      }),
    )

    expect(await screen.findByText('Принято заданий (уникальных businessTaskId)')).toBeInTheDocument()
    const grid = document.querySelector('.stat-grid')
    expect(grid).not.toBeNull()
    expect(grid).toHaveTextContent('0')
    expect(grid).toHaveTextContent('NORMAL')
    expect(requestedUrls(calls).filter((url) => url.startsWith('/management/api/state'))).toHaveLength(1)
  })

  it('реестр заданий показывает таблицу со ссылками на карточки', async () => {
    renderAt(
      '/tasks',
      consoleDataHandler({
        tasks: pageOf([taskDetail(TASK_ID_A)]),
      }),
    )

    expect(await screen.findByRole('table')).toBeInTheDocument()
    const link = screen.getByRole('link', { name: TASK_ID_A })
    expect(link).toHaveAttribute('href', `/tasks/${TASK_ID_A}`)
  })

  it('пока сессия проверяется, защищённые маршруты показывают загрузку', () => {
    renderAt('/tasks', () => new Promise<Response>(() => {}))

    expect(screen.getByRole('status')).toHaveTextContent('Проверка сессии владельца')
    expect(screen.queryByRole('navigation')).not.toBeInTheDocument()
  })

  it('анонимный посетитель защищённого маршрута перенаправляется на страницу входа', async () => {
    const calls = renderAt('/tasks', async (url) =>
      url === '/management/api/me'
        ? apiErrorResponse(401, 'UNAUTHENTICATED', 'Сессия владельца отсутствует', url)
        : apiErrorResponse(404, 'NOT_FOUND', 'Неизвестный путь', url),
    )

    expect(await screen.findByRole('heading', { name: 'Вход владельца' })).toBeInTheDocument()
    expect(screen.getByLabelText(/логин владельца/i)).toBeInTheDocument()
    expect(screen.getByLabelText(/^пароль$/i)).toBeInTheDocument()
    expect(requestedUrls(calls)).toEqual(['/management/api/me'])
    expect(screen.queryByRole('navigation')).not.toBeInTheDocument()
  })

  it('сбой начального чтения сессии показывается ошибкой; повтор восстанавливает консоль', async () => {
    let meAttempts = 0
    renderAt('/tasks', async (url) => {
      if (url === '/management/api/me') {
        meAttempts += 1
        if (meAttempts === 1) {
          return Promise.reject(new TypeError('fetch failed'))
        }
        return jsonResponse({ login: 'owner' })
      }
      return consoleDataHandler({ tasks: pageOf([taskDetail(TASK_ID_A)]) })(url)
    })

    const alert = await screen.findByRole('alert')
    expect(alert).toHaveTextContent('Сетевой сбой')

    fireEvent.click(screen.getByRole('button', { name: 'Повторить' }))

    expect(await screen.findByRole('table')).toBeInTheDocument()
    expect(meAttempts).toBe(2)
  })

  it('вошедший владелец видит логин в шапке и кнопку выхода', async () => {
    renderAt('/', consoleDataHandler({ me: { login: 'owner-demo' } }))

    expect(await screen.findByText('owner-demo')).toBeInTheDocument()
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
