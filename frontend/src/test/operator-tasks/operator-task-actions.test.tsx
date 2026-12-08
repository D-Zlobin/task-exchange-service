import { fireEvent, render, screen, waitFor, within } from '@testing-library/react'
import { MemoryRouter } from 'react-router-dom'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { OperatorTaskDetails } from '../../features/operator-tasks/OperatorTaskDetails'
import { meAuthenticated, stubFetchRoutes } from '../auth-helpers'
import { jsonResponse } from '../fetch-mock'
import {
  OPERATOR,
  TASK_ID_1,
  operatorActionError,
  operatorActionRequests,
  operatorRequestUrls,
  operatorTaskDetails,
  operatorTaskDetailsRoute,
  operatorTaskManualCloseRoute,
  operatorTaskOperationsRoute,
  operatorTaskResultsRoute,
  operatorTaskRetryRoute,
  stubRandomUUID,
  deliveryOperationPage,
  inboundResultPage,
} from './helpers'

const RETRY_KEY_1 = '99999999-2222-4333-8444-555555555551'
const RETRY_KEY_2 = '99999999-2222-4333-8444-555555555552'
const CLOSE_KEY_1 = '88888888-2222-4333-8444-555555555551'
const CLOSE_KEY_2 = '88888888-2222-4333-8444-555555555552'

function renderCard() {
  return render(
    <MemoryRouter initialEntries={[`/operator/tasks/${TASK_ID_1}`]}>
      <OperatorTaskDetails businessTaskId={TASK_ID_1} />
    </MemoryRouter>,
  )
}

function operationUrls(fetchMock: ReturnType<typeof vi.fn>): string[] {
  return operatorRequestUrls(fetchMock).filter((url) => url.startsWith(`/api/operator/tasks/${TASK_ID_1}/operations?`))
}

function resultUrls(fetchMock: ReturnType<typeof vi.fn>): string[] {
  return operatorRequestUrls(fetchMock).filter((url) => url.startsWith(`/api/operator/tasks/${TASK_ID_1}/results?`))
}

function detailsUrls(fetchMock: ReturnType<typeof vi.fn>): string[] {
  return operatorRequestUrls(fetchMock).filter((url) => url === `/api/operator/tasks/${TASK_ID_1}`)
}

function stubActionRoutes(
  overrides: {
    details?: () => Response | Promise<Response>
    operations?: () => Response | Promise<Response>
    results?: () => Response | Promise<Response>
    retry?: () => Response | Promise<Response>
    close?: () => Response | Promise<Response>
  } = {},
) {
  return stubFetchRoutes(
    meAuthenticated(OPERATOR),
    operatorTaskDetailsRoute(TASK_ID_1, overrides.details ?? (() => jsonResponse(operatorTaskDetails()))),
    operatorTaskOperationsRoute(TASK_ID_1, overrides.operations ?? (() => jsonResponse(deliveryOperationPage()))),
    operatorTaskResultsRoute(TASK_ID_1, overrides.results ?? (() => jsonResponse(inboundResultPage()))),
    operatorTaskRetryRoute(TASK_ID_1, overrides.retry ?? (() => jsonResponse(operatorTaskDetails()))),
    operatorTaskManualCloseRoute(
      TASK_ID_1,
      overrides.close ?? (() => jsonResponse(operatorTaskDetails({ exchangeState: 'MANUALLY_CLOSED' }))),
    ),
  )
}

async function findActions() {
  return screen.findByLabelText('Действия оператора')
}

async function waitRetryIdle(actions: HTMLElement) {
  await waitFor(() => expect(within(actions).getByRole('button', { name: 'Повторить' })).toBeEnabled())
}

beforeEach(() => {
  localStorage.clear()
})

afterEach(() => {
  vi.useRealTimers()
  vi.unstubAllGlobals()
})

describe('operator-tasks: ручной retry', () => {
  it('отправляет POST с ключом без тела и перечитывает карточку и журналы', async () => {
    stubRandomUUID([RETRY_KEY_1])
    let detailsReads = 0
    const fetchMock = stubActionRoutes({
      details: () => {
        detailsReads += 1
        return jsonResponse(
          detailsReads === 1
            ? operatorTaskDetails()
            : operatorTaskDetails({ exchangeState: 'PENDING_RESULT', attemptCount: 1, acceptConfirmed: true }),
        )
      },
    })

    renderCard()

    const actions = await findActions()
    fireEvent.click(within(actions).getByRole('button', { name: 'Повторить' }))

    const exchangeBlock = await screen.findByLabelText('Состояние обмена')
    await waitFor(() => expect(within(exchangeBlock).getByText('Ожидает результат')).toBeInTheDocument())

    const requests = operatorActionRequests(fetchMock, 'retry')
    expect(requests).toHaveLength(1)
    expect(requests[0].key).toBe(RETRY_KEY_1)
    expect(requests[0].body).toBeNull()

    // Карточка и оба журнала перечитаны с сервера после действия
    expect(detailsUrls(fetchMock)).toHaveLength(2)
    expect(operationUrls(fetchMock)).toHaveLength(2)
    expect(resultUrls(fetchMock)).toHaveLength(2)
  })

  it('двойной клик не создаёт вторую операцию: один запрос с одним ключом', async () => {
    stubRandomUUID([RETRY_KEY_1, RETRY_KEY_2])
    let resolveRetry: ((response: Response) => void) | null = null
    const fetchMock = stubActionRoutes({
      retry: () =>
        new Promise<Response>((resolve) => {
          resolveRetry = resolve
        }),
    })

    renderCard()

    const actions = await findActions()
    fireEvent.click(within(actions).getByRole('button', { name: 'Повторить' }))
    const pending = await within(actions).findByRole('button', { name: 'Отправка…' })
    expect(pending).toBeDisabled()
    fireEvent.click(pending)

    resolveRetry!(jsonResponse(operatorTaskDetails({ attemptCount: 1 })))
    await waitFor(() => expect(operatorActionRequests(fetchMock, 'retry')).toHaveLength(1))
    expect(operatorActionRequests(fetchMock, 'retry')[0].key).toBe(RETRY_KEY_1)
  })

  it('после сетевого сбоя повтор использует тот же ключ, намеренный новый retry — новый', async () => {
    stubRandomUUID([RETRY_KEY_1, RETRY_KEY_2])
    let attempt = 0
    const fetchMock = stubActionRoutes({
      retry: () => {
        attempt += 1
        return attempt === 1
          ? Promise.reject(new TypeError('fetch failed'))
          : jsonResponse(operatorTaskDetails({ attemptCount: attempt }))
      },
    })

    renderCard()

    const actions = await findActions()
    fireEvent.click(within(actions).getByRole('button', { name: 'Повторить' }))
    const alert = await within(actions).findByRole('alert')
    expect(alert).toHaveTextContent('Сбой связи с сервером: исход повтора неизвестен.')
    expect(alert).toHaveTextContent('тот же ключ защиты от дублей')

    // Повтор неподтверждённого действия — прежний ключ
    await waitRetryIdle(actions)
    fireEvent.click(within(actions).getByRole('button', { name: 'Повторить' }))
    await waitFor(() => expect(operatorActionRequests(fetchMock, 'retry')).toHaveLength(2))
    expect(operatorActionRequests(fetchMock, 'retry').map((request) => request.key)).toEqual([
      RETRY_KEY_1,
      RETRY_KEY_1,
    ])

    // Успех подтверждён: следующий намеренный retry — новый ключ
    await waitRetryIdle(actions)
    fireEvent.click(within(actions).getByRole('button', { name: 'Повторить' }))
    await waitFor(() => expect(operatorActionRequests(fetchMock, 'retry')).toHaveLength(3))
    expect(operatorActionRequests(fetchMock, 'retry')[2].key).toBe(RETRY_KEY_2)
  })

  it('отказ 409 показывает сообщение сервера и перечитывает карточку', async () => {
    let detailsReads = 0
    const fetchMock = stubActionRoutes({
      details: () => {
        detailsReads += 1
        return jsonResponse(operatorTaskDetails())
      },
      retry: () =>
        operatorActionError(
          409,
          'INVALID_STATE_TRANSITION',
          'Задание закрыто оператором и не может быть отправлено повторно',
          `/api/operator/tasks/${TASK_ID_1}/retry`,
        ),
    })

    renderCard()

    const actions = await findActions()
    fireEvent.click(within(actions).getByRole('button', { name: 'Повторить' }))

    const alert = await within(actions).findByRole('alert')
    expect(alert).toHaveTextContent('Задание закрыто оператором и не может быть отправлено повторно')
    // Определённый отказ не предлагает повтор с тем же ключом
    expect(alert).not.toHaveTextContent('тот же ключ')
    await waitFor(() => expect(detailsUrls(fetchMock)).toHaveLength(2))
  })

  it('после ручного закрытия запрещён и объяснён состоянием, запрос не отправляется', async () => {
    const fetchMock = stubActionRoutes({
      details: () =>
        jsonResponse(
          operatorTaskDetails({
            exchangeState: 'MANUALLY_CLOSED',
            manuallyClosed: {
              closedBy: 'operator',
              closedAt: '2026-12-08T11:00:00Z',
              reason: 'Инициатор подтвердил получение по телефону',
            },
          }),
        ),
    })

    renderCard()

    const actions = await findActions()
    expect(within(actions).getByRole('button', { name: 'Повторить' })).toBeDisabled()
    expect(
      within(actions).getByText(/Повтор недоступен: задание закрыто оператором и не может быть отправлено повторно/),
    ).toBeInTheDocument()
    expect(operatorActionRequests(fetchMock, 'retry')).toHaveLength(0)
  })

  it('при актуальном успехе retry и close запрещены и объяснены состоянием', async () => {
    const fetchMock = stubActionRoutes({
      details: () =>
        jsonResponse(operatorTaskDetails({ exchangeState: 'PROCESSING_COMPLETED', actualOutcome: 'SUCCESS' })),
    })

    renderCard()

    const actions = await findActions()
    expect(within(actions).getByRole('button', { name: 'Повторить' })).toBeDisabled()
    expect(within(actions).getByRole('button', { name: 'Считать выполненным' })).toBeDisabled()
    expect(
      within(actions).getByText(/Повтор недоступен: актуальный фактический результат задания — успех/),
    ).toBeInTheDocument()
    expect(
      within(actions).getByText(/Закрытие недоступно: актуальный фактический результат задания — успех/),
    ).toBeInTheDocument()
    expect(operatorActionRequests(fetchMock, 'retry')).toHaveLength(0)
    expect(operatorActionRequests(fetchMock, 'manual-close')).toHaveLength(0)
  })

  it('актуальная ошибка исполнения снова разрешает оба действия', async () => {
    stubActionRoutes({
      details: () =>
        jsonResponse(operatorTaskDetails({ exchangeState: 'PENDING_RETRY', actualOutcome: 'FAILURE' })),
    })

    renderCard()

    const actions = await findActions()
    expect(within(actions).getByRole('button', { name: 'Повторить' })).toBeEnabled()
    expect(within(actions).getByRole('button', { name: 'Считать выполненным' })).toBeEnabled()
  })
})

describe('operator-tasks: ручное закрытие («Считать выполненным»)', () => {
  it('требует причину до отправки: пустая и слишком длинная отклоняются без запроса', async () => {
    const fetchMock = stubActionRoutes()

    renderCard()

    const actions = await findActions()
    fireEvent.click(within(actions).getByRole('button', { name: 'Считать выполненным' }))
    const form = await within(actions).findByLabelText('Ручное закрытие задания')

    fireEvent.click(within(form).getByRole('button', { name: 'Подтвердить закрытие' }))
    expect(within(form).getByRole('alert')).toHaveTextContent(
      'Укажите причину закрытия: от 1 до 1000 символов после обрезки пробелов.',
    )
    expect(operatorActionRequests(fetchMock, 'manual-close')).toHaveLength(0)

    fireEvent.change(within(form).getByLabelText(/Причина закрытия/), { target: { value: '   ' } })
    fireEvent.click(within(form).getByRole('button', { name: 'Подтвердить закрытие' }))
    expect(within(form).getByRole('alert')).toHaveTextContent('Укажите причину закрытия')
    expect(operatorActionRequests(fetchMock, 'manual-close')).toHaveLength(0)

    fireEvent.change(within(form).getByLabelText(/Причина закрытия/), { target: { value: 'я'.repeat(1001) } })
    fireEvent.click(within(form).getByRole('button', { name: 'Подтвердить закрытие' }))
    expect(within(form).getByRole('alert')).toHaveTextContent('Укажите причину закрытия')
    expect(operatorActionRequests(fetchMock, 'manual-close')).toHaveLength(0)
  })

  it('отправляет обрезанную причину с ключом, объясняет отсутствие подделки факта и перечитывает карточку', async () => {
    stubRandomUUID([CLOSE_KEY_1])
    let detailsReads = 0
    const fetchMock = stubActionRoutes({
      details: () => {
        detailsReads += 1
        return jsonResponse(
          detailsReads === 1
            ? operatorTaskDetails()
            : operatorTaskDetails({
                exchangeState: 'MANUALLY_CLOSED',
                manuallyClosed: {
                  closedBy: 'operator',
                  closedAt: '2026-12-08T11:00:00Z',
                  reason: 'Инициатор отозвал задание',
                },
              }),
        )
      },
    })

    renderCard()

    const actions = await findActions()
    fireEvent.click(within(actions).getByRole('button', { name: 'Считать выполненным' }))
    const form = await within(actions).findByLabelText('Ручное закрытие задания')

    // Явное объяснение: закрытие не подделывает факт исполнения
    expect(form).toHaveTextContent('Ручное закрытие не подделывает факт исполнения')
    expect(form).toHaveTextContent('фактический результат останется неподтверждённым')

    fireEvent.change(within(form).getByLabelText(/Причина закрытия/), {
      target: { value: '  Инициатор отозвал задание  ' },
    })
    fireEvent.click(within(form).getByRole('button', { name: 'Подтвердить закрытие' }))

    await waitFor(() => expect(operatorActionRequests(fetchMock, 'manual-close')).toHaveLength(1))
    const [request] = operatorActionRequests(fetchMock, 'manual-close')
    expect(request.key).toBe(CLOSE_KEY_1)
    expect(request.body).toEqual({ reason: 'Инициатор отозвал задание' })

    // Форма закрылась, карточка и журналы перечитаны, состояние обновлено
    await waitFor(() =>
      expect(within(actions).queryByLabelText('Ручное закрытие задания')).not.toBeInTheDocument(),
    )
    const exchangeBlock = await screen.findByLabelText('Состояние обмена')
    await waitFor(() => expect(within(exchangeBlock).getByText('Закрыто вручную')).toBeInTheDocument())
    expect(within(exchangeBlock).getByText('Не подтверждён')).toBeInTheDocument()
    expect(detailsUrls(fetchMock)).toHaveLength(2)
    expect(operationUrls(fetchMock)).toHaveLength(2)
    expect(resultUrls(fetchMock)).toHaveLength(2)
    // Матрица пересчитана: retry после закрытия запрещён
    expect(within(actions).getByRole('button', { name: 'Повторить' })).toBeDisabled()
  })

  it('двойной клик по подтверждению отправляет один запрос с одним ключом', async () => {
    stubRandomUUID([CLOSE_KEY_1, CLOSE_KEY_2])
    let resolveClose: ((response: Response) => void) | null = null
    const fetchMock = stubActionRoutes({
      close: () =>
        new Promise<Response>((resolve) => {
          resolveClose = resolve
        }),
    })

    renderCard()

    const actions = await findActions()
    fireEvent.click(within(actions).getByRole('button', { name: 'Считать выполненным' }))
    const form = await within(actions).findByLabelText('Ручное закрытие задания')
    fireEvent.change(within(form).getByLabelText(/Причина закрытия/), { target: { value: 'Причина' } })
    fireEvent.click(within(form).getByRole('button', { name: 'Подтвердить закрытие' }))

    const pending = await within(form).findByRole('button', { name: 'Закрытие…' })
    expect(pending).toBeDisabled()
    fireEvent.click(pending)

    resolveClose!(jsonResponse(operatorTaskDetails({ exchangeState: 'MANUALLY_CLOSED' })))
    await waitFor(() => expect(operatorActionRequests(fetchMock, 'manual-close')).toHaveLength(1))
    expect(operatorActionRequests(fetchMock, 'manual-close')[0].key).toBe(CLOSE_KEY_1)
  })

  it('при неизвестном исходе повтор той же причины использует прежний ключ', async () => {
    stubRandomUUID([CLOSE_KEY_1, CLOSE_KEY_2])
    let attempt = 0
    const fetchMock = stubActionRoutes({
      close: () => {
        attempt += 1
        return attempt === 1
          ? Promise.reject(new TypeError('fetch failed'))
          : jsonResponse(operatorTaskDetails({ exchangeState: 'MANUALLY_CLOSED' }))
      },
    })

    renderCard()

    const actions = await findActions()
    fireEvent.click(within(actions).getByRole('button', { name: 'Считать выполненным' }))
    const form = await within(actions).findByLabelText('Ручное закрытие задания')
    fireEvent.change(within(form).getByLabelText(/Причина закрытия/), { target: { value: 'Причина А' } })
    fireEvent.click(within(form).getByRole('button', { name: 'Подтвердить закрытие' }))

    const alert = await within(form).findByRole('alert')
    expect(alert).toHaveTextContent('Сбой связи с сервером: исход закрытия неизвестен.')
    expect(alert).toHaveTextContent('тот же ключ защиты от дублей')

    fireEvent.click(within(form).getByRole('button', { name: 'Подтвердить закрытие' }))
    await waitFor(() => expect(operatorActionRequests(fetchMock, 'manual-close')).toHaveLength(2))
    expect(operatorActionRequests(fetchMock, 'manual-close').map((request) => request.key)).toEqual([
      CLOSE_KEY_1,
      CLOSE_KEY_1,
    ])
    expect(operatorActionRequests(fetchMock, 'manual-close').map((request) => request.body)).toEqual([
      { reason: 'Причина А' },
      { reason: 'Причина А' },
    ])
  })

  it('изменённая после сбоя причина отправляется с новым ключом', async () => {
    stubRandomUUID([CLOSE_KEY_1, CLOSE_KEY_2])
    let attempt = 0
    const fetchMock = stubActionRoutes({
      close: () => {
        attempt += 1
        return attempt === 1
          ? Promise.reject(new TypeError('fetch failed'))
          : jsonResponse(operatorTaskDetails({ exchangeState: 'MANUALLY_CLOSED' }))
      },
    })

    renderCard()

    const actions = await findActions()
    fireEvent.click(within(actions).getByRole('button', { name: 'Считать выполненным' }))
    const form = await within(actions).findByLabelText('Ручное закрытие задания')
    fireEvent.change(within(form).getByLabelText(/Причина закрытия/), { target: { value: 'Причина А' } })
    fireEvent.click(within(form).getByRole('button', { name: 'Подтвердить закрытие' }))
    await within(form).findByRole('alert')

    fireEvent.change(within(form).getByLabelText(/Причина закрытия/), { target: { value: 'Причина Б' } })
    fireEvent.click(within(form).getByRole('button', { name: 'Подтвердить закрытие' }))
    await waitFor(() => expect(operatorActionRequests(fetchMock, 'manual-close')).toHaveLength(2))
    expect(operatorActionRequests(fetchMock, 'manual-close').map((request) => request.key)).toEqual([
      CLOSE_KEY_1,
      CLOSE_KEY_2,
    ])
    expect(operatorActionRequests(fetchMock, 'manual-close')[1].body).toEqual({ reason: 'Причина Б' })
  })

  it('конфликт другой причины после закрытия показывает сообщение сервера, форма остаётся', async () => {
    const fetchMock = stubActionRoutes({
      details: () =>
        jsonResponse(
          operatorTaskDetails({
            exchangeState: 'MANUALLY_CLOSED',
            manuallyClosed: { closedBy: 'operator', closedAt: '2026-12-08T11:00:00Z', reason: 'Первая причина' },
          }),
        ),
      close: () =>
        operatorActionError(
          409,
          'CONFLICT',
          'Задание уже закрыто с другой причиной; первое закрытие не переписывается',
          `/api/operator/tasks/${TASK_ID_1}/manual-close`,
        ),
    })

    renderCard()

    const actions = await findActions()
    // Закрытое задание: retry запрещён, повторное закрытие разрешено серверной матрицей
    expect(within(actions).getByRole('button', { name: 'Повторить' })).toBeDisabled()
    fireEvent.click(within(actions).getByRole('button', { name: 'Считать выполненным' }))
    const form = await within(actions).findByLabelText('Ручное закрытие задания')
    expect(form).toHaveTextContent('Задание уже закрыто: operator')
    expect(form).toHaveTextContent('закрытие с другой причиной будет отклонено как конфликт')

    fireEvent.change(within(form).getByLabelText(/Причина закрытия/), { target: { value: 'Другая причина' } })
    fireEvent.click(within(form).getByRole('button', { name: 'Подтвердить закрытие' }))

    const alert = await within(form).findByRole('alert')
    expect(alert).toHaveTextContent('Задание уже закрыто с другой причиной; первое закрытие не переписывается')
    expect(within(actions).getByLabelText('Ручное закрытие задания')).toBeInTheDocument()
    expect(operatorActionRequests(fetchMock, 'manual-close')).toHaveLength(1)
  })

  it('отмена закрывает форму без запроса и очищает причину', async () => {
    const fetchMock = stubActionRoutes()

    renderCard()

    const actions = await findActions()
    fireEvent.click(within(actions).getByRole('button', { name: 'Считать выполненным' }))
    const form = await within(actions).findByLabelText('Ручное закрытие задания')
    fireEvent.change(within(form).getByLabelText(/Причина закрытия/), { target: { value: 'Черновая причина' } })
    fireEvent.click(within(form).getByRole('button', { name: 'Отмена' }))

    expect(within(actions).queryByLabelText('Ручное закрытие задания')).not.toBeInTheDocument()
    expect(operatorActionRequests(fetchMock, 'manual-close')).toHaveLength(0)

    fireEvent.click(within(actions).getByRole('button', { name: 'Считать выполненным' }))
    const reopened = await within(actions).findByLabelText('Ручное закрытие задания')
    expect(within(reopened).getByLabelText(/Причина закрытия/)).toHaveValue('')
  })
})
