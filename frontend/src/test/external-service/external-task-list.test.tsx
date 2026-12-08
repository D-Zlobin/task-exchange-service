import { fireEvent, render, screen, waitFor, within } from '@testing-library/react'
import { MemoryRouter, Route, Routes, useSearchParams } from 'react-router-dom'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { formatUtcAsLocal } from '../../api/datetime'
import { ExternalServiceTasksPage } from '../../pages/ExternalServiceTasksPage'
import { stubFetchRoutes } from '../auth-helpers'
import { jsonResponse } from '../fetch-mock'
import {
  externalJournalUrls,
  externalReadError,
  externalTaskListItem,
  externalTaskListRoute,
  externalTaskPage,
  searchParamOf,
  TASK_ID_1,
  TASK_ID_2,
} from './helpers'

const LIST_PATH = '/api/external-service/tasks'

function SearchParamsProbe() {
  const [searchParams] = useSearchParams()
  return <output data-testid="search-params">{searchParams.toString()}</output>
}

function renderTaskList(initialEntry = '/external-service/tasks') {
  return render(
    <MemoryRouter initialEntries={[initialEntry]}>
      <SearchParamsProbe />
      <Routes>
        <Route path="/external-service/tasks" element={<ExternalServiceTasksPage />} />
      </Routes>
    </MemoryRouter>,
  )
}

function listUrls(fetchMock: ReturnType<typeof vi.fn>): string[] {
  return externalJournalUrls(fetchMock, LIST_PATH)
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

describe('external-service: реестр внешних заданий', () => {
  it('загружает реестр и показывает задания со ссылками на карточки, состояниями и счётчиками', async () => {
    const fetchMock = stubFetchRoutes(
      externalTaskListRoute(() =>
        jsonResponse(
          externalTaskPage({
            content: [
              externalTaskListItem(),
              externalTaskListItem({
                businessTaskId: TASK_ID_2,
                title: 'Сверка остатков',
                status: 'NOT_ACCEPTED',
                operationsTotal: 1,
                executionsTotal: 0,
              }),
            ],
            totalElements: 2,
          }),
        ),
      ),
    )

    renderTaskList()

    expect(await screen.findByRole('heading', { name: 'Внешние задания' })).toBeInTheDocument()
    const items = screen.getByRole('list', { name: 'Внешние задания' })
    const view = within(items)
    expect(view.getByRole('link', { name: 'Выгрузка реестра контрагентов' })).toHaveAttribute(
      'href',
      `/external-service/tasks/${TASK_ID_1}`,
    )
    expect(view.getByRole('link', { name: 'Сверка остатков' })).toHaveAttribute(
      'href',
      `/external-service/tasks/${TASK_ID_2}`,
    )
    expect(view.getByText('Исполнено успешно')).toBeInTheDocument()
    expect(view.getByText('Не принято')).toBeInTheDocument()
    expect(view.getByText(/Операций: 3 · Исполнений: 1/)).toBeInTheDocument()

    await waitFor(() => expect(listUrls(fetchMock)).toHaveLength(1))
    const url = listUrls(fetchMock)[0]
    expect(searchParamOf(url, 'page')).toBe('0')
    expect(searchParamOf(url, 'size')).toBe('20')
    expect(searchParamOf(url, 'sort')).toBe('createdAt,desc')
    expect(searchParamOf(url, 'query')).toBeNull()
    expect(searchParamOf(url, 'status')).toBeNull()
  })

  it('фильтр по внешнему состоянию отправляет status и сбрасывает страницу', async () => {
    const fetchMock = stubFetchRoutes(externalTaskListRoute())

    renderTaskList('/external-service/tasks?page=1')

    await waitFor(() => expect(listUrls(fetchMock)).toHaveLength(1))
    fireEvent.change(screen.getByLabelText('Внешнее состояние'), { target: { value: 'ACCEPTED' } })

    await waitFor(() => expect(listUrls(fetchMock)).toHaveLength(2))
    const url = lastListUrl(fetchMock)
    expect(searchParamOf(url, 'status')).toBe('ACCEPTED')
    expect(searchParamOf(url, 'page')).toBe('0')
    expect(screen.getByTestId('search-params')).toHaveTextContent('status=ACCEPTED')
  })

  it('поиск по идентификатору задания отправляется параметром query после подтверждения формы', async () => {
    const fetchMock = stubFetchRoutes(externalTaskListRoute())

    renderTaskList()

    await waitFor(() => expect(listUrls(fetchMock)).toHaveLength(1))
    fireEvent.change(screen.getByLabelText('Поиск по идентификатору задания'), {
      target: { value: '11111111' },
    })
    fireEvent.click(screen.getByRole('button', { name: 'Найти' }))

    await waitFor(() => expect(listUrls(fetchMock)).toHaveLength(2))
    expect(searchParamOf(lastListUrl(fetchMock), 'query')).toBe('11111111')
  })

  it('сортировка по идентификатору отправляет sort=businessTaskId,asc', async () => {
    const fetchMock = stubFetchRoutes(externalTaskListRoute())

    renderTaskList()

    await waitFor(() => expect(listUrls(fetchMock)).toHaveLength(1))
    fireEvent.change(screen.getByLabelText('Сортировка'), { target: { value: 'businessTaskId,asc' } })

    await waitFor(() => expect(listUrls(fetchMock)).toHaveLength(2))
    expect(searchParamOf(lastListUrl(fetchMock), 'sort')).toBe('businessTaskId,asc')
    expect(screen.getByTestId('search-params')).toHaveTextContent('sort=businessTaskId%2Casc')
  })

  it('пагинация запрашивает следующую страницу и отражает её в адресе', async () => {
    const fetchMock = stubFetchRoutes(
      externalTaskListRoute((url) => {
        const page = Number(searchParamOf(url, 'page') ?? '0')
        return jsonResponse(
          externalTaskPage({
            page,
            totalElements: 40,
            totalPages: 2,
            content: [externalTaskListItem({ businessTaskId: page === 0 ? TASK_ID_1 : TASK_ID_2 })],
          }),
        )
      }),
    )

    renderTaskList()

    expect(await screen.findByText('Показано 1 из 40')).toBeInTheDocument()
    fireEvent.click(screen.getByRole('button', { name: 'Вперёд' }))

    await waitFor(() => expect(listUrls(fetchMock)).toHaveLength(2))
    expect(searchParamOf(lastListUrl(fetchMock), 'page')).toBe('1')
    expect(await screen.findByText('Страница 2 из 2')).toBeInTheDocument()
  })

  it('пустой реестр без фильтров и с фильтрами объясняется по-разному', async () => {
    stubFetchRoutes(
      externalTaskListRoute(() => jsonResponse(externalTaskPage({ content: [], totalElements: 0, totalPages: 0 }))),
    )

    const first = renderTaskList()
    expect(await screen.findByText('Внешних заданий не найдено')).toBeInTheDocument()
    expect(screen.getByText(/появятся после первой доставки/)).toBeInTheDocument()
    first.unmount()

    renderTaskList('/external-service/tasks?status=ACCEPTED')
    expect(await screen.findByText('Внешних заданий не найдено')).toBeInTheDocument()
    expect(screen.getByText('Попробуйте изменить поисковую строку или фильтры.')).toBeInTheDocument()
  })

  it('ошибка 502 показывается явно со временем последнего чтения и не подменяется пустым реестром', async () => {
    let attempts = 0
    const fetchMock = stubFetchRoutes(
      externalTaskListRoute(() => {
        attempts += 1
        return attempts === 1
          ? externalReadError('Эмулятор недоступен', '2026-12-08T09:50:00Z', LIST_PATH)
          : jsonResponse(externalTaskPage())
      }),
    )

    renderTaskList()

    const alert = await screen.findByRole('alert')
    expect(alert).toHaveTextContent('Внешний сервис недоступен')
    expect(alert).toHaveTextContent(`Последнее успешное чтение: ${formatUtcAsLocal('2026-12-08T09:50:00Z')}`)
    expect(screen.queryByText('Внешних заданий не найдено')).not.toBeInTheDocument()

    fireEvent.click(screen.getByRole('button', { name: 'Повторить загрузку' }))
    expect(await screen.findByRole('list', { name: 'Внешние задания' })).toBeInTheDocument()
    expect(listUrls(fetchMock)).toHaveLength(2)
  })

  it('показывает состояние загрузки до ответа сервера', async () => {
    let resolveList: ((response: Response) => void) | null = null
    stubFetchRoutes(
      externalTaskListRoute(
        () =>
          new Promise<Response>((resolve) => {
            resolveList = resolve
          }),
      ),
    )

    renderTaskList()

    expect(await screen.findByText('Загрузка внешних заданий…')).toBeInTheDocument()
    resolveList!(jsonResponse(externalTaskPage()))
    expect(await screen.findByRole('list', { name: 'Внешние задания' })).toBeInTheDocument()
  })

  it('недопустимые значения фильтров в адресе опускаются и не превращаются в ошибку сервера', async () => {
    const fetchMock = stubFetchRoutes(externalTaskListRoute())

    renderTaskList('/external-service/tasks?status=BROKEN&sort=title,asc&page=-3')

    await waitFor(() => expect(listUrls(fetchMock)).toHaveLength(1))
    const url = listUrls(fetchMock)[0]
    expect(searchParamOf(url, 'status')).toBeNull()
    expect(searchParamOf(url, 'sort')).toBe('createdAt,desc')
    expect(searchParamOf(url, 'page')).toBe('0')
  })
})
