import { fireEvent, render, screen, waitFor } from '@testing-library/react'
import { MemoryRouter, Route, Routes } from 'react-router-dom'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { AuthProvider } from '../../features/auth/AuthProvider'
import { ExecutionReportPage } from '../../pages/ExecutionReportPage'
import { meAuthenticated, stubFetchRoutes } from '../auth-helpers'
import {
  csvRequestUrls,
  csvRoute,
  csvServerError,
  csvSuccessResponse,
  executionReportPage,
  INITIATOR,
  OPERATOR,
  reportRequestUrls,
  reportRoute,
  restoreBlobDownload,
  searchParamOf,
  stubBlobDownload,
} from './helpers'
import { jsonResponse } from '../fetch-mock'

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

const FROM_ISO = '2026-12-08T00:00:00.000Z'
const TO_ISO = '2026-12-09T00:00:00.000Z'

beforeEach(() => {
  localStorage.clear()
})

afterEach(() => {
  restoreBlobDownload()
  vi.restoreAllMocks()
  vi.unstubAllGlobals()
})

describe('execution-report: выгрузка CSV', () => {
  it('CSV оператора выгружается с теми же областью и фильтрами, что JSON-отчёт', async () => {
    const download = stubBlobDownload()
    const fetchMock = stubFetchRoutes(meAuthenticated(OPERATOR), reportRoute(), csvRoute())

    renderReport(
      `/reports/executions?initiator=ivan&from=${encodeURIComponent(FROM_ISO)}&to=${encodeURIComponent(TO_ISO)}&page=1`,
    )

    await waitFor(() => expect(reportRequestUrls(fetchMock)).toHaveLength(1))
    fireEvent.click(await screen.findByRole('button', { name: 'Выгрузить CSV' }))

    await waitFor(() => expect(csvRequestUrls(fetchMock)).toHaveLength(1))
    const csvUrl = csvRequestUrls(fetchMock)[0]
    const jsonUrl = reportRequestUrls(fetchMock)[0]
    // Те же область и фильтры, что у JSON-отчёта.
    expect(searchParamOf(csvUrl, 'scope')).toBe(searchParamOf(jsonUrl, 'scope'))
    expect(searchParamOf(csvUrl, 'initiator')).toBe(searchParamOf(jsonUrl, 'initiator'))
    expect(searchParamOf(csvUrl, 'from')).toBe(searchParamOf(jsonUrl, 'from'))
    expect(searchParamOf(csvUrl, 'to')).toBe(searchParamOf(jsonUrl, 'to'))
    expect(searchParamOf(csvUrl, 'scope')).toBe('all')
    expect(searchParamOf(csvUrl, 'initiator')).toBe('ivan')
    // Пагинация и сортировка в CSV не передаются.
    expect(searchParamOf(csvUrl, 'page')).toBeNull()
    expect(searchParamOf(csvUrl, 'size')).toBeNull()
    expect(searchParamOf(csvUrl, 'sort')).toBeNull()

    // Blob скачан под именем из Content-Disposition, ссылка отозвана.
    await waitFor(() => expect(download.createObjectURL).toHaveBeenCalledWith(expect.any(Blob)))
    expect(download.clicks).toHaveLength(1)
    expect(download.clicks[0].download).toBe('executions-2026-12-08.csv')
    expect(download.clicks[0].href).toBe('blob:mock-url')
    expect(download.revokeObjectURL).toHaveBeenCalledWith('blob:mock-url')
  })

  it('CSV инициатора всегда scope=mine без фильтра по инициатору', async () => {
    const download = stubBlobDownload()
    const fetchMock = stubFetchRoutes(meAuthenticated(INITIATOR), reportRoute(), csvRoute())

    renderReport('/reports/executions?scope=all&initiator=ivan')

    await waitFor(() => expect(reportRequestUrls(fetchMock)).toHaveLength(1))
    fireEvent.click(await screen.findByRole('button', { name: 'Выгрузить CSV' }))

    await waitFor(() => expect(csvRequestUrls(fetchMock)).toHaveLength(1))
    const csvUrl = csvRequestUrls(fetchMock)[0]
    expect(searchParamOf(csvUrl, 'scope')).toBe('mine')
    expect(searchParamOf(csvUrl, 'initiator')).toBeNull()
    await waitFor(() => expect(download.createObjectURL).toHaveBeenCalled())
  })

  it('имя файла читается из RFC 5987 filename*', async () => {
    const download = stubBlobDownload()
    stubFetchRoutes(
      meAuthenticated(OPERATOR),
      reportRoute(),
      csvRoute(() =>
        csvSuccessResponse('a,b\n', "attachment; filename*=UTF-8''executions-2026-12-09.csv"),
      ),
    )

    renderReport()

    fireEvent.click(await screen.findByRole('button', { name: 'Выгрузить CSV' }))

    await waitFor(() => expect(download.clicks).toHaveLength(1))
    expect(download.clicks[0].download).toBe('executions-2026-12-09.csv')
  })

  it('без Content-Disposition используется запасное имя файла', async () => {
    const download = stubBlobDownload()
    stubFetchRoutes(
      meAuthenticated(OPERATOR),
      reportRoute(),
      csvRoute(() => csvSuccessResponse('a,b\n', null)),
    )

    renderReport()

    fireEvent.click(await screen.findByRole('button', { name: 'Выгрузить CSV' }))

    await waitFor(() => expect(download.clicks).toHaveLength(1))
    expect(download.clicks[0].download).toBe('executions-report.csv')
  })

  it('ошибка экспорта отлична от ошибки чтения и не скрывает загруженный отчёт', async () => {
    const download = stubBlobDownload()
    stubFetchRoutes(
      meAuthenticated(OPERATOR),
      reportRoute(),
      csvRoute(() => csvServerError('Хранилище отчётов недоступно')),
    )

    renderReport()

    expect(await screen.findByRole('list', { name: 'Задания отчёта фактического успеха' })).toBeInTheDocument()
    fireEvent.click(screen.getByRole('button', { name: 'Выгрузить CSV' }))

    const alert = await screen.findByRole('alert')
    expect(alert).toHaveTextContent('Не удалось выгрузить CSV')
    expect(alert).toHaveTextContent('Хранилище отчётов недоступно')
    expect(alert).toHaveTextContent('Код ошибки: INTERNAL_ERROR')
    // Ошибка чтения отчёта при этом не показывается, данные остаются.
    expect(screen.queryByText('Не удалось загрузить данные')).not.toBeInTheDocument()
    expect(screen.getByRole('list', { name: 'Задания отчёта фактического успеха' })).toBeInTheDocument()
    expect(download.createObjectURL).not.toHaveBeenCalled()
    expect(screen.getByRole('button', { name: 'Выгрузить CSV' })).toBeEnabled()
  })

  it('сетевой сбой экспорта показывает ошибку связи без скачивания', async () => {
    const download = stubBlobDownload()
    stubFetchRoutes(
      meAuthenticated(OPERATOR),
      reportRoute(),
      csvRoute(() => Promise.reject(new TypeError('fetch failed'))),
    )

    renderReport()

    fireEvent.click(await screen.findByRole('button', { name: 'Выгрузить CSV' }))

    const alert = await screen.findByRole('alert')
    expect(alert).toHaveTextContent('Не удалось выгрузить CSV')
    expect(alert).toHaveTextContent('Проверьте соединение и повторите попытку.')
    expect(download.createObjectURL).not.toHaveBeenCalled()
    expect(download.clicks).toHaveLength(0)
  })

  it('повторный клик до ответа сервера не отправляет второй экспорт', async () => {
    const download = stubBlobDownload()
    let resolveCsv: ((response: Response) => void) | null = null
    const gate = new Promise<Response>((resolve) => {
      resolveCsv = resolve
    })
    const fetchMock = stubFetchRoutes(
      meAuthenticated(OPERATOR),
      reportRoute(),
      csvRoute(() => gate),
    )

    renderReport()

    fireEvent.click(await screen.findByRole('button', { name: 'Выгрузить CSV' }))
    expect(await screen.findByRole('button', { name: 'Выгрузка…' })).toBeDisabled()
    fireEvent.click(screen.getByRole('button', { name: 'Выгрузка…' }))

    expect(csvRequestUrls(fetchMock)).toHaveLength(1)

    resolveCsv!(csvSuccessResponse())
    await waitFor(() => expect(download.createObjectURL).toHaveBeenCalled())
    expect(csvRequestUrls(fetchMock)).toHaveLength(1)
    expect(screen.getByRole('button', { name: 'Выгрузить CSV' })).toBeEnabled()
  })

  it('пустой отчёт всё равно позволяет выгрузить CSV с теми же фильтрами', async () => {
    const download = stubBlobDownload()
    const fetchMock = stubFetchRoutes(
      meAuthenticated(OPERATOR),
      reportRoute(() => jsonResponse(executionReportPage({ content: [], totalElements: 0, totalPages: 0 }))),
      csvRoute(),
    )

    renderReport('/reports/executions?initiator=ivan')

    expect(await screen.findByText('Фактических успехов не найдено')).toBeInTheDocument()
    fireEvent.click(screen.getByRole('button', { name: 'Выгрузить CSV' }))

    await waitFor(() => expect(csvRequestUrls(fetchMock)).toHaveLength(1))
    expect(searchParamOf(csvRequestUrls(fetchMock)[0], 'initiator')).toBe('ivan')
    await waitFor(() => expect(download.createObjectURL).toHaveBeenCalled())
  })
})