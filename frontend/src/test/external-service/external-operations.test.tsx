import { fireEvent, render, screen, waitFor, within } from '@testing-library/react'
import { MemoryRouter, Route, Routes, useSearchParams } from 'react-router-dom'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { formatUtcAsLocal } from '../../api/datetime'
import { ExternalServiceOperationsPage } from '../../pages/ExternalServiceOperationsPage'
import { stubFetchRoutes } from '../auth-helpers'
import { jsonResponse } from '../fetch-mock'
import {
  CORRELATION_ID_1,
  externalOperation,
  externalOperationPage,
  externalOperationsRoute,
  externalReadError,
  externalJournalUrls,
  OPERATION_ID_1,
  OPERATION_ID_2,
  searchParamOf,
  TASK_ID_1,
} from './helpers'

const JOURNAL_PATH = '/api/external-service/operations'

function SearchParamsProbe() {
  const [searchParams] = useSearchParams()
  return <output data-testid="search-params">{searchParams.toString()}</output>
}

function renderOperations(initialEntry = '/external-service/operations') {
  return render(
    <MemoryRouter initialEntries={[initialEntry]}>
      <SearchParamsProbe />
      <Routes>
        <Route path="/external-service/operations" element={<ExternalServiceOperationsPage />} />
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

describe('external-service: журнал внешних операций', () => {
  it('показывает операции с operation_id, correlation ID и ссылкой на задание', async () => {
    const fetchMock = stubFetchRoutes(
      externalOperationsRoute(() =>
        jsonResponse(
          externalOperationPage({
            content: [
              externalOperation(),
              externalOperation({
                operationId: OPERATION_ID_2,
                outcome: 'TEMPORARY_ERROR',
                correlationId: null,
                receivedAt: '2026-12-08T10:00:20Z',
              }),
              externalOperation({
                operationId: '22222222-2222-4333-8444-555555555553',
                outcome: 'PERMANENT_REJECTION',
                correlationId: null,
                rejectionReason: 'Поле description превышает допустимую длину',
              }),
            ],
            totalElements: 3,
          }),
        ),
      ),
    )

    renderOperations()

    expect(await screen.findByRole('heading', { name: 'Внешние операции' })).toBeInTheDocument()
    const items = screen.getByRole('list', { name: 'Внешние операции' })
    const view = within(items)
    expect(view.getByText(OPERATION_ID_1)).toBeInTheDocument()
    expect(view.getByText(OPERATION_ID_2)).toBeInTheDocument()
    expect(view.getByText(CORRELATION_ID_1)).toBeInTheDocument()
    expect(view.getByText('Принято')).toBeInTheDocument()
    expect(view.getByText('Временная ошибка')).toBeInTheDocument()
    expect(view.getByText('Постоянный отказ содержимого')).toBeInTheDocument()
    expect(view.getByText('Причина отказа: Поле description превышает допустимую длину')).toBeInTheDocument()
    // Несколько операций одного задания ссылаются на одну внешнюю карточку.
    const taskLinks = view.getAllByRole('link', { name: TASK_ID_1 })
    expect(taskLinks.length).toBeGreaterThanOrEqual(3)
    expect(taskLinks[0]).toHaveAttribute('href', `/external-service/tasks/${TASK_ID_1}`)

    await waitFor(() => expect(journalUrls(fetchMock)).toHaveLength(1))
    const url = journalUrls(fetchMock)[0]
    expect(searchParamOf(url, 'sort')).toBe('receivedAt,desc')
    expect(searchParamOf(url, 'page')).toBe('0')
    expect(searchParamOf(url, 'size')).toBe('20')
    expect(searchParamOf(url, 'businessTaskId')).toBeNull()
    expect(searchParamOf(url, 'outcome')).toBeNull()
  })

  it('фильтр по заданию принимает UUID и отправляет businessTaskId', async () => {
    const fetchMock = stubFetchRoutes(externalOperationsRoute())

    renderOperations('/external-service/operations?page=1')

    await waitFor(() => expect(journalUrls(fetchMock)).toHaveLength(1))
    fireEvent.change(screen.getByLabelText('Идентификатор задания (UUID)'), {
      target: { value: TASK_ID_1 },
    })
    fireEvent.click(screen.getByRole('button', { name: 'Найти' }))

    await waitFor(() => expect(journalUrls(fetchMock)).toHaveLength(2))
    const url = lastJournalUrl(fetchMock)
    expect(searchParamOf(url, 'businessTaskId')).toBe(TASK_ID_1)
    expect(searchParamOf(url, 'page')).toBe('0')
    expect(screen.getByTestId('search-params')).toHaveTextContent(`businessTaskId=${TASK_ID_1}`)
  })

  it('некорректный идентификатор задания отклоняется до запроса с понятной ошибкой', async () => {
    const fetchMock = stubFetchRoutes(externalOperationsRoute())

    renderOperations()

    await waitFor(() => expect(journalUrls(fetchMock)).toHaveLength(1))
    fireEvent.change(screen.getByLabelText('Идентификатор задания (UUID)'), {
      target: { value: 'не-uuid' },
    })
    fireEvent.click(screen.getByRole('button', { name: 'Найти' }))

    expect(await screen.findByRole('alert')).toHaveTextContent(
      'Укажите идентификатор задания в формате UUID или оставьте поле пустым.',
    )
    expect(journalUrls(fetchMock)).toHaveLength(1)
  })

  it('фильтр по исходу операции отправляет outcome', async () => {
    const fetchMock = stubFetchRoutes(externalOperationsRoute())

    renderOperations()

    await waitFor(() => expect(journalUrls(fetchMock)).toHaveLength(1))
    fireEvent.change(screen.getByLabelText('Исход операции'), { target: { value: 'TEMPORARY_ERROR' } })

    await waitFor(() => expect(journalUrls(fetchMock)).toHaveLength(2))
    expect(searchParamOf(lastJournalUrl(fetchMock), 'outcome')).toBe('TEMPORARY_ERROR')
  })

  it('фильтры из адреса применяются к запросу (ссылка с карточки задания)', async () => {
    const fetchMock = stubFetchRoutes(externalOperationsRoute())

    renderOperations(`/external-service/operations?businessTaskId=${TASK_ID_1}&outcome=ACCEPTED`)

    await waitFor(() => expect(journalUrls(fetchMock)).toHaveLength(1))
    const url = journalUrls(fetchMock)[0]
    expect(searchParamOf(url, 'businessTaskId')).toBe(TASK_ID_1)
    expect(searchParamOf(url, 'outcome')).toBe('ACCEPTED')
    expect(screen.getByLabelText('Идентификатор задания (UUID)')).toHaveValue(TASK_ID_1)
  })

  it('пагинация запрашивает следующую страницу', async () => {
    const fetchMock = stubFetchRoutes(
      externalOperationsRoute((url) => {
        const page = Number(searchParamOf(url, 'page') ?? '0')
        return jsonResponse(
          externalOperationPage({
            page,
            totalElements: 40,
            totalPages: 2,
            content: [externalOperation({ operationId: page === 0 ? OPERATION_ID_1 : OPERATION_ID_2 })],
          }),
        )
      }),
    )

    renderOperations()

    expect(await screen.findByText('Показано 1 из 40')).toBeInTheDocument()
    fireEvent.click(screen.getByRole('button', { name: 'Вперёд' }))

    await waitFor(() => expect(journalUrls(fetchMock)).toHaveLength(2))
    expect(searchParamOf(lastJournalUrl(fetchMock), 'page')).toBe('1')
  })

  it('пустой журнал отличается от ошибки чтения', async () => {
    stubFetchRoutes(
      externalOperationsRoute(() =>
        jsonResponse(externalOperationPage({ content: [], totalElements: 0, totalPages: 0 })),
      ),
    )

    renderOperations()

    expect(await screen.findByText('Операций пока нет')).toBeInTheDocument()
    expect(screen.getByText(/появятся после первой доставки задания/)).toBeInTheDocument()
    expect(screen.queryByRole('alert')).not.toBeInTheDocument()
  })

  it('ошибка 502 показывает сообщение и время последнего чтения, а не пустой журнал', async () => {
    stubFetchRoutes(
      externalOperationsRoute(() => externalReadError('Эмулятор недоступен', null, JOURNAL_PATH)),
    )

    renderOperations()

    const alert = await screen.findByRole('alert')
    expect(alert).toHaveTextContent('Внешний сервис недоступен')
    expect(alert).toHaveTextContent('Успешных чтений внешнего сервиса ещё не было.')
    expect(screen.queryByText('Операций пока нет')).not.toBeInTheDocument()
  })

  it('показывает состояние загрузки до ответа сервера', async () => {
    let resolveList: ((response: Response) => void) | null = null
    stubFetchRoutes(
      externalOperationsRoute(
        () =>
          new Promise<Response>((resolve) => {
            resolveList = resolve
          }),
      ),
    )

    renderOperations()

    expect(await screen.findByText('Загрузка операций…')).toBeInTheDocument()
    resolveList!(jsonResponse(externalOperationPage()))
    expect(await screen.findByRole('list', { name: 'Внешние операции' })).toBeInTheDocument()
  })

  it('недопустимые значения фильтров в адресе опускаются', async () => {
    const fetchMock = stubFetchRoutes(externalOperationsRoute())

    renderOperations('/external-service/operations?businessTaskId=не-uuid&outcome=UNKNOWN&sort=title,asc')

    await waitFor(() => expect(journalUrls(fetchMock)).toHaveLength(1))
    const url = journalUrls(fetchMock)[0]
    expect(searchParamOf(url, 'businessTaskId')).toBeNull()
    expect(searchParamOf(url, 'outcome')).toBeNull()
    expect(searchParamOf(url, 'sort')).toBe('receivedAt,desc')
  })

  it('время получения операции форматируется в локальный пояс', async () => {
    stubFetchRoutes(externalOperationsRoute())

    renderOperations()

    expect(
      await screen.findByText(`Получена ${formatUtcAsLocal('2026-12-08T10:00:05Z')}`),
    ).toBeInTheDocument()
  })
})
