import { act, fireEvent, render, screen, waitFor, within } from '@testing-library/react'
import { MemoryRouter, Route, Routes, useSearchParams } from 'react-router-dom'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { OperatorTasksPage } from '../../pages/OperatorTasksPage'
import { utcIsoToLocalInputValue } from '../../features/operator-tasks/task-list-params'
import { meAuthenticated, stubFetchRoutes } from '../auth-helpers'
import { jsonResponse } from '../fetch-mock'
import {
  OPERATOR,
  TASK_ID_1,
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

function renderList(initialEntry = '/operator/tasks') {
  return render(
    <MemoryRouter initialEntries={[initialEntry]}>
      <SearchParamsProbe />
      <Routes>
        <Route path="/operator/tasks" element={<OperatorTasksPage />} />
      </Routes>
    </MemoryRouter>,
  )
}

function listUrls(fetchMock: ReturnType<typeof vi.fn>): string[] {
  return operatorRequestUrls(fetchMock).filter((url) => url.startsWith('/api/operator/tasks?'))
}

function lastListUrl(fetchMock: ReturnType<typeof vi.fn>): string {
  const urls = listUrls(fetchMock)
  return urls[urls.length - 1]
}

beforeEach(() => {
  localStorage.clear()
})

afterEach(() => {
  vi.useRealTimers()
  vi.unstubAllGlobals()
})

describe('operator-tasks: общий технический реестр', () => {
  it('загружает реестр и показывает ссылку на техническую карточку, состояния и счётчики', async () => {
    const fetchMock = stubFetchRoutes(
      meAuthenticated(OPERATOR),
      operatorTaskListRoute(() =>
        jsonResponse(
          operatorTaskPage({
            content: [
              operatorTaskListItem({
                exchangeState: 'PENDING_RETRY',
                actualOutcome: 'NOT_CONFIRMED',
                errorClass: 'TEMPORARY',
                attemptCount: 3,
                nextAttemptAt: '2026-12-08T12:30:00Z',
              }),
            ],
            totalElements: 1,
          }),
        ),
      ),
    )

    renderList()

    expect(await screen.findByRole('heading', { name: 'Технический реестр заданий' })).toBeInTheDocument()
    const cardLink = await screen.findByRole('link', { name: 'Выгрузка реестра' })
    expect(cardLink).toHaveAttribute('href', `/operator/tasks/${TASK_ID_1}`)
    const items = screen.getByRole('list', { name: 'Задания оператора' })
    const view = within(items)
    expect(view.getByText('Ожидает повтора')).toBeInTheDocument()
    expect(view.getByText('Не подтверждён')).toBeInTheDocument()
    expect(view.getByText('Временная ошибка')).toBeInTheDocument()
    expect(view.getByText(/Отправок: 3/)).toBeInTheDocument()
    expect(view.getByText(/Следующая попытка:/)).toBeInTheDocument()
    expect(view.getByText(/Инициатор initiator/)).toBeInTheDocument()

    await waitFor(() => expect(listUrls(fetchMock)).toHaveLength(1))
    const url = listUrls(fetchMock)[0]
    expect(searchParamOf(url, 'page')).toBe('0')
    expect(searchParamOf(url, 'size')).toBe('20')
    expect(searchParamOf(url, 'sort')).toBe('createdAt,desc')
    expect(searchParamOf(url, 'query')).toBeNull()
    expect(searchParamOf(url, 'exchangeState')).toBeNull()
    expect(searchParamOf(url, 'actualOutcome')).toBeNull()
    expect(searchParamOf(url, 'errorClass')).toBeNull()
    expect(searchParamOf(url, 'initiator')).toBeNull()
    expect(searchParamOf(url, 'from')).toBeNull()
    expect(searchParamOf(url, 'to')).toBeNull()
  })

  it('фильтр по состоянию обмена отправляет exchangeState и сбрасывает страницу', async () => {
    const fetchMock = stubFetchRoutes(meAuthenticated(OPERATOR), operatorTaskListRoute())

    renderList('/operator/tasks?page=1')

    await waitFor(() => expect(listUrls(fetchMock)).toHaveLength(1))
    fireEvent.change(screen.getByLabelText('Состояние обмена'), { target: { value: 'ACTION_REQUIRED' } })

    await waitFor(() => expect(listUrls(fetchMock)).toHaveLength(2))
    const url = lastListUrl(fetchMock)
    expect(searchParamOf(url, 'exchangeState')).toBe('ACTION_REQUIRED')
    expect(searchParamOf(url, 'page')).toBe('0')
    expect(screen.getByTestId('search-params')).toHaveTextContent('exchangeState=ACTION_REQUIRED')
  })

  it('фильтр по фактическому результату отправляет actualOutcome', async () => {
    const fetchMock = stubFetchRoutes(meAuthenticated(OPERATOR), operatorTaskListRoute())

    renderList()

    await waitFor(() => expect(listUrls(fetchMock)).toHaveLength(1))
    fireEvent.change(screen.getByLabelText('Фактический результат'), { target: { value: 'FAILURE' } })

    await waitFor(() => expect(listUrls(fetchMock)).toHaveLength(2))
    expect(searchParamOf(lastListUrl(fetchMock), 'actualOutcome')).toBe('FAILURE')
  })

  it('фильтр по классу ошибки отправляет errorClass', async () => {
    const fetchMock = stubFetchRoutes(meAuthenticated(OPERATOR), operatorTaskListRoute())

    renderList()

    await waitFor(() => expect(listUrls(fetchMock)).toHaveLength(1))
    fireEvent.change(screen.getByLabelText('Класс ошибки'), { target: { value: 'PERMANENT_CONTENT' } })

    await waitFor(() => expect(listUrls(fetchMock)).toHaveLength(2))
    expect(searchParamOf(lastListUrl(fetchMock), 'errorClass')).toBe('PERMANENT_CONTENT')
  })

  it('поиск и фильтр по инициатору отправляются формой и сбрасывают страницу', async () => {
    const fetchMock = stubFetchRoutes(meAuthenticated(OPERATOR), operatorTaskListRoute())

    renderList('/operator/tasks?page=1')

    await waitFor(() => expect(listUrls(fetchMock)).toHaveLength(1))
    fireEvent.change(screen.getByLabelText('Поиск по названию и описанию'), {
      target: { value: 'месячный отчёт' },
    })
    fireEvent.change(screen.getByLabelText('Инициатор'), { target: { value: 'ivan' } })
    fireEvent.click(screen.getByRole('button', { name: 'Найти' }))

    await waitFor(() => expect(listUrls(fetchMock)).toHaveLength(2))
    const url = lastListUrl(fetchMock)
    expect(searchParamOf(url, 'query')).toBe('месячный отчёт')
    expect(searchParamOf(url, 'initiator')).toBe('ivan')
    expect(searchParamOf(url, 'page')).toBe('0')
  })

  it('фильтры времени из локальных полей отправляются как UTC ISO', async () => {
    const fetchMock = stubFetchRoutes(meAuthenticated(OPERATOR), operatorTaskListRoute())

    renderList()

    await waitFor(() => expect(listUrls(fetchMock)).toHaveLength(1))
    fireEvent.change(screen.getByLabelText('Создано от (локальное время)'), {
      target: { value: '2026-12-08T09:00' },
    })
    fireEvent.change(screen.getByLabelText('Создано до (локальное время)'), {
      target: { value: '2026-12-09T18:30' },
    })
    fireEvent.click(screen.getByRole('button', { name: 'Найти' }))

    await waitFor(() => expect(listUrls(fetchMock)).toHaveLength(2))
    const url = lastListUrl(fetchMock)
    expect(searchParamOf(url, 'from')).toBe(new Date('2026-12-08T09:00').toISOString())
    expect(searchParamOf(url, 'to')).toBe(new Date('2026-12-09T18:30').toISOString())
    expect(screen.getByTestId('search-params')).toHaveTextContent(
      `from=${encodeURIComponent(new Date('2026-12-08T09:00').toISOString())}`,
    )
  })

  it('сортировка по времени создания отправляет sort', async () => {
    const fetchMock = stubFetchRoutes(meAuthenticated(OPERATOR), operatorTaskListRoute())

    renderList()

    await waitFor(() => expect(listUrls(fetchMock)).toHaveLength(1))
    fireEvent.change(screen.getByLabelText('Сортировка'), { target: { value: 'createdAt,asc' } })

    await waitFor(() => expect(listUrls(fetchMock)).toHaveLength(2))
    expect(searchParamOf(lastListUrl(fetchMock), 'sort')).toBe('createdAt,asc')
  })

  it('пагинация: «Вперёд» запрашивает следующую страницу, «Назад» недоступна на первой', async () => {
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

    renderList()

    expect(await screen.findByRole('button', { name: 'Назад' })).toBeDisabled()
    fireEvent.click(screen.getByRole('button', { name: 'Вперёд' }))

    await waitFor(() => expect(listUrls(fetchMock)).toHaveLength(2))
    expect(searchParamOf(lastListUrl(fetchMock), 'page')).toBe('1')
    expect(screen.getByTestId('search-params')).toHaveTextContent('page=1')

    await waitFor(() => expect(screen.getByRole('button', { name: 'Назад' })).toBeEnabled())
  })

  it('восстанавливает фильтры, сортировку и страницу из query-строки адреса', async () => {
    const fromIso = '2026-12-08T00:00:00.000Z'
    const toIso = '2026-12-09T00:00:00.000Z'
    const fetchMock = stubFetchRoutes(meAuthenticated(OPERATOR), operatorTaskListRoute())

    renderList(
      `/operator/tasks?query=%D0%BE%D1%82%D1%87%D1%91%D1%82&exchangeState=PENDING_RESULT&actualOutcome=SUCCESS&errorClass=TEMPORARY&initiator=ivan&from=${encodeURIComponent(fromIso)}&to=${encodeURIComponent(toIso)}&sort=createdAt%2Casc&page=1`,
    )

    expect(await screen.findByLabelText('Поиск по названию и описанию')).toHaveValue('отчёт')
    expect(screen.getByLabelText('Состояние обмена')).toHaveValue('PENDING_RESULT')
    expect(screen.getByLabelText('Фактический результат')).toHaveValue('SUCCESS')
    expect(screen.getByLabelText('Класс ошибки')).toHaveValue('TEMPORARY')
    expect(screen.getByLabelText('Инициатор')).toHaveValue('ivan')
    expect(screen.getByLabelText('Создано от (локальное время)')).toHaveValue(utcIsoToLocalInputValue(fromIso))
    expect(screen.getByLabelText('Создано до (локальное время)')).toHaveValue(utcIsoToLocalInputValue(toIso))
    expect(screen.getByLabelText('Сортировка')).toHaveValue('createdAt,asc')
    expect(screen.getByTestId('search-params')).toHaveTextContent('page=1')

    await waitFor(() => expect(listUrls(fetchMock)).toHaveLength(1))
    const url = listUrls(fetchMock)[0]
    expect(searchParamOf(url, 'query')).toBe('отчёт')
    expect(searchParamOf(url, 'exchangeState')).toBe('PENDING_RESULT')
    expect(searchParamOf(url, 'actualOutcome')).toBe('SUCCESS')
    expect(searchParamOf(url, 'errorClass')).toBe('TEMPORARY')
    expect(searchParamOf(url, 'initiator')).toBe('ivan')
    expect(searchParamOf(url, 'from')).toBe(fromIso)
    expect(searchParamOf(url, 'to')).toBe(toIso)
    expect(searchParamOf(url, 'sort')).toBe('createdAt,asc')
    expect(searchParamOf(url, 'page')).toBe('1')
  })

  it('недопустимые параметры адреса опускаются к значениям по умолчанию', async () => {
    const fetchMock = stubFetchRoutes(meAuthenticated(OPERATOR), operatorTaskListRoute())

    renderList('/operator/tasks?exchangeState=HACKED&actualOutcome=HACKED&errorClass=HACKED&sort=createdAt,desc;drop&page=-3&from=not-a-date&to=%20')

    await waitFor(() => expect(listUrls(fetchMock)).toHaveLength(1))
    const url = listUrls(fetchMock)[0]
    expect(searchParamOf(url, 'exchangeState')).toBeNull()
    expect(searchParamOf(url, 'actualOutcome')).toBeNull()
    expect(searchParamOf(url, 'errorClass')).toBeNull()
    expect(searchParamOf(url, 'sort')).toBe('createdAt,desc')
    expect(searchParamOf(url, 'page')).toBe('0')
    expect(searchParamOf(url, 'from')).toBeNull()
    expect(searchParamOf(url, 'to')).toBeNull()
    expect(screen.getByLabelText('Состояние обмена')).toHaveValue('')
    expect(screen.getByLabelText('Сортировка')).toHaveValue('createdAt,desc')
  })

  it('пустой реестр без фильтров и с фильтрами показывает разные пустые состояния', async () => {
    stubFetchRoutes(
      meAuthenticated(OPERATOR),
      operatorTaskListRoute(() =>
        jsonResponse(operatorTaskPage({ content: [], totalElements: 0, totalPages: 0 })),
      ),
    )

    renderList()

    expect(await screen.findByText('Заданий не найдено')).toBeInTheDocument()
    expect(screen.getByText(/Новые задания инициаторов появятся/)).toBeInTheDocument()
  })

  it('пустой результат при активных фильтрах предлагает изменить запрос', async () => {
    stubFetchRoutes(
      meAuthenticated(OPERATOR),
      operatorTaskListRoute(() =>
        jsonResponse(operatorTaskPage({ content: [], totalElements: 0, totalPages: 0 })),
      ),
    )

    renderList('/operator/tasks?exchangeState=ACTION_REQUIRED')

    expect(await screen.findByText('Заданий не найдено')).toBeInTheDocument()
    expect(screen.getByText(/Попробуйте изменить поисковую строку или фильтры/)).toBeInTheDocument()
  })

  it('ошибка загрузки показывается явно и повторная попытка перечитывает реестр', async () => {
    let attempts = 0
    const fetchMock = stubFetchRoutes(
      meAuthenticated(OPERATOR),
      operatorTaskListRoute(() => {
        attempts += 1
        return attempts === 1 ? operatorServerError() : jsonResponse(operatorTaskPage())
      }),
    )

    renderList()

    const alert = await screen.findByRole('alert')
    expect(alert).toHaveTextContent('Внутренняя ошибка сервера')
    expect(screen.queryByText('Заданий не найдено')).not.toBeInTheDocument()

    fireEvent.click(screen.getByRole('button', { name: 'Повторить загрузку' }))

    expect(await screen.findByRole('link', { name: 'Выгрузка реестра' })).toBeInTheDocument()
    await waitFor(() => expect(listUrls(fetchMock)).toHaveLength(2))
  })

  it('сетевой сбой не подменяется пустым реестром', async () => {
    stubFetchRoutes(
      meAuthenticated(OPERATOR),
      operatorTaskListRoute(() => Promise.reject(new TypeError('fetch failed'))),
    )

    renderList()

    const alert = await screen.findByRole('alert')
    expect(alert).toHaveTextContent('Сбой связи с сервером')
    expect(alert).toHaveTextContent('Проверьте соединение и повторите попытку.')
    expect(screen.queryByText('Заданий не найдено')).not.toBeInTheDocument()
  })

  it('при смене страницы ошибка не оставляет устаревшую выдачу на экране', async () => {
    stubFetchRoutes(
      meAuthenticated(OPERATOR),
      operatorTaskListRoute((url) =>
        url.includes('page=1')
          ? operatorServerError()
          : jsonResponse(
              operatorTaskPage({
                content: [operatorTaskListItem({ title: 'Первая страница' })],
                totalElements: 21,
                totalPages: 2,
              }),
            ),
      ),
    )

    renderList()

    expect(await screen.findByRole('link', { name: 'Первая страница' })).toBeInTheDocument()
    fireEvent.click(screen.getByRole('button', { name: 'Вперёд' }))

    const alert = await screen.findByRole('alert')
    expect(alert).toHaveTextContent('Внутренняя ошибка сервера')
    expect(screen.queryByRole('link', { name: 'Первая страница' })).not.toBeInTheDocument()
  })

  it('короткий опрос дозапрашивает реестр и останавливается после unmount', async () => {
    vi.useFakeTimers()
    const fetchMock = stubFetchRoutes(meAuthenticated(OPERATOR), operatorTaskListRoute())

    const view = renderList()

    await act(async () => {
      await vi.advanceTimersByTimeAsync(0)
    })
    expect(listUrls(fetchMock)).toHaveLength(1)

    await act(async () => {
      await vi.advanceTimersByTimeAsync(5000)
    })
    expect(listUrls(fetchMock)).toHaveLength(2)

    view.unmount()
    await act(async () => {
      await vi.advanceTimersByTimeAsync(15000)
    })
    expect(listUrls(fetchMock)).toHaveLength(2)
  })
})
