import { act, fireEvent, render, screen, waitFor, within } from '@testing-library/react'
import { MemoryRouter } from 'react-router-dom'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { AuthProvider } from '../../features/auth/AuthProvider'
import { ManagerDashboardPage } from '../../pages/ManagerDashboardPage'
import { DEMO_USERS, meAuthenticated, stubFetchRoutes } from '../auth-helpers'
import { jsonResponse } from '../fetch-mock'
import { dashboardBody, dashboardRoute, dashboardUrls } from './helpers'

/**
 * Маршрут /dashboard подключает координатор интеграции, поэтому тесты
 * рендерят страницу напрямую с собственным MemoryRouter и AuthProvider.
 */
function renderDashboardPage() {
  return render(
    <MemoryRouter initialEntries={['/dashboard']}>
      <AuthProvider>
        <ManagerDashboardPage />
      </AuthProvider>
    </MemoryRouter>,
  )
}

beforeEach(() => {
  localStorage.clear()
})

afterEach(() => {
  vi.useRealTimers()
  vi.unstubAllGlobals()
})

describe('manager-dashboard: сводная панель руководителя', () => {
  it('показывает все шесть показателей с доступными подписями и значениями', async () => {
    const fetchMock = stubFetchRoutes(meAuthenticated(DEMO_USERS.MANAGER), dashboardRoute())

    renderDashboardPage()

    const metrics = await screen.findByRole('list', { name: 'Показатели обмена' })
    expect(screen.getByRole('heading', { name: 'Сводная панель' })).toBeInTheDocument()
    const view = within(metrics)
    const expected: ReadonlyArray<readonly [string, string]> = [
      ['Всего заданий', '41'],
      ['Ожидают', '7'],
      ['Требуют действия', '3'],
      ['Закрыты оператором', '5'],
      ['Фактически успешны', '20'],
      ['Ошибка исполнения', '6'],
    ]
    for (const [label, value] of expected) {
      const card = view.getByText(label).closest('.dashboard-metric')
      expect(card).not.toBeNull()
      expect(within(card as HTMLElement).getByText(value)).toBeInTheDocument()
    }
    expect(view.getByText('Ожидают отправки, повтора или результата')).toBeInTheDocument()
    expect(
      view.getByText('Актуальный подтверждённый успешный фактический результат'),
    ).toBeInTheDocument()

    await waitFor(() => expect(dashboardUrls(fetchMock)).toHaveLength(1))
  })

  it('до ответа сервера показывает состояние загрузки без показателей', async () => {
    let resolveDashboard: (response: Response) => void = () => {}
    const pending = new Promise<Response>((resolve) => {
      resolveDashboard = resolve
    })
    stubFetchRoutes(meAuthenticated(DEMO_USERS.MANAGER), dashboardRoute(() => pending))

    renderDashboardPage()

    expect(await screen.findByText('Загрузка показателей…')).toBeInTheDocument()
    expect(screen.queryByRole('list', { name: 'Показатели обмена' })).not.toBeInTheDocument()

    resolveDashboard(jsonResponse(dashboardBody()))
    expect(await screen.findByRole('list', { name: 'Показатели обмена' })).toBeInTheDocument()
  })

  it('показатели со ссылкой ведут в общий реестр с точным фильтром', async () => {
    stubFetchRoutes(meAuthenticated(DEMO_USERS.MANAGER), dashboardRoute())

    renderDashboardPage()

    const metrics = await screen.findByRole('list', { name: 'Показатели обмена' })
    const view = within(metrics)
    expect(view.getByRole('link', { name: /Всего заданий/ })).toHaveAttribute('href', '/tasks')
    expect(view.getByRole('link', { name: /Требуют действия/ })).toHaveAttribute(
      'href',
      '/tasks?exchangeState=ACTION_REQUIRED',
    )
    expect(view.getByRole('link', { name: /Закрыты оператором/ })).toHaveAttribute(
      'href',
      '/tasks?exchangeState=MANUALLY_CLOSED',
    )
    expect(view.getByRole('link', { name: /Фактически успешны/ })).toHaveAttribute(
      'href',
      '/tasks?actualOutcome=SUCCESS',
    )
    expect(view.getByRole('link', { name: /Ошибка исполнения/ })).toHaveAttribute(
      'href',
      '/tasks?actualOutcome=FAILURE',
    )
    // «Ожидают» объединяет три состояния обмена: точного фильтра реестра нет,
    // поэтому показатель не подменяется приблизительной ссылкой.
    expect(view.queryByRole('link', { name: /^Ожидают/ })).not.toBeInTheDocument()
  })

  it('даёт навигацию к существующим read-only разделам без новых маршрутов', async () => {
    stubFetchRoutes(meAuthenticated(DEMO_USERS.MANAGER), dashboardRoute())

    renderDashboardPage()

    const sections = await screen.findByRole('navigation', { name: 'Разделы наблюдения' })
    const view = within(sections)
    expect(view.getByRole('link', { name: /Входящие ошибки/ })).toHaveAttribute(
      'href',
      '/inbound-errors',
    )
    expect(view.getByRole('link', { name: /Внешний сервис/ })).toHaveAttribute(
      'href',
      '/external-service',
    )
    expect(view.getByRole('link', { name: /Отчёт фактического успеха/ })).toHaveAttribute(
      'href',
      '/reports/executions',
    )
  })

  it('не содержит изменяющих действий: ни кнопок, ни ссылок на создание или управление', async () => {
    stubFetchRoutes(meAuthenticated(DEMO_USERS.MANAGER), dashboardRoute())

    renderDashboardPage()

    await screen.findByRole('list', { name: 'Показатели обмена' })
    expect(screen.queryAllByRole('button')).toHaveLength(0)
    const allowedPrefixes = ['/tasks', '/inbound-errors', '/external-service', '/reports/executions']
    for (const link of screen.getAllByRole('link')) {
      const href = link.getAttribute('href') ?? ''
      expect(
        allowedPrefixes.some((prefix) => href === prefix || href.startsWith(`${prefix}?`)),
      ).toBe(true)
    }
    expect(
      screen.queryByRole('link', { name: /Создать|Новое задание|Закрыть|Запустить|Разрешить/ }),
    ).not.toBeInTheDocument()
  })

  it('ошибка загрузки показывается явно, повтор перечитывает показатели', async () => {
    let attempts = 0
    const fetchMock = stubFetchRoutes(
      meAuthenticated(DEMO_USERS.MANAGER),
      dashboardRoute(() => {
        attempts += 1
        return attempts === 1
          ? jsonResponse(
              {
                timestamp: '2026-12-08T10:00:00Z',
                status: 500,
                code: 'INTERNAL_ERROR',
                message: 'Внутренняя ошибка сервера',
                path: '/api/dashboard',
              },
              500,
            )
          : jsonResponse(dashboardBody())
      }),
    )

    renderDashboardPage()

    const alert = await screen.findByRole('alert')
    expect(alert).toHaveTextContent('Внутренняя ошибка сервера')
    expect(screen.queryByRole('list', { name: 'Показатели обмена' })).not.toBeInTheDocument()
    expect(screen.queryByText('Всего заданий')).not.toBeInTheDocument()

    fireEvent.click(screen.getByRole('button', { name: 'Повторить загрузку' }))

    expect(await screen.findByRole('list', { name: 'Показатели обмена' })).toBeInTheDocument()
    await waitFor(() => expect(dashboardUrls(fetchMock)).toHaveLength(2))
  })

  it('сетевой сбой не подменяется нулевыми показателями', async () => {
    stubFetchRoutes(
      meAuthenticated(DEMO_USERS.MANAGER),
      dashboardRoute(() => Promise.reject(new TypeError('fetch failed'))),
    )

    renderDashboardPage()

    const alert = await screen.findByRole('alert')
    expect(alert).toHaveTextContent('Сбой связи с сервером')
    expect(screen.queryByText('Всего заданий')).not.toBeInTheDocument()
  })

  it('все ссылки панели доступны с клавиатуры и получают фокус', async () => {
    stubFetchRoutes(meAuthenticated(DEMO_USERS.MANAGER), dashboardRoute())

    renderDashboardPage()

    await screen.findByRole('list', { name: 'Показатели обмена' })
    const links = screen.getAllByRole('link')
    expect(links.length).toBeGreaterThan(0)
    for (const link of links) {
      expect(link).not.toHaveAttribute('tabindex', '-1')
      link.focus()
      expect(link).toHaveFocus()
    }
  })

  it('короткий опрос обновляет показатели и останавливается после unmount', async () => {
    vi.useFakeTimers()
    const fetchMock = stubFetchRoutes(meAuthenticated(DEMO_USERS.MANAGER), dashboardRoute())

    const view = renderDashboardPage()

    await act(async () => {
      await vi.advanceTimersByTimeAsync(0)
    })
    expect(dashboardUrls(fetchMock)).toHaveLength(1)
    expect(screen.getByRole('list', { name: 'Показатели обмена' })).toBeInTheDocument()

    await act(async () => {
      await vi.advanceTimersByTimeAsync(5000)
    })
    expect(dashboardUrls(fetchMock)).toHaveLength(2)

    view.unmount()
    await act(async () => {
      await vi.advanceTimersByTimeAsync(15000)
    })
    expect(dashboardUrls(fetchMock)).toHaveLength(2)
  })

  it.each(['INITIATOR', 'OPERATOR'] as const)(
    '%s видит честную заглушку без запроса показателей',
    async (role) => {
      const fetchMock = stubFetchRoutes(meAuthenticated(DEMO_USERS[role]))

      renderDashboardPage()

      expect(await screen.findByRole('heading', { name: 'Сводная панель' })).toBeInTheDocument()
      expect(screen.getByText('Placeholder / Заглушка')).toBeInTheDocument()
      expect(screen.queryByRole('list', { name: 'Показатели обмена' })).not.toBeInTheDocument()
      expect(dashboardUrls(fetchMock)).toHaveLength(0)
    },
  )
})
