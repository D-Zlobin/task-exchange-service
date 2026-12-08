import { fireEvent, screen } from '@testing-library/react'
import { afterEach, describe, expect, it, vi } from 'vitest'
import { SCENARIO_PRESETS } from '../../features/scenario/presets'
import {
  apiErrorResponse,
  jsonResponse,
  renderConsole,
  requestedUrls,
  stateBody,
  stubFetch,
} from '../console-harness'

const PRESET_ORDER = [
  'NORMAL',
  'UNAVAILABLE',
  'THREE_TEMPORARY_FAILURES',
  'LOST_RESPONSE_AFTER_EXECUTION',
  'PERMANENT_CONTENT_REJECTION',
  'EXECUTION_FAILURE',
  'DELAYED_RESULT_10S',
  'MANUAL_RESULT_DELIVERY',
] as const

const EXACT_DESCRIPTIONS: Record<string, string> = {
  NORMAL:
    'Задание принимается и успешно исполняется один раз, результат автоматически доставляется без дублей в обычном порядке',
  UNAVAILABLE:
    'POST /external-api/tasks возвращает временную ошибку 503, исполнение не начинается; консоль остаётся доступной',
  THREE_TEMPORARY_FAILURES:
    'Первые три операции каждого business_task_id получают временную ошибку 503, следующая операция обрабатывается по NORMAL; счётчики сохраняются',
  LOST_RESPONSE_AFTER_EXECUTION:
    'Запрос обрабатывается и результат сохраняется, но синхронный ответ не возвращается и основной клиент получает таймаут; повторы имеют новые operation_id, но не повторяют исполнение. Пока пресет активен, callback удерживается, а результат доступен сверке; после выбора NORMAL отложенный callback доставляется автоматически',
  PERMANENT_CONTENT_REJECTION: 'Задание отклоняется с ошибкой валидации 422 до исполнения',
  EXECUTION_FAILURE:
    'Задание принимается, одно бизнес-исполнение завершается ошибкой, результат с ошибкой доставляется',
  DELAYED_RESULT_10S:
    'Задание успешно исполняется, результат сохраняется сразу и автоматически доставляется через 10 секунд',
  MANUAL_RESULT_DELIVERY:
    'Результат сохраняется без callback; владелец выбирает и доставляет result_id вручную в произвольном порядке, включая повтор одного идентификатора',
}

function scenarioHandler(
  options: {
    state?: unknown
    onPut?: (init?: RequestInit) => Promise<Response>
  } = {},
) {
  return async (url: string, init?: RequestInit): Promise<Response> => {
    if (url === '/management/api/me') {
      return jsonResponse({ login: 'owner' })
    }
    if (url.startsWith('/management/api/state')) {
      return jsonResponse(options.state ?? stateBody())
    }
    if (url === '/management/api/scenario') {
      if (init?.method !== 'PUT') {
        return apiErrorResponse(405, 'METHOD_NOT_ALLOWED', 'Ожидался PUT', url)
      }
      return options.onPut ? options.onPut(init) : jsonResponse(stateBody())
    }
    return apiErrorResponse(404, 'NOT_FOUND', `Неизвестный путь консоли: ${url}`, url)
  }
}

function radio(preset: string): HTMLInputElement {
  return screen.getByRole('radio', { name: new RegExp(preset) }) as HTMLInputElement
}

function putCalls(calls: { url: string; init?: RequestInit }[]): { url: string; init?: RequestInit }[] {
  return calls.filter((call) => call.url === '/management/api/scenario')
}

describe('выбор глобального пресета в консоли владельца (WP-03-06)', () => {
  afterEach(() => {
    vi.restoreAllMocks()
  })

  it('показывает активный пресет и ровно восемь фиксированных пресетов в порядке контракта', async () => {
    stubFetch(scenarioHandler({ state: stateBody({ activeScenario: 'THREE_TEMPORARY_FAILURES' }) }))
    renderConsole('/')

    expect(await screen.findByText('Принято заданий (уникальных businessTaskId)')).toBeInTheDocument()

    const radios = screen.getAllByRole('radio')
    expect(radios).toHaveLength(8)
    expect(radios.map((item) => (item as HTMLInputElement).value)).toEqual([...PRESET_ORDER])
    expect(SCENARIO_PRESETS.map((preset) => preset.value)).toEqual([...PRESET_ORDER])

    const active = radio('THREE_TEMPORARY_FAILURES')
    expect(active.checked).toBe(true)
    expect(screen.getByText(/Сейчас активен:/)).toHaveTextContent('THREE_TEMPORARY_FAILURES')
    expect(document.querySelector('.stat-grid')).toHaveTextContent('THREE_TEMPORARY_FAILURES')
  })

  it.each(PRESET_ORDER.map((preset) => [preset, EXACT_DESCRIPTIONS[preset]] as const))(
    'показывает точное описание пресета %s из спецификации',
    async (preset, description) => {
      stubFetch(scenarioHandler({ state: stateBody({ activeScenario: 'NORMAL' }) }))
      renderConsole('/')

      expect(await screen.findByText('Принято заданий (уникальных businessTaskId)')).toBeInTheDocument()
      expect(radio(preset)).toBeInTheDocument()
      expect(screen.getByText(description)).toBeInTheDocument()
    },
  )

  it('постоянно предупреждает о глобальной области действия и отсутствии изменений прошлых записей', async () => {
    stubFetch(scenarioHandler())
    renderConsole('/')

    const note = await screen.findByText(/Пресет применяется глобально ко всем новым входящим операциям/)
    expect(note).toHaveTextContent('не изменяет прошлые операции, исполнения и результаты')
    expect(note).toHaveTextContent('не отменяет уже запланированные события')
    expect(note).toHaveTextContent('произвольные параметры и комбинации не задаются')
    expect(note).toHaveTextContent('остаётся доступной при любом пресете, включая UNAVAILABLE')
  })

  it('не предлагает произвольные параметры: нет текстовых полей, списков выбора и числовых вводов', async () => {
    stubFetch(scenarioHandler())
    renderConsole('/')

    await screen.findByText('Принято заданий (уникальных businessTaskId)')
    expect(screen.queryByRole('textbox')).not.toBeInTheDocument()
    expect(screen.queryByRole('combobox')).not.toBeInTheDocument()
    expect(screen.queryByRole('spinbutton')).not.toBeInTheDocument()
  })

  it('блокирует отправку, пока выбран уже активный пресет', async () => {
    let putAttempts = 0
    const calls = stubFetch(
      scenarioHandler({
        state: stateBody({ activeScenario: 'NORMAL' }),
        onPut: async () => {
          putAttempts += 1
          return jsonResponse(stateBody())
        },
      }),
    )
    renderConsole('/')

    expect(await screen.findByRole('button', { name: 'Изменить пресет' })).toBeDisabled()
    expect(putAttempts).toBe(0)
    expect(putCalls(calls)).toHaveLength(0)
  })

  it('подтверждение показывает текущий и новый пресет; отмена не отправляет PUT', async () => {
    const calls = stubFetch(scenarioHandler({ state: stateBody({ activeScenario: 'NORMAL' }) }))
    renderConsole('/')

    await screen.findByText('Принято заданий (уникальных businessTaskId)')
    fireEvent.click(radio('UNAVAILABLE'))
    expect(screen.getByRole('button', { name: 'Изменить пресет' })).toBeEnabled()

    fireEvent.click(screen.getByRole('button', { name: 'Изменить пресет' }))

    const dialog = screen.getByRole('alertdialog', { name: 'Подтверждение смены глобального пресета' })
    expect(dialog).toHaveTextContent('сейчас активен «Обычная работа»')
    expect(dialog).toHaveTextContent('будет выбран «Внешнее API недоступно (временная 503)»')
    expect(dialog).toHaveTextContent('только на новые входящие операции')
    expect(dialog).toHaveTextContent('Уже записанные операции, исполнения и результаты останутся без изменений')
    expect(dialog).toHaveTextContent('уже запланированные события не будут отменены')

    fireEvent.click(screen.getByRole('button', { name: 'Отмена' }))

    expect(screen.queryByRole('alertdialog')).not.toBeInTheDocument()
    expect(putCalls(calls)).toHaveLength(0)
  })

  it('подтверждённая смена отправляет один PUT и обновляет активный пресет и счётчики из ответа сервера', async () => {
    const calls = stubFetch(
      scenarioHandler({
        state: stateBody({ activeScenario: 'NORMAL', tasksReceived: 3 }),
        onPut: async () => jsonResponse(stateBody({ activeScenario: 'DELAYED_RESULT_10S', tasksReceived: 7 })),
      }),
    )
    renderConsole('/')

    await screen.findByText('Принято заданий (уникальных businessTaskId)')
    fireEvent.click(radio('DELAYED_RESULT_10S'))
    fireEvent.click(screen.getByRole('button', { name: 'Изменить пресет' }))
    fireEvent.click(screen.getByRole('button', { name: 'Подтвердить смену пресета' }))

    expect(
      await screen.findByText(/Активное значение обновлено из ответа эмулятора/),
    ).toHaveTextContent('Пресет «Результат с задержкой 10 секунд» применён')

    const stateGets = requestedUrls(calls).filter((url) => url.startsWith('/management/api/state'))
    expect(stateGets).toHaveLength(1)
    const puts = putCalls(calls)
    expect(puts).toHaveLength(1)
    expect(puts[0].init?.method).toBe('PUT')
    expect(puts[0].init?.headers).toMatchObject({ 'Content-Type': 'application/json' })
    expect(JSON.parse(String(puts[0].init?.body))).toEqual({ scenario: 'DELAYED_RESULT_10S' })

    expect(screen.getByText(/Сейчас активен:/)).toHaveTextContent('DELAYED_RESULT_10S')
    expect(document.querySelector('.stat-grid')).toHaveTextContent('DELAYED_RESULT_10S')
    expect(document.querySelector('.stat-grid')).toHaveTextContent('7')
    expect(radio('DELAYED_RESULT_10S').checked).toBe(true)
    expect(screen.getByRole('button', { name: 'Изменить пресет' })).toBeDisabled()
    expect(screen.queryByRole('alertdialog')).not.toBeInTheDocument()
  })

  it('двойной клик по подтверждению отправляет ровно один PUT', async () => {
    let resolvePut: (response: Response) => void = () => {}
    const calls = stubFetch(
      scenarioHandler({
        onPut: () =>
          new Promise<Response>((resolve) => {
            resolvePut = resolve
          }),
      }),
    )
    renderConsole('/')

    await screen.findByText('Принято заданий (уникальных businessTaskId)')
    fireEvent.click(radio('EXECUTION_FAILURE'))
    fireEvent.click(screen.getByRole('button', { name: 'Изменить пресет' }))
    const confirm = screen.getByRole('button', { name: 'Подтвердить смену пресета' })
    fireEvent.click(confirm)
    fireEvent.click(confirm)

    expect(putCalls(calls)).toHaveLength(1)
    expect(screen.getByText(/Применение пресета…/)).toBeInTheDocument()

    resolvePut(jsonResponse(stateBody({ activeScenario: 'EXECUTION_FAILURE' })))
    expect(await screen.findByText(/Активное значение обновлено из ответа эмулятора/)).toBeInTheDocument()
    expect(putCalls(calls)).toHaveLength(1)
  })

  it('во время отправки подтверждение и отмена заблокированы', async () => {
    let resolvePut: (response: Response) => void = () => {}
    stubFetch(
      scenarioHandler({
        onPut: () =>
          new Promise<Response>((resolve) => {
            resolvePut = resolve
          }),
      }),
    )
    renderConsole('/')

    await screen.findByText('Принято заданий (уникальных businessTaskId)')
    fireEvent.click(radio('MANUAL_RESULT_DELIVERY'))
    fireEvent.click(screen.getByRole('button', { name: 'Изменить пресет' }))
    fireEvent.click(screen.getByRole('button', { name: 'Подтвердить смену пресета' }))

    expect(screen.getByRole('button', { name: 'Подтвердить смену пресета' })).toBeDisabled()
    expect(screen.getByRole('button', { name: 'Отмена' })).toBeDisabled()
    expect(radio('MANUAL_RESULT_DELIVERY')).toBeDisabled()

    resolvePut(jsonResponse(stateBody({ activeScenario: 'MANUAL_RESULT_DELIVERY' })))
    expect(await screen.findByText(/Активное значение обновлено из ответа эмулятора/)).toBeInTheDocument()
  })

  it('ошибка управляющего API показывает код и HTTP, активный пресет не меняется, повтор успешен', async () => {
    let attempts = 0
    const calls = stubFetch(
      scenarioHandler({
        state: stateBody({ activeScenario: 'NORMAL' }),
        onPut: async () => {
          attempts += 1
          if (attempts === 1) {
            return apiErrorResponse(
              500,
              'SCENARIO_CHANGE_FAILED',
              'Не удалось сохранить пресет',
              '/management/api/scenario',
            )
          }
          return jsonResponse(stateBody({ activeScenario: 'PERMANENT_CONTENT_REJECTION' }))
        },
      }),
    )
    renderConsole('/')

    await screen.findByText('Принято заданий (уникальных businessTaskId)')
    fireEvent.click(radio('PERMANENT_CONTENT_REJECTION'))
    fireEvent.click(screen.getByRole('button', { name: 'Изменить пресет' }))
    fireEvent.click(screen.getByRole('button', { name: 'Подтвердить смену пресета' }))

    const alert = await screen.findByRole('alert')
    expect(alert).toHaveTextContent('SCENARIO_CHANGE_FAILED')
    expect(alert).toHaveTextContent('HTTP 500')
    expect(alert).not.toHaveTextContent('at ')

    expect(screen.getByText(/Сейчас активен:/)).toHaveTextContent('NORMAL')
    expect(document.querySelector('.stat-grid')).toHaveTextContent('NORMAL')
    expect(screen.getByRole('alertdialog')).toBeInTheDocument()

    fireEvent.click(screen.getByRole('button', { name: 'Подтвердить смену пресета' }))

    expect(await screen.findByText(/Активное значение обновлено из ответа эмулятора/)).toBeInTheDocument()
    expect(putCalls(calls)).toHaveLength(2)
    expect(screen.getByText(/Сейчас активен:/)).toHaveTextContent('PERMANENT_CONTENT_REJECTION')
  })

  it('сетевой сбой отправки показывает честную ошибку и не меняет активный пресет', async () => {
    stubFetch(
      scenarioHandler({
        state: stateBody({ activeScenario: 'NORMAL' }),
        onPut: async () => {
          throw new TypeError('fetch failed')
        },
      }),
    )
    renderConsole('/')

    await screen.findByText('Принято заданий (уникальных businessTaskId)')
    fireEvent.click(radio('LOST_RESPONSE_AFTER_EXECUTION'))
    fireEvent.click(screen.getByRole('button', { name: 'Изменить пресет' }))
    fireEvent.click(screen.getByRole('button', { name: 'Подтвердить смену пресета' }))

    const alert = await screen.findByRole('alert')
    expect(alert).toHaveTextContent('Сетевой сбой')
    expect(alert).toHaveTextContent('не подменены пустым журналом')
    expect(screen.getByText(/Сейчас активен:/)).toHaveTextContent('NORMAL')
  })

  it('нельзя выбрать одновременно два пресета: радиокнопка переключает единственный выбор', async () => {
    let putAttempts = 0
    const calls = stubFetch(
      scenarioHandler({
        state: stateBody({ activeScenario: 'NORMAL' }),
        onPut: async () => {
          putAttempts += 1
          return jsonResponse(stateBody())
        },
      }),
    )
    renderConsole('/')

    await screen.findByText('Принято заданий (уникальных businessTaskId)')
    expect(radio('NORMAL').checked).toBe(true)

    fireEvent.click(radio('EXECUTION_FAILURE'))
    expect(radio('EXECUTION_FAILURE').checked).toBe(true)
    expect(radio('NORMAL').checked).toBe(false)
    expect(screen.getAllByRole('radio').filter((item) => (item as HTMLInputElement).checked)).toHaveLength(1)

    fireEvent.click(radio('EXECUTION_FAILURE'))
    expect(radio('EXECUTION_FAILURE').checked).toBe(true)
    expect(putAttempts).toBe(0)
    expect(putCalls(calls)).toHaveLength(0)
  })

  it('все запросы страницы идут только под /management/api/', async () => {
    const calls = stubFetch(scenarioHandler())
    renderConsole('/')

    await screen.findByText('Принято заданий (уникальных businessTaskId)')
    expect(requestedUrls(calls).every((url) => url.startsWith('/management/api/'))).toBe(true)
  })
})
