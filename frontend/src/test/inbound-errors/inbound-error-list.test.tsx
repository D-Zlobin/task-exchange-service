import { fireEvent, render, screen, waitFor, within } from '@testing-library/react'
import { MemoryRouter, Route, Routes, useSearchParams } from 'react-router-dom'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { InboundErrorsPage } from '../../pages/InboundErrorsPage'
import { meAuthenticated, stubFetchRoutes } from '../auth-helpers'
import { jsonResponse } from '../fetch-mock'
import {
  ERROR_ID_1,
  ERROR_ID_2,
  OPERATOR,
  TASK_ID_1,
  inboundErrorListItem,
  inboundErrorListRoute,
  inboundErrorPage,
  inboundErrorRequestUrls,
  inboundErrorServerError,
  searchParamOf,
} from './helpers'

function SearchParamsProbe() {
  const [searchParams] = useSearchParams()
  return <output data-testid="search-params">{searchParams.toString()}</output>
}

function renderList(initialEntry = '/inbound-errors') {
  return render(
    <MemoryRouter initialEntries={[initialEntry]}>
      <SearchParamsProbe />
      <Routes>
        <Route path="/inbound-errors" element={<InboundErrorsPage />} />
      </Routes>
    </MemoryRouter>,
  )
}

function listUrls(fetchMock: ReturnType<typeof vi.fn>): string[] {
  return inboundErrorRequestUrls(fetchMock).filter((url) => url.startsWith('/api/operator/inbound-errors?'))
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

describe('inbound-errors: общий реестр входящих ошибок', () => {
  it('загружает реестр и показывает записи со ссылкой на карточку, состояниями и классами', async () => {
    const fetchMock = stubFetchRoutes(
      meAuthenticated(OPERATOR),
      inboundErrorListRoute(() =>
        jsonResponse(
          inboundErrorPage({
            content: [
              inboundErrorListItem(),
              inboundErrorListItem({
                id: ERROR_ID_2,
                status: 'RESOLVED',
                errorClass: 'UNAUTHENTICATED',
                businessTaskId: null,
                operationId: null,
                reprocessable: false,
                message: 'Сообщение без успешной технической аутентификации',
              }),
            ],
            totalElements: 2,
          }),
        ),
      ),
    )

    renderList()

    expect(await screen.findByRole('heading', { name: 'Входящие ошибки' })).toBeInTheDocument()
    const items = screen.getByRole('list', { name: 'Входящие ошибки' })
    const view = within(items)
    const cardLink = view.getByRole('link', { name: 'Повреждённое сообщение' })
    expect(cardLink).toHaveAttribute('href', `/inbound-errors/${ERROR_ID_1}`)
    expect(view.getByRole('link', { name: 'Неаутентифицированное сообщение' })).toHaveAttribute(
      'href',
      `/inbound-errors/${ERROR_ID_2}`,
    )
    expect(view.getByText('Сообщение не прошло валидацию схемы результата')).toBeInTheDocument()
    expect(view.getAllByText('Открыта')).toHaveLength(1)
    expect(view.getAllByText('Решена')).toHaveLength(1)
    expect(view.getByText(`Задание: ${TASK_ID_1}`)).toBeInTheDocument()

    await waitFor(() => expect(listUrls(fetchMock)).toHaveLength(1))
    const url = listUrls(fetchMock)[0]
    expect(searchParamOf(url, 'page')).toBe('0')
    expect(searchParamOf(url, 'size')).toBe('20')
    expect(searchParamOf(url, 'sort')).toBe('receivedAt,desc')
    expect(searchParamOf(url, 'status')).toBeNull()
    expect(searchParamOf(url, 'errorClass')).toBeNull()
    expect(searchParamOf(url, 'businessTaskId')).toBeNull()
    expect(searchParamOf(url, 'query')).toBeNull()
  })

  it('запись без businessTaskId отображается в реестре с явной пометкой', async () => {
    stubFetchRoutes(
      meAuthenticated(OPERATOR),
      inboundErrorListRoute(() =>
        jsonResponse(
          inboundErrorPage({
            content: [
              inboundErrorListItem({
                errorClass: 'MALFORMED_PAYLOAD',
                businessTaskId: null,
                operationId: null,
                message: 'Тело сообщения не является корректным JSON',
              }),
            ],
          }),
        ),
      ),
    )

    renderList()

    const items = await screen.findByRole('list', { name: 'Входящие ошибки' })
    expect(within(items).getByText('Задание: не определено')).toBeInTheDocument()
    expect(within(items).getByText('Тело сообщения не является корректным JSON')).toBeInTheDocument()
  })

  it('фильтр по состоянию отправляет status и сбрасывает страницу', async () => {
    const fetchMock = stubFetchRoutes(meAuthenticated(OPERATOR), inboundErrorListRoute())

    renderList('/inbound-errors?page=1')

    await waitFor(() => expect(listUrls(fetchMock)).toHaveLength(1))
    fireEvent.change(screen.getByLabelText('Состояние ошибки'), { target: { value: 'OPEN' } })

    await waitFor(() => expect(listUrls(fetchMock)).toHaveLength(2))
    const url = lastListUrl(fetchMock)
    expect(searchParamOf(url, 'status')).toBe('OPEN')
    expect(searchParamOf(url, 'page')).toBe('0')
    expect(screen.getByTestId('search-params')).toHaveTextContent('status=OPEN')
  })

  it('фильтр по классу ошибки отправляет errorClass', async () => {
    const fetchMock = stubFetchRoutes(meAuthenticated(OPERATOR), inboundErrorListRoute())

    renderList()

    await waitFor(() => expect(listUrls(fetchMock)).toHaveLength(1))
    fireEvent.change(screen.getByLabelText('Класс ошибки'), { target: { value: 'UNAUTHENTICATED' } })

    await waitFor(() => expect(listUrls(fetchMock)).toHaveLength(2))
    expect(searchParamOf(lastListUrl(fetchMock), 'errorClass')).toBe('UNAUTHENTICATED')
  })

  it('фильтр по идентификатору задания отправляет businessTaskId корректного UUID', async () => {
    const fetchMock = stubFetchRoutes(meAuthenticated(OPERATOR), inboundErrorListRoute())

    renderList()

    await waitFor(() => expect(listUrls(fetchMock)).toHaveLength(1))
    fireEvent.change(screen.getByLabelText('Идентификатор задания (UUID)'), {
      target: { value: TASK_ID_1 },
    })
    fireEvent.click(screen.getByRole('button', { name: 'Найти' }))

    await waitFor(() => expect(listUrls(fetchMock)).toHaveLength(2))
    expect(searchParamOf(lastListUrl(fetchMock), 'businessTaskId')).toBe(TASK_ID_1)
    expect(screen.getByTestId('search-params')).toHaveTextContent(`businessTaskId=${TASK_ID_1}`)
  })

  it('некорректный идентификатор задания отклоняется до запроса с понятной ошибкой', async () => {
    const fetchMock = stubFetchRoutes(meAuthenticated(OPERATOR), inboundErrorListRoute())

    renderList()

    await waitFor(() => expect(listUrls(fetchMock)).toHaveLength(1))
    fireEvent.change(screen.getByLabelText('Идентификатор задания (UUID)'), {
      target: { value: 'не-uuid' },
    })
    fireEvent.click(screen.getByRole('button', { name: 'Найти' }))

    expect(await screen.findByRole('alert')).toHaveTextContent(
      'Укажите идентификатор задания в формате UUID или оставьте поле пустым.',
    )
    expect(listUrls(fetchMock)).toHaveLength(1)
  })

  it('поисковая строка отправляется параметром query после подтверждения формы', async () => {
    const fetchMock = stubFetchRoutes(meAuthenticated(OPERATOR), inboundErrorListRoute())

    renderList()

    await waitFor(() => expect(listUrls(fetchMock)).toHaveLength(1))
    fireEvent.change(screen.getByLabelText('Поиск по идентификаторам и диагностике'), {
      target: { value: 'валидацию схемы' },
    })
    fireEvent.click(screen.getByRole('button', { name: 'Найти' }))

    await waitFor(() => expect(listUrls(fetchMock)).toHaveLength(2))
    expect(searchParamOf(lastListUrl(fetchMock), 'query')).toBe('валидацию схемы')
  })

  it('пагинация запрашивает следующую страницу и отражает её в адресе', async () => {
    const fetchMock = stubFetchRoutes(
      meAuthenticated(OPERATOR),
      inboundErrorListRoute((url) => {
        const page = Number(searchParamOf(url, 'page') ?? '0')
        return jsonResponse(
          inboundErrorPage({
            page,
            totalElements: 40,
            totalPages: 2,
            content: [inboundErrorListItem({ id: page === 0 ? ERROR_ID_1 : ERROR_ID_2 })],
          }),
        )
      }),
    )

    renderList()

    expect(await screen.findByText('Показано 1 из 40')).toBeInTheDocument()
    fireEvent.click(screen.getByRole('button', { name: 'Вперёд' }))

    await waitFor(() => expect(listUrls(fetchMock)).toHaveLength(2))
    expect(searchParamOf(lastListUrl(fetchMock), 'page')).toBe('1')
    expect(screen.getByTestId('search-params')).toHaveTextContent('page=1')
    expect(await screen.findByText('Страница 2 из 2')).toBeInTheDocument()
  })

  it('пустой реестр без фильтров и с фильтрами объясняется по-разному', async () => {
    stubFetchRoutes(
      meAuthenticated(OPERATOR),
      inboundErrorListRoute(() => jsonResponse(inboundErrorPage({ content: [], totalElements: 0, totalPages: 0 }))),
    )

    const first = renderList()
    expect(await screen.findByText('Входящих ошибок не найдено')).toBeInTheDocument()
    expect(
      screen.getByText(/Повреждённые, неизвестные и неаутентифицированные входящие сообщения появятся/),
    ).toBeInTheDocument()
    first.unmount()

    renderList('/inbound-errors?status=RESOLVED')
    expect(await screen.findByText('Входящих ошибок не найдено')).toBeInTheDocument()
    expect(screen.getByText('Попробуйте изменить поисковую строку или фильтры.')).toBeInTheDocument()
  })

  it('ошибка чтения показывается явно и не подменяется пустым реестром; повтор перезагружает', async () => {
    let attempts = 0
    const fetchMock = stubFetchRoutes(
      meAuthenticated(OPERATOR),
      inboundErrorListRoute(() => {
        attempts += 1
        return attempts === 1 ? inboundErrorServerError('Реестр временно недоступен') : jsonResponse(inboundErrorPage())
      }),
    )

    renderList()

    const alert = await screen.findByRole('alert')
    expect(alert).toHaveTextContent('Не удалось загрузить данные')
    expect(alert).toHaveTextContent('Реестр временно недоступен')
    expect(screen.queryByText('Входящих ошибок не найдено')).not.toBeInTheDocument()

    fireEvent.click(screen.getByRole('button', { name: 'Повторить загрузку' }))
    expect(await screen.findByRole('list', { name: 'Входящие ошибки' })).toBeInTheDocument()
    expect(listUrls(fetchMock)).toHaveLength(2)
  })

  it('показывает состояние загрузки до ответа сервера', async () => {
    let resolveList: ((response: Response) => void) | null = null
    stubFetchRoutes(
      meAuthenticated(OPERATOR),
      inboundErrorListRoute(
        () =>
          new Promise<Response>((resolve) => {
            resolveList = resolve
          }),
      ),
    )

    renderList()

    expect(await screen.findByText('Загрузка входящих ошибок…')).toBeInTheDocument()
    resolveList!(jsonResponse(inboundErrorPage()))
    expect(await screen.findByRole('list', { name: 'Входящие ошибки' })).toBeInTheDocument()
  })

  it('недопустимые значения фильтров в адресе опускаются и не превращаются в ошибку сервера', async () => {
    const fetchMock = stubFetchRoutes(meAuthenticated(OPERATOR), inboundErrorListRoute())

    renderList('/inbound-errors?status=BROKEN&errorClass=UNKNOWN&businessTaskId=не-uuid&page=-3')

    await waitFor(() => expect(listUrls(fetchMock)).toHaveLength(1))
    const url = listUrls(fetchMock)[0]
    expect(searchParamOf(url, 'status')).toBeNull()
    expect(searchParamOf(url, 'errorClass')).toBeNull()
    expect(searchParamOf(url, 'businessTaskId')).toBeNull()
    expect(searchParamOf(url, 'page')).toBe('0')
  })
})
