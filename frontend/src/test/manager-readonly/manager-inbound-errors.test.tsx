import { fireEvent, screen, waitFor, within } from '@testing-library/react'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { meAuthenticated, stubFetchRoutes } from '../auth-helpers'
import { renderAppAt } from '../render-app'
import {
  ERROR_ID_1,
  inboundErrorDetailsRoute,
  inboundErrorListRoute,
  inboundErrorMutationRequests,
  inboundErrorPage,
  inboundErrorRequestUrls,
  MANAGER,
  searchParamOf,
  TASK_ID_1,
} from '../inbound-errors/helpers'
import { jsonResponse } from '../fetch-mock'

beforeEach(() => {
  localStorage.clear()
})

afterEach(() => {
  vi.useRealTimers()
  vi.unstubAllGlobals()
})

describe('manager-readonly: реестр входящих ошибок руководителя', () => {
  it('руководитель получает общий реестр со ссылками на карточки без действий оператора', async () => {
    const fetchMock = stubFetchRoutes(meAuthenticated(MANAGER), inboundErrorListRoute())

    renderAppAt('/inbound-errors')

    expect(await screen.findByRole('heading', { name: 'Входящие ошибки' })).toBeInTheDocument()
    const list = await screen.findByRole('list', { name: 'Входящие ошибки' })
    const view = within(list)
    expect(view.getByRole('link', { name: 'Повреждённое сообщение' })).toHaveAttribute(
      'href',
      `/inbound-errors/${ERROR_ID_1}`,
    )
    expect(view.getByText(`Задание: ${TASK_ID_1}`)).toBeInTheDocument()

    // Ни кнопок, ни форм изменяющих действий оператора.
    expect(
      screen.queryByRole('button', { name: /Повторить обработку|Отметить решённой/ }),
    ).not.toBeInTheDocument()
    expect(screen.queryByLabelText('Действия оператора')).not.toBeInTheDocument()

    await waitFor(() => expect(inboundErrorRequestUrls(fetchMock).length).toBeGreaterThan(0))
    expect(inboundErrorMutationRequests(fetchMock)).toEqual([])
  })

  it('фильтры реестра отправляют те же контрактные параметры и сбрасывают страницу', async () => {
    const fetchMock = stubFetchRoutes(
      meAuthenticated(MANAGER),
      inboundErrorListRoute(() =>
        jsonResponse(inboundErrorPage({ totalElements: 41, totalPages: 3 })),
      ),
    )

    renderAppAt('/inbound-errors?page=2')

    await screen.findByRole('list', { name: 'Входящие ошибки' })
    await waitFor(() => expect(inboundErrorRequestUrls(fetchMock)).toHaveLength(1))
    expect(searchParamOf(inboundErrorRequestUrls(fetchMock)[0], 'page')).toBe('2')

    fireEvent.change(screen.getByLabelText('Состояние ошибки'), { target: { value: 'OPEN' } })
    await waitFor(() => expect(inboundErrorRequestUrls(fetchMock)).toHaveLength(2))
    expect(searchParamOf(inboundErrorRequestUrls(fetchMock)[1], 'status')).toBe('OPEN')
    expect(searchParamOf(inboundErrorRequestUrls(fetchMock)[1], 'page')).toBe('0')

    fireEvent.change(screen.getByLabelText('Класс ошибки'), { target: { value: 'UNAUTHENTICATED' } })
    fireEvent.change(screen.getByLabelText('Поиск по идентификаторам и диагностике'), {
      target: { value: 'payload' },
    })
    fireEvent.change(screen.getByLabelText('Идентификатор задания (UUID)'), {
      target: { value: TASK_ID_1 },
    })
    fireEvent.click(screen.getByRole('button', { name: 'Найти' }))

    await waitFor(() => expect(inboundErrorRequestUrls(fetchMock).length).toBeGreaterThanOrEqual(4))
    const urls = inboundErrorRequestUrls(fetchMock)
    const last = urls[urls.length - 1]
    expect(searchParamOf(last, 'status')).toBe('OPEN')
    expect(searchParamOf(last, 'errorClass')).toBe('UNAUTHENTICATED')
    expect(searchParamOf(last, 'query')).toBe('payload')
    expect(searchParamOf(last, 'businessTaskId')).toBe(TASK_ID_1)
    expect(searchParamOf(last, 'page')).toBe('0')
    expect(inboundErrorMutationRequests(fetchMock)).toEqual([])
  })

  it('реестр доступен с клавиатуры: фильтры, ссылка карточки и пагинация получают фокус', async () => {
    stubFetchRoutes(
      meAuthenticated(MANAGER),
      inboundErrorListRoute(() =>
        jsonResponse(inboundErrorPage({ totalElements: 21, totalPages: 2 })),
      ),
    )

    renderAppAt('/inbound-errors')

    const cardLink = await screen.findByRole('link', { name: 'Повреждённое сообщение' })
    const focusable = [
      screen.getByLabelText('Поиск по идентификаторам и диагностике'),
      screen.getByLabelText('Состояние ошибки'),
      screen.getByLabelText('Класс ошибки'),
      screen.getByLabelText('Идентификатор задания (UUID)'),
      screen.getByLabelText('Сортировка'),
      screen.getByRole('button', { name: 'Найти' }),
      cardLink,
      screen.getByRole('button', { name: 'Вперёд' }),
    ]
    for (const element of focusable) {
      expect(element).not.toHaveAttribute('tabindex', '-1')
      element.focus()
      expect(element).toHaveFocus()
    }
  })

  it('карточка входящей ошибки по прямому маршруту — только чтение, без изменяющих запросов', async () => {
    const fetchMock = stubFetchRoutes(meAuthenticated(MANAGER), inboundErrorDetailsRoute(ERROR_ID_1))

    renderAppAt(`/inbound-errors/${ERROR_ID_1}`)

    expect(await screen.findByRole('heading', { name: 'Входящая ошибка' })).toBeInTheDocument()
    expect(screen.getByLabelText('Диагностика ошибки')).toBeInTheDocument()
    expect(screen.getByLabelText('Очищенный payload')).toBeInTheDocument()
    expect(screen.getByLabelText('Связанные идентификаторы')).toBeInTheDocument()
    expect(screen.getByLabelText('История обработки')).toBeInTheDocument()
    expect(screen.getByText(/Представление только для чтения/)).toBeInTheDocument()
    expect(
      screen.queryByRole('button', { name: /Повторить обработку|Отметить решённой/ }),
    ).not.toBeInTheDocument()

    await waitFor(() => expect(inboundErrorRequestUrls(fetchMock).length).toBeGreaterThan(0))
    expect(inboundErrorMutationRequests(fetchMock)).toEqual([])
  })
})
