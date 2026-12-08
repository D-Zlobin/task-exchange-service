import { fireEvent, render, screen, waitFor, within } from '@testing-library/react'
import { MemoryRouter, Route, Routes } from 'react-router-dom'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { AuthProvider } from '../../features/auth/AuthProvider'
import { InboundErrorDetailsPage } from '../../pages/InboundErrorDetailsPage'
import { meAuthenticated, stubFetchRoutes } from '../auth-helpers'
import { jsonResponse } from '../fetch-mock'
import {
  ERROR_ID_1,
  MANAGER,
  OPERATOR,
  TASK_ID_1,
  inboundErrorActionError,
  inboundErrorActionRequests,
  inboundErrorDetails,
  inboundErrorDetailsRoute,
  inboundErrorMutationRequests,
  inboundErrorReprocessRoute,
  inboundErrorRequestUrls,
  inboundErrorResolveRoute,
  stubRandomUUID,
} from './helpers'

const REPROCESS_KEY_1 = '99999999-2222-4333-8444-555555555551'
const REPROCESS_KEY_2 = '99999999-2222-4333-8444-555555555552'
const RESOLVE_KEY_1 = '88888888-2222-4333-8444-555555555551'
const RESOLVE_KEY_2 = '88888888-2222-4333-8444-555555555552'

function renderDetails() {
  return render(
    <MemoryRouter initialEntries={[`/inbound-errors/${ERROR_ID_1}`]}>
      <AuthProvider>
        <Routes>
          <Route path="/inbound-errors/:id" element={<InboundErrorDetailsPage />} />
        </Routes>
      </AuthProvider>
    </MemoryRouter>,
  )
}

function detailsUrls(fetchMock: ReturnType<typeof vi.fn>): string[] {
  return inboundErrorRequestUrls(fetchMock).filter((url) => url === `/api/operator/inbound-errors/${ERROR_ID_1}`)
}

function stubActionRoutes(
  user: typeof OPERATOR | typeof MANAGER = OPERATOR,
  overrides: {
    details?: () => Response | Promise<Response>
    reprocess?: () => Response | Promise<Response>
    resolve?: () => Response | Promise<Response>
  } = {},
) {
  return stubFetchRoutes(
    meAuthenticated(user),
    inboundErrorDetailsRoute(ERROR_ID_1, overrides.details ?? (() => jsonResponse(inboundErrorDetails()))),
    inboundErrorReprocessRoute(
      ERROR_ID_1,
      overrides.reprocess ??
        (() => jsonResponse(inboundErrorDetails({ status: 'RESOLVED', linkedBusinessTaskId: TASK_ID_1 }))),
    ),
    inboundErrorResolveRoute(
      ERROR_ID_1,
      overrides.resolve ?? (() => jsonResponse(inboundErrorDetails({ status: 'RESOLVED' }))),
    ),
  )
}

async function findActions() {
  return screen.findByLabelText('Действия оператора')
}

beforeEach(() => {
  localStorage.clear()
})

afterEach(() => {
  vi.useRealTimers()
  vi.unstubAllGlobals()
})

describe('inbound-errors: повторная обработка', () => {
  it('отправляет POST с ключом без тела и показывает автоматическое закрытие после успеха', async () => {
    stubRandomUUID([REPROCESS_KEY_1])
    let reprocessed = false
    const fetchMock = stubActionRoutes(OPERATOR, {
      details: () =>
        jsonResponse(
          reprocessed
            ? inboundErrorDetails({
                status: 'RESOLVED',
                linkedBusinessTaskId: TASK_ID_1,
                processingHistory: [
                  { at: '2026-12-08T10:00:00Z', actor: 'SYSTEM', action: 'RECEIVED', message: null, reason: null },
                  {
                    at: '2026-12-08T10:10:00Z',
                    actor: 'operator',
                    action: 'REPROCESS_SUCCEEDED',
                    message: 'Сообщение обработано успешно',
                    reason: null,
                  },
                  {
                    at: '2026-12-08T10:10:00Z',
                    actor: 'SYSTEM',
                    action: 'RESOLVED',
                    message: 'Ошибка закрыта автоматически после успешной обработки',
                    reason: null,
                  },
                ],
              })
            : inboundErrorDetails(),
        ),
      reprocess: () => {
        reprocessed = true
        return jsonResponse(inboundErrorDetails({ status: 'RESOLVED', linkedBusinessTaskId: TASK_ID_1 }))
      },
    })

    renderDetails()

    const actions = await findActions()
    fireEvent.click(within(actions).getByRole('button', { name: 'Повторить обработку' }))

    // Карточка перечитана, автоматическое закрытие видно без перезагрузки страницы
    expect(await within(actions).findByText(/ошибка закрыта автоматически и связана с заданием/)).toBeInTheDocument()
    const diagnostics = await screen.findByLabelText('Диагностика ошибки')
    await waitFor(() => expect(within(diagnostics).getByText('Решена')).toBeInTheDocument())
    const linked = screen.getByLabelText('Связанные идентификаторы')
    expect(within(linked).queryByText('Не связано')).not.toBeInTheDocument()
    const history = screen.getByLabelText('История обработки')
    expect(within(history).getByText('Повторная обработка успешна')).toBeInTheDocument()
    expect(within(history).getByText('Отмечена решённой')).toBeInTheDocument()

    const requests = inboundErrorActionRequests(fetchMock, 'reprocess')
    expect(requests).toHaveLength(1)
    expect(requests[0].key).toBe(REPROCESS_KEY_1)
    expect(requests[0].body).toBeNull()
    expect(detailsUrls(fetchMock)).toHaveLength(2)

    // Матрица пересчитана по решённой ошибке: обе команды недоступны
    expect(within(actions).getByRole('button', { name: 'Повторить обработку' })).toBeDisabled()
    expect(within(actions).getByRole('button', { name: 'Отметить решённой' })).toBeDisabled()
  })

  it('не называет успехом ответ 200 с открытой ошибкой и выдаёт новый ключ следующей попытке', async () => {
    stubRandomUUID([REPROCESS_KEY_1, REPROCESS_KEY_2])
    const fetchMock = stubActionRoutes(OPERATOR, {
      reprocess: () =>
        jsonResponse(
          inboundErrorDetails({
            status: 'OPEN',
            processingHistory: [
              { at: '2026-12-08T10:00:00Z', actor: 'SYSTEM', action: 'RECEIVED', message: null, reason: null },
              {
                at: '2026-12-08T10:10:00Z',
                actor: 'operator',
                action: 'REPROCESS_ATTEMPTED',
                message: 'Задание по-прежнему неизвестно',
                reason: null,
              },
            ],
          }),
        ),
    })

    renderDetails()
    const actions = await findActions()
    fireEvent.click(within(actions).getByRole('button', { name: 'Повторить обработку' }))

    expect(await within(actions).findByRole('alert')).toHaveTextContent(
      'Повторная обработка не выполнена: ошибка остаётся открытой',
    )
    expect(within(actions).queryByText(/ошибка закрыта автоматически и связана с заданием/)).not.toBeInTheDocument()

    fireEvent.click(within(actions).getByRole('button', { name: 'Повторить обработку' }))
    await waitFor(() => expect(inboundErrorActionRequests(fetchMock, 'reprocess')).toHaveLength(2))
    expect(inboundErrorActionRequests(fetchMock, 'reprocess').map((request) => request.key)).toEqual([
      REPROCESS_KEY_1,
      REPROCESS_KEY_2,
    ])
  })

  it('двойной клик не создаёт вторую команду: один запрос с одним ключом', async () => {
    stubRandomUUID([REPROCESS_KEY_1, REPROCESS_KEY_2])
    let resolveReprocess: ((response: Response) => void) | null = null
    const fetchMock = stubActionRoutes(OPERATOR, {
      reprocess: () =>
        new Promise<Response>((resolve) => {
          resolveReprocess = resolve
        }),
    })

    renderDetails()

    const actions = await findActions()
    fireEvent.click(within(actions).getByRole('button', { name: 'Повторить обработку' }))
    const pending = await within(actions).findByRole('button', { name: 'Отправка…' })
    expect(pending).toBeDisabled()
    fireEvent.click(pending)

    resolveReprocess!(jsonResponse(inboundErrorDetails({ status: 'RESOLVED', linkedBusinessTaskId: TASK_ID_1 })))
    await waitFor(() => expect(inboundErrorActionRequests(fetchMock, 'reprocess')).toHaveLength(1))
    expect(inboundErrorActionRequests(fetchMock, 'reprocess')[0].key).toBe(REPROCESS_KEY_1)
  })

  it('после сетевого сбоя повтор использует тот же ключ защиты от дублей', async () => {
    stubRandomUUID([REPROCESS_KEY_1, REPROCESS_KEY_2])
    let attempt = 0
    const fetchMock = stubActionRoutes(OPERATOR, {
      reprocess: () => {
        attempt += 1
        return attempt === 1
          ? Promise.reject(new TypeError('fetch failed'))
          : jsonResponse(inboundErrorDetails({ status: 'RESOLVED', linkedBusinessTaskId: TASK_ID_1 }))
      },
    })

    renderDetails()

    const actions = await findActions()
    fireEvent.click(within(actions).getByRole('button', { name: 'Повторить обработку' }))
    const alert = await within(actions).findByRole('alert')
    expect(alert).toHaveTextContent('Сбой связи с сервером: исход повторной обработки неизвестен.')
    expect(alert).toHaveTextContent('тот же ключ защиты от дублей')

    await waitFor(() =>
      expect(within(actions).getByRole('button', { name: 'Повторить обработку' })).toBeEnabled(),
    )
    fireEvent.click(within(actions).getByRole('button', { name: 'Повторить обработку' }))
    await waitFor(() => expect(inboundErrorActionRequests(fetchMock, 'reprocess')).toHaveLength(2))
    expect(inboundErrorActionRequests(fetchMock, 'reprocess').map((request) => request.key)).toEqual([
      REPROCESS_KEY_1,
      REPROCESS_KEY_1,
    ])
    expect(await within(actions).findByText(/ошибка закрыта автоматически/)).toBeInTheDocument()
  })

  it('конфликт 409 показывает сообщение сервера, перечитывает карточку, новая попытка — новый ключ', async () => {
    stubRandomUUID([REPROCESS_KEY_1, REPROCESS_KEY_2])
    let attempt = 0
    const fetchMock = stubActionRoutes(OPERATOR, {
      reprocess: () => {
        attempt += 1
        return attempt === 1
          ? inboundErrorActionError(
              409,
              'INVALID_STATE_TRANSITION',
              'Ошибка уже решена и не может быть обработана повторно',
              `/api/operator/inbound-errors/${ERROR_ID_1}/reprocess`,
            )
          : jsonResponse(inboundErrorDetails({ status: 'RESOLVED', linkedBusinessTaskId: TASK_ID_1 }))
      },
    })

    renderDetails()

    const actions = await findActions()
    fireEvent.click(within(actions).getByRole('button', { name: 'Повторить обработку' }))

    const alert = await within(actions).findByRole('alert')
    expect(alert).toHaveTextContent('Ошибка уже решена и не может быть обработана повторно')
    // Определённый отказ не предлагает повтор с тем же ключом
    expect(alert).not.toHaveTextContent('тот же ключ')
    // Карточка перечитана после определённого ответа
    await waitFor(() => expect(detailsUrls(fetchMock)).toHaveLength(2))

    await waitFor(() =>
      expect(within(actions).getByRole('button', { name: 'Повторить обработку' })).toBeEnabled(),
    )
    fireEvent.click(within(actions).getByRole('button', { name: 'Повторить обработку' }))
    await waitFor(() => expect(inboundErrorActionRequests(fetchMock, 'reprocess')).toHaveLength(2))
    expect(inboundErrorActionRequests(fetchMock, 'reprocess').map((request) => request.key)).toEqual([
      REPROCESS_KEY_1,
      REPROCESS_KEY_2,
    ])
  })

  it('неаутентифицированное сообщение: обработка запрещена и объяснена, запрос не отправляется', async () => {
    const fetchMock = stubActionRoutes(OPERATOR, {
      details: () =>
        jsonResponse(
          inboundErrorDetails({
            errorClass: 'UNAUTHENTICATED',
            reprocessable: false,
            message: 'Сообщение без успешной технической аутентификации',
          }),
        ),
    })

    renderDetails()

    const actions = await findActions()
    expect(within(actions).getByRole('button', { name: 'Повторить обработку' })).toBeDisabled()
    expect(
      within(actions).getByText(/Повторная обработка запрещена: сообщение не прошло техническую аутентификацию/),
    ).toBeInTheDocument()
    expect(within(actions).getByText(/можно только просмотреть и закрыть с причиной/)).toBeInTheDocument()
    // Ручное разрешение такого сообщения остаётся доступным
    expect(within(actions).getByRole('button', { name: 'Отметить решённой' })).toBeEnabled()
    expect(inboundErrorActionRequests(fetchMock, 'reprocess')).toHaveLength(0)
  })

  it('решённая ошибка запрещает обе команды с объяснением состояния', async () => {
    const fetchMock = stubActionRoutes(OPERATOR, {
      details: () => jsonResponse(inboundErrorDetails({ status: 'RESOLVED', linkedBusinessTaskId: TASK_ID_1 })),
    })

    renderDetails()

    const actions = await findActions()
    expect(within(actions).getByRole('button', { name: 'Повторить обработку' })).toBeDisabled()
    expect(within(actions).getByRole('button', { name: 'Отметить решённой' })).toBeDisabled()
    expect(within(actions).getByText('Повторная обработка недоступна: ошибка уже решена.')).toBeInTheDocument()
    expect(
      within(actions).getByText('Ошибка уже отмечена решённой; повторное разрешение не требуется.'),
    ).toBeInTheDocument()
    expect(inboundErrorMutationRequests(fetchMock)).toHaveLength(0)
  })
})

describe('inbound-errors: ручное разрешение («Отметить решённой»)', () => {
  it('требует причину до отправки: пустая и слишком длинная отклоняются без запроса', async () => {
    const fetchMock = stubActionRoutes()

    renderDetails()

    const actions = await findActions()
    fireEvent.click(within(actions).getByRole('button', { name: 'Отметить решённой' }))
    const form = await within(actions).findByLabelText('Ручное разрешение входящей ошибки')

    fireEvent.click(within(form).getByRole('button', { name: 'Подтвердить решение' }))
    expect(within(form).getByRole('alert')).toHaveTextContent(
      'Укажите причину решения: от 1 до 1000 символов после обрезки пробелов.',
    )
    expect(inboundErrorActionRequests(fetchMock, 'resolve')).toHaveLength(0)

    fireEvent.change(within(form).getByLabelText(/Причина решения/), { target: { value: '   ' } })
    fireEvent.click(within(form).getByRole('button', { name: 'Подтвердить решение' }))
    expect(within(form).getByRole('alert')).toHaveTextContent('Укажите причину решения')
    expect(inboundErrorActionRequests(fetchMock, 'resolve')).toHaveLength(0)

    fireEvent.change(within(form).getByLabelText(/Причина решения/), { target: { value: 'я'.repeat(1001) } })
    fireEvent.click(within(form).getByRole('button', { name: 'Подтвердить решение' }))
    expect(within(form).getByRole('alert')).toHaveTextContent('Укажите причину решения')
    expect(inboundErrorActionRequests(fetchMock, 'resolve')).toHaveLength(0)
  })

  it('отправляет обрезанную причину с ключом и перечитывает карточку', async () => {
    stubRandomUUID([RESOLVE_KEY_1])
    let resolved = false
    const fetchMock = stubActionRoutes(OPERATOR, {
      details: () =>
        jsonResponse(
          resolved
            ? inboundErrorDetails({
                status: 'RESOLVED',
                processingHistory: [
                  { at: '2026-12-08T10:00:00Z', actor: 'SYSTEM', action: 'RECEIVED', message: null, reason: null },
                  {
                    at: '2026-12-08T10:15:00Z',
                    actor: 'operator',
                    action: 'RESOLVED',
                    message: null,
                    reason: 'Сообщение обработано внешним сервисом повторно',
                  },
                ],
              })
            : inboundErrorDetails(),
        ),
      resolve: () => {
        resolved = true
        return jsonResponse(inboundErrorDetails({ status: 'RESOLVED' }))
      },
    })

    renderDetails()

    const actions = await findActions()
    fireEvent.click(within(actions).getByRole('button', { name: 'Отметить решённой' }))
    const form = await within(actions).findByLabelText('Ручное разрешение входящей ошибки')

    // Явное объяснение: разрешение не обрабатывает сообщение и не меняет задание
    expect(form).toHaveTextContent('закрывает ошибку без обработки сообщения')
    expect(form).toHaveTextContent('фактическое состояние задания при этом не изменяется')

    fireEvent.change(within(form).getByLabelText(/Причина решения/), {
      target: { value: '  Сообщение обработано внешним сервисом повторно  ' },
    })
    fireEvent.click(within(form).getByRole('button', { name: 'Подтвердить решение' }))

    await waitFor(() => expect(inboundErrorActionRequests(fetchMock, 'resolve')).toHaveLength(1))
    const [request] = inboundErrorActionRequests(fetchMock, 'resolve')
    expect(request.key).toBe(RESOLVE_KEY_1)
    expect(request.body).toEqual({ reason: 'Сообщение обработано внешним сервисом повторно' })

    // Форма закрылась, карточка перечитана, история показывает ручное решение с причиной
    await waitFor(() =>
      expect(within(actions).queryByLabelText('Ручное разрешение входящей ошибки')).not.toBeInTheDocument(),
    )
    const diagnostics = await screen.findByLabelText('Диагностика ошибки')
    await waitFor(() => expect(within(diagnostics).getByText('Решена')).toBeInTheDocument())
    const history = screen.getByLabelText('История обработки')
    expect(within(history).getByText('Отмечена решённой')).toBeInTheDocument()
    expect(
      within(history).getByText('Причина: Сообщение обработано внешним сервисом повторно'),
    ).toBeInTheDocument()
    expect(detailsUrls(fetchMock)).toHaveLength(2)
  })

  it('двойной клик по подтверждению отправляет один запрос с одним ключом', async () => {
    stubRandomUUID([RESOLVE_KEY_1, RESOLVE_KEY_2])
    let resolveResolve: ((response: Response) => void) | null = null
    const fetchMock = stubActionRoutes(OPERATOR, {
      resolve: () =>
        new Promise<Response>((resolve) => {
          resolveResolve = resolve
        }),
    })

    renderDetails()

    const actions = await findActions()
    fireEvent.click(within(actions).getByRole('button', { name: 'Отметить решённой' }))
    const form = await within(actions).findByLabelText('Ручное разрешение входящей ошибки')
    fireEvent.change(within(form).getByLabelText(/Причина решения/), { target: { value: 'Причина' } })
    fireEvent.click(within(form).getByRole('button', { name: 'Подтвердить решение' }))

    const pending = await within(form).findByRole('button', { name: 'Отправка…' })
    expect(pending).toBeDisabled()
    fireEvent.click(pending)

    resolveResolve!(jsonResponse(inboundErrorDetails({ status: 'RESOLVED' })))
    await waitFor(() => expect(inboundErrorActionRequests(fetchMock, 'resolve')).toHaveLength(1))
    expect(inboundErrorActionRequests(fetchMock, 'resolve')[0].key).toBe(RESOLVE_KEY_1)
  })

  it('при неизвестном исходе повтор той же причины использует прежний ключ', async () => {
    stubRandomUUID([RESOLVE_KEY_1, RESOLVE_KEY_2])
    let attempt = 0
    const fetchMock = stubActionRoutes(OPERATOR, {
      resolve: () => {
        attempt += 1
        return attempt === 1
          ? Promise.reject(new TypeError('fetch failed'))
          : jsonResponse(inboundErrorDetails({ status: 'RESOLVED' }))
      },
    })

    renderDetails()

    const actions = await findActions()
    fireEvent.click(within(actions).getByRole('button', { name: 'Отметить решённой' }))
    const form = await within(actions).findByLabelText('Ручное разрешение входящей ошибки')
    fireEvent.change(within(form).getByLabelText(/Причина решения/), { target: { value: 'Причина А' } })
    fireEvent.click(within(form).getByRole('button', { name: 'Подтвердить решение' }))

    const alert = await within(form).findByRole('alert')
    expect(alert).toHaveTextContent('Сбой связи с сервером: исход разрешения неизвестен.')
    expect(alert).toHaveTextContent('тот же ключ защиты от дублей')

    fireEvent.click(within(form).getByRole('button', { name: 'Подтвердить решение' }))
    await waitFor(() => expect(inboundErrorActionRequests(fetchMock, 'resolve')).toHaveLength(2))
    expect(inboundErrorActionRequests(fetchMock, 'resolve').map((request) => request.key)).toEqual([
      RESOLVE_KEY_1,
      RESOLVE_KEY_1,
    ])
    expect(inboundErrorActionRequests(fetchMock, 'resolve').map((request) => request.body)).toEqual([
      { reason: 'Причина А' },
      { reason: 'Причина А' },
    ])
  })

  it('изменённая после сбоя причина — новая намеренная команда с новым ключом', async () => {
    stubRandomUUID([RESOLVE_KEY_1, RESOLVE_KEY_2])
    let attempt = 0
    const fetchMock = stubActionRoutes(OPERATOR, {
      resolve: () => {
        attempt += 1
        return attempt === 1
          ? Promise.reject(new TypeError('fetch failed'))
          : jsonResponse(inboundErrorDetails({ status: 'RESOLVED' }))
      },
    })

    renderDetails()

    const actions = await findActions()
    fireEvent.click(within(actions).getByRole('button', { name: 'Отметить решённой' }))
    const form = await within(actions).findByLabelText('Ручное разрешение входящей ошибки')
    fireEvent.change(within(form).getByLabelText(/Причина решения/), { target: { value: 'Причина А' } })
    fireEvent.click(within(form).getByRole('button', { name: 'Подтвердить решение' }))
    await within(form).findByRole('alert')

    fireEvent.change(within(form).getByLabelText(/Причина решения/), { target: { value: 'Причина Б' } })
    fireEvent.click(within(form).getByRole('button', { name: 'Подтвердить решение' }))
    await waitFor(() => expect(inboundErrorActionRequests(fetchMock, 'resolve')).toHaveLength(2))
    expect(inboundErrorActionRequests(fetchMock, 'resolve').map((request) => request.key)).toEqual([
      RESOLVE_KEY_1,
      RESOLVE_KEY_2,
    ])
    expect(inboundErrorActionRequests(fetchMock, 'resolve')[1].body).toEqual({ reason: 'Причина Б' })
  })

  it('конфликт другой причины после решения показывает сообщение сервера без потери введённой причины', async () => {
    const fetchMock = stubActionRoutes(OPERATOR, {
      resolve: () =>
        inboundErrorActionError(
          409,
          'CONFLICT',
          'Ошибка уже решена с другой причиной; первое решение не переписывается',
          `/api/operator/inbound-errors/${ERROR_ID_1}/resolve`,
        ),
    })

    renderDetails()

    const actions = await findActions()
    fireEvent.click(within(actions).getByRole('button', { name: 'Отметить решённой' }))
    const form = await within(actions).findByLabelText('Ручное разрешение входящей ошибки')
    fireEvent.change(within(form).getByLabelText(/Причина решения/), { target: { value: 'Другая причина' } })
    fireEvent.click(within(form).getByRole('button', { name: 'Подтвердить решение' }))

    const alert = await within(form).findByRole('alert')
    expect(alert).toHaveTextContent('Ошибка уже решена с другой причиной; первое решение не переписывается')
    // Форма остаётся открытой, введённая причина не потеряна, карточка перечитана
    expect(within(actions).getByLabelText('Ручное разрешение входящей ошибки')).toBeInTheDocument()
    expect(within(form).getByLabelText(/Причина решения/)).toHaveValue('Другая причина')
    await waitFor(() => expect(detailsUrls(fetchMock)).toHaveLength(2))
    expect(inboundErrorActionRequests(fetchMock, 'resolve')).toHaveLength(1)
  })

  it('отмена закрывает форму без запроса и очищает причину', async () => {
    const fetchMock = stubActionRoutes()

    renderDetails()

    const actions = await findActions()
    fireEvent.click(within(actions).getByRole('button', { name: 'Отметить решённой' }))
    const form = await within(actions).findByLabelText('Ручное разрешение входящей ошибки')
    fireEvent.change(within(form).getByLabelText(/Причина решения/), { target: { value: 'Черновая причина' } })
    fireEvent.click(within(form).getByRole('button', { name: 'Отмена' }))

    expect(within(actions).queryByLabelText('Ручное разрешение входящей ошибки')).not.toBeInTheDocument()
    expect(inboundErrorActionRequests(fetchMock, 'resolve')).toHaveLength(0)

    fireEvent.click(within(actions).getByRole('button', { name: 'Отметить решённой' }))
    const reopened = await within(actions).findByLabelText('Ручное разрешение входящей ошибки')
    expect(within(reopened).getByLabelText(/Причина решения/)).toHaveValue('')
  })
})

describe('inbound-errors: представление руководителя только для чтения', () => {
  it('руководитель видит те же данные карточки без кнопок и изменяющих запросов', async () => {
    const fetchMock = stubActionRoutes(MANAGER)

    renderDetails()

    // Те же представления: диагностика, payload, связанные идентификаторы, история
    expect(await screen.findByRole('heading', { name: 'Входящая ошибка' })).toBeInTheDocument()
    expect(screen.getByLabelText('Диагностика ошибки')).toBeInTheDocument()
    expect(screen.getByLabelText('Очищенный payload')).toBeInTheDocument()
    expect(screen.getByLabelText('Связанные идентификаторы')).toBeInTheDocument()
    expect(screen.getByLabelText('История обработки')).toBeInTheDocument()
    expect(
      screen.getByText(/Представление только для чтения: повторная обработка и разрешение входящих ошибок/),
    ).toBeInTheDocument()

    // Ни кнопок, ни формы, ни изменяющих запросов
    expect(screen.queryByLabelText('Действия оператора')).not.toBeInTheDocument()
    expect(screen.queryByRole('button', { name: 'Повторить обработку' })).not.toBeInTheDocument()
    expect(screen.queryByRole('button', { name: 'Отметить решённой' })).not.toBeInTheDocument()
    expect(screen.queryByLabelText('Ручное разрешение входящей ошибки')).not.toBeInTheDocument()
    expect(inboundErrorMutationRequests(fetchMock)).toHaveLength(0)
  })

  it('оператор на той же карточке получает обе команды', async () => {
    stubActionRoutes(OPERATOR)

    renderDetails()

    const actions = await findActions()
    expect(within(actions).getByRole('button', { name: 'Повторить обработку' })).toBeEnabled()
    expect(within(actions).getByRole('button', { name: 'Отметить решённой' })).toBeEnabled()
  })
})
