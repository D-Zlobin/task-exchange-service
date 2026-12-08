import { afterEach, describe, expect, it, vi } from 'vitest'
import { MANAGEMENT_API_PREFIX, managementApi } from '../../api/client'

function jsonResponse(body: unknown, status = 200): Response {
  return new Response(JSON.stringify(body), {
    status,
    headers: { 'Content-Type': 'application/json' },
  })
}

describe('клиент смены глобального пресета (WP-03-06)', () => {
  afterEach(() => {
    vi.restoreAllMocks()
    vi.unstubAllGlobals()
  })

  it('setScenario отправляет PUT /management/api/scenario с телом { scenario }', async () => {
    const fetchMock = vi.fn(async (_input: RequestInfo | URL, _init?: RequestInit): Promise<Response> =>
      jsonResponse({
        activeScenario: 'UNAVAILABLE',
        tasksReceived: 3,
        operationsReceived: 5,
        executionsCompleted: 2,
        resultsPendingDelivery: 1,
      }),
    )
    vi.stubGlobal('fetch', fetchMock)

    const state = await managementApi.setScenario('UNAVAILABLE')

    expect(state.activeScenario).toBe('UNAVAILABLE')
    expect(state.tasksReceived).toBe(3)
    expect(String(fetchMock.mock.calls[0][0])).toBe(`${MANAGEMENT_API_PREFIX}/scenario`)
    const init = fetchMock.mock.calls[0][1] as RequestInit
    expect(init.method).toBe('PUT')
    expect(init.credentials).toBe('same-origin')
    expect(init.headers).toMatchObject({ 'Content-Type': 'application/json' })
    expect(JSON.parse(String(init.body))).toEqual({ scenario: 'UNAVAILABLE' })
  })

  it('setScenario принимает каждый из восьми пресетов контракта', async () => {
    const fetchMock = vi.fn(async (_input: RequestInfo | URL, _init?: RequestInit): Promise<Response> =>
      jsonResponse({
        activeScenario: 'NORMAL',
        tasksReceived: 0,
        operationsReceived: 0,
        executionsCompleted: 0,
        resultsPendingDelivery: 0,
      }),
    )
    vi.stubGlobal('fetch', fetchMock)

    const presets = [
      'NORMAL',
      'UNAVAILABLE',
      'THREE_TEMPORARY_FAILURES',
      'LOST_RESPONSE_AFTER_EXECUTION',
      'PERMANENT_CONTENT_REJECTION',
      'EXECUTION_FAILURE',
      'DELAYED_RESULT_10S',
      'MANUAL_RESULT_DELIVERY',
    ] as const

    for (const preset of presets) {
      await managementApi.setScenario(preset)
      const init = fetchMock.mock.calls.at(-1)?.[1] as RequestInit
      expect(JSON.parse(String(init.body))).toEqual({ scenario: preset })
    }
    expect(fetchMock.mock.calls).toHaveLength(presets.length)
  })

  it('setScenario не уходит за пределы управляющего префикса', async () => {
    const fetchMock = vi.fn(async (_input: RequestInfo | URL, _init?: RequestInit): Promise<Response> =>
      jsonResponse({
        activeScenario: 'NORMAL',
        tasksReceived: 0,
        operationsReceived: 0,
        executionsCompleted: 0,
        resultsPendingDelivery: 0,
      }),
    )
    vi.stubGlobal('fetch', fetchMock)

    await managementApi.setScenario('EXECUTION_FAILURE')

    const url = String(fetchMock.mock.calls[0][0])
    expect(url.startsWith(`${MANAGEMENT_API_PREFIX}/`)).toBe(true)
    expect(url.startsWith('/api/')).toBe(false)
  })
})
