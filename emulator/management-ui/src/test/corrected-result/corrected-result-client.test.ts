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

const TASK_ID = '11111111-2222-3333-4444-555555555555'

const CREATED_VIEW = {
  resultId: '10000000-0000-4000-8000-0000000000c1',
  businessTaskId: TASK_ID,
  outcome: 'SUCCESS',
  source: 'CORRECTED',
  occurredAt: '2026-12-08T09:00:00Z',
  sequence: 42,
}

describe('клиент создания исправленного результата (WP-04-13)', () => {
  afterEach(() => {
    vi.restoreAllMocks()
    vi.unstubAllGlobals()
  })

  it('createCorrectedResult отправляет POST с Idempotency-Key и телом успешного результата', async () => {
    const fetchMock = stubFetch(async () => jsonResponse(CREATED_VIEW, 201))

    const response = await managementApi.createCorrectedResult(
      TASK_ID,
      { outcome: 'SUCCESS', payload: { status: 'ok' }, occurredAt: '2026-12-08T09:00:00Z' },
      'create-key-1',
    )

    expect(response).toEqual(CREATED_VIEW)
    expect(String(fetchMock.mock.calls[0][0])).toBe(
      `${MANAGEMENT_API_PREFIX}/tasks/${TASK_ID}/results`,
    )
    const init = fetchMock.mock.calls[0][1] as RequestInit
    expect(init.method).toBe('POST')
    expect(init.credentials).toBe('same-origin')
    expect(init.headers).toMatchObject({
      'Content-Type': 'application/json',
      'Idempotency-Key': 'create-key-1',
    })
    expect(JSON.parse(String(init.body))).toEqual({
      outcome: 'SUCCESS',
      payload: { status: 'ok' },
      occurredAt: '2026-12-08T09:00:00Z',
    })
  })

  it('тело результата с ошибкой исполнения содержит errorMessage без payload', async () => {
    const fetchMock = stubFetch(async () =>
      jsonResponse({ ...CREATED_VIEW, outcome: 'FAILURE' }, 201),
    )

    await managementApi.createCorrectedResult(
      TASK_ID,
      { outcome: 'FAILURE', errorMessage: 'Исполнение отклонено внешней системой', occurredAt: '2026-12-08T08:00:00Z' },
      'create-key-2',
    )

    expect(JSON.parse(String((fetchMock.mock.calls[0][1] as RequestInit).body))).toEqual({
      outcome: 'FAILURE',
      errorMessage: 'Исполнение отклонено внешней системой',
      occurredAt: '2026-12-08T08:00:00Z',
    })
  })

  it('не выходит за префикс управляющего API при создании результата', async () => {
    const fetchMock = stubFetch(async () => jsonResponse(CREATED_VIEW, 201))

    await managementApi.createCorrectedResult(
      TASK_ID,
      { outcome: 'SUCCESS', payload: {}, occurredAt: '2026-12-08T09:00:00Z' },
      'create-key-1',
    )

    const url = String(fetchMock.mock.calls[0][0])
    expect(url.startsWith(`${MANAGEMENT_API_PREFIX}/`)).toBe(true)
    expect(url.startsWith('/api/')).toBe(false)
  })

  it('пробрасывает сигнал отмены в fetch', async () => {
    const fetchMock = stubFetch(async () => jsonResponse(CREATED_VIEW, 201))
    const controller = new AbortController()

    await managementApi.createCorrectedResult(
      TASK_ID,
      { outcome: 'SUCCESS', payload: {}, occurredAt: '2026-12-08T09:00:00Z' },
      'create-key-1',
      { signal: controller.signal },
    )

    expect((fetchMock.mock.calls[0][1] as RequestInit).signal).toBe(controller.signal)
  })

  it('409 о незавершённом исполнении превращается в ManagementApiError с кодом', async () => {
    stubFetch(async () =>
      jsonResponse(
        {
          timestamp: '2026-12-09T00:00:00Z',
          status: 409,
          code: 'CONFLICT',
          message:
            'Бизнес-исполнение задания ещё не завершено: исправленный результат допускается только после завершённого успешного или неуспешного исполнения',
          path: `/management/api/tasks/${TASK_ID}/results`,
        },
        409,
      ),
    )

    const error = await managementApi
      .createCorrectedResult(
        TASK_ID,
        { outcome: 'SUCCESS', payload: {}, occurredAt: '2026-12-08T09:00:00Z' },
        'create-key-1',
      )
      .catch((caught: unknown) => caught)

    expect(error).toBeInstanceOf(ManagementApiError)
    const apiError = error as ManagementApiError
    expect(apiError.status).toBe(409)
    expect(apiError.code).toBe('CONFLICT')
    expect(apiError.message).toContain('ещё не завершено')
  })

  it('400 с fieldErrors сохраняет ошибки полей', async () => {
    stubFetch(async () =>
      jsonResponse(
        {
          timestamp: '2026-12-09T00:00:00Z',
          status: 400,
          code: 'VALIDATION_ERROR',
          message: 'Поля запроса не прошли проверку',
          path: `/management/api/tasks/${TASK_ID}/results`,
          fieldErrors: [{ field: 'payload', message: 'payload обязателен для успешного результата' }],
        },
        400,
      ),
    )

    const error = await managementApi
      .createCorrectedResult(
        TASK_ID,
        { outcome: 'SUCCESS', payload: {}, occurredAt: '2026-12-08T09:00:00Z' },
        'create-key-1',
      )
      .catch((caught: unknown) => caught)

    expect(error).toBeInstanceOf(ManagementApiError)
    expect((error as ManagementApiError).fieldErrors).toEqual([
      { field: 'payload', message: 'payload обязателен для успешного результата' },
    ])
  })

  it('AbortError отмены пробрасывается как есть, а не оборачивается в ManagementNetworkError', async () => {
    const abortError = new DOMException('The operation was aborted', 'AbortError')
    stubFetch(async () => {
      throw abortError
    })

    const error = await managementApi
      .createCorrectedResult(
        TASK_ID,
        { outcome: 'SUCCESS', payload: {}, occurredAt: '2026-12-08T09:00:00Z' },
        'create-key-1',
      )
      .catch((caught: unknown) => caught)

    expect(error).toBe(abortError)
    expect(error).not.toBeInstanceOf(ManagementNetworkError)
  })
})
