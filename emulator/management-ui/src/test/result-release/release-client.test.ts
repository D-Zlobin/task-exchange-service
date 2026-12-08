import { afterEach, describe, expect, it, vi } from 'vitest'
import {
  MANAGEMENT_API_PREFIX,
  ManagementApiError,
  ManagementNetworkError,
  managementApi,
} from '../../api/client'

function jsonResponse(body: unknown, status = 200): Response {
  return new Response(JSON.stringify(body), {
    status,
    headers: { 'Content-Type': 'application/json' },
  })
}

function stubFetch(impl: (input: RequestInfo | URL, init?: RequestInit) => Promise<Response>) {
  const fetchMock = vi.fn(impl)
  vi.stubGlobal('fetch', fetchMock)
  return fetchMock
}

const ID_FIRST = '10000000-0000-4000-8000-000000000001'
const ID_SECOND = '10000000-0000-4000-8000-000000000002'

describe('клиент ручной доставки результатов (WP-03-08)', () => {
  afterEach(() => {
    vi.restoreAllMocks()
    vi.unstubAllGlobals()
  })

  it('releaseResults отправляет POST с Idempotency-Key и упорядоченным телом resultIds', async () => {
    const fetchMock = stubFetch(async () =>
      jsonResponse({
        deliveries: [
          { resultId: ID_SECOND, deliveredAt: '2026-12-08T10:20:02Z' },
          { resultId: ID_FIRST, deliveredAt: '2026-12-08T10:20:01Z' },
        ],
      }),
    )

    const response = await managementApi.releaseResults([ID_SECOND, ID_FIRST], 'release-key-1')

    expect(response.deliveries.map((delivery) => delivery.resultId)).toEqual([ID_SECOND, ID_FIRST])
    expect(String(fetchMock.mock.calls[0][0])).toBe(`${MANAGEMENT_API_PREFIX}/results/release`)
    const init = fetchMock.mock.calls[0][1] as RequestInit
    expect(init.method).toBe('POST')
    expect(init.credentials).toBe('same-origin')
    expect(init.headers).toMatchObject({
      'Content-Type': 'application/json',
      'Idempotency-Key': 'release-key-1',
    })
    expect(JSON.parse(String(init.body))).toEqual({ resultIds: [ID_SECOND, ID_FIRST] })
  })

  it('releaseResults пробрасывает сигнал отмены в fetch', async () => {
    const fetchMock = stubFetch(async () => jsonResponse({ deliveries: [] }))
    const controller = new AbortController()

    await managementApi.releaseResults([ID_FIRST], 'release-key-1', { signal: controller.signal })

    expect((fetchMock.mock.calls[0][1] as RequestInit).signal).toBe(controller.signal)
  })

  it('не оставляет префикс управляющего API при ручной доставке', async () => {
    const fetchMock = stubFetch(async () => jsonResponse({ deliveries: [] }))

    await managementApi.releaseResults([ID_FIRST], 'release-key-1')

    const url = String(fetchMock.mock.calls[0][0])
    expect(url.startsWith(`${MANAGEMENT_API_PREFIX}/`)).toBe(true)
    expect(url.startsWith('/api/')).toBe(false)
  })

  it('целое отклонение команды (422) превращается в ManagementApiError с кодом', async () => {
    stubFetch(async () =>
      jsonResponse(
        {
          timestamp: '2026-12-08T00:00:00Z',
          status: 422,
          code: 'RESULTS_NOT_DELIVERABLE',
          message: 'Хотя бы один resultId неизвестен или не подлежит доставке',
          path: '/management/api/results/release',
        },
        422,
      ),
    )

    const error = await managementApi
      .releaseResults([ID_FIRST], 'release-key-1')
      .catch((caught: unknown) => caught)

    expect(error).toBeInstanceOf(ManagementApiError)
    const apiError = error as ManagementApiError
    expect(apiError.status).toBe(422)
    expect(apiError.code).toBe('RESULTS_NOT_DELIVERABLE')
    expect(apiError.message).toContain('не подлежит доставке')
  })

  it('AbortError отмены пробрасывается как есть, а не оборачивается в ManagementNetworkError', async () => {
    const abortError = new DOMException('The operation was aborted', 'AbortError')
    stubFetch(async () => {
      throw abortError
    })

    const error = await managementApi
      .releaseResults([ID_FIRST], 'release-key-1')
      .catch((caught: unknown) => caught)

    expect(error).toBe(abortError)
    expect(error).not.toBeInstanceOf(ManagementNetworkError)
  })
})
