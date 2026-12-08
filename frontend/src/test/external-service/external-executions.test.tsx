import { fireEvent, render, screen, waitFor, within } from '@testing-library/react'
import { MemoryRouter, Route, Routes, useSearchParams } from 'react-router-dom'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { ExternalServiceExecutionsPage } from '../../pages/ExternalServiceExecutionsPage'
import { stubFetchRoutes } from '../auth-helpers'
import { jsonResponse } from '../fetch-mock'
import {
  externalExecution,
  externalExecutionPage,
  externalExecutionsRoute,
  externalJournalUrls,
  externalReadError,
  searchParamOf,
  TASK_ID_1,
  TASK_ID_2,
} from './helpers'

const JOURNAL_PATH = '/api/external-service/executions'

function SearchParamsProbe() {
  const [searchParams] = useSearchParams()
  return <output data-testid="search-params">{searchParams.toString()}</output>
}

function renderExecutions(initialEntry = '/external-service/executions') {
  return render(
    <MemoryRouter initialEntries={[initialEntry]}>
      <SearchParamsProbe />
      <Routes>
        <Route path="/external-service/executions" element={<ExternalServiceExecutionsPage />} />
      </Routes>
    </MemoryRouter>,
  )
}

function journalUrls(fetchMock: ReturnType<typeof vi.fn>): string[] {
  return externalJournalUrls(fetchMock, JOURNAL_PATH)
}

function lastJournalUrl(fetchMock: ReturnType<typeof vi.fn>): string {
  const urls = journalUrls(fetchMock)
  return urls[urls.length - 1]
}

beforeEach(() => {
  localStorage.clear()
})

afterEach(() => {
  vi.useRealTimers()
  vi.unstubAllGlobals()
})

describe('external-service: журнал внешних исполнений', () => {
  it('показывает независимые исполнения со ссылками на задания', async () => {
    const fetchMock = stubFetchRoutes(
      externalExecutionsRoute(() =>
        jsonResponse(
          externalExecutionPage({
            content: [
              externalExecution(),
              externalExecution({
                executionId: 42,
                businessTaskId: TASK_ID_2,
                outcome: 'FAILURE',
                occurredAt: '2026-12-08T11:01:00Z',
              }),
            ],
            totalElements: 2,
          }),
        ),
      ),
    )

    renderExecutions()

    expect(await screen.findByRole('heading', { name: 'Внешние исполнения' })).toBeInTheDocument()
    expect(screen.getByText(/одно задание исполняется не более одного раза/)).toBeInTheDocument()
    const items = screen.getByRole('list', { name: 'Внешние исполнения' })
    const view = within(items)
    expect(view.getByText('41')).toBeInTheDocument()
    expect(view.getByText('42')).toBeInTheDocument()
    expect(view.getByText('Успешно')).toBeInTheDocument()
    expect(view.getByText('Ошибка исполнения')).toBeInTheDocument()
    expect(view.getByRole('link', { name: TASK_ID_1 })).toHaveAttribute(
      'href',
      `/external-service/tasks/${TASK_ID_1}`,
    )

    await waitFor(() => expect(journalUrls(fetchMock)).toHaveLength(1))
    const url = journalUrls(fetchMock)[0]
    expect(searchParamOf(url, 'sort')).toBe('occurredAt,desc')
    expect(searchParamOf(url, 'page')).toBe('0')
    expect(searchParamOf(url, 'size')).toBe('20')
  })

  it('фильтр по исходу исполнения отправляет outcome и сбрасывает страницу', async () => {
    const fetchMock = stubFetchRoutes(externalExecutionsRoute())

    renderExecutions('/external-service/executions?page=1')

    await waitFor(() => expect(journalUrls(fetchMock)).toHaveLength(1))
    fireEvent.change(screen.getByLabelText('Исход исполнения'), { target: { value: 'FAILURE' } })

    await waitFor(() => expect(journalUrls(fetchMock)).toHaveLength(2))
    const url = lastJournalUrl(fetchMock)
    expect(searchParamOf(url, 'outcome')).toBe('FAILURE')
    expect(searchParamOf(url, 'page')).toBe('0')
    expect(screen.getByTestId('search-params')).toHaveTextContent('outcome=FAILURE')
  })

  it('фильтр по заданию валидирует UUID до запроса', async () => {
    const fetchMock = stubFetchRoutes(externalExecutionsRoute())

    renderExecutions()

    await waitFor(() => expect(journalUrls(fetchMock)).toHaveLength(1))
    fireEvent.change(screen.getByLabelText('Идентификатор задания (UUID)'), {
      target: { value: '123' },
    })
    fireEvent.click(screen.getByRole('button', { name: 'Найти' }))

    expect(await screen.findByRole('alert')).toHaveTextContent(/формате UUID/)
    expect(journalUrls(fetchMock)).toHaveLength(1)

    fireEvent.change(screen.getByLabelText('Идентификатор задания (UUID)'), {
      target: { value: TASK_ID_1 },
    })
    fireEvent.click(screen.getByRole('button', { name: 'Найти' }))

    await waitFor(() => expect(journalUrls(fetchMock)).toHaveLength(2))
    expect(searchParamOf(lastJournalUrl(fetchMock), 'businessTaskId')).toBe(TASK_ID_1)
  })

  it('сортировка по номеру исполнения отправляет executionId,asc', async () => {
    const fetchMock = stubFetchRoutes(externalExecutionsRoute())

    renderExecutions()

    await waitFor(() => expect(journalUrls(fetchMock)).toHaveLength(1))
    fireEvent.change(screen.getByLabelText('Сортировка'), { target: { value: 'executionId,asc' } })

    await waitFor(() => expect(journalUrls(fetchMock)).toHaveLength(2))
    expect(searchParamOf(lastJournalUrl(fetchMock), 'sort')).toBe('executionId,asc')
  })

  it('пустой журнал показывает понятное состояние', async () => {
    stubFetchRoutes(
      externalExecutionsRoute(() =>
        jsonResponse(externalExecutionPage({ content: [], totalElements: 0, totalPages: 0 })),
      ),
    )

    renderExecutions()

    expect(await screen.findByText('Исполнений пока нет')).toBeInTheDocument()
    expect(screen.queryByRole('alert')).not.toBeInTheDocument()
  })

  it('ошибка 502 не превращается в пустой журнал и показывает время последнего чтения', async () => {
    stubFetchRoutes(
      externalExecutionsRoute(() =>
        externalReadError('Эмулятор недоступен', '2026-12-08T09:30:00Z', JOURNAL_PATH),
      ),
    )

    renderExecutions()

    const alert = await screen.findByRole('alert')
    expect(alert).toHaveTextContent('Внешний сервис недоступен')
    expect(alert).toHaveTextContent('Последнее успешное чтение:')
    expect(screen.queryByText('Исполнений пока нет')).not.toBeInTheDocument()
  })

  it('показывает состояние загрузки до ответа сервера', async () => {
    let resolveList: ((response: Response) => void) | null = null
    stubFetchRoutes(
      externalExecutionsRoute(
        () =>
          new Promise<Response>((resolve) => {
            resolveList = resolve
          }),
      ),
    )

    renderExecutions()

    expect(await screen.findByText('Загрузка исполнений…')).toBeInTheDocument()
    resolveList!(jsonResponse(externalExecutionPage()))
    expect(await screen.findByRole('list', { name: 'Внешние исполнения' })).toBeInTheDocument()
  })
})
