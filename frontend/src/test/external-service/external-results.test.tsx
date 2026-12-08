import { fireEvent, render, screen, waitFor, within } from '@testing-library/react'
import { MemoryRouter, Route, Routes, useSearchParams } from 'react-router-dom'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { formatUtcAsLocal } from '../../api/datetime'
import { ExternalServiceResultsPage } from '../../pages/ExternalServiceResultsPage'
import { stubFetchRoutes } from '../auth-helpers'
import { jsonResponse } from '../fetch-mock'
import {
  externalJournalUrls,
  externalReadError,
  externalResultEntry,
  externalResultsPage,
  externalResultsRoute,
  OPERATION_ID_1,
  RESULT_ID_1,
  RESULT_ID_2,
  searchParamOf,
  TASK_ID_1,
} from './helpers'

const JOURNAL_PATH = '/api/external-service/results'

function SearchParamsProbe() {
  const [searchParams] = useSearchParams()
  return <output data-testid="search-params">{searchParams.toString()}</output>
}

function renderResults(initialEntry = '/external-service/results') {
  return render(
    <MemoryRouter initialEntries={[initialEntry]}>
      <SearchParamsProbe />
      <Routes>
        <Route path="/external-service/results" element={<ExternalServiceResultsPage />} />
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

describe('external-service: журнал внешних результатов', () => {
  it('показывает результаты с result_id, попытками доставки и происхождением', async () => {
    const fetchMock = stubFetchRoutes(
      externalResultsRoute(() =>
        jsonResponse(
          externalResultsPage({
            content: [
              externalResultEntry(),
              externalResultEntry({
                sequence: 8,
                resultId: RESULT_ID_2,
                operationId: null,
                source: 'CORRECTED',
                outcome: 'FAILURE',
                occurredAt: '2026-12-08T09:59:00Z',
                delivery: {
                  status: 'PENDING',
                  attempts: 0,
                  lastAttemptAt: null,
                  deliveredAt: null,
                },
              }),
            ],
            totalElements: 2,
          }),
        ),
      ),
    )

    renderResults()

    expect(await screen.findByRole('heading', { name: 'Внешние результаты' })).toBeInTheDocument()
    const items = screen.getByRole('list', { name: 'Внешние результаты' })
    const view = within(items)
    expect(view.getByText(RESULT_ID_1)).toBeInTheDocument()
    expect(view.getByText(RESULT_ID_2)).toBeInTheDocument()
    expect(view.getByText('Исправленный результат')).toBeInTheDocument()
    expect(view.getByText('Доставлен')).toBeInTheDocument()
    expect(view.getByText('Ожидает доставки')).toBeInTheDocument()
    expect(view.getByText(OPERATION_ID_1)).toBeInTheDocument()
    expect(view.getByText(/нет \(исправленный результат без новой операции\)/)).toBeInTheDocument()
    expect(view.getByText(/Попыток доставки: 1/)).toBeInTheDocument()
    expect(
      view.getByText(`Исход ${formatUtcAsLocal('2026-12-08T09:59:00Z')}`),
    ).toBeInTheDocument()
    const taskLinks = view.getAllByRole('link', { name: TASK_ID_1 })
    expect(taskLinks).toHaveLength(2)
    expect(taskLinks[0]).toHaveAttribute('href', `/external-service/tasks/${TASK_ID_1}`)

    await waitFor(() => expect(journalUrls(fetchMock)).toHaveLength(1))
    const url = journalUrls(fetchMock)[0]
    expect(searchParamOf(url, 'sort')).toBe('sequence,desc')
    expect(searchParamOf(url, 'page')).toBe('0')
    expect(searchParamOf(url, 'size')).toBe('20')
    expect(searchParamOf(url, 'source')).toBeNull()
    expect(searchParamOf(url, 'deliveryStatus')).toBeNull()
  })

  it('фильтры по исходу, происхождению и состоянию доставки отправляются в запросе', async () => {
    const fetchMock = stubFetchRoutes(externalResultsRoute())

    renderResults()

    await waitFor(() => expect(journalUrls(fetchMock)).toHaveLength(1))
    fireEvent.change(screen.getByLabelText('Исход результата'), { target: { value: 'FAILURE' } })
    await waitFor(() => expect(journalUrls(fetchMock)).toHaveLength(2))
    fireEvent.change(screen.getByLabelText('Происхождение'), { target: { value: 'CORRECTED' } })
    await waitFor(() => expect(journalUrls(fetchMock)).toHaveLength(3))
    fireEvent.change(screen.getByLabelText('Состояние доставки'), { target: { value: 'HELD' } })

    await waitFor(() => expect(journalUrls(fetchMock)).toHaveLength(4))
    const url = lastJournalUrl(fetchMock)
    expect(searchParamOf(url, 'outcome')).toBe('FAILURE')
    expect(searchParamOf(url, 'source')).toBe('CORRECTED')
    expect(searchParamOf(url, 'deliveryStatus')).toBe('HELD')
    expect(screen.getByTestId('search-params')).toHaveTextContent('deliveryStatus=HELD')
  })

  it('фильтр по заданию и сортировка по времени исхода отправляются в запросе', async () => {
    const fetchMock = stubFetchRoutes(externalResultsRoute())

    renderResults()

    await waitFor(() => expect(journalUrls(fetchMock)).toHaveLength(1))
    fireEvent.change(screen.getByLabelText('Идентификатор задания (UUID)'), {
      target: { value: TASK_ID_1 },
    })
    fireEvent.click(screen.getByRole('button', { name: 'Найти' }))
    await waitFor(() => expect(journalUrls(fetchMock)).toHaveLength(2))
    fireEvent.change(screen.getByLabelText('Сортировка'), { target: { value: 'occurredAt,desc' } })

    await waitFor(() => expect(journalUrls(fetchMock)).toHaveLength(3))
    const url = lastJournalUrl(fetchMock)
    expect(searchParamOf(url, 'businessTaskId')).toBe(TASK_ID_1)
    expect(searchParamOf(url, 'sort')).toBe('occurredAt,desc')
  })

  it('некорректный UUID задания отклоняется до запроса', async () => {
    const fetchMock = stubFetchRoutes(externalResultsRoute())

    renderResults()

    await waitFor(() => expect(journalUrls(fetchMock)).toHaveLength(1))
    fireEvent.change(screen.getByLabelText('Идентификатор задания (UUID)'), {
      target: { value: 'abc' },
    })
    fireEvent.click(screen.getByRole('button', { name: 'Найти' }))

    expect(await screen.findByRole('alert')).toHaveTextContent(/формате UUID/)
    expect(journalUrls(fetchMock)).toHaveLength(1)
  })

  it('пагинация запрашивает следующую страницу', async () => {
    const fetchMock = stubFetchRoutes(
      externalResultsRoute((url) => {
        const page = Number(searchParamOf(url, 'page') ?? '0')
        return jsonResponse(
          externalResultsPage({
            page,
            totalElements: 40,
            totalPages: 2,
            content: [externalResultEntry({ resultId: page === 0 ? RESULT_ID_1 : RESULT_ID_2 })],
          }),
        )
      }),
    )

    renderResults()

    expect(await screen.findByText('Показано 1 из 40')).toBeInTheDocument()
    fireEvent.click(screen.getByRole('button', { name: 'Вперёд' }))

    await waitFor(() => expect(journalUrls(fetchMock)).toHaveLength(2))
    expect(searchParamOf(lastJournalUrl(fetchMock), 'page')).toBe('1')
  })

  it('пустой журнал и ошибка чтения различимы', async () => {
    let attempts = 0
    stubFetchRoutes(
      externalResultsRoute(() => {
        attempts += 1
        return attempts === 1
          ? jsonResponse(externalResultsPage({ content: [], totalElements: 0, totalPages: 0 }))
          : externalReadError('Эмулятор недоступен', '2026-12-08T09:20:00Z', JOURNAL_PATH)
      }),
    )

    const first = renderResults()
    expect(await screen.findByText('Результатов пока нет')).toBeInTheDocument()
    expect(screen.getByText(/появятся после первого завершённого исполнения/)).toBeInTheDocument()
    first.unmount()

    renderResults()
    const alert = await screen.findByRole('alert')
    expect(alert).toHaveTextContent('Внешний сервис недоступен')
    expect(alert).toHaveTextContent(`Последнее успешное чтение: ${formatUtcAsLocal('2026-12-08T09:20:00Z')}`)
    expect(screen.queryByText('Результатов пока нет')).not.toBeInTheDocument()
  })

  it('показывает состояние загрузки до ответа сервера', async () => {
    let resolveList: ((response: Response) => void) | null = null
    stubFetchRoutes(
      externalResultsRoute(
        () =>
          new Promise<Response>((resolve) => {
            resolveList = resolve
          }),
      ),
    )

    renderResults()

    expect(await screen.findByText('Загрузка результатов…')).toBeInTheDocument()
    resolveList!(jsonResponse(externalResultsPage()))
    expect(await screen.findByRole('list', { name: 'Внешние результаты' })).toBeInTheDocument()
  })
})
