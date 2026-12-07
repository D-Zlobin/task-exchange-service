import { render, screen } from '@testing-library/react'
import { MemoryRouter } from 'react-router-dom'
import { describe, expect, it, vi } from 'vitest'
import { AppRoutes } from '../App'

function renderAt(path: string) {
  const fetchMock = vi.fn((_input: RequestInfo | URL) => new Promise<Response>(() => {}))
  vi.stubGlobal('fetch', fetchMock)
  render(
    <MemoryRouter initialEntries={[path]}>
      <AppRoutes />
    </MemoryRouter>,
  )
  return fetchMock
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
    ['/login', 'Вход владельца', 'POST /management/api/auth/login'],
  ])('маршрут %s показывает заглушку «%s» со связанным endpoint', (path, heading, endpoint) => {
    renderAt(path)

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
    ['/login'],
  ])('открытие маршрута %s не выполняет сетевых запросов', (path) => {
    const fetchMock = renderAt(path)

    expect(fetchMock).not.toHaveBeenCalled()
    expect(screen.queryByRole('table')).not.toBeInTheDocument()
    expect(screen.queryByRole('button')).not.toBeInTheDocument()
  })

  it('карточка задания показывает UUID из адреса и ничего не запрашивает', () => {
    const fetchMock = renderAt(`/tasks/${TASK_ID}`)

    expect(screen.getByText(TASK_ID, { selector: 'code' })).toBeInTheDocument()
    expect(fetchMock).not.toHaveBeenCalled()
  })

  it('страница входа — заглушка без формы и без управляющих элементов', () => {
    const fetchMock = renderAt('/login')

    expect(screen.queryByRole('textbox')).not.toBeInTheDocument()
    expect(screen.queryByLabelText(/пароль/i)).not.toBeInTheDocument()
    expect(fetchMock).not.toHaveBeenCalled()
  })

  it('неизвестный маршрут показывает страницу 404', () => {
    renderAt('/no-such-route')

    expect(screen.getByRole('heading', { name: 'Страница не найдена' })).toBeInTheDocument()
  })

  it('навигация содержит ссылки на все разделы консоли', () => {
    renderAt('/')

    const nav = screen.getByRole('navigation')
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
      ['Вход владельца', '/login'],
    ])
  })
})
