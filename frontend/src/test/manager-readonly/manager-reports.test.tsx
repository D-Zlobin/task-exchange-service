import { fireEvent, screen, waitFor, within } from '@testing-library/react'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { formatUtcAsLocal } from '../../api/datetime'
import { meAuthenticated, stubFetchRoutes } from '../auth-helpers'
import { renderAppAt } from '../render-app'
import { jsonResponse } from '../fetch-mock'
import {
  csvRequestUrls,
  csvRoute,
  executionReportItem,
  executionReportPage,
  MANAGER,
  reportRequestUrls,
  reportRoute,
  restoreBlobDownload,
  searchParamOf,
  stubBlobDownload,
  TASK_ID_2,
} from '../reports/helpers'

const FROM_ISO = '2026-12-08T00:00:00.000Z'
const TO_ISO = '2026-12-09T00:00:00.000Z'

beforeEach(() => {
  localStorage.clear()
})

afterEach(() => {
  restoreBlobDownload()
  vi.useRealTimers()
  vi.unstubAllGlobals()
})

describe('manager-readonly: отчёт фактического успеха руководителя', () => {
  it('область следует из роли: scope=mine в адресе не попадает ни в JSON, ни в CSV', async () => {
    const download = stubBlobDownload()
    const fetchMock = stubFetchRoutes(meAuthenticated(MANAGER), reportRoute(), csvRoute())

    renderAppAt('/reports/executions?scope=mine')

    expect(await screen.findByRole('heading', { name: 'Отчёт фактического успеха' })).toBeInTheDocument()
    expect(screen.getByText(/Общий отчёт по всем инициаторам/)).toBeInTheDocument()
    await waitFor(() => expect(reportRequestUrls(fetchMock)).toHaveLength(1))
    expect(searchParamOf(reportRequestUrls(fetchMock)[0], 'scope')).toBe('all')

    fireEvent.click(await screen.findByRole('button', { name: 'Выгрузить CSV' }))
    await waitFor(() => expect(csvRequestUrls(fetchMock)).toHaveLength(1))
    expect(searchParamOf(csvRequestUrls(fetchMock)[0], 'scope')).toBe('all')
    await waitFor(() => expect(download.createObjectURL).toHaveBeenCalled())
  })

  it('CSV выгружается с теми же областью и фильтрами периода/инициатора, что JSON-отчёт', async () => {
    const download = stubBlobDownload()
    const fetchMock = stubFetchRoutes(meAuthenticated(MANAGER), reportRoute(), csvRoute())

    renderAppAt(
      `/reports/executions?initiator=petr&from=${encodeURIComponent(FROM_ISO)}&to=${encodeURIComponent(TO_ISO)}&page=1`,
    )

    await waitFor(() => expect(reportRequestUrls(fetchMock)).toHaveLength(1))
    fireEvent.click(await screen.findByRole('button', { name: 'Выгрузить CSV' }))

    await waitFor(() => expect(csvRequestUrls(fetchMock)).toHaveLength(1))
    const csvUrl = csvRequestUrls(fetchMock)[0]
    const jsonUrl = reportRequestUrls(fetchMock)[0]
    for (const name of ['scope', 'initiator', 'from', 'to']) {
      expect(searchParamOf(csvUrl, name)).toBe(searchParamOf(jsonUrl, name))
    }
    expect(searchParamOf(csvUrl, 'scope')).toBe('all')
    expect(searchParamOf(csvUrl, 'initiator')).toBe('petr')
    expect(searchParamOf(csvUrl, 'from')).toBe(FROM_ISO)
    expect(searchParamOf(csvUrl, 'to')).toBe(TO_ISO)
    // Пагинация в CSV не передаётся.
    expect(searchParamOf(csvUrl, 'page')).toBeNull()
    expect(searchParamOf(csvUrl, 'size')).toBeNull()

    await waitFor(() => expect(download.createObjectURL).toHaveBeenCalled())
    expect(download.clicks).toHaveLength(1)
    expect(download.clicks[0].download).toBe('executions-2026-12-08.csv')
  })

  it('признак предшествующего ручного закрытия виден с датой и причиной', async () => {
    stubFetchRoutes(
      meAuthenticated(MANAGER),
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
                manualClosePreceded: false,
              }),
            ],
            totalElements: 2,
          }),
        ),
      ),
    )

    renderAppAt('/reports/executions')

    const items = await screen.findByRole('list', { name: 'Задания отчёта фактического успеха' })
    const view = within(items)
    expect(view.getByText('Было ручное закрытие')).toBeInTheDocument()
    expect(
      view.getByText(
        `Закрыто оператором до успеха — ${formatUtcAsLocal('2026-12-08T08:00:00Z')} · Причина: Внешний сервис долго не отвечал`,
      ),
    ).toBeInTheDocument()
    // Поздний успех показан как фактический успех; задание без закрытия — без чужих признаков.
    expect(view.getAllByText('Было ручное закрытие')).toHaveLength(1)
    expect(view.getByText('Квартальный отчёт')).toBeInTheDocument()
  })

  it('отчёт не содержит изменяющих действий: все запросы страницы — GET', async () => {
    const download = stubBlobDownload()
    const fetchMock = stubFetchRoutes(meAuthenticated(MANAGER), reportRoute(), csvRoute())

    renderAppAt('/reports/executions')

    await screen.findByRole('list', { name: 'Задания отчёта фактического успеха' })
    fireEvent.click(screen.getByRole('button', { name: 'Выгрузить CSV' }))
    await waitFor(() => expect(download.createObjectURL).toHaveBeenCalled())

    const methods = fetchMock.mock.calls.map(
      (call) => (call[1] as RequestInit | undefined)?.method ?? 'GET',
    )
    expect(new Set(methods)).toEqual(new Set(['GET']))
    const buttonNames = screen.getAllByRole('button').map((button) => button.textContent)
    expect(buttonNames.sort()).toEqual(['Выйти', 'Выгрузить CSV', 'Назад', 'Вперёд', 'Применить'].sort())
    expect(
      screen.queryByRole('button', { name: /Повторить|Закрыть|Запустить сверку|обработку|решённой/ }),
    ).not.toBeInTheDocument()
  })

  it('фильтры отчёта и выгрузка CSV доступны с клавиатуры', async () => {
    stubFetchRoutes(meAuthenticated(MANAGER), reportRoute(), csvRoute())

    renderAppAt('/reports/executions')

    await screen.findByRole('list', { name: 'Задания отчёта фактического успеха' })
    const focusable = [
      screen.getByLabelText('Инициатор'),
      screen.getByLabelText('Период от (локальное время)'),
      screen.getByLabelText('Период до (локальное время)'),
      screen.getByRole('button', { name: 'Применить' }),
      screen.getByRole('button', { name: 'Выгрузить CSV' }),
    ]
    for (const element of focusable) {
      expect(element).not.toHaveAttribute('tabindex', '-1')
      element.focus()
      expect(element).toHaveFocus()
    }
  })
})
