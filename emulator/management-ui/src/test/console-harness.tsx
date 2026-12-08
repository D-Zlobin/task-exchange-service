import { render, screen } from '@testing-library/react'
import { MemoryRouter, useLocation } from 'react-router-dom'
import { vi } from 'vitest'
import { AppRoutes } from '../App'
import { AuthProvider } from '../features/auth/OwnerAuthContext'

export function jsonResponse(body: unknown, status = 200): Response {
  return new Response(JSON.stringify(body), {
    status,
    headers: { 'Content-Type': 'application/json' },
  })
}

export function apiErrorResponse(
  status: number,
  code: string,
  message: string,
  path: string,
): Response {
  return jsonResponse(
    { timestamp: '2026-12-08T00:00:00Z', status, code, message, path },
    status,
  )
}

export interface RecordedCall {
  url: string
  init?: RequestInit
}

export function stubFetch(handler: (url: string, init?: RequestInit) => Promise<Response>): RecordedCall[] {
  const calls: RecordedCall[] = []
  const fetchMock = vi.fn((input: RequestInfo | URL, init?: RequestInit) => {
    calls.push({ url: String(input), init })
    return handler(String(input), init)
  })
  vi.stubGlobal('fetch', fetchMock)
  return calls
}

export function requestedUrls(calls: RecordedCall[]): string[] {
  return calls.map((call) => call.url)
}

function LocationProbe() {
  const location = useLocation()
  return <span data-testid="location">{location.pathname + location.search}</span>
}

export function renderConsole(initialPath: string) {
  return render(
    <MemoryRouter initialEntries={[initialPath]}>
      <LocationProbe />
      <AuthProvider>
        <AppRoutes />
      </AuthProvider>
    </MemoryRouter>,
  )
}

export function currentLocation(): string {
  return screen.getByTestId('location').textContent ?? ''
}

// ---------------------------------------------------------------------------
// Фикстуры данных управляющего API (docs/contracts/emulator-api.openapi.yaml).
// ---------------------------------------------------------------------------

export const TASK_ID_A = '11111111-2222-3333-4444-555555555555'
export const TASK_ID_B = 'aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee'
export const OPERATION_ID_1 = '00000001-1111-4111-8111-111111111111'
export const OPERATION_ID_2 = '00000002-2222-4222-8222-222222222222'
export const OPERATION_ID_3 = '00000003-3333-4333-8333-333333333333'

export function stateBody(overrides: Record<string, unknown> = {}) {
  return {
    activeScenario: 'NORMAL',
    tasksReceived: 3,
    operationsReceived: 5,
    executionsCompleted: 2,
    resultsPendingDelivery: 1,
    ...overrides,
  }
}

export function taskSummary(businessTaskId: string, overrides: Record<string, unknown> = {}) {
  return {
    businessTaskId,
    title: `Задание ${businessTaskId.slice(0, 8)}`,
    createdAt: '2026-12-08T10:15:30Z',
    status: 'ACCEPTED',
    operationsTotal: 1,
    executionsTotal: 0,
    ...overrides,
  }
}

export function taskDetail(businessTaskId: string, overrides: Record<string, unknown> = {}) {
  return {
    businessTaskId,
    title: `Задание ${businessTaskId.slice(0, 8)}`,
    description: 'Описание внешнего задания',
    createdAt: '2026-12-08T10:15:30Z',
    status: 'EXECUTION_SUCCEEDED',
    operationsTotal: 2,
    executionsTotal: 1,
    execution: {
      executionId: 7,
      outcome: 'SUCCESS',
      occurredAt: '2026-12-08T10:16:00Z',
    },
    ...overrides,
  }
}

export function operationEntry(operationId: string, businessTaskId: string, overrides: Record<string, unknown> = {}) {
  return {
    operationId,
    businessTaskId,
    receivedAt: '2026-12-08T10:15:30Z',
    correlationId: null,
    outcome: 'ACCEPTED',
    rejectionReason: null,
    ...overrides,
  }
}

export function executionEntry(executionId: number, businessTaskId: string, overrides: Record<string, unknown> = {}) {
  return {
    executionId,
    businessTaskId,
    outcome: 'SUCCESS',
    occurredAt: '2026-12-08T10:16:00Z',
    ...overrides,
  }
}

export function resultEntry(sequence: number, resultId: string, overrides: Record<string, unknown> = {}) {
  return {
    sequence,
    resultId,
    businessTaskId: TASK_ID_A,
    operationId: OPERATION_ID_1,
    outcome: 'SUCCESS',
    source: 'EXECUTION',
    occurredAt: '2026-12-08T10:16:00Z',
    delivery: { status: 'PENDING', attempts: 0, lastAttemptAt: null, deliveredAt: null },
    ...overrides,
  }
}

export function auditEntry(auditId: number, overrides: Record<string, unknown> = {}) {
  return {
    auditId,
    occurredAt: '2026-12-08T10:16:00Z',
    actor: 'owner',
    actorKind: 'USER',
    action: 'SCENARIO_CHANGED',
    scenario: 'NORMAL',
    resultIds: null,
    ...overrides,
  }
}

export interface PageMeta {
  page?: number
  size?: number
  totalElements?: number
  totalPages?: number
}

export function pageOf(content: unknown[], meta: PageMeta = {}) {
  const size = meta.size ?? 10
  const totalElements = meta.totalElements ?? content.length
  const totalPages = meta.totalPages ?? (content.length === 0 ? 0 : 1)
  return { content, page: meta.page ?? 0, size, totalElements, totalPages }
}

interface ConsoleData {
  me?: unknown
  state?: unknown
  tasks?: unknown
  taskDetail?: unknown
  operations?: unknown
  executions?: unknown
  results?: unknown
  audit?: unknown
}

/**
 * Диспетчер fetch-мока по путям управляющего API: /me → владелец,
 * реализованные read endpoint'ы → переданные тела, остальное → 404.
 * Все пути строго внутри /management/api/.
 */
export function consoleDataHandler(data: ConsoleData = {}) {
  const echoPageMeta = (url: string, body: unknown) => {
    const requested = new URL(url, 'http://console.test')
    const page = requested.searchParams.get('page')
    const size = requested.searchParams.get('size')
    const record = body as Record<string, unknown>
    if (page !== null && Number.isInteger(Number(page))) {
      record.page = Number(page)
    }
    if (size !== null && Number.isInteger(Number(size))) {
      record.size = Number(size)
    }
    return record
  }
  return async (url: string): Promise<Response> => {
    if (url === '/management/api/me') {
      return jsonResponse(data.me ?? { login: 'owner' })
    }
    if (url.startsWith('/management/api/state')) {
      return jsonResponse(data.state ?? stateBody())
    }
    if (url.startsWith('/management/api/tasks/')) {
      if (data.taskDetail === null) {
        return apiErrorResponse(404, 'EXTERNAL_TASK_NOT_FOUND', 'Внешнее задание не найдено', url)
      }
      return jsonResponse(data.taskDetail ?? taskDetail(TASK_ID_A))
    }
    if (url.startsWith('/management/api/tasks')) {
      return jsonResponse(echoPageMeta(url, data.tasks ?? pageOf([], { size: 10 })))
    }
    if (url.startsWith('/management/api/operations')) {
      return jsonResponse(echoPageMeta(url, data.operations ?? pageOf([], { size: 10 })))
    }
    if (url.startsWith('/management/api/executions')) {
      return jsonResponse(echoPageMeta(url, data.executions ?? pageOf([], { size: 10 })))
    }
    if (url.startsWith('/management/api/results')) {
      return jsonResponse(echoPageMeta(url, data.results ?? pageOf([], { size: 10 })))
    }
    if (url.startsWith('/management/api/audit')) {
      return jsonResponse(echoPageMeta(url, data.audit ?? pageOf([], { size: 10 })))
    }
    return apiErrorResponse(404, 'NOT_FOUND', `Неизвестный путь консоли: ${url}`, url)
  }
}
