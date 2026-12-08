import { fireEvent, render, screen, waitFor, within } from '@testing-library/react'
import { MemoryRouter, Route, Routes, useSearchParams } from 'react-router-dom'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { ExternalServiceAuditPage } from '../../pages/ExternalServiceAuditPage'
import { stubFetchRoutes } from '../auth-helpers'
import { jsonResponse } from '../fetch-mock'
import {
  externalAuditEntry,
  externalAuditPage,
  externalAuditRoute,
  externalJournalUrls,
  externalReadError,
  RESULT_ID_1,
  RESULT_ID_2,
  searchParamOf,
} from './helpers'

const JOURNAL_PATH = '/api/external-service/audit'

function SearchParamsProbe() {
  const [searchParams] = useSearchParams()
  return <output data-testid="search-params">{searchParams.toString()}</output>
}

function renderAudit(initialEntry = '/external-service/audit') {
  return render(
    <MemoryRouter initialEntries={[initialEntry]}>
      <SearchParamsProbe />
      <Routes>
        <Route path="/external-service/audit" element={<ExternalServiceAuditPage />} />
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

describe('external-service: внешний аудит', () => {
  it('показывает записи аудита с автором, действием, пресетом и ссылками на результаты', async () => {
    const fetchMock = stubFetchRoutes(
      externalAuditRoute(() =>
        jsonResponse(
          externalAuditPage({
            content: [
              externalAuditEntry(),
              externalAuditEntry({
                auditId: 16,
                action: 'RESULT_DELIVERED',
                actor: 'SYSTEM',
                actorKind: 'SYSTEM',
                scenario: null,
                resultIds: [RESULT_ID_1, RESULT_ID_2],
              }),
            ],
            totalElements: 2,
          }),
        ),
      ),
    )

    renderAudit()

    expect(await screen.findByRole('heading', { name: 'Внешний аудит' })).toBeInTheDocument()
    const items = screen.getByRole('list', { name: 'Внешний аудит' })
    const view = within(items)
    expect(view.getByText('Смена пресета')).toBeInTheDocument()
    expect(view.getByText('Автоматическая доставка результата')).toBeInTheDocument()
    expect(view.getByText('Автор: owner (Владелец)')).toBeInTheDocument()
    expect(view.getByText('Автор: SYSTEM (Система)')).toBeInTheDocument()
    expect(view.getByText(/Новый пресет:/)).toHaveTextContent('Отложенный результат (10 с)')
    expect(view.getByText(RESULT_ID_1)).toBeInTheDocument()
    expect(view.getByRole('link', { name: RESULT_ID_2 })).toHaveAttribute('href', '/external-service/results')

    await waitFor(() => expect(journalUrls(fetchMock)).toHaveLength(1))
    const url = journalUrls(fetchMock)[0]
    expect(searchParamOf(url, 'sort')).toBe('occurredAt,desc')
    expect(searchParamOf(url, 'page')).toBe('0')
    expect(searchParamOf(url, 'size')).toBe('20')
    expect(searchParamOf(url, 'action')).toBeNull()
  })

  it('фильтр по типу действия отправляет action и сбрасывает страницу', async () => {
    const fetchMock = stubFetchRoutes(externalAuditRoute())

    renderAudit('/external-service/audit?page=1')

    await waitFor(() => expect(journalUrls(fetchMock)).toHaveLength(1))
    fireEvent.change(screen.getByLabelText('Действие'), { target: { value: 'SCENARIO_CHANGED' } })

    await waitFor(() => expect(journalUrls(fetchMock)).toHaveLength(2))
    const url = lastJournalUrl(fetchMock)
    expect(searchParamOf(url, 'action')).toBe('SCENARIO_CHANGED')
    expect(searchParamOf(url, 'page')).toBe('0')
    expect(screen.getByTestId('search-params')).toHaveTextContent('action=SCENARIO_CHANGED')
  })

  it('сортировка по номеру записи отправляет auditId,desc', async () => {
    const fetchMock = stubFetchRoutes(externalAuditRoute())

    renderAudit()

    await waitFor(() => expect(journalUrls(fetchMock)).toHaveLength(1))
    fireEvent.change(screen.getByLabelText('Сортировка'), { target: { value: 'auditId,desc' } })

    await waitFor(() => expect(journalUrls(fetchMock)).toHaveLength(2))
    expect(searchParamOf(lastJournalUrl(fetchMock), 'sort')).toBe('auditId,desc')
  })

  it('пагинация запрашивает следующую страницу', async () => {
    const fetchMock = stubFetchRoutes(
      externalAuditRoute((url) => {
        const page = Number(searchParamOf(url, 'page') ?? '0')
        return jsonResponse(
          externalAuditPage({
            page,
            totalElements: 40,
            totalPages: 2,
            content: [externalAuditEntry({ auditId: page === 0 ? 15 : 16 })],
          }),
        )
      }),
    )

    renderAudit()

    expect(await screen.findByText('Показано 1 из 40')).toBeInTheDocument()
    fireEvent.click(screen.getByRole('button', { name: 'Вперёд' }))

    await waitFor(() => expect(journalUrls(fetchMock)).toHaveLength(2))
    expect(searchParamOf(lastJournalUrl(fetchMock), 'page')).toBe('1')
  })

  it('пустой аудит показывает понятное состояние без ошибки', async () => {
    stubFetchRoutes(
      externalAuditRoute(() => jsonResponse(externalAuditPage({ content: [], totalElements: 0, totalPages: 0 }))),
    )

    renderAudit()

    expect(await screen.findByText('Записей аудита пока нет')).toBeInTheDocument()
    expect(screen.getByText(/Смены пресетов, создание и доставка результатов появятся/)).toBeInTheDocument()
    expect(screen.queryByRole('alert')).not.toBeInTheDocument()
  })

  it('ошибка 502 показывается явно и не подменяется пустым аудитом', async () => {
    stubFetchRoutes(
      externalAuditRoute(() => externalReadError('Эмулятор недоступен', null, JOURNAL_PATH)),
    )

    renderAudit()

    const alert = await screen.findByRole('alert')
    expect(alert).toHaveTextContent('Внешний сервис недоступен')
    expect(alert).toHaveTextContent('Успешных чтений внешнего сервиса ещё не было.')
    expect(screen.queryByText('Записей аудита пока нет')).not.toBeInTheDocument()
  })

  it('показывает состояние загрузки до ответа сервера', async () => {
    let resolveList: ((response: Response) => void) | null = null
    stubFetchRoutes(
      externalAuditRoute(
        () =>
          new Promise<Response>((resolve) => {
            resolveList = resolve
          }),
      ),
    )

    renderAudit()

    expect(await screen.findByText('Загрузка аудита…')).toBeInTheDocument()
    resolveList!(jsonResponse(externalAuditPage()))
    expect(await screen.findByRole('list', { name: 'Внешний аудит' })).toBeInTheDocument()
  })

  it('недопустимые значения фильтров в адресе опускаются', async () => {
    const fetchMock = stubFetchRoutes(externalAuditRoute())

    renderAudit('/external-service/audit?action=DELETE_ALL&sort=actor,asc')

    await waitFor(() => expect(journalUrls(fetchMock)).toHaveLength(1))
    const url = journalUrls(fetchMock)[0]
    expect(searchParamOf(url, 'action')).toBeNull()
    expect(searchParamOf(url, 'sort')).toBe('occurredAt,desc')
  })
})
