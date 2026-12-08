import { fireEvent, screen, waitFor, within } from '@testing-library/react'
import { afterEach, describe, expect, it, vi } from 'vitest'
import {
  apiErrorResponse,
  consoleDataHandler,
  currentLocation,
  jsonResponse,
  pageOf,
  type RecordedCall,
  renderConsole,
  requestedUrls,
  resultEntry,
  stateBody,
  stubFetch,
  TASK_ID_A,
  taskDetail,
} from '../console-harness'

const RESULT_OLD = '10000000-0000-4000-8000-00000000000a'
const CREATED_ID = '10000000-0000-4000-8000-0000000000c1'
const CREATE_URL = `/management/api/tasks/${TASK_ID_A}/results`

function createdView(overrides: Record<string, unknown> = {}) {
  return {
    resultId: CREATED_ID,
    businessTaskId: TASK_ID_A,
    outcome: 'SUCCESS',
    source: 'CORRECTED',
    occurredAt: '2026-12-08T09:00:00Z',
    sequence: 42,
    ...overrides,
  }
}

interface CorrectedHandlerOptions {
  task?: unknown | ((url: string) => unknown)
  state?: unknown
  results?: unknown | ((url: string) => unknown)
  onCreate?: (init?: RequestInit) => Promise<Response>
  onRelease?: (init?: RequestInit) => Promise<Response>
}

function correctedHandler(options: CorrectedHandlerOptions = {}) {
  return async (url: string, init?: RequestInit): Promise<Response> => {
    if (url === '/management/api/me') {
      return jsonResponse({ login: 'owner' })
    }
    if (url.startsWith('/management/api/state')) {
      return jsonResponse(options.state ?? stateBody())
    }
    if (init?.method === 'POST' && url.startsWith('/management/api/tasks/') && url.endsWith('/results')) {
      return options.onCreate ? options.onCreate(init) : jsonResponse(createdView(), 201)
    }
    if (url === '/management/api/results/release') {
      if (init?.method !== 'POST') {
        return apiErrorResponse(405, 'METHOD_NOT_ALLOWED', 'Ожидался POST', url)
      }
      return options.onRelease ? options.onRelease(init) : jsonResponse({ deliveries: [] })
    }
    if (url.startsWith('/management/api/tasks/')) {
      const body = typeof options.task === 'function' ? options.task(url) : options.task
      if (body === null) {
        return apiErrorResponse(404, 'EXTERNAL_TASK_NOT_FOUND', 'Внешнее задание не найдено', url)
      }
      return jsonResponse(body ?? taskDetail(TASK_ID_A))
    }
    if (url.startsWith('/management/api/results')) {
      const body = typeof options.results === 'function' ? options.results(url) : options.results
      return jsonResponse(body ?? pageOf([], { size: 10 }))
    }
    return apiErrorResponse(404, 'NOT_FOUND', `Неизвестный путь консоли: ${url}`, url)
  }
}

function stubCreateKeys(keys: string[]) {
  let index = 0
  vi.stubGlobal('crypto', {
    randomUUID: () => keys[index++] ?? `unexpected-key-${index}`,
  })
}

function createCalls(calls: RecordedCall[]): RecordedCall[] {
  return calls.filter(
    (call) =>
      call.init?.method === 'POST' &&
      call.url.startsWith('/management/api/tasks/') &&
      call.url.endsWith('/results'),
  )
}

function releaseCalls(calls: RecordedCall[]): RecordedCall[] {
  return calls.filter((call) => call.url === '/management/api/results/release')
}

function taskDetailCalls(calls: RecordedCall[]): string[] {
  return requestedUrls(calls).filter(
    (url) => url.startsWith('/management/api/tasks/') && !url.endsWith('/results'),
  )
}

function idempotencyKeyOf(call: RecordedCall): string {
  return (call.init?.headers as Record<string, string>)['Idempotency-Key']
}

async function fillOccurredAt(value: string) {
  fireEvent.change(screen.getByLabelText(/Время наступления исхода occurredAt/), {
    target: { value },
  })
}

async function fillPayload(value: string) {
  fireEvent.change(await screen.findByLabelText(/Payload успешного результата/), {
    target: { value },
  })
}

function submitCreate() {
  fireEvent.click(screen.getByRole('button', { name: 'Создать исправленный результат' }))
}

async function findSuccessBlock(): Promise<HTMLElement> {
  const text = await screen.findByText(/Исправленный результат создан новой записью/)
  return text.closest('.state-block') as HTMLElement
}

describe('создание исправленного результата в консоли владельца (WP-04-13)', () => {
  afterEach(() => {
    vi.restoreAllMocks()
  })

  it('без businessTaskId показывает приглашение; проверка задания открывает форму для завершённого исполнения', async () => {
    const calls = stubFetch(correctedHandler())
    renderConsole('/results')

    expect(await screen.findByRole('heading', { name: 'Создать исправленный результат' })).toBeInTheDocument()
    expect(screen.getByText(/Укажите businessTaskId внешнего задания/)).toBeInTheDocument()
    expect(screen.getByText(/прежние результаты, операции и журнал исполнений не изменяются/)).toBeInTheDocument()
    expect(screen.getByText(/счётчик бизнес-исполнений не увеличивается/)).toBeInTheDocument()
    expect(taskDetailCalls(calls)).toHaveLength(0)

    fireEvent.change(screen.getByLabelText('BusinessTaskId задания для исправления'), {
      target: { value: TASK_ID_A },
    })
    fireEvent.click(screen.getByRole('button', { name: 'Проверить задание' }))

    expect(await screen.findByLabelText(/Payload успешного результата/)).toBeInTheDocument()
    expect(screen.getByText(/Бизнес-исполнение завершено:/)).toBeInTheDocument()
    expect(screen.getByRole('radio', { name: 'Успех (SUCCESS)' })).toBeChecked()
    expect(screen.getByLabelText(/Время наступления исхода occurredAt/)).toBeInTheDocument()
    expect(taskDetailCalls(calls)).toEqual([`/management/api/tasks/${TASK_ID_A}`])
  })

  it('предзаполняет задание из фильтра журнала результатов', async () => {
    const calls = stubFetch(correctedHandler())
    renderConsole(`/results?businessTaskId=${TASK_ID_A}`)

    expect(await screen.findByLabelText(/Payload успешного результата/)).toBeInTheDocument()
    expect(screen.getByLabelText('BusinessTaskId задания для исправления')).toHaveValue(TASK_ID_A)
    expect(taskDetailCalls(calls)).toEqual([`/management/api/tasks/${TASK_ID_A}`])
  })

  it.each<[string, Record<string, unknown>]>([
    ['ACCEPTED', { status: 'ACCEPTED', operationsTotal: 3, executionsTotal: 0, execution: null }],
    [
      'REJECTED_CONTENT',
      { status: 'REJECTED_CONTENT', operationsTotal: 1, executionsTotal: 0, execution: null },
    ],
  ])(
    'до завершённого исполнения (%s) действие недоступно с объяснением; серверная проверка объявлена основной',
    async (_status, overrides) => {
      stubFetch(correctedHandler({ task: taskDetail(TASK_ID_A, overrides) }))
      renderConsole(`/results?businessTaskId=${TASK_ID_A}`)

      expect(await screen.findByText(/Создание исправленного результата пока недоступно/)).toBeInTheDocument()
      expect(screen.getByText(/бизнес-исполнение задания ещё не завершено/)).toBeInTheDocument()
      expect(screen.getByText(/только после завершённого успешного или неуспешного\s+исполнения/)).toBeInTheDocument()
      expect(screen.getByText(/HTTP 409/)).toBeInTheDocument()
      expect(screen.getByText(/серверная\s+проверка основная/)).toBeInTheDocument()
      expect(
        screen.queryByRole('button', { name: 'Создать исправленный результат' }),
      ).not.toBeInTheDocument()
      expect(screen.queryByLabelText(/Payload успешного результата/)).not.toBeInTheDocument()
    },
  )

  it('404 задания показывается ошибкой без формы; повтор перечитывает карточку', async () => {
    let attempts = 0
    stubFetch(
      correctedHandler({
        task: () => {
          attempts += 1
          return attempts === 1 ? null : taskDetail(TASK_ID_A)
        },
      }),
    )
    renderConsole(`/results?businessTaskId=${TASK_ID_A}`)

    const alert = await screen.findByRole('alert')
    expect(alert).toHaveTextContent('EXTERNAL_TASK_NOT_FOUND')
    expect(screen.queryByLabelText(/Payload успешного результата/)).not.toBeInTheDocument()

    fireEvent.click(screen.getByRole('button', { name: 'Повторить' }))
    expect(await screen.findByLabelText(/Payload успешного результата/)).toBeInTheDocument()
    expect(attempts).toBe(2)
  })

  it('успешная ветка: payload JSON и occurredAt уходят новой командой с ключом; журнал перечитывается, счётчик исполнений прежний', async () => {
    stubCreateKeys(['create-key-1'])
    let resultsGets = 0
    const calls = stubFetch(
      correctedHandler({
        results: () => {
          resultsGets += 1
          if (resultsGets === 1) {
            return pageOf([resultEntry(1, RESULT_OLD)])
          }
          return pageOf([
            resultEntry(42, CREATED_ID, { source: 'CORRECTED', occurredAt: '2026-12-08T09:00:00Z' }),
            resultEntry(1, RESULT_OLD),
          ])
        },
        onCreate: async () => jsonResponse(createdView(), 201),
      }),
    )
    renderConsole(`/results?businessTaskId=${TASK_ID_A}`)

    // прежняя запись видна в журнале до создания
    expect(await screen.findByText(RESULT_OLD)).toBeInTheDocument()
    await fillPayload('{"status":"исправлено","попытка":2}')
    await fillOccurredAt('2026-12-08T09:00')
    submitCreate()

    const success = await findSuccessBlock()
    expect(success).toHaveTextContent(CREATED_ID)
    expect(success).toHaveTextContent('sequence 42')
    expect(success).toHaveTextContent('Успешный исход')
    expect(success).toHaveTextContent('наступил 2026-12-08 09:00:00 UTC')
    expect(success).toHaveTextContent(
      'Прежние записи журнала результатов и журнал исполнений не изменены',
    )
    expect(success).toHaveTextContent('фактических исполнений по заданию по-прежнему 1 (до создания — 1)')
    expect(success).toHaveTextContent('Журнал результатов выше перечитан')
    // пресет NORMAL: обычное правило автоматической доставки, без текста ручного режима
    expect(success).toHaveTextContent('автоматическая доставка ближайшим циклом')
    expect(success).not.toHaveTextContent('автоматический callback не отправляется')

    const creates = createCalls(calls)
    expect(creates).toHaveLength(1)
    expect(creates[0].url).toBe(CREATE_URL)
    expect(idempotencyKeyOf(creates[0])).toBe('create-key-1')
    expect(JSON.parse(String(creates[0].init?.body))).toEqual({
      outcome: 'SUCCESS',
      payload: { status: 'исправлено', попытка: 2 },
      occurredAt: '2026-12-08T09:00:00Z',
    })

    // журнал результатов перечитан: новая запись появилась, прежняя осталась
    await waitFor(() => expect(resultsGets).toBe(2))
    await waitFor(() =>
      expect(screen.getAllByText(CREATED_ID).length).toBeGreaterThanOrEqual(2),
    )
    expect(screen.getByText(RESULT_OLD)).toBeInTheDocument()
    // карточка задания перечитана: счётчик исполнений подтверждён сервером
    await waitFor(() => expect(taskDetailCalls(calls).length).toBe(2))
  })

  it('ветка FAILURE: поле payload скрыто, понятное errorMessage уходит без payload', async () => {
    stubCreateKeys(['create-key-1'])
    const calls = stubFetch(
      correctedHandler({
        onCreate: async () => jsonResponse(createdView({ outcome: 'FAILURE' }), 201),
      }),
    )
    renderConsole(`/results?businessTaskId=${TASK_ID_A}`)

    fireEvent.click(await screen.findByRole('radio', { name: 'Ошибка исполнения (FAILURE)' }))
    expect(screen.queryByLabelText(/Payload успешного результата/)).not.toBeInTheDocument()
    const messageInput = screen.getByLabelText(/Понятное сообщение об ошибке исполнения/)
    fireEvent.change(messageInput, {
      target: { value: 'Внешняя система отклонила документ: неверный формат реквизитов' },
    })
    await fillOccurredAt('2026-12-08T08:30')
    submitCreate()

    const success = await findSuccessBlock()
    expect(success).toHaveTextContent('Ошибка исполнения')

    const creates = createCalls(calls)
    expect(creates).toHaveLength(1)
    const body = JSON.parse(String(creates[0].init?.body)) as Record<string, unknown>
    expect(body).toEqual({
      outcome: 'FAILURE',
      errorMessage: 'Внешняя система отклонила документ: неверный формат реквизитов',
      occurredAt: '2026-12-08T08:30:00Z',
    })
    expect('payload' in body).toBe(false)
  })

  it('occurredAt раньше предыдущего сообщения передаётся как есть в UTC', async () => {
    stubCreateKeys(['create-key-1'])
    const calls = stubFetch(
      correctedHandler({
        // сервер возвращает явный occurredAt созданной записи
        onCreate: async (init) => {
          const body = JSON.parse(String(init?.body)) as { occurredAt: string }
          return jsonResponse(createdView({ occurredAt: body.occurredAt }), 201)
        },
      }),
    )
    renderConsole(`/results?businessTaskId=${TASK_ID_A}`)

    // предыдущее исполнение наступило 2026-12-08T10:16:00Z — указываем более ранний момент
    expect(await screen.findByText(/наступил 2026-12-08 10:16:00 UTC/)).toBeInTheDocument()
    await fillPayload('{"status":"ok"}')
    await fillOccurredAt('2026-12-08T08:00')
    submitCreate()

    const success = await findSuccessBlock()
    expect(success).toHaveTextContent('наступил 2026-12-08 08:00:00 UTC')
    expect(JSON.parse(String(createCalls(calls)[0].init?.body))).toMatchObject({
      occurredAt: '2026-12-08T08:00:00Z',
    })
  })

  it('клиентская валидация SUCCESS: без payload, с некорректным JSON и с массивом команда не отправляется, данные сохраняются', async () => {
    const calls = stubFetch(correctedHandler())
    renderConsole(`/results?businessTaskId=${TASK_ID_A}`)

    await screen.findByLabelText(/Payload успешного результата/)
    await fillOccurredAt('2026-12-08T09:00')

    submitCreate()
    let alert = await screen.findByRole('alert')
    expect(alert).toHaveTextContent('Команда не отправлена')
    expect(alert).toHaveTextContent('payload обязателен для успешного результата')
    expect(createCalls(calls)).toHaveLength(0)

    await fillPayload('{сломанный json')
    submitCreate()
    alert = await screen.findByRole('alert')
    expect(alert).toHaveTextContent('payload должен быть корректным JSON')
    expect(createCalls(calls)).toHaveLength(0)

    await fillPayload('[1,2]')
    submitCreate()
    alert = await screen.findByRole('alert')
    expect(alert).toHaveTextContent('payload должен быть JSON-объектом')
    expect(createCalls(calls)).toHaveLength(0)
    // введённое значение не потеряно
    expect(screen.getByLabelText(/Payload успешного результата/)).toHaveValue('[1,2]')

    await fillPayload('{"status":"ok"}')
    submitCreate()
    await findSuccessBlock()
    expect(createCalls(calls)).toHaveLength(1)
  })

  it('клиентская валидация FAILURE: пустой errorMessage и отсутствующий occurredAt не отправляются', async () => {
    const calls = stubFetch(correctedHandler())
    renderConsole(`/results?businessTaskId=${TASK_ID_A}`)

    fireEvent.click(await screen.findByRole('radio', { name: 'Ошибка исполнения (FAILURE)' }))
    submitCreate()

    const alert = await screen.findByRole('alert')
    expect(alert).toHaveTextContent('errorMessage обязателен для результата с ошибкой исполнения')
    expect(alert).toHaveTextContent('Укажите явное время наступления исхода occurredAt')
    expect(createCalls(calls)).toHaveLength(0)

    fireEvent.change(screen.getByLabelText(/Понятное сообщение об ошибке исполнения/), {
      target: { value: 'Понятная ошибка' },
    })
    await fillOccurredAt('2026-12-08T08:30')
    submitCreate()
    await findSuccessBlock()
    expect(createCalls(calls)).toHaveLength(1)
  })

  it('двойной клик по созданию отправляет ровно один POST', async () => {
    stubCreateKeys(['create-key-1'])
    let resolveCreate: (response: Response) => void = () => {}
    const calls = stubFetch(
      correctedHandler({
        onCreate: () =>
          new Promise<Response>((resolve) => {
            resolveCreate = resolve
          }),
      }),
    )
    renderConsole(`/results?businessTaskId=${TASK_ID_A}`)

    await fillPayload('{"status":"ok"}')
    await fillOccurredAt('2026-12-08T09:00')
    const submitButton = screen.getByRole('button', { name: 'Создать исправленный результат' })
    fireEvent.click(submitButton)
    fireEvent.click(submitButton)

    expect(createCalls(calls)).toHaveLength(1)
    expect(screen.getByText('Создание исправленного результата…')).toBeInTheDocument()

    resolveCreate(jsonResponse(createdView(), 201))
    await findSuccessBlock()
    expect(createCalls(calls)).toHaveLength(1)
  })

  it('сетевой сбой: исход неопределён, повтор той же команды использует прежний ключ и не создаёт второй результат', async () => {
    stubCreateKeys(['create-key-1'])
    let createAttempts = 0
    let resultsGets = 0
    const calls = stubFetch(
      correctedHandler({
        results: () => {
          resultsGets += 1
          return pageOf([])
        },
        onCreate: async () => {
          createAttempts += 1
          if (createAttempts === 1) {
            throw new TypeError('fetch failed')
          }
          return jsonResponse(createdView(), 201)
        },
      }),
    )
    renderConsole(`/results?businessTaskId=${TASK_ID_A}`)

    await fillPayload('{"status":"ok"}')
    await fillOccurredAt('2026-12-08T09:00')
    submitCreate()

    const alert = await screen.findByRole('alert')
    expect(alert).toHaveTextContent('Сетевой сбой')
    expect(alert).toHaveTextContent('Исход команды не определён')
    expect(alert).toHaveTextContent('прежний Idempotency-Key')
    expect(alert).toHaveTextContent('введённые данные сохранены')
    // журнал не перечитывался: определённого успеха ещё не было
    expect(resultsGets).toBe(1)
    // введённые данные на месте
    expect(screen.getByLabelText(/Payload успешного результата/)).toHaveValue('{"status":"ok"}')

    submitCreate()
    await findSuccessBlock()
    const creates = createCalls(calls)
    expect(creates).toHaveLength(2)
    expect(idempotencyKeyOf(creates[0])).toBe('create-key-1')
    expect(idempotencyKeyOf(creates[1])).toBe('create-key-1')
    expect(JSON.parse(String(creates[0].init?.body))).toEqual(
      JSON.parse(String(creates[1].init?.body)),
    )
    await waitFor(() => expect(resultsGets).toBe(2))
  })

  it('после определённого успеха следующая намеренная команда получает новый ключ', async () => {
    stubCreateKeys(['create-key-1', 'create-key-2'])
    const calls = stubFetch(correctedHandler())
    renderConsole(`/results?businessTaskId=${TASK_ID_A}`)

    await fillPayload('{"status":"ok"}')
    await fillOccurredAt('2026-12-08T09:00')
    submitCreate()
    await findSuccessBlock()

    // та же форма без изменений — но это уже новая намеренная команда
    submitCreate()
    await waitFor(() => expect(createCalls(calls)).toHaveLength(2))
    const creates = createCalls(calls)
    expect(idempotencyKeyOf(creates[0])).toBe('create-key-1')
    expect(idempotencyKeyOf(creates[1])).toBe('create-key-2')
  })

  it('409 о незавершённом исполнении показывается без потери данных; повтор использует прежний ключ', async () => {
    stubCreateKeys(['create-key-1'])
    let createAttempts = 0
    const calls = stubFetch(
      correctedHandler({
        onCreate: async () => {
          createAttempts += 1
          if (createAttempts === 1) {
            return apiErrorResponse(
              409,
              'CONFLICT',
              'Бизнес-исполнение задания ещё не завершено: исправленный результат допускается только после завершённого успешного или неуспешного исполнения',
              CREATE_URL,
            )
          }
          return jsonResponse(createdView(), 201)
        },
      }),
    )
    renderConsole(`/results?businessTaskId=${TASK_ID_A}`)

    await fillPayload('{"status":"ok"}')
    await fillOccurredAt('2026-12-08T09:00')
    submitCreate()

    const alert = await screen.findByRole('alert')
    expect(alert).toHaveTextContent('CONFLICT')
    expect(alert).toHaveTextContent('HTTP 409')
    expect(alert).toHaveTextContent('ещё не завершено')
    expect(alert).toHaveTextContent('Введённые данные сохранены')
    expect(screen.getByLabelText(/Payload успешного результата/)).toHaveValue('{"status":"ok"}')

    submitCreate()
    await findSuccessBlock()
    const creates = createCalls(calls)
    expect(creates).toHaveLength(2)
    expect(idempotencyKeyOf(creates[0])).toBe('create-key-1')
    expect(idempotencyKeyOf(creates[1])).toBe('create-key-1')
  })

  it('400 с fieldErrors показывается без потери введённых данных', async () => {
    stubCreateKeys(['create-key-1'])
    const calls = stubFetch(
      correctedHandler({
        onCreate: async () =>
          jsonResponse(
            {
              timestamp: '2026-12-09T00:00:00Z',
              status: 400,
              code: 'VALIDATION_ERROR',
              message: 'Поля запроса не прошли проверку',
              path: CREATE_URL,
              fieldErrors: [{ field: 'occurredAt', message: 'occurredAt должен быть корректной датой-временем UTC' }],
            },
            400,
          ),
      }),
    )
    renderConsole(`/results?businessTaskId=${TASK_ID_A}`)

    await fillPayload('{"status":"ok"}')
    await fillOccurredAt('2026-12-08T09:00')
    submitCreate()

    const alert = await screen.findByRole('alert')
    expect(alert).toHaveTextContent('VALIDATION_ERROR')
    expect(alert).toHaveTextContent('HTTP 400')
    expect(alert).toHaveTextContent('occurredAt')
    expect(screen.getByLabelText(/Payload успешного результата/)).toHaveValue('{"status":"ok"}')
    expect(createCalls(calls)).toHaveLength(1)
  })

  it('в MANUAL_RESULT_DELIVERY явно показано ожидание release; новый результат доступен для выбора и добавляется в очередь', async () => {
    stubCreateKeys(['create-key-1'])
    let resultsGets = 0
    stubFetch(
      correctedHandler({
        state: stateBody({ activeScenario: 'MANUAL_RESULT_DELIVERY' }),
        results: () => {
          resultsGets += 1
          if (resultsGets === 1) {
            return pageOf([])
          }
          return pageOf([resultEntry(42, CREATED_ID, { source: 'CORRECTED' })])
        },
      }),
    )
    renderConsole(`/results?businessTaskId=${TASK_ID_A}`)

    // заметка ручного режима видна ещё до создания
    expect(
      await screen.findByText(/автоматический callback не отправляется — созданный\s+результат останется ожидающим \(PENDING\)/),
    ).toBeInTheDocument()

    await fillPayload('{"status":"ok"}')
    await fillOccurredAt('2026-12-08T09:00')
    submitCreate()

    const success = await findSuccessBlock()
    expect(success).toHaveTextContent('MANUAL_RESULT_DELIVERY')
    expect(success).toHaveTextContent('остаётся ожидающим (PENDING) до ручной команды доставки')
    expect(success).not.toHaveTextContent('автоматическая доставка ближайшим циклом')

    // журнал перечитан: новый результат ожидает доставки и доступен для выбора
    const checkbox = await screen.findByRole('checkbox', {
      name: `Выбрать результат ${CREATED_ID} к ручной доставке`,
    })
    expect(checkbox).toBeEnabled()
    expect(screen.getByText('Исправленный владельцем', { selector: 'td .badge' })).toBeInTheDocument()

    // кнопка успеха добавляет результат в очередь существующего release UI
    fireEvent.click(screen.getByRole('button', { name: 'Добавить resultId в очередь ручной доставки' }))
    const queue = within(screen.getByRole('list', { name: 'Очередь ручной доставки' })).getAllByRole('listitem')
    expect(queue).toHaveLength(1)
    expect(queue[0]).toHaveTextContent(CREATED_ID)
  })

  it('созданный результат доставляется через release UI, а намеренный повтор того же resultId идёт отдельной командой с новым ключом', async () => {
    stubCreateKeys(['create-key-1', 'release-key-1', 'release-key-2'])
    let resultsGets = 0
    const calls = stubFetch(
      correctedHandler({
        state: stateBody({ activeScenario: 'MANUAL_RESULT_DELIVERY' }),
        results: () => {
          resultsGets += 1
          if (resultsGets === 1) {
            return pageOf([])
          }
          return pageOf([resultEntry(42, CREATED_ID, { source: 'CORRECTED' })])
        },
        onRelease: async (init) => {
          const body = JSON.parse(String(init?.body)) as { resultIds: string[] }
          return jsonResponse({
            deliveries: body.resultIds.map((resultId, index) => ({
              resultId,
              deliveredAt: `2026-12-09T10:00:0${index + 1}Z`,
            })),
          })
        },
      }),
    )
    renderConsole(`/results?businessTaskId=${TASK_ID_A}`)

    await fillPayload('{"status":"ok"}')
    await fillOccurredAt('2026-12-08T09:00')
    submitCreate()
    await findSuccessBlock()
    fireEvent.click(screen.getByRole('button', { name: 'Добавить resultId в очередь ручной доставки' }))

    // первая команда доставки
    fireEvent.click(screen.getByRole('button', { name: 'Подготовить команду доставки (1)' }))
    fireEvent.click(screen.getByRole('button', { name: 'Подтвердить доставку' }))
    expect(await screen.findByText(/Доставлено результатов: 1/)).toBeInTheDocument()

    // очередь сохранена: повторная отправка — намеренно новая команда с новым ключом (дубль)
    fireEvent.click(screen.getByRole('button', { name: 'Подготовить команду доставки (1)' }))
    fireEvent.click(screen.getByRole('button', { name: 'Подтвердить доставку' }))
    await waitFor(() => expect(releaseCalls(calls)).toHaveLength(2))

    const releases = releaseCalls(calls)
    expect(JSON.parse(String(releases[0].init?.body))).toEqual({ resultIds: [CREATED_ID] })
    expect(JSON.parse(String(releases[1].init?.body))).toEqual({ resultIds: [CREATED_ID] })
    expect(idempotencyKeyOf(releases[0])).toBe('release-key-1')
    expect(idempotencyKeyOf(releases[1])).toBe('release-key-2')
  })

  it('размонтирование страницы отменяет незавершённое создание', async () => {
    let resolveCreate: (response: Response) => void = () => {}
    let createInit: RequestInit | undefined
    stubFetch(
      correctedHandler({
        onCreate: (init) => {
          createInit = init
          return new Promise<Response>((resolve) => {
            resolveCreate = resolve
          })
        },
      }),
    )
    const view = renderConsole(`/results?businessTaskId=${TASK_ID_A}`)

    await fillPayload('{"status":"ok"}')
    await fillOccurredAt('2026-12-08T09:00')
    submitCreate()
    await waitFor(() => expect(createInit).toBeDefined())

    view.unmount()
    expect((createInit?.signal as AbortSignal | null | undefined)?.aborted).toBe(true)

    resolveCreate(jsonResponse(createdView(), 201))
    await new Promise((resolve) => setTimeout(resolve, 0))
  })

  it('с карточки задания ссылка открывает журнал результатов с предустановленной формой создания', async () => {
    stubFetch(consoleDataHandler({ taskDetail: taskDetail(TASK_ID_A) }))
    renderConsole(`/tasks/${TASK_ID_A}`)

    const link = await screen.findByRole('link', {
      name: 'Результаты этого businessTaskId и создание исправленного результата',
    })
    expect(link).toHaveAttribute('href', `/results?businessTaskId=${TASK_ID_A}`)
    fireEvent.click(link)

    expect(await screen.findByRole('heading', { name: 'Журнал результатов и доставок' })).toBeInTheDocument()
    expect(currentLocation()).toBe(`/results?businessTaskId=${TASK_ID_A}`)
    expect(await screen.findByLabelText(/Payload успешного результата/)).toBeInTheDocument()
    expect(screen.getByLabelText('BusinessTaskId задания для исправления')).toHaveValue(TASK_ID_A)
  })
})
