import { act, fireEvent, render, screen, waitFor, within } from '@testing-library/react'
import { MemoryRouter, useSearchParams } from 'react-router-dom'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { InitiatorTaskList } from '../../features/initiator-tasks/InitiatorTaskList'
import { meAuthenticated, DEMO_USERS, stubFetchRoutes } from '../auth-helpers'
import { jsonResponse } from '../fetch-mock'
import { renderAppAt } from '../render-app'
import {
  INITIATOR,
  TASK_ID_1,
  listRequestUrls,
  searchParamOf,
  serverError,
  taskListItem,
  taskListRoute,
  taskPage,
} from './helpers'

function SearchParamsProbe() {
  const [searchParams] = useSearchParams()
  return <output data-testid="search-params">{searchParams.toString()}</output>
}

function renderList(initialEntry = '/tasks') {
  return render(
    <MemoryRouter initialEntries={[initialEntry]}>
      <SearchParamsProbe />
      <InitiatorTaskList />
    </MemoryRouter>,
  )
}

function listUrls(fetchMock: ReturnType<typeof vi.fn>): string[] {
  return listRequestUrls(fetchMock).filter((url) => url.startsWith('/api/tasks?'))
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

describe('initiator-tasks: список собственных заданий', () => {
  it('загружает реестр со scope=mine и показывает ссылки на карточку и создание', async () => {
    const fetchMock = stubFetchRoutes(meAuthenticated(INITIATOR), taskListRoute())

    renderAppAt('/tasks')

    expect(await screen.findByRole('heading', { name: 'Реестр заданий' })).toBeInTheDocument()
    const cardLink = await screen.findByRole('link', { name: 'Выгрузка реестра' })
    expect(cardLink).toHaveAttribute('href', `/tasks/${TASK_ID_1}`)
    expect(screen.getByRole('link', { name: 'Новое задание' })).toHaveAttribute('href', '/tasks/new')
    expect(screen.getByRole('link', { name: 'Создать задание' })).toHaveAttribute('href', '/tasks/new')
    expect(screen.queryByText('Placeholder / Заглушка')).not.toBeInTheDocument()

    await waitFor(() => expect(listUrls(fetchMock)).toHaveLength(1))
    const url = listUrls(fetchMock)[0]
    expect(searchParamOf(url, 'scope')).toBe('mine')
    expect(searchParamOf(url, 'page')).toBe('0')
  })

  it('показывает пользовательский статус и время создания каждого задания', async () => {
    stubFetchRoutes(
      meAuthenticated(INITIATOR),
      taskListRoute(() =>
        jsonResponse(
          taskPage({
            content: [
              taskListItem({ userStatus: 'DONE' }),
              taskListItem({
                businessTaskId: '11111111-2222-4333-8444-555555555559',
                title: 'Ждёт исправления',
                userStatus: 'ACTION_REQUIRED',
              }),
              taskListItem({
                businessTaskId: '11111111-2222-4333-8444-555555555558',
                title: 'Отправляется ночью',
                userStatus: 'SENDING',
              }),
            ],
            totalElements: 3,
          }),
        ),
      ),
    )

    renderAppAt('/tasks')

    const items = await screen.findByRole('list', { name: 'Задания инициатора' })
    const view = within(items)
    expect(view.getByText('Отправляется')).toBeInTheDocument()
    expect(view.getByText('Выполнено')).toBeInTheDocument()
    expect(view.getByText('Требуется моё действие')).toBeInTheDocument()
    expect(view.getAllByText(/Создано/).length).toBe(3)
  })

  it('восстанавливает поиск, фильтр, сортировку и страницу из query-строки адреса', async () => {
    const fetchMock = stubFetchRoutes(meAuthenticated(INITIATOR), taskListRoute())

    renderList('/tasks?query=%D1%81%D0%B5%D0%BA%D1%80%D0%B5%D1%82&status=DONE&sort=createdAt%2Casc&page=1')

    const input = await screen.findByLabelText('Поиск по названию и описанию')
    expect(input).toHaveValue('секрет')
    expect(screen.getByLabelText('Статус')).toHaveValue('DONE')
    expect(screen.getByLabelText('Сортировка')).toHaveValue('createdAt,asc')
    expect(screen.getByTestId('search-params')).toHaveTextContent('page=1')

    await waitFor(() => expect(listUrls(fetchMock)).toHaveLength(1))
    const url = listUrls(fetchMock)[0]
    expect(searchParamOf(url, 'query')).toBe('секрет')
    expect(searchParamOf(url, 'status')).toBe('DONE')
    expect(searchParamOf(url, 'sort')).toBe('createdAt,asc')
    expect(searchParamOf(url, 'page')).toBe('1')
  })

  it('поиск по названию и описанию отправляет query и сбрасывает страницу', async () => {
    const fetchMock = stubFetchRoutes(meAuthenticated(INITIATOR), taskListRoute())

    renderList('/tasks?page=1')

    await waitFor(() => expect(listUrls(fetchMock)).toHaveLength(1))
    fireEvent.change(await screen.findByLabelText('Поиск по названию и описанию'), {
      target: { value: 'месячный отчёт' },
    })
    fireEvent.click(screen.getByRole('button', { name: 'Найти' }))

    await waitFor(() => expect(listUrls(fetchMock)).toHaveLength(2))
    const url = lastListUrl(fetchMock)
    expect(searchParamOf(url, 'query')).toBe('месячный отчёт')
    expect(searchParamOf(url, 'page')).toBe('0')
    expect(screen.getByTestId('search-params')).toHaveTextContent('query=')
    expect(screen.getByTestId('search-params')).not.toHaveTextContent('page=1')
  })

  it('фильтр по пользовательскому статусу отправляет status и сбрасывает страницу', async () => {
    const fetchMock = stubFetchRoutes(meAuthenticated(INITIATOR), taskListRoute())

    renderList('/tasks?page=1')

    await waitFor(() => expect(listUrls(fetchMock)).toHaveLength(1))
    fireEvent.change(screen.getByLabelText('Статус'), { target: { value: 'ACTION_REQUIRED' } })

    await waitFor(() => expect(listUrls(fetchMock)).toHaveLength(2))
    const url = lastListUrl(fetchMock)
    expect(searchParamOf(url, 'status')).toBe('ACTION_REQUIRED')
    expect(searchParamOf(url, 'page')).toBe('0')
  })

  it('сортировка по времени создания отправляет sort', async () => {
    const fetchMock = stubFetchRoutes(meAuthenticated(INITIATOR), taskListRoute())

    renderList('/tasks')

    await waitFor(() => expect(listUrls(fetchMock)).toHaveLength(1))
    fireEvent.change(screen.getByLabelText('Сортировка'), { target: { value: 'createdAt,asc' } })

    await waitFor(() => expect(listUrls(fetchMock)).toHaveLength(2))
    expect(searchParamOf(lastListUrl(fetchMock), 'sort')).toBe('createdAt,asc')
    expect(screen.getByTestId('search-params')).toHaveTextContent('sort=createdAt%2Casc')
  })

  it('недопустимые параметры адреса опускаются к значениям по умолчанию', async () => {
    const fetchMock = stubFetchRoutes(meAuthenticated(INITIATOR), taskListRoute())

    renderList('/tasks?status=HACKED&sort=createdAt,desc;drop&page=-3')

    await waitFor(() => expect(listUrls(fetchMock)).toHaveLength(1))
    const url = listUrls(fetchMock)[0]
    expect(searchParamOf(url, 'status')).toBeNull()
    expect(searchParamOf(url, 'sort')).toBe('createdAt,desc')
    expect(searchParamOf(url, 'page')).toBe('0')
    expect(screen.getByLabelText('Статус')).toHaveValue('')
    expect(screen.getByLabelText('Сортировка')).toHaveValue('createdAt,desc')
  })

  it('пагинация: «Вперёд» запрашивает следующую страницу, «Назад» недоступна на первой', async () => {
    const fetchMock = stubFetchRoutes(
      meAuthenticated(INITIATOR),
      taskListRoute((url) =>
        jsonResponse(
          taskPage({
            page: Number(searchParamOf(url, 'page') ?? '0'),
            totalElements: 21,
            totalPages: 2,
          }),
        ),
      ),
    )

    renderList('/tasks')

    expect(await screen.findByRole('button', { name: 'Назад' })).toBeDisabled()
    const forward = screen.getByRole('button', { name: 'Вперёд' })
    expect(forward).toBeEnabled()
    fireEvent.click(forward)

    await waitFor(() => expect(listUrls(fetchMock)).toHaveLength(2))
    expect(searchParamOf(lastListUrl(fetchMock), 'page')).toBe('1')
    expect(screen.getByTestId('search-params')).toHaveTextContent('page=1')

    await waitFor(() => expect(screen.getByRole('button', { name: 'Назад' })).toBeEnabled())
  })

  it('пустой реестр без фильтров предлагает создать задание', async () => {
    stubFetchRoutes(
      meAuthenticated(INITIATOR),
      taskListRoute(() => jsonResponse(taskPage({ content: [], totalElements: 0, totalPages: 0 }))),
    )

    renderAppAt('/tasks')

    expect(await screen.findByText('Заданий не найдено')).toBeInTheDocument()
    expect(screen.getByText(/Создайте первое задание/)).toBeInTheDocument()
  })

  it('пустой результат при активных фильтрах предлагает изменить запрос', async () => {
    stubFetchRoutes(
      meAuthenticated(INITIATOR),
      taskListRoute(() => jsonResponse(taskPage({ content: [], totalElements: 0, totalPages: 0 }))),
    )

    renderList('/tasks?query=отсутствует')

    expect(await screen.findByText('Заданий не найдено')).toBeInTheDocument()
    expect(screen.getByText(/Попробуйте изменить поисковую строку или фильтр/)).toBeInTheDocument()
  })

  it('ошибка загрузки показывается явно и повторная попытка перечитывает реестр', async () => {
    let attempts = 0
    const fetchMock = stubFetchRoutes(
      meAuthenticated(INITIATOR),
      taskListRoute(() => {
        attempts += 1
        return attempts === 1 ? serverError() : jsonResponse(taskPage())
      }),
    )

    renderAppAt('/tasks')

    const alert = await screen.findByRole('alert')
    expect(alert).toHaveTextContent('Внутренняя ошибка сервера')
    expect(screen.queryByText('Заданий не найдено')).not.toBeInTheDocument()

    fireEvent.click(screen.getByRole('button', { name: 'Повторить загрузку' }))

    expect(await screen.findByRole('link', { name: 'Выгрузка реестра' })).toBeInTheDocument()
    await waitFor(() => expect(listUrls(fetchMock)).toHaveLength(2))
  })

  it('сетевой сбой не подменяется пустым реестром', async () => {
    stubFetchRoutes(
      meAuthenticated(INITIATOR),
      taskListRoute(() => Promise.reject(new TypeError('fetch failed'))),
    )

    renderAppAt('/tasks')

    const alert = await screen.findByRole('alert')
    expect(alert).toHaveTextContent('Сбой связи с сервером')
    expect(alert).toHaveTextContent('Проверьте соединение и повторите попытку.')
  })

  it('при смене страницы ошибка не оставляет устаревшую выдачу на экране', async () => {
    stubFetchRoutes(
      meAuthenticated(INITIATOR),
      taskListRoute((url) =>
        url.includes('page=1')
          ? serverError()
          : jsonResponse(
              taskPage({
                content: [taskListItem({ title: 'Первая страница' })],
                totalElements: 21,
                totalPages: 2,
              }),
            ),
      ),
    )

    renderList('/tasks')

    expect(await screen.findByRole('link', { name: 'Первая страница' })).toBeInTheDocument()
    fireEvent.click(screen.getByRole('button', { name: 'Вперёд' }))

    const alert = await screen.findByRole('alert')
    expect(alert).toHaveTextContent('Внутренняя ошибка сервера')
    expect(screen.queryByRole('link', { name: 'Первая страница' })).not.toBeInTheDocument()
  })

  it('короткий опрос дозапрашивает реестр и останавливается после unmount', async () => {
    vi.useFakeTimers()
    const fetchMock = stubFetchRoutes(meAuthenticated(INITIATOR), taskListRoute())

    const view = renderAppAt('/tasks')

    await act(async () => {
      await vi.advanceTimersByTimeAsync(0)
    })
    expect(listUrls(fetchMock)).toHaveLength(1)
    expect(
      within(screen.getByRole('list', { name: 'Задания инициатора' })).getByText('Отправляется'),
    ).toBeInTheDocument()

    await act(async () => {
      await vi.advanceTimersByTimeAsync(5000)
    })
    expect(listUrls(fetchMock)).toHaveLength(2)

    await act(async () => {
      await vi.advanceTimersByTimeAsync(5000)
    })
    expect(listUrls(fetchMock)).toHaveLength(3)

    view.unmount()
    await act(async () => {
      await vi.advanceTimersByTimeAsync(15000)
    })
    expect(listUrls(fetchMock)).toHaveLength(3)
  })

  it('OPERATOR на /tasks видит честную заглушку без запроса реестра инициатора', async () => {
    const fetchMock = stubFetchRoutes(meAuthenticated(DEMO_USERS.OPERATOR))

    renderAppAt('/tasks')

    expect(await screen.findByRole('heading', { name: 'Реестр заданий' })).toBeInTheDocument()
    expect(screen.getByText('Placeholder / Заглушка')).toBeInTheDocument()
    expect(screen.queryByLabelText('Поиск по названию и описанию')).not.toBeInTheDocument()
    expect(listUrls(fetchMock)).toHaveLength(0)
  })

  it('MANAGER на /tasks получает общий реестр, а не экран инициатора', async () => {
    const fetchMock = stubFetchRoutes(meAuthenticated(DEMO_USERS.MANAGER), taskListRoute())

    renderAppAt('/tasks')

    expect(await screen.findByRole('heading', { name: 'Реестр заданий' })).toBeInTheDocument()
    expect(screen.queryByText('Placeholder / Заглушка')).not.toBeInTheDocument()
    expect(screen.queryByRole('link', { name: 'Новое задание' })).not.toBeInTheDocument()
    await waitFor(() => expect(listUrls(fetchMock)).toHaveLength(1))
    expect(searchParamOf(listUrls(fetchMock)[0], 'scope')).toBe('all')
  })
})
