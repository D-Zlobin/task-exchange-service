import { fireEvent, screen } from '@testing-library/react'
import { afterEach, describe, expect, it, vi } from 'vitest'
import {
  apiErrorResponse,
  consoleDataHandler,
  currentLocation,
  jsonResponse,
  renderConsole,
  requestedUrls,
  stateBody,
  stubFetch,
} from '../console-harness'

describe('сводная панель владельца (WP-02-11)', () => {
  afterEach(() => {
    vi.restoreAllMocks()
  })

  it('показывает честные счётчики и активный пресет из GET /management/api/state', async () => {
    const calls = stubFetch(
      consoleDataHandler({
        state: {
          activeScenario: 'THREE_TEMPORARY_FAILURES',
          tasksReceived: 4,
          operationsReceived: 9,
          executionsCompleted: 3,
          resultsPendingDelivery: 2,
        },
      }),
    )
    renderConsole('/')

    expect(await screen.findByText('Принято заданий (уникальных businessTaskId)')).toBeInTheDocument()
    const grid = document.querySelector('.stat-grid')
    expect(grid).toHaveTextContent('4')
    expect(grid).toHaveTextContent('9')
    expect(grid).toHaveTextContent('3')
    expect(grid).toHaveTextContent('2')
    expect(grid).toHaveTextContent('THREE_TEMPORARY_FAILURES')
    expect(requestedUrls(calls).filter((url) => url.startsWith('/management/api/state'))).toHaveLength(1)
  })

  it('нулевые счётчики показываются как 0, а не как заглушка или прочерк', async () => {
    stubFetch(consoleDataHandler({ state: stateBody({ tasksReceived: 0, operationsReceived: 0, executionsCompleted: 0, resultsPendingDelivery: 0 }) }))
    renderConsole('/')

    expect(await screen.findByText('Принято заданий (уникальных businessTaskId)')).toBeInTheDocument()
    const grid = document.querySelector('.stat-grid')
    expect(grid).toHaveTextContent('0')
    expect(grid).not.toHaveTextContent('—')
  })

  it('пока сводка читается, показывается индикатор загрузки', async () => {
    stubFetch(async (url) => {
      if (url === '/management/api/me') {
        return jsonResponse({ login: 'owner' })
      }
      return new Promise<Response>(() => {})
    })
    renderConsole('/')

    expect(await screen.findByText(/Загрузка сводки эмулятора/)).toBeInTheDocument()
  })

  it('сбой чтения показывает ошибку с повтором; повторный запрос обновляет счётчики', async () => {
    let attempts = 0
    const calls = stubFetch(async (url) => {
      if (url === '/management/api/me') {
        return jsonResponse({ login: 'owner' })
      }
      attempts += 1
      if (attempts === 1) {
        return Promise.reject(new TypeError('fetch failed'))
      }
      return jsonResponse(stateBody({ tasksReceived: 8 }))
    })
    renderConsole('/')

    const alert = await screen.findByRole('alert')
    expect(alert).toHaveTextContent('Сетевой сбой')
    expect(document.querySelector('.stat-grid')).toBeNull()

    fireEvent.click(screen.getByRole('button', { name: 'Повторить' }))

    expect(await screen.findByText('Принято заданий (уникальных businessTaskId)')).toBeInTheDocument()
    expect(document.querySelector('.stat-grid')).toHaveTextContent('8')
    expect(requestedUrls(calls).filter((url) => url.startsWith('/management/api/state'))).toHaveLength(2)
  })

  it('ошибка управляющего API показывает стабильный код без stack trace', async () => {
    stubFetch(async (url) => {
      if (url === '/management/api/me') {
        return jsonResponse({ login: 'owner' })
      }
      return apiErrorResponse(503, 'SCENARIO_UNAVAILABLE', 'Эмулятор временно недоступен', url)
    })
    renderConsole('/')

    const alert = await screen.findByRole('alert')
    expect(alert).toHaveTextContent('SCENARIO_UNAVAILABLE')
    expect(alert).toHaveTextContent('HTTP 503')
    expect(alert).not.toHaveTextContent('at ')
  })

  it('поздний ответ после unmount не вызывает обновления состояния и ошибок консоли', async () => {
    let resolveState: (response: Response) => void = () => {}
    stubFetch(async (url) => {
      if (url === '/management/api/me') {
        return jsonResponse({ login: 'owner' })
      }
      if (url.startsWith('/management/api/state')) {
        return new Promise<Response>((resolve) => {
          resolveState = resolve
        })
      }
      return apiErrorResponse(404, 'NOT_FOUND', url, url)
    })
    const consoleError = vi.spyOn(console, 'error').mockImplementation(() => {})
    try {
      const { unmount } = renderConsole('/')

      expect(await screen.findByText(/Загрузка сводки эмулятора/)).toBeInTheDocument()
      unmount()
      resolveState(jsonResponse(stateBody()))
      await Promise.resolve()

      expect(consoleError).not.toHaveBeenCalled()
    } finally {
      consoleError.mockRestore()
    }
  })

  it('на сводке доступен выбор глобального пресета из восьми фиксированных значений; других редактирующих действий нет', async () => {
    stubFetch(consoleDataHandler({ state: stateBody({ activeScenario: 'NORMAL' }) }))
    renderConsole('/')

    await screen.findByText('Принято заданий (уникальных businessTaskId)')
    const radios = screen.getAllByRole('radio')
    expect(radios).toHaveLength(8)
    expect(radios.map((item) => (item as HTMLInputElement).value)).toEqual([
      'NORMAL',
      'UNAVAILABLE',
      'THREE_TEMPORARY_FAILURES',
      'LOST_RESPONSE_AFTER_EXECUTION',
      'PERMANENT_CONTENT_REJECTION',
      'EXECUTION_FAILURE',
      'DELAYED_RESULT_10S',
      'MANUAL_RESULT_DELIVERY',
    ])
    expect(screen.getByRole('button', { name: 'Изменить пресет' })).toBeDisabled()
    expect(screen.queryByRole('form')).not.toBeInTheDocument()
    for (const button of screen.getAllByRole('button')) {
      expect(button.textContent).not.toMatch(/создать|достав/i)
    }
  })

  it('запросы сводки идут только под /management/api/', async () => {
    const calls = stubFetch(consoleDataHandler())
    renderConsole('/')

    await screen.findByText('Принято заданий (уникальных businessTaskId)')
    expect(currentLocation()).toBe('/')
    expect(requestedUrls(calls).every((url) => url.startsWith('/management/api/'))).toBe(true)
  })
})
