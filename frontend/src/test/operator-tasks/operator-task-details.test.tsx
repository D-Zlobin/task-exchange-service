import { fireEvent, render, screen, waitFor, within } from '@testing-library/react'
import { MemoryRouter, Route, Routes } from 'react-router-dom'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { OperatorTaskDetails } from '../../features/operator-tasks/OperatorTaskDetails'
import { OperatorTaskDetailsPage } from '../../pages/OperatorTaskDetailsPage'
import { meAuthenticated, stubFetchRoutes } from '../auth-helpers'
import { jsonResponse } from '../fetch-mock'
import {
  OPERATION_ID_1,
  OPERATION_ID_2,
  OPERATOR,
  RESULT_ID_1,
  RESULT_ID_2,
  TASK_ID_1,
  operatorRequestUrls,
  operatorServerError,
  operatorTaskDetails,
  operatorTaskDetailsRoute,
  operatorTaskOperationsRoute,
  operatorTaskResultsRoute,
  deliveryOperation,
  deliveryOperationPage,
  inboundResult,
  inboundResultPage,
  searchParamOf,
} from './helpers'

function renderDetails(id = TASK_ID_1) {
  return render(
    <MemoryRouter initialEntries={[`/operator/tasks/${id}`]}>
      <OperatorTaskDetails businessTaskId={id} />
    </MemoryRouter>,
  )
}

function renderDetailsPage(id: string | null) {
  return render(
    <MemoryRouter initialEntries={[id ? `/operator/tasks/${id}` : '/operator/tasks']}>
      <Routes>
        <Route path="/operator/tasks" element={<OperatorTaskDetailsPage />} />
        <Route path="/operator/tasks/:businessTaskId" element={<OperatorTaskDetailsPage />} />
      </Routes>
    </MemoryRouter>,
  )
}

function operationUrls(fetchMock: ReturnType<typeof vi.fn>): string[] {
  return operatorRequestUrls(fetchMock).filter((url) => url.startsWith(`/api/operator/tasks/${TASK_ID_1}/operations?`))
}

function resultUrls(fetchMock: ReturnType<typeof vi.fn>): string[] {
  return operatorRequestUrls(fetchMock).filter((url) => url.startsWith(`/api/operator/tasks/${TASK_ID_1}/results?`))
}

function stubCardRoutes(overrides: {
  details?: () => Response | Promise<Response>
  operations?: () => Response | Promise<Response>
  results?: () => Response | Promise<Response>
} = {}) {
  return stubFetchRoutes(
    meAuthenticated(OPERATOR),
    operatorTaskDetailsRoute(TASK_ID_1, overrides.details ?? (() => jsonResponse(operatorTaskDetails()))),
    operatorTaskOperationsRoute(TASK_ID_1, overrides.operations ?? (() => jsonResponse(deliveryOperationPage()))),
    operatorTaskResultsRoute(TASK_ID_1, overrides.results ?? (() => jsonResponse(inboundResultPage()))),
  )
}

beforeEach(() => {
  localStorage.clear()
})

afterEach(() => {
  vi.useRealTimers()
  vi.unstubAllGlobals()
})

describe('operator-tasks: техническая карточка задания', () => {
  it('показывает бизнес-поля только для чтения и раздельные состояния', async () => {
    stubCardRoutes()

    renderDetails()

    expect(await screen.findByRole('heading', { name: 'Выгрузка реестра' })).toBeInTheDocument()
    const businessBlock = screen.getByLabelText('Бизнес-поля задания')
    expect(within(businessBlock).getByText('Сформировать выгрузку за месяц')).toBeInTheDocument()
    expect(within(businessBlock).getByText(TASK_ID_1)).toBeInTheDocument()
    expect(within(businessBlock).getByText('initiator')).toBeInTheDocument()
    expect(businessBlock.querySelector('input, textarea, select')).toBeNull()

    const exchangeBlock = screen.getByLabelText('Состояние обмена')
    expect(within(exchangeBlock).getByText('Ожидает отправки')).toBeInTheDocument()
    expect(within(exchangeBlock).getByText('Не подтверждён')).toBeInTheDocument()
    expect(within(exchangeBlock).getByText('Число отправок')).toBeInTheDocument()
    expect(within(exchangeBlock).getByText('0')).toBeInTheDocument()
    expect(within(exchangeBlock).getByText('Следующая попытка')).toBeInTheDocument()
    expect(within(exchangeBlock).getByText('Не запланирована')).toBeInTheDocument()
    expect(within(exchangeBlock).getByText('Нет')).toBeInTheDocument()

    // Ручные действия доступны до ручного закрытия и актуального успеха
    expect(screen.getByRole('button', { name: 'Повторить' })).toBeEnabled()
    expect(screen.getByRole('button', { name: 'Считать выполненным' })).toBeEnabled()
  })

  it('показывает класс и текст последней ошибки, число отправок и следующую попытку', async () => {
    stubCardRoutes({
      details: () =>
        jsonResponse(
          operatorTaskDetails({
            exchangeState: 'PENDING_RETRY',
            actualOutcome: 'FAILURE',
            lastErrorClass: 'TEMPORARY',
            lastErrorMessage: 'Внешний сервис временно недоступен (HTTP 503)',
            attemptCount: 7,
            nextAttemptAt: '2026-12-08T12:30:00Z',
            acceptConfirmed: true,
            acceptConfirmedAt: '2026-12-08T10:00:20Z',
          }),
        ),
    })

    renderDetails()

    const exchangeBlock = await screen.findByLabelText('Состояние обмена')
    expect(within(exchangeBlock).getByText('Ожидает повтора')).toBeInTheDocument()
    expect(within(exchangeBlock).getByText('Ошибка исполнения')).toBeInTheDocument()
    expect(within(exchangeBlock).getByText('Временная ошибка')).toBeInTheDocument()
    expect(within(exchangeBlock).getByRole('alert')).toHaveTextContent(
      'Последняя ошибка: Внешний сервис временно недоступен (HTTP 503)',
    )
    expect(within(exchangeBlock).getByText('7')).toBeInTheDocument()
    expect(within(exchangeBlock).getByText(/Да, /)).toBeInTheDocument()
  })

  it('показывает ручное закрытие с автором, временем и причиной без фактического успеха', async () => {
    stubCardRoutes({
      details: () =>
        jsonResponse(
          operatorTaskDetails({
            exchangeState: 'MANUALLY_CLOSED',
            actualOutcome: 'NOT_CONFIRMED',
            attemptCount: 2,
            manuallyClosed: {
              closedBy: 'operator',
              closedAt: '2026-12-08T11:00:00Z',
              reason: 'Инициатор подтвердил получение по телефону',
            },
          }),
        ),
    })

    renderDetails()

    const exchangeBlock = await screen.findByLabelText('Состояние обмена')
    const alert = within(exchangeBlock).getByRole('alert')
    expect(alert).toHaveTextContent('Закрыто оператором')
    expect(alert).toHaveTextContent('operator')
    expect(alert).toHaveTextContent('Причина: Инициатор подтвердил получение по телефону')
    expect(within(exchangeBlock).getByText('Закрыто вручную')).toBeInTheDocument()
    expect(within(exchangeBlock).getByText('Не подтверждён')).toBeInTheDocument()
  })

  it('показывает исправленную копию со ссылкой на исходное задание', async () => {
    stubCardRoutes({
      details: () =>
        jsonResponse(
          operatorTaskDetails({
            correctedFromTaskId: '11111111-2222-4333-8444-555555555559',
          }),
        ),
    })

    renderDetails()

    const link = await screen.findByRole('link', { name: '11111111-2222-4333-8444-555555555559' })
    expect(link).toHaveAttribute('href', '/operator/tasks/11111111-2222-4333-8444-555555555559')
  })

  it('журнал операций: operation_id и correlation ID на каждую отправку, длительность и payload по раскрытию', async () => {
    const fetchMock = stubCardRoutes({
      operations: () =>
        jsonResponse(
          deliveryOperationPage({
            content: [
              deliveryOperation(),
              deliveryOperation({
                operationId: OPERATION_ID_2,
                outcome: 'TEMPORARY_ERROR',
                responsePayload: null,
                errorMessage: 'Таймаут ожидания ответа (3000 мс)',
                durationMs: 3000,
                correlationId: '44444444-2222-4333-8444-555555555552',
              }),
            ],
            totalElements: 2,
          }),
        ),
    })

    renderDetails()

    const section = await screen.findByLabelText('Операции доставки')
    expect(operationUrls(fetchMock)).toHaveLength(1)
    expect(searchParamOf(operationUrls(fetchMock)[0], 'page')).toBe('0')
    expect(searchParamOf(operationUrls(fetchMock)[0], 'size')).toBe('20')

    const view = within(section)
    expect(await view.findByText(`operation_id: ${OPERATION_ID_1}`)).toBeInTheDocument()
    expect(view.getByText(`operation_id: ${OPERATION_ID_2}`)).toBeInTheDocument()
    expect(view.getByText(/correlation ID: 44444444-2222-4333-8444-555555555551/)).toBeInTheDocument()
    expect(view.getByText(/correlation ID: 44444444-2222-4333-8444-555555555552/)).toBeInTheDocument()
    expect(view.getByText(/Длительность: 850 мс/)).toBeInTheDocument()
    expect(view.getByText(/Длительность: 3000 мс/)).toBeInTheDocument()
    expect(view.getByText('Принято')).toBeInTheDocument()
    expect(view.getByText('Временная ошибка')).toBeInTheDocument()
    expect(view.getByText(/Ошибка: Таймаут ожидания ответа/)).toBeInTheDocument()

    // Технические детали доступны по раскрытию (запрос и ответ операции)
    const requestDetails = view.getAllByText('Запрос')[0].closest('details')!
    expect(requestDetails).not.toHaveAttribute('open')
    fireEvent.click(view.getAllByText('Запрос')[0])
    expect(requestDetails).toHaveAttribute('open')
    expect(within(requestDetails).getByText(/"description": "Сформировать выгрузку за месяц"/)).toBeInTheDocument()

    const responseDetails = view.getAllByText('Ответ')[0].closest('details')!
    fireEvent.click(view.getAllByText('Ответ')[0])
    expect(responseDetails).toHaveAttribute('open')
    expect(within(responseDetails).getByText(/"status": "accepted"/)).toBeInTheDocument()

    // Ошибочная операция не имеет ответа: вместо payload честная причина
    const failedResponseDetails = view.getAllByText('Ответ')[1].closest('details')!
    fireEvent.click(view.getAllByText('Ответ')[1])
    expect(failedResponseDetails).toHaveAttribute('open')
    expect(
      within(failedResponseDetails).getByText(/Ответ не получен: операция завершилась ошибкой/),
    ).toBeInTheDocument()
  })

  it('хронология результатов сохраняет порядок получения и помечает дубликат и актуальный результат', async () => {
    const fetchMock = stubCardRoutes({
      results: () =>
        jsonResponse(
          inboundResultPage({
            content: [
              inboundResult({
                receiveSeq: 1,
                receivedAt: '2026-12-08T10:01:05Z',
                payload: { total: 42, note: '<b>важно</b>' },
              }),
              inboundResult({
                resultId: RESULT_ID_1,
                receiveSeq: 2,
                receivedAt: '2026-12-08T10:02:05Z',
                occurredAt: '2026-12-08T10:01:00Z',
              }),
              inboundResult({
                resultId: RESULT_ID_2,
                operationId: null,
                channel: 'RECONCILIATION',
                outcome: 'FAILURE',
                payload: null,
                receiveSeq: 3,
                receivedAt: '2026-12-08T10:03:05Z',
                occurredAt: '2026-12-08T09:30:00Z',
              }),
            ],
            totalElements: 3,
          }),
        ),
    })

    renderDetails()

    const section = await screen.findByLabelText('Хронология результатов')
    expect(resultUrls(fetchMock)).toHaveLength(1)
    expect(searchParamOf(resultUrls(fetchMock)[0], 'page')).toBe('0')

    const items = await within(section).findByRole('list', { name: 'Результаты в порядке получения' })
    const entries = within(items).getAllByRole('listitem')
    expect(entries).toHaveLength(3)

    // Порядок получения как в ответе API: №1, №2 (дубликат), №3 (актуальный)
    expect(within(entries[0]).getByText(/№ 1/)).toBeInTheDocument()
    expect(within(entries[1]).getByText(/№ 2/)).toBeInTheDocument()
    expect(within(entries[1]).getByText('Дубликат')).toBeInTheDocument()
    expect(within(entries[2]).getByText(/№ 3/)).toBeInTheDocument()
    expect(within(entries[2]).getByText('Актуальный результат')).toBeInTheDocument()
    expect(within(entries[0]).queryByText('Дубликат')).not.toBeInTheDocument()
    expect(within(entries[0]).queryByText('Актуальный результат')).not.toBeInTheDocument()

    expect(within(entries[2]).getByText('Канал: Сверка')).toBeInTheDocument()
    expect(
      within(entries[2]).getByText(/результат получен только сверкой/),
    ).toBeInTheDocument()
    expect(within(entries[2]).getByText(/Наступил во внешней системе/)).toBeInTheDocument()

    // Payload по раскрытию: записи не перепутаны, HTML показывается как текст
    const firstDetails = within(entries[0]).getByText('Содержимое результата').closest('details')!
    expect(firstDetails).not.toHaveAttribute('open')
    fireEvent.click(within(entries[0]).getByText('Содержимое результата'))
    expect(firstDetails).toHaveAttribute('open')
    expect(within(firstDetails).getByText(/"total": 42/)).toBeInTheDocument()
    expect(within(firstDetails).getByText(/<b>важно<\/b>/)).toBeInTheDocument()
  })

  it('пагинация журналов карточки запрашивает следующие страницы операций и результатов', async () => {
    const fetchMock = stubCardRoutes({
      operations: () =>
        jsonResponse(
          deliveryOperationPage({
            content: [deliveryOperation()],
            totalElements: 21,
            totalPages: 2,
          }),
        ),
      results: () =>
        jsonResponse(
          inboundResultPage({
            content: [inboundResult()],
            totalElements: 21,
            totalPages: 2,
          }),
        ),
    })

    renderDetails()

    const operationsSection = await screen.findByLabelText('Операции доставки')
    const resultsSection = screen.getByLabelText('Хронология результатов')
    // Кнопки пагинации появляются только после ответа собственных запросов
    // журналов: ждём сам элемент, а не соседний признак загрузки.
    fireEvent.click(await within(operationsSection).findByRole('button', { name: 'Вперёд' }))
    fireEvent.click(await within(resultsSection).findByRole('button', { name: 'Вперёд' }))

    await waitFor(() => expect(operationUrls(fetchMock)).toHaveLength(2))
    expect(searchParamOf(operationUrls(fetchMock)[1], 'page')).toBe('1')
    await waitFor(() => expect(resultUrls(fetchMock)).toHaveLength(2))
    expect(searchParamOf(resultUrls(fetchMock)[1], 'page')).toBe('1')
  })

  it('пустые журналы показывают честные пустые состояния', async () => {
    stubCardRoutes({
      operations: () =>
        jsonResponse(deliveryOperationPage({ content: [], totalElements: 0, totalPages: 0 })),
      results: () => jsonResponse(inboundResultPage({ content: [], totalElements: 0, totalPages: 0 })),
    })

    renderDetails()

    expect(await screen.findByText('Операций доставки пока нет')).toBeInTheDocument()
    expect(screen.getByText('Результаты пока не получены')).toBeInTheDocument()
    expect(screen.getByText(/Каждая физическая отправка задания появится/)).toBeInTheDocument()
  })

  it('ошибка журнала операций показывается явно и не подменяется пустым журналом', async () => {
    let operationAttempts = 0
    const fetchMock = stubCardRoutes({
      operations: () => {
        operationAttempts += 1
        return operationAttempts === 1
          ? operatorServerError('Сбой чтения журнала операций', `/api/operator/tasks/${TASK_ID_1}/operations`)
          : jsonResponse(deliveryOperationPage())
      },
    })

    renderDetails()

    const section = await screen.findByLabelText('Операции доставки')
    const alert = await within(section).findByRole('alert')
    expect(alert).toHaveTextContent('Сбой чтения журнала операций')
    expect(within(section).queryByText('Операций доставки пока нет')).not.toBeInTheDocument()
    // Соседняя секция результатов при этом читается
    expect(await screen.findByLabelText('Хронология результатов')).toBeInTheDocument()

    fireEvent.click(within(section).getByRole('button', { name: 'Повторить загрузку' }))
    await waitFor(() => expect(within(section).getByText(`operation_id: ${OPERATION_ID_1}`)).toBeInTheDocument())
    expect(operationUrls(fetchMock)).toHaveLength(2)
  })

  it('ошибка журнала результатов не удаляет уже показанную карточку', async () => {
    stubCardRoutes({
      results: () =>
        operatorServerError('Сбой чтения результатов', `/api/operator/tasks/${TASK_ID_1}/results`),
    })

    renderDetails()

    const section = await screen.findByLabelText('Хронология результатов')
    const alert = await within(section).findByRole('alert')
    expect(alert).toHaveTextContent('Сбой чтения результатов')
    expect(within(section).queryByText('Результаты пока не получены')).not.toBeInTheDocument()
    // Карточка и операции остаются на экране
    expect(screen.getByRole('heading', { name: 'Выгрузка реестра' })).toBeInTheDocument()
    expect(within(screen.getByLabelText('Операции доставки')).getByText(`operation_id: ${OPERATION_ID_1}`)).toBeInTheDocument()
  })

  it('ошибка загрузки карточки показывается явно и повторная попытка перечитывает задание', async () => {
    let attempts = 0
    stubCardRoutes({
      details: () => {
        attempts += 1
        return attempts === 1
          ? operatorServerError('Задание не найдено', `/api/operator/tasks/${TASK_ID_1}`)
          : jsonResponse(operatorTaskDetails())
      },
    })

    renderDetails()

    const alert = await screen.findByRole('alert')
    expect(alert).toHaveTextContent('Задание не найдено')
    expect(screen.queryByLabelText('Бизнес-поля задания')).not.toBeInTheDocument()

    fireEvent.click(screen.getByRole('button', { name: 'Повторить загрузку' }))
    expect(await screen.findByLabelText('Бизнес-поля задания')).toBeInTheDocument()
  })

  it('сетевой сбой карточки не подменяется пустыми журналами', async () => {
    stubCardRoutes({
      details: () => Promise.reject(new TypeError('fetch failed')),
    })

    renderDetails()

    const alert = await screen.findByRole('alert')
    expect(alert).toHaveTextContent('Сбой связи с сервером')
    expect(screen.queryByLabelText('Операции доставки')).not.toBeInTheDocument()
    expect(screen.queryByText('Операций доставки пока нет')).not.toBeInTheDocument()
  })

  it('страница карточки читает идентификатор из адреса', async () => {
    stubCardRoutes()

    renderDetailsPage(TASK_ID_1)

    expect(await screen.findByRole('heading', { name: 'Выгрузка реестра' })).toBeInTheDocument()
    expect(screen.getByLabelText('Бизнес-поля задания')).toBeInTheDocument()
  })

  it('страница карточки без идентификатора показывает пустое состояние без запросов', async () => {
    renderDetailsPage(null)

    expect(screen.getByText('Карточка задания')).toBeInTheDocument()
    expect(screen.getByText(/В адресе отсутствует идентификатор задания/)).toBeInTheDocument()
  })

  it('payload с HTML показывается как текст без интерпретации тегов', async () => {
    stubCardRoutes({
      results: () =>
        jsonResponse(
          inboundResultPage({
            content: [
              inboundResult({ payload: { note: '<img src=x onerror=alert(1)>' } }),
            ],
          }),
        ),
    })

    renderDetails()

    const section = await screen.findByLabelText('Хронология результатов')
    fireEvent.click(within(section).getByText('Содержимое результата'))
    expect(screen.getByText(/<img src=x onerror=alert\(1\)>/)).toBeInTheDocument()
    expect(document.querySelector('img')).toBeNull()
  })
})
