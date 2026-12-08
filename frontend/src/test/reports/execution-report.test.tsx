import { fireEvent, render, screen, waitFor, within } from '@testing-library/react'
import { MemoryRouter, Route, Routes } from 'react-router-dom'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { formatUtcAsLocal } from '../../api/datetime'
import { AuthProvider } from '../../features/auth/AuthProvider'
import { utcIsoToLocalInputValue } from '../../features/reports/report-params'
import { ExecutionReportPage } from '../../pages/ExecutionReportPage'
import { meAuthenticated, stubFetchRoutes } from '../auth-helpers'
import { jsonResponse } from '../fetch-mock'
import {
  executionReportItem,
  executionReportPage,
  INITIATOR,
  MANAGER,
  OPERATOR,
  reportRequestUrls,
  reportRoute,
  reportServerError,
  searchParamOf,
  TASK_ID_1,
  TASK_ID_2,
} from './helpers'

function renderReport(initialEntry = '/reports/executions') {
  return render(
    <MemoryRouter initialEntries={[initialEntry]}>
      <AuthProvider>
        <Routes>
          <Route path="/reports/executions" element={<ExecutionReportPage />} />
        </Routes>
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

describe('execution-report: области по ролям', () => {
  it('инициатор всегда получает scope=mine и не видит фильтр по инициатору', async () => {
    const fetchMock = stubFetchRoutes(meAuthenticated(INITIATOR), reportRoute())

    renderReport()

    expect(await screen.findByRole('heading', { name: 'Отчёт фактического успеха' })).toBeInTheDocument()
    expect(screen.getByText(/Отчёт по вашим заданиям/)).toBeInTheDocument()
    expect(screen.queryByLabelText('Инициатор')).not.toBeInTheDocument()

    await waitFor(() => expect(reportRequestUrls(fetchMock)).toHaveLength(1))
    const url = reportRequestUrls(fetchMock)[0]
    expect(searchParamOf(url, 'scope')).toBe('mine')
    expect(searchParamOf(url, 'initiator')).toBeNull()
    expect(searchParamOf(url, 'page')).toBe('0')
    expect(searchParamOf(url, 'size')).toBe('20')
  })

  it('инициатор не может подменить scope или добавить чужого инициатора через адрес', async () => {
    const fetchMock = stubFetchRoutes(meAuthenticated(INITIATOR), reportRoute())

    renderReport('/reports/executions?scope=all&initiator=ivan&page=1')

    await waitFor(() => expect(reportRequestUrls(fetchMock)).toHaveLength(1))
    const url = reportRequestUrls(fetchMock)[0]
    expect(searchParamOf(url, 'scope')).toBe('mine')
    expect(searchParamOf(url, 'initiator')).toBeNull()
    expect(searchParamOf(url, 'page')).toBe('1')
    expect(screen.queryByLabelText('Инициатор')).not.toBeInTheDocument()
  })

  it('оператор получает общий отчёт scope=all и фильтрует по инициатору', async () => {
    const fetchMock = stubFetchRoutes(meAuthenticated(OPERATOR), reportRoute())

    renderReport('/reports/executions?page=1')

    expect(await screen.findByText(/Общий отчёт по всем инициаторам/)).toBeInTheDocument()
    await waitFor(() => expect(reportRequestUrls(fetchMock)).toHaveLength(1))
    expect(searchParamOf(reportRequestUrls(fetchMock)[0], 'scope')).toBe('all')

    fireEvent.change(screen.getByLabelText('Инициатор'), { target: { value: 'ivan' } })
    fireEvent.click(screen.getByRole('button', { name: 'Применить' }))

    await waitFor(() => expect(reportRequestUrls(fetchMock)).toHaveLength(2))
    const url = reportRequestUrls(fetchMock)[1]
    expect(searchParamOf(url, 'scope')).toBe('all')
    expect(searchParamOf(url, 'initiator')).toBe('ivan')
    expect(searchParamOf(url, 'page')).toBe('0')
  })

  it('руководитель получает общий отчёт с фильтрами периода и инициатора', async () => {
    const fetchMock = stubFetchRoutes(meAuthenticated(MANAGER), reportRoute())

    renderReport()

    expect(await screen.findByLabelText('Инициатор')).toBeInTheDocument()
    expect(screen.getByLabelText('Период от (локальное время)')).toBeInTheDocument()
    expect(screen.getByLabelText('Период до (локальное время)')).toBeInTheDocument()

    await waitFor(() => expect(reportRequestUrls(fetchMock)).toHaveLength(1))
    expect(searchParamOf(reportRequestUrls(fetchMock)[0], 'scope')).toBe('all')

    fireEvent.change(screen.getByLabelText('Период от (локальное время)'), {
      target: { value: '2026-12-08T09:00' },
    })
    fireEvent.change(screen.getByLabelText('Период до (локальное время)'), {
      target: { value: '2026-12-09T18:30' },
    })
    fireEvent.change(screen.getByLabelText('Инициатор'), { target: { value: 'petr' } })
    fireEvent.click(screen.getByRole('button', { name: 'Применить' }))

    await waitFor(() => expect(reportRequestUrls(fetchMock)).toHaveLength(2))
    const url = reportRequestUrls(fetchMock)[1]
    expect(searchParamOf(url, 'scope')).toBe('all')
    expect(searchParamOf(url, 'initiator')).toBe('petr')
    expect(searchParamOf(url, 'from')).toBe(new Date('2026-12-08T09:00').toISOString())
    expect(searchParamOf(url, 'to')).toBe(new Date('2026-12-09T18:30').toISOString())
  })
})

describe('execution-report: отображение результата', () => {
  it('показывает occurredAt/succeededAt и поясняет, что приём и закрытие успехом не считаются', async () => {
    stubFetchRoutes(
      meAuthenticated(OPERATOR),
      reportRoute(() =>
        jsonResponse(
          executionReportPage({
            content: [
              executionReportItem({ occurredAt: '2026-12-08T09:30:00Z', succeededAt: '2026-12-08T09:31:05Z' }),
            ],
          }),
        ),
      ),
    )

    renderReport()

    expect(
      await screen.findByText(/приём задания и ручное закрытие успехом не считаются/),
    ).toBeInTheDocument()
    const items = screen.getByRole('list', { name: 'Задания отчёта фактического успеха' })
    const view = within(items)
    expect(view.getByText('Месячная выгрузка')).toBeInTheDocument()
    expect(view.getByText(`Задание ${TASK_ID_1} · Инициатор initiator`)).toBeInTheDocument()
    expect(
      view.getByText(
        `Фактический успех: ${formatUtcAsLocal('2026-12-08T09:30:00Z')} · Получен: ${formatUtcAsLocal('2026-12-08T09:31:05Z')}`,
      ),
    ).toBeInTheDocument()
    // Без предшествующего закрытия ни бейджа, ни данных закрытия нет.
    expect(view.queryByText('Было ручное закрытие')).not.toBeInTheDocument()
    expect(view.queryByText(/Закрыто оператором до успеха/)).not.toBeInTheDocument()
  })

  it('задание с предшествующим ручным закрытием показывает дату и причину закрытия', async () => {
    stubFetchRoutes(
      meAuthenticated(OPERATOR),
      reportRoute(() =>
        jsonResponse(
          executionReportPage({
            content: [
              executionReportItem({
                manualClosePreceded: true,
                manualClosedAt: '2026-12-08T08:00:00Z',
                manualCloseReason: 'Внешний сервис долго не отвечал',
              }),
              executionReportItem({
                businessTaskId: TASK_ID_2,
                title: 'Квартальный отчёт',
                occurredAt: '2026-12-07T15:00:00Z',
                succeededAt: '2026-12-07T15:01:00Z',
                manualClosePreceded: false,
              }),
            ],
            totalElements: 2,
          }),
        ),
      ),
    )

    renderReport()

    const items = await screen.findByRole('list', { name: 'Задания отчёта фактического успеха' })
    const view = within(items)
    expect(view.getByText('Было ручное закрытие')).toBeInTheDocument()
    expect(
      view.getByText(
        `Закрыто оператором до успеха — ${formatUtcAsLocal('2026-12-08T08:00:00Z')} · Причина: Внешний сервис долго не отвечал`,
      ),
    ).toBeInTheDocument()
    // Поздний успех всё равно показан как фактический успех.
    expect(
      view.getByText(
        `Фактический успех: ${formatUtcAsLocal('2026-12-08T09:30:00Z')} · Получен: ${formatUtcAsLocal('2026-12-08T09:31:05Z')}`,
      ),
    ).toBeInTheDocument()
    // Задание без закрытия не получает чужих признаков.
    expect(view.getAllByText('Было ручное закрытие')).toHaveLength(1)
  })

  it('пагинация запрашивает следующую страницу', async () => {
    const fetchMock = stubFetchRoutes(
      meAuthenticated(OPERATOR),
      reportRoute((url) =>
        jsonResponse(
          executionReportPage({
            page: Number(searchParamOf(url, 'page') ?? '0'),
            totalElements: 21,
            totalPages: 2,
          }),
        ),
      ),
    )

    renderReport()

    expect(await screen.findByRole('button', { name: 'Назад' })).toBeDisabled()
    fireEvent.click(screen.getByRole('button', { name: 'Вперёд' }))

    await waitFor(() => expect(reportRequestUrls(fetchMock)).toHaveLength(2))
    expect(searchParamOf(reportRequestUrls(fetchMock)[1], 'page')).toBe('1')
    await waitFor(() => expect(screen.getByRole('button', { name: 'Назад' })).toBeEnabled())
  })

  it('восстанавливает фильтры и страницу из query-строки адреса', async () => {
    const fromIso = '2026-12-08T00:00:00.000Z'
    const toIso = '2026-12-09T00:00:00.000Z'
    const fetchMock = stubFetchRoutes(meAuthenticated(OPERATOR), reportRoute())

    renderReport(
      `/reports/executions?initiator=ivan&from=${encodeURIComponent(fromIso)}&to=${encodeURIComponent(toIso)}&page=1`,
    )

    expect(await screen.findByLabelText('Инициатор')).toHaveValue('ivan')
    expect(screen.getByLabelText('Период от (локальное время)')).toHaveValue(utcIsoToLocalInputValue(fromIso))
    expect(screen.getByLabelText('Период до (локальное время)')).toHaveValue(utcIsoToLocalInputValue(toIso))

    await waitFor(() => expect(reportRequestUrls(fetchMock)).toHaveLength(1))
    const url = reportRequestUrls(fetchMock)[0]
    expect(searchParamOf(url, 'initiator')).toBe('ivan')
    expect(searchParamOf(url, 'from')).toBe(fromIso)
    expect(searchParamOf(url, 'to')).toBe(toIso)
    expect(searchParamOf(url, 'page')).toBe('1')
  })

  it('недопустимые параметры адреса опускаются к значениям по умолчанию', async () => {
    const fetchMock = stubFetchRoutes(meAuthenticated(OPERATOR), reportRoute())

    renderReport('/reports/executions?from=not-a-date&to=%20&page=-3')

    await waitFor(() => expect(reportRequestUrls(fetchMock)).toHaveLength(1))
    const url = reportRequestUrls(fetchMock)[0]
    expect(searchParamOf(url, 'from')).toBeNull()
    expect(searchParamOf(url, 'to')).toBeNull()
    expect(searchParamOf(url, 'page')).toBe('0')
  })
})

describe('execution-report: состояния чтения', () => {
  it('пустой отчёт без фильтров и с фильтрами показывает разные пустые состояния', async () => {
    stubFetchRoutes(
      meAuthenticated(OPERATOR),
      reportRoute(() => jsonResponse(executionReportPage({ content: [], totalElements: 0, totalPages: 0 }))),
    )

    renderReport()

    expect(await screen.findByText('Фактических успехов не найдено')).toBeInTheDocument()
    expect(
      screen.getByText(/после подтверждённого успешного фактического результата/),
    ).toBeInTheDocument()
  })

  it('пустой результат при активных фильтрах предлагает изменить запрос', async () => {
    stubFetchRoutes(
      meAuthenticated(OPERATOR),
      reportRoute(() => jsonResponse(executionReportPage({ content: [], totalElements: 0, totalPages: 0 }))),
    )

    renderReport('/reports/executions?initiator=ivan')

    expect(await screen.findByText('Фактических успехов не найдено')).toBeInTheDocument()
    expect(screen.getByText(/Попробуйте изменить период или фильтр по инициатору/)).toBeInTheDocument()
  })

  it('состояние загрузки показывается до получения отчёта', async () => {
    let resolveReport: ((response: Response) => void) | null = null
    const gate = new Promise<Response>((resolve) => {
      resolveReport = resolve
    })
    stubFetchRoutes(meAuthenticated(OPERATOR), reportRoute(() => gate))

    renderReport()

    expect(await screen.findByText('Формирование отчёта…')).toBeInTheDocument()

    resolveReport!(jsonResponse(executionReportPage()))
    expect(await screen.findByRole('list', { name: 'Задания отчёта фактического успеха' })).toBeInTheDocument()
  })

  it('ошибка чтения показывается явно и повторная попытка перечитывает отчёт', async () => {
    let attempts = 0
    const fetchMock = stubFetchRoutes(
      meAuthenticated(OPERATOR),
      reportRoute(() => {
        attempts += 1
        return attempts === 1 ? reportServerError() : jsonResponse(executionReportPage())
      }),
    )

    renderReport()

    const alert = await screen.findByRole('alert')
    expect(alert).toHaveTextContent('Не удалось загрузить данные')
    expect(alert).toHaveTextContent('Внутренняя ошибка сервера')
    expect(screen.queryByText('Фактических успехов не найдено')).not.toBeInTheDocument()

    fireEvent.click(screen.getByRole('button', { name: 'Повторить загрузку' }))

    expect(await screen.findByRole('list', { name: 'Задания отчёта фактического успеха' })).toBeInTheDocument()
    await waitFor(() => expect(reportRequestUrls(fetchMock)).toHaveLength(2))
  })

  it('сетевой сбой не подменяется пустым отчётом', async () => {
    stubFetchRoutes(
      meAuthenticated(OPERATOR),
      reportRoute(() => Promise.reject(new TypeError('fetch failed'))),
    )

    renderReport()

    const alert = await screen.findByRole('alert')
    expect(alert).toHaveTextContent('Сбой связи с сервером')
    expect(alert).toHaveTextContent('Проверьте соединение и повторите попытку.')
    expect(screen.queryByText('Фактических успехов не найдено')).not.toBeInTheDocument()
  })
})