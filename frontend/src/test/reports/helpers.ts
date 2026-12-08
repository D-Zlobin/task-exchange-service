import { vi } from 'vitest'
import { jsonResponse } from '../fetch-mock'
import type { FetchRoute } from '../auth-helpers'

export const INITIATOR = { login: 'initiator', displayName: 'Демо Инициатор', role: 'INITIATOR' as const }
export const OPERATOR = { login: 'operator', displayName: 'Демо Оператор', role: 'OPERATOR' as const }
export const MANAGER = { login: 'manager', displayName: 'Демо Руководитель', role: 'MANAGER' as const }

export const TASK_ID_1 = '11111111-2222-4333-8444-555555555551'
export const TASK_ID_2 = '11111111-2222-4333-8444-555555555552'

export function executionReportItem(overrides: Record<string, unknown> = {}) {
  return {
    businessTaskId: TASK_ID_1,
    title: 'Месячная выгрузка',
    initiatorLogin: 'initiator',
    occurredAt: '2026-12-08T09:30:00Z',
    succeededAt: '2026-12-08T09:31:05Z',
    manualClosePreceded: false,
    manualClosedAt: null,
    manualCloseReason: null,
    ...overrides,
  }
}

export function executionReportPage(overrides: Record<string, unknown> = {}) {
  return {
    content: [executionReportItem()],
    page: 0,
    size: 20,
    totalElements: 1,
    totalPages: 1,
    ...overrides,
  }
}

export function reportServerError(message = 'Внутренняя ошибка сервера') {
  return jsonResponse(
    {
      timestamp: '2026-12-08T10:00:00Z',
      status: 500,
      code: 'INTERNAL_ERROR',
      message,
      path: '/api/reports/executions',
    },
    500,
  )
}

export function csvServerError(message = 'Внутренняя ошибка сервера') {
  return jsonResponse(
    {
      timestamp: '2026-12-08T10:00:00Z',
      status: 500,
      code: 'INTERNAL_ERROR',
      message,
      path: '/api/reports/executions.csv',
    },
    500,
  )
}

/** Успешный CSV-ответ: Blob с текстом и заголовок Content-Disposition. */
export function csvSuccessResponse(
  csv = 'businessTaskId,title\n111,Месячная выгрузка\n',
  disposition: string | null = 'attachment; filename="executions-2026-12-08.csv"',
): Response {
  return {
    ok: true,
    status: 200,
    statusText: 'OK',
    blob: async () => new Blob([csv], { type: 'text/csv' }),
    headers: new Headers(disposition ? { 'Content-Disposition': disposition } : {}),
    json: async () => {
      throw new Error('CSV-ответ не является JSON')
    },
  } as unknown as Response
}

function getJsonReport(url: string, init?: RequestInit): boolean {
  return (init?.method ?? 'GET') === 'GET' && url.startsWith('/api/reports/executions?')
}

function getCsvReport(url: string, init?: RequestInit): boolean {
  return (init?.method ?? 'GET') === 'GET' && url.startsWith('/api/reports/executions.csv?')
}

/** GET /api/reports/executions (JSON) со свободным обработчиком ответа. */
export function reportRoute(
  respond: (url: string, init?: RequestInit) => Response | Promise<Response> = () =>
    jsonResponse(executionReportPage()),
): FetchRoute {
  return { match: getJsonReport, respond }
}

/** GET /api/reports/executions.csv со свободным обработчиком ответа. */
export function csvRoute(
  respond: (url: string, init?: RequestInit) => Response | Promise<Response> = () =>
    csvSuccessResponse(),
): FetchRoute {
  return { match: getCsvReport, respond }
}

/** GET-запросы JSON-отчёта. */
export function reportRequestUrls(fetchMock: ReturnType<typeof vi.fn>): string[] {
  return fetchMock.mock.calls
    .map((call) => String(call[0]))
    .filter((url) => url.startsWith('/api/reports/executions?'))
}

/** GET-запросы CSV-выгрузки. */
export function csvRequestUrls(fetchMock: ReturnType<typeof vi.fn>): string[] {
  return fetchMock.mock.calls
    .map((call) => String(call[0]))
    .filter((url) => url.startsWith('/api/reports/executions.csv?'))
}

export function searchParamOf(url: string, name: string): string | null {
  return new URL(url, 'http://localhost').searchParams.get(name)
}

export interface AnchorClick {
  download: string
  href: string | null
}

/**
 * Перехват скачивания: object-ссылки URL и клик по anchor. jsdom не
 * реализует createObjectURL, поэтому они подставляются; возвращает шпионы и
 * список перехваченных кликов с именем файла.
 */
export function stubBlobDownload() {
  const clicks: AnchorClick[] = []
  const createObjectURL = vi.fn(() => 'blob:mock-url')
  const revokeObjectURL = vi.fn()
  Object.defineProperty(URL, 'createObjectURL', { value: createObjectURL, configurable: true, writable: true })
  Object.defineProperty(URL, 'revokeObjectURL', { value: revokeObjectURL, configurable: true, writable: true })
  const clickSpy = vi
    .spyOn(HTMLAnchorElement.prototype, 'click')
    .mockImplementation(function (this: HTMLAnchorElement) {
      clicks.push({ download: this.download, href: this.getAttribute('href') })
    })
  return { clicks, createObjectURL, revokeObjectURL, clickSpy }
}

/** Снятие перехвата скачивания после теста. */
export function restoreBlobDownload() {
  delete (URL as unknown as Record<string, unknown>).createObjectURL
  delete (URL as unknown as Record<string, unknown>).revokeObjectURL
}