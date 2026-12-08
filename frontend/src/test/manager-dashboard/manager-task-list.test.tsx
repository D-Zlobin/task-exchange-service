import { fireEvent, screen, waitFor, within } from '@testing-library/react'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { utcIsoToLocalInputValue } from '../../features/initiator-tasks/manager-task-list-params'
import { DEMO_USERS, meAuthenticated, stubFetchRoutes } from '../auth-helpers'
import { jsonResponse } from '../fetch-mock'
import { renderAppAt } from '../render-app'
import {
  listRequestUrls,
  searchParamOf,
  serverError,
  TASK_ID_1,
  TASK_ID_2,
  taskListItem,
  taskListRoute,
  taskPage,
} from '../initiator-tasks/helpers'

const MANAGER = DEMO_USERS.MANAGER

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

describe('manager-tasks: общий реестр руководителя на /tasks', () => {
  it('запрашивает общий реестр со scope=all и не показывает действия инициатора', async () => {
    const fetchMock = stubFetchRoutes(meAuthenticated(MANAGER), taskListRoute())

    renderAppAt('/tasks')

    expect(await screen.findByRole('heading', { name: 'Реестр заданий' })).toBeInTheDocument()
    expect(screen.queryByText('Placeholder / Заглушка')).not.toBeInTheDocument()
    const cardLink = await screen.findByRole('link', { name: 'Выгрузка реестра' })
    expect(cardLink).toHaveAttribute('href', `/tasks/${TASK_ID_1}`)
    expect(screen.queryByRole('link', { name: 'Новое задание' })).not.toBeInTheDocument()
    expect(screen.queryByRole('link', { name: 'Создать задание' })).not.toBeInTheDocument()

    await waitFor(() => expect(listUrls(fetchMock)).toHaveLength(1))
    const url = listUrls(fetchMock)[0]
    expect(searchParamOf(url, 'scope')).toBe('all')
    expect(searchParamOf(url, 'page')).toBe('0')
    expect(searchParamOf(url, 'size')).toBe('20')
    expect(searchParamOf(url, 'status')).toBeNull()
  })

  it('показывает инициатора, состояние обмена и фактический результат каждого задания', async () => {
    stubFetchRoutes(
      meAuthenticated(MANAGER),
      taskListRoute(() =>
        jsonResponse(
          taskPage({
            content: [
              taskListItem({
                initiatorLogin: 'ivan',
                userStatus: 'DONE',
                exchangeState: 'PROCESSING_COMPLETED',
                actualOutcome: 'SUCCESS',
              }),
              taskListItem({
                businessTaskId: TASK_ID_2,
                title: 'Сбой выгрузки',
                initiatorLogin: 'olga',
                userStatus: 'ACTION_REQUIRED',
                exchangeState: 'ACTION_REQUIRED',
                actualOutcome: 'FAILURE',
              }),
            ],
            totalElements: 2,
          }),
        ),
      ),
    )

    renderAppAt('/tasks')

    const items = await screen.findByRole('list', { name: 'Задания общего реестра' })
    const view = within(items)
    expect(view.getByText(/Инициатор ivan/)).toBeInTheDocument()
    expect(view.getByText(/Инициатор olga/)).toBeInTheDocument()
    expect(view.getByText(/Обмен: Обработка завершена · Фактический результат: Успешно/)).toBeInTheDocument()
    expect(view.getByText(/Обмен: Требует действия · Фактический результат: Ошибка исполнения/)).toBeInTheDocument()
    expect(view.getByText('Выполнено')).toBeInTheDocument()
    expect(view.getByText('Требуется моё действие')).toBeInTheDocument()
  })

  it('не показывает инициаторский фильтр пользовательского статуса', async () => {
    stubFetchRoutes(meAuthenticated(MANAGER), taskListRoute())

    renderAppAt('/tasks')

    expect(await screen.findByLabelText('Состояние обмена')).toBeInTheDocument()
    expect(screen.getByLabelText('Фактический результат')).toBeInTheDocument()
    expect(screen.getByLabelText('Инициатор')).toBeInTheDocument()
    expect(screen.queryByLabelText('Статус')).not.toBeInTheDocument()
  })

  it('фильтры инициатора, состояния, исхода и периода отправляются разрешёнными параметрами', async () => {
    const fetchMock = stubFetchRoutes(meAuthenticated(MANAGER), taskListRoute())

    renderAppAt('/tasks?page=1')

    await waitFor(() => expect(listUrls(fetchMock)).toHaveLength(1))
    fireEvent.change(await screen.findByLabelText('Поиск по названию и описанию'), {
      target: { value: 'выгрузка' },
    })
    fireEvent.change(screen.getByLabelText('Инициатор'), { target: { value: 'ivan' } })
    fireEvent.change(screen.getByLabelText('Создано от (локальное время)'), {
      target: { value: '2026-12-08T09:00' },
    })
    fireEvent.change(screen.getByLabelText('Создано до (локальное время)'), {
      target: { value: '2026-12-09T18:30' },
    })
    // Выбор в списках применяется сразу и сам сбрасывает страницу.
    fireEvent.change(screen.getByLabelText('Состояние обмена'), {
      target: { value: 'MANUALLY_CLOSED' },
    })
    fireEvent.change(screen.getByLabelText('Фактический результат'), {
      target: { value: 'SUCCESS' },
    })
    fireEvent.click(screen.getByRole('button', { name: 'Найти' }))

    await waitFor(() => {
      const url = lastListUrl(fetchMock)
      expect(searchParamOf(url, 'scope')).toBe('all')
      expect(searchParamOf(url, 'query')).toBe('выгрузка')
      expect(searchParamOf(url, 'exchangeState')).toBe('MANUALLY_CLOSED')
      expect(searchParamOf(url, 'actualOutcome')).toBe('SUCCESS')
      expect(searchParamOf(url, 'initiator')).toBe('ivan')
      expect(searchParamOf(url, 'from')).toBe(new Date('2026-12-08T09:00').toISOString())
      expect(searchParamOf(url, 'to')).toBe(new Date('2026-12-09T18:30').toISOString())
      expect(searchParamOf(url, 'page')).toBe('0')
      expect(searchParamOf(url, 'status')).toBeNull()
    })
  })

  it('восстанавливает фильтры и страницу из адреса, включая ссылки показателей панели', async () => {
    const from = '2026-12-08T06:00:00.000Z'
    const fetchMock = stubFetchRoutes(meAuthenticated(MANAGER), taskListRoute())

    renderAppAt(
      `/tasks?exchangeState=MANUALLY_CLOSED&actualOutcome=SUCCESS&initiator=ivan&from=${encodeURIComponent(from)}&sort=createdAt%2Casc&page=1`,
    )

    expect(await screen.findByLabelText('Состояние обмена')).toHaveValue('MANUALLY_CLOSED')
    expect(screen.getByLabelText('Фактический результат')).toHaveValue('SUCCESS')
    expect(screen.getByLabelText('Инициатор')).toHaveValue('ivan')
    expect(screen.getByLabelText('Создано от (локальное время)')).toHaveValue(
      utcIsoToLocalInputValue(from),
    )
    expect(screen.getByLabelText('Сортировка')).toHaveValue('createdAt,asc')

    await waitFor(() => expect(listUrls(fetchMock)).toHaveLength(1))
    const url = listUrls(fetchMock)[0]
    expect(searchParamOf(url, 'exchangeState')).toBe('MANUALLY_CLOSED')
    expect(searchParamOf(url, 'actualOutcome')).toBe('SUCCESS')
    expect(searchParamOf(url, 'initiator')).toBe('ivan')
    expect(searchParamOf(url, 'from')).toBe(from)
    expect(searchParamOf(url, 'sort')).toBe('createdAt,asc')
    expect(searchParamOf(url, 'page')).toBe('1')
  })

  it('недопустимые параметры адреса опускаются к значениям по умолчанию', async () => {
    const fetchMock = stubFetchRoutes(meAuthenticated(MANAGER), taskListRoute())

    renderAppAt('/tasks?exchangeState=HACKED&actualOutcome=DROP&from=not-a-date&page=-2')

    await waitFor(() => expect(listUrls(fetchMock)).toHaveLength(1))
    const url = listUrls(fetchMock)[0]
    expect(searchParamOf(url, 'exchangeState')).toBeNull()
    expect(searchParamOf(url, 'actualOutcome')).toBeNull()
    expect(searchParamOf(url, 'from')).toBeNull()
    expect(searchParamOf(url, 'page')).toBe('0')
    expect(screen.getByLabelText('Состояние обмена')).toHaveValue('')
  })

  it('пагинация запрашивает следующую страницу общего реестра', async () => {
    const fetchMock = stubFetchRoutes(
      meAuthenticated(MANAGER),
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

    renderAppAt('/tasks')

    expect(await screen.findByRole('button', { name: 'Назад' })).toBeDisabled()
    fireEvent.click(screen.getByRole('button', { name: 'Вперёд' }))

    await waitFor(() => expect(listUrls(fetchMock)).toHaveLength(2))
    expect(searchParamOf(lastListUrl(fetchMock), 'page')).toBe('1')
    expect(searchParamOf(lastListUrl(fetchMock), 'scope')).toBe('all')
  })

  it('пустой общий реестр честно сообщает об отсутствии заданий', async () => {
    stubFetchRoutes(
      meAuthenticated(MANAGER),
      taskListRoute(() => jsonResponse(taskPage({ content: [], totalElements: 0, totalPages: 0 }))),
    )

    renderAppAt('/tasks')

    expect(await screen.findByText('Заданий не найдено')).toBeInTheDocument()
    expect(screen.getByText(/Задания инициаторов появятся в этом реестре/)).toBeInTheDocument()
  })

  it('пустой результат при активных фильтрах предлагает изменить запрос', async () => {
    stubFetchRoutes(
      meAuthenticated(MANAGER),
      taskListRoute(() => jsonResponse(taskPage({ content: [], totalElements: 0, totalPages: 0 }))),
    )

    renderAppAt('/tasks?initiator=nichego')

    expect(await screen.findByText('Заданий не найдено')).toBeInTheDocument()
    expect(
      screen.getByText(/Попробуйте изменить поисковую строку или фильтры/),
    ).toBeInTheDocument()
  })

  it('ошибка загрузки показывается явно и повтор перечитывает реестр', async () => {
    let attempts = 0
    const fetchMock = stubFetchRoutes(
      meAuthenticated(MANAGER),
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

  it('не содержит изменяющих действий: только поиск, пагинация и ссылки чтения', async () => {
    stubFetchRoutes(meAuthenticated(MANAGER), taskListRoute())

    renderAppAt('/tasks')

    await screen.findByRole('link', { name: 'Выгрузка реестра' })
    const buttonNames = screen.getAllByRole('button').map((button) => button.textContent)
    expect(buttonNames.sort()).toEqual(['Вперёд', 'Назад', 'Найти', 'Выйти'].sort())
    expect(screen.queryByRole('link', { name: /Создать|Новое задание/ })).not.toBeInTheDocument()
    const main = screen.getByRole('main')
    for (const link of within(main).getAllByRole('link')) {
      expect(link.getAttribute('href')).toMatch(/^\/tasks\//)
    }
  })

  it('фильтры и ссылки реестра доступны с клавиатуры', async () => {
    stubFetchRoutes(meAuthenticated(MANAGER), taskListRoute())

    renderAppAt('/tasks')

    const cardLink = await screen.findByRole('link', { name: 'Выгрузка реестра' })
    const focusable = [
      screen.getByLabelText('Поиск по названию и описанию'),
      screen.getByLabelText('Состояние обмена'),
      screen.getByLabelText('Фактический результат'),
      screen.getByLabelText('Инициатор'),
      screen.getByLabelText('Создано от (локальное время)'),
      screen.getByLabelText('Создано до (локальное время)'),
      screen.getByLabelText('Сортировка'),
      screen.getByRole('button', { name: 'Найти' }),
      cardLink,
    ]
    for (const element of focusable) {
      expect(element).not.toHaveAttribute('tabindex', '-1')
      element.focus()
      expect(element).toHaveFocus()
    }
  })
})
