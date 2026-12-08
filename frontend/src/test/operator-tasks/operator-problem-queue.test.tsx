import { fireEvent, render, screen, waitFor, within } from '@testing-library/react'
import { MemoryRouter, useSearchParams } from 'react-router-dom'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { OperatorProblemQueuePage } from '../../pages/OperatorProblemQueuePage'
import { meAuthenticated, stubFetchRoutes } from '../auth-helpers'
import { jsonResponse } from '../fetch-mock'
import {
  OPERATOR,
  operatorRequestUrls,
  operatorServerError,
  operatorTaskListItem,
  operatorTaskListRoute,
  operatorTaskPage,
  searchParamOf,
} from './helpers'

function SearchParamsProbe() {
  const [searchParams] = useSearchParams()
  return <output data-testid="search-params">{searchParams.toString()}</output>
}

function renderQueue(initialEntry = '/operator/problems') {
  return render(
    <MemoryRouter initialEntries={[initialEntry]}>
      <SearchParamsProbe />
      <OperatorProblemQueuePage />
    </MemoryRouter>,
  )
}

function listUrls(fetchMock: ReturnType<typeof vi.fn>): string[] {
  return operatorRequestUrls(fetchMock).filter((url) => url.startsWith('/api/operator/tasks?'))
}

beforeEach(() => {
  localStorage.clear()
})

afterEach(() => {
  vi.useRealTimers()
  vi.unstubAllGlobals()
})

describe('operator-tasks: очередь проблем', () => {
  it('всегда запрашивает exchangeState=ACTION_REQUIRED, даже когда фильтр состояния скрыт', async () => {
    const fetchMock = stubFetchRoutes(meAuthenticated(OPERATOR), operatorTaskListRoute())

    renderQueue()

    expect(await screen.findByRole('heading', { name: 'Очередь проблем' })).toBeInTheDocument()
    expect(screen.getByText(/Состояние обмена: Требует действия/)).toBeInTheDocument()
    expect(screen.queryByLabelText('Состояние обмена')).not.toBeInTheDocument()
    expect(screen.getByText(/Задания, требующие действия оператора/)).toBeInTheDocument()

    await waitFor(() => expect(listUrls(fetchMock)).toHaveLength(1))
    expect(searchParamOf(listUrls(fetchMock)[0], 'exchangeState')).toBe('ACTION_REQUIRED')
  })

  it('предустановленный фильтр не дублируется в адрес и сохраняется при смене страницы', async () => {
    const fetchMock = stubFetchRoutes(
      meAuthenticated(OPERATOR),
      operatorTaskListRoute((url) =>
        jsonResponse(
          operatorTaskPage({
            page: Number(searchParamOf(url, 'page') ?? '0'),
            totalElements: 21,
            totalPages: 2,
          }),
        ),
      ),
    )

    renderQueue()

    await waitFor(() => expect(listUrls(fetchMock)).toHaveLength(1))
    expect(screen.getByTestId('search-params')).not.toHaveTextContent('exchangeState')

    fireEvent.click(screen.getByRole('button', { name: 'Вперёд' }))

    await waitFor(() => expect(listUrls(fetchMock)).toHaveLength(2))
    const url = listUrls(fetchMock)[1]
    expect(searchParamOf(url, 'exchangeState')).toBe('ACTION_REQUIRED')
    expect(searchParamOf(url, 'page')).toBe('1')
    expect(screen.getByTestId('search-params')).toHaveTextContent('page=1')
    expect(screen.getByTestId('search-params')).not.toHaveTextContent('exchangeState')
  })

  it('чужой exchangeState в адресе не пробивает предустановку очереди', async () => {
    const fetchMock = stubFetchRoutes(meAuthenticated(OPERATOR), operatorTaskListRoute())

    renderQueue('/operator/problems?exchangeState=PENDING_SEND')

    await waitFor(() => expect(listUrls(fetchMock)).toHaveLength(1))
    expect(searchParamOf(listUrls(fetchMock)[0], 'exchangeState')).toBe('ACTION_REQUIRED')
  })

  it('фильтр класса ошибки различает временную и постоянную ошибку в очереди', async () => {
    const fetchMock = stubFetchRoutes(
      meAuthenticated(OPERATOR),
      operatorTaskListRoute(() =>
        jsonResponse(
          operatorTaskPage({
            content: [
              operatorTaskListItem({
                exchangeState: 'ACTION_REQUIRED',
                errorClass: 'TEMPORARY',
                nextAttemptAt: '2026-12-08T12:30:00Z',
              }),
              operatorTaskListItem({
                businessTaskId: '11111111-2222-4333-8444-555555555559',
                title: 'Некорректное описание',
                exchangeState: 'ACTION_REQUIRED',
                errorClass: 'PERMANENT_CONTENT',
                nextAttemptAt: null,
              }),
            ],
            totalElements: 2,
          }),
        ),
      ),
    )

    renderQueue()

    const items = await screen.findByRole('list', { name: 'Задания оператора' })
    const view = within(items)
    expect(view.getByText('Временная ошибка')).toBeInTheDocument()
    expect(view.getByText('Постоянная ошибка содержимого')).toBeInTheDocument()
    expect(view.getAllByText('Требует действия').length).toBe(2)
    expect(view.getByText(/Следующая попытка:/)).toBeInTheDocument()
    expect(view.getAllByText(/Отправок: /).length).toBe(2)

    await waitFor(() => expect(listUrls(fetchMock)).toHaveLength(1))
    expect(searchParamOf(listUrls(fetchMock)[0], 'errorClass')).toBeNull()

    fireEvent.change(await screen.findByLabelText('Класс ошибки'), { target: { value: 'PERMANENT_CONTENT' } })

    await waitFor(() => expect(listUrls(fetchMock)).toHaveLength(2))
    expect(searchParamOf(listUrls(fetchMock)[1], 'errorClass')).toBe('PERMANENT_CONTENT')
    expect(searchParamOf(listUrls(fetchMock)[1], 'exchangeState')).toBe('ACTION_REQUIRED')
  })

  it('очередь читает тот же реестр /api/operator/tasks и явно показывает ошибку чтения', async () => {
    stubFetchRoutes(
      meAuthenticated(OPERATOR),
      operatorTaskListRoute(() => operatorServerError()),
    )

    renderQueue()

    const alert = await screen.findByRole('alert')
    expect(alert).toHaveTextContent('Внутренняя ошибка сервера')
    expect(screen.queryByText('Заданий не найдено')).not.toBeInTheDocument()
  })
})
