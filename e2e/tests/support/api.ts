import { expect, request, type APIRequestContext, type APIResponse } from '@playwright/test'

/**
 * API-helpers независимого регрессионного набора WP-02-12.
 * Только fetch-контексты @playwright/test + Node: реальные логины с сохранением
 * серверной cookie (SECREATE_SESSION / EMULATOR_OWNER_SESSION), безопасный JSON-
 * обмен с проверкой формата ошибок. Ожидания — из docs/spec/06-acceptance-tests.md
 * (П02/П03/П15) и OpenAPI-контрактов docs/contracts/.
 */

export const BACKEND_URL = process.env.E2E_BACKEND_URL ?? 'http://127.0.0.1:8080'
export const EMULATOR_URL = process.env.E2E_EMULATOR_URL ?? 'http://127.0.0.1:8081'
export const SERVICE_TOKEN =
  process.env.E2E_EMULATOR_SERVICE_TOKEN ?? 'secreate-local-service-token'

export const MAIN_SESSION_COOKIE = 'SECREATE_SESSION'
export const OWNER_SESSION_COOKIE = 'EMULATOR_OWNER_SESSION'

export type MainRole = 'initiator' | 'operator' | 'manager'

export const MAIN_CREDENTIALS: Record<MainRole, { login: string; password: string }> = {
  initiator: { login: 'initiator', password: 'initiator-password' },
  operator: { login: 'operator', password: 'operator-password' },
  manager: { login: 'manager', password: 'manager-password' },
}

/** Демонстрационный владелец консоли эмулятора (отдельный контур). */
export const OWNER_CREDENTIALS = { login: 'owner', password: 'owner-password' }

// ---------------------------------------------------------------------------
// Контрактные представления (docs/contracts/main-api.openapi.yaml,
// emulator-api.openapi.yaml)
// ---------------------------------------------------------------------------

export interface ErrorResponse {
  timestamp: string
  status: number
  code: string
  message: string
  path: string
  fieldErrors?: Array<{ field: string; message: string; code?: string }>
}

export interface UserInfo {
  login: string
  displayName: string | null
  role: 'INITIATOR' | 'OPERATOR' | 'MANAGER'
}

export interface TaskDetails {
  businessTaskId: string
  title: string
  description: string
  createdAt: string
  initiatorLogin: string
  correctedFromTaskId: string | null
  userStatus: 'SENDING' | 'DONE' | 'ACTION_REQUIRED' | 'CLOSED_BY_OPERATOR'
  acceptance: { confirmed: boolean; confirmedAt: string | null }
  requiredAction: { type: 'NONE' | 'CORRECTED_COPY_REQUIRED'; message: string | null }
  actualResult: {
    outcome: 'NOT_CONFIRMED' | 'SUCCESS' | 'FAILURE'
    payload: Record<string, unknown> | null
    userMessage: string | null
  }
  manualClose: { closedBy: string; closedAt: string; reason: string } | null
}

export interface PageMeta {
  page: number
  size: number
  totalElements: number
  totalPages: number
}

export interface TaskListItem {
  businessTaskId: string
  title: string
  createdAt: string
  initiatorLogin: string
  userStatus: string
  correctedFromTaskId: string | null
}

export interface HistoryEntry {
  at: string
  type: string
  author: string
  message?: string
  reason?: string | null
  businessTaskId?: string | null
  operationId?: string | null
  resultId?: string | null
}

export interface OwnerView {
  login: string
}

export interface EmulatorStateView {
  activeScenario: string
  tasksReceived: number
  operationsReceived: number
  executionsCompleted: number
  resultsPendingDelivery: number
}

export interface ExternalTaskSummary {
  businessTaskId: string
  title: string
  createdAt: string
  status: string
  operationsTotal: number
  executionsTotal: number
}

export interface ExternalTaskDetail extends ExternalTaskSummary {
  description: string
  execution: { executionId: number; outcome: string; occurredAt: string } | null
}

export interface ExternalOperationEntry {
  operationId: string
  businessTaskId: string
  receivedAt: string
  correlationId: string | null
  outcome: 'ACCEPTED' | 'TEMPORARY_ERROR' | 'PERMANENT_REJECTION'
  rejectionReason: string | null
}

export interface ExecutionEntry {
  executionId: number
  businessTaskId: string
  outcome: 'SUCCESS' | 'FAILURE'
  occurredAt: string
}

export interface SubmitExternalTaskResponse {
  businessTaskId: string
  operationId: string
  status: 'ACCEPTED'
}

// ---------------------------------------------------------------------------
// Безопасный JSON-обмен
// ---------------------------------------------------------------------------

export interface JsonResult {
  status: number
  /** Распарсенное тело; null, если тело пустое. */
  body: unknown
  /** Сырое тело ответа (для диагностики). */
  raw: string
  response: APIResponse
}

function describeBody(raw: string): string {
  return raw.length > 500 ? `${raw.slice(0, 500)}…(${raw.length} байт)` : raw
}

/** Парсит тело ответа как JSON; падает с диагностикой, если это невозможно. */
export async function readJson(response: APIResponse): Promise<JsonResult> {
  const raw = await response.text()
  if (raw === '') {
    return { status: response.status(), body: null, raw, response }
  }
  const contentType = response.headers()['content-type'] ?? ''
  if (!contentType.includes('application/json')) {
    throw new Error(
      `Ожидался application/json, получен "${contentType}" (HTTP ${response.status()}): ` +
        describeBody(raw),
    )
  }
  try {
    return { status: response.status(), body: JSON.parse(raw), raw, response }
  } catch {
    throw new Error(
      `Тело ответа не является JSON (HTTP ${response.status()}): ${describeBody(raw)}`,
    )
  }
}

/** GET с ожиданием успешного JSON (2xx). */
export async function getJson<T>(ctx: APIRequestContext, path: string): Promise<T> {
  const result = await readJson(await ctx.get(path, { headers: { Accept: 'application/json' } }))
  expect(result.status, `GET ${path} → ${result.status}`).toBeLessThan(300)
  return result.body as T
}

type SendOptions = {
  data?: unknown
  headers?: Record<string, string>
}

/** Отправка JSON-запроса; статус не проверяется — используйте expectApiError/getJson. */
export async function sendJson(
  ctx: APIRequestContext,
  method: 'GET' | 'POST' | 'PUT' | 'PATCH' | 'DELETE',
  path: string,
  options: SendOptions = {},
): Promise<JsonResult> {
  const response = await ctx.fetch(path, {
    method,
    headers: {
      Accept: 'application/json',
      ...(options.data !== undefined ? { 'Content-Type': 'application/json' } : {}),
      ...options.headers,
    },
    data: options.data !== undefined ? JSON.stringify(options.data) : undefined,
  })
  return readJson(response)
}

/**
 * Проверяет отказ по контракту ErrorResponse: статус, машинный код, обязательные
 * поля и отсутствие stack trace / внутренних деталей.
 */
export function expectApiError(
  result: JsonResult,
  status: number,
  code?: string,
): ErrorResponse {
  expect(result.status, `HTTP-статус (тело: ${describeBody(result.raw)})`).toBe(status)
  expect(result.body, 'тело ошибки').toBeTruthy()
  const error = result.body as ErrorResponse
  expect(typeof error, 'тип тела').toBe('object')
  expect(error.status, 'поле status').toBe(status)
  expect(typeof error.code, 'поле code').toBe('string')
  if (code !== undefined) {
    expect(error.code, 'машинный код ошибки').toBe(code)
  }
  expect(typeof error.message, 'поле message').toBe('string')
  expect(typeof error.path, 'поле path').toBe('string')
  expect(typeof error.timestamp, 'поле timestamp').toBe('string')
  expect(result.raw, 'тело без stack trace').not.toMatch(/stackTrace|"trace"|Exception/)
  return error
}

// ---------------------------------------------------------------------------
// Контексты и реальные логины
// ---------------------------------------------------------------------------

/** Анонимный контекст основного backend или эмулятора. */
export async function newApiContext(baseURL: string): Promise<APIRequestContext> {
  return request.newContext({ baseURL })
}

/** Значение cookie из заголовка Set-Cookie ответа входа. */
export function sessionTokenFrom(setCookie: string | undefined, cookieName: string): string {
  expect(setCookie, `Set-Cookie ${cookieName} установлен`).toBeTruthy()
  const match = setCookie!.match(new RegExp(`${cookieName}=([^;]+)`))
  expect(match, `cookie ${cookieName} в Set-Cookie`).toBeTruthy()
  return match![1]
}

/** Выполняет реальный логин и возвращает контекст с серверной сессией и её токеном. */
export async function loginMainContext(
  role: MainRole,
  baseURL: string = BACKEND_URL,
): Promise<{ ctx: APIRequestContext; login: string; token: string }> {
  const credentials = MAIN_CREDENTIALS[role]
  const anon = await newApiContext(baseURL)
  const response = await anon.post('/api/auth/login', {
    headers: { 'Content-Type': 'application/json', Accept: 'application/json' },
    data: JSON.stringify(credentials),
  })
  const result = await readJson(response)
  expect(result.status, `логин ${credentials.login} → ${result.status}`).toBe(200)
  const token = sessionTokenFrom(response.headers()['set-cookie'], MAIN_SESSION_COOKIE)
  const ctx = await request.newContext({
    baseURL,
    extraHTTPHeaders: { Cookie: `${MAIN_SESSION_COOKIE}=${token}` },
  })
  await anon.dispose()
  return { ctx, login: credentials.login, token }
}

/** Контекст владельца с реальной сессией консоли эмулятора. */
export async function loginOwnerContext(
  baseURL: string = EMULATOR_URL,
): Promise<APIRequestContext> {
  const anon = await newApiContext(baseURL)
  const response = await anon.post('/management/api/auth/login', {
    headers: { 'Content-Type': 'application/json', Accept: 'application/json' },
    data: JSON.stringify(OWNER_CREDENTIALS),
  })
  const result = await readJson(response)
  expect(result.status, `логин владельца → ${result.status}`).toBe(200)
  const token = sessionTokenFrom(response.headers()['set-cookie'], OWNER_SESSION_COOKIE)
  const ctx = await request.newContext({
    baseURL,
    extraHTTPHeaders: { Cookie: `${OWNER_SESSION_COOKIE}=${token}` },
  })
  await anon.dispose()
  return ctx
}

/** Контекст внешнего контура с сервисным токеном. */
export async function serviceContext(baseURL: string = EMULATOR_URL): Promise<APIRequestContext> {
  return request.newContext({
    baseURL,
    extraHTTPHeaders: {
      'X-Service-Token': SERVICE_TOKEN,
      Accept: 'application/json',
    },
  })
}

export async function disposeAll(contexts: Array<APIRequestContext | undefined>): Promise<void> {
  for (const ctx of contexts) {
    if (ctx) await ctx.dispose()
  }
}

/**
 * Выполняет действие в одноразовом контексте с заданными заголовками
 * (повторная серверная сессия или сервисный токен); контекст гарантированно
 * закрывается — используется для параллельных запросов без общего состояния.
 */
export async function withExtraHeaders<T>(
  baseURL: string,
  headers: Record<string, string>,
  invoke: (ctx: APIRequestContext) => Promise<T>,
): Promise<T> {
  const ctx = await request.newContext({ baseURL, extraHTTPHeaders: headers })
  try {
    return await invoke(ctx)
  } finally {
    await ctx.dispose()
  }
}
