import { randomUUID } from 'node:crypto'
import { expect, request, type APIRequestContext } from '@playwright/test'
import {
  BACKEND_URL,
  SERVICE_TOKEN,
  getJson,
  readJson,
  sendJson,
  type JsonResult,
} from '../../support/api'
import { queryCount, queryScalar } from '../../support/db'

/**
 * Package-helpers независимого API-набора WP-04-15 (П02, П09 и полная матрица
 * запрещённых действий): типизированные обёртки над реальными endpoint
 * callback, реестра входящих ошибок, отчётов и консоли владельца, а также
 * структурированные SQL-проверки обеих PostgreSQL. SQL используется только
 * для независимой верификации (SELECT): бизнес-состояние меняется исключительно
 * через реальные API. Все значения в запросах — литералы, собранные из
 * уникальных UUID прогона вызывающим кодом.
 */

function sqlLiteral(value: string): string {
  return `'${value.replaceAll("'", "''")}'`
}

// ---------------------------------------------------------------------------
// Контрактные представления (docs/contracts/main-api.openapi.yaml,
// emulator-api.openapi.yaml)
// ---------------------------------------------------------------------------

export type InboundErrorClass =
  | 'MALFORMED_PAYLOAD'
  | 'UNKNOWN_BUSINESS_TASK'
  | 'TEMPORARILY_UNPROCESSABLE'
  | 'UNAUTHENTICATED'

export type InboundErrorStatus = 'OPEN' | 'RESOLVED'

export type InboundErrorHistoryAction =
  | 'RECEIVED'
  | 'REPROCESS_ATTEMPTED'
  | 'REPROCESS_SUCCEEDED'
  | 'RESOLVED'

export interface InboundErrorListItem {
  id: string
  receivedAt: string
  status: InboundErrorStatus
  errorClass: InboundErrorClass
  businessTaskId: string | null
  operationId: string | null
  resultId: string | null
  message: string
  reprocessable: boolean
}

export interface ProcessingHistoryEntry {
  at: string
  actor: string
  action: InboundErrorHistoryAction
  message?: string | null
  reason?: string | null
}

export interface InboundErrorDetails extends InboundErrorListItem {
  sanitizedPayload: Record<string, unknown> | null
  diagnostics: string
  linkedBusinessTaskId: string | null
  processingHistory: ProcessingHistoryEntry[]
}

export interface Paged<T> {
  page: number
  size: number
  totalElements: number
  totalPages: number
  content: T[]
}

export interface DashboardView {
  totalTasks: number
  pendingTasks: number
  actionRequiredTasks: number
  manuallyClosedTasks: number
  succeededTasks: number
  executionErrorTasks: number
}

export interface AuditEntry {
  auditId: number
  occurredAt: string
  actor: string
  actorKind: 'USER' | 'SYSTEM'
  action: 'SCENARIO_CHANGED' | 'CORRECTED_RESULT_CREATED' | 'RESULTS_RELEASED'
  scenario: string | null
  resultIds?: string[]
}

// ---------------------------------------------------------------------------
// Технический callback эмулятора (POST /api/integration/results)
// ---------------------------------------------------------------------------

/** Валидное сообщение IntegrationResultMessage; поля можно переопределить. */
export function callbackMessage(overrides: Record<string, unknown> = {}): Record<string, unknown> {
  return {
    resultId: randomUUID(),
    businessTaskId: randomUUID(),
    source: 'EXECUTION',
    operationId: randomUUID(),
    outcome: 'SUCCESS',
    payload: { processed: true },
    occurredAt: new Date().toISOString(),
    sequence: 1,
    correlationId: randomUUID(),
    ...overrides,
  }
}

/**
 * Отправка сырого тела callback с заданным сервисным токеном (null — без
 * заголовка). Отдельный одноразовый контекст: на путь callback не должна
 * попадать никакая браузерная сессия.
 */
export async function postRawCallback(
  rawBody: string,
  token: string | null = SERVICE_TOKEN,
): Promise<JsonResult> {
  const headers: Record<string, string> = {
    Accept: 'application/json',
    'Content-Type': 'application/json',
  }
  if (token !== null) headers['X-Service-Token'] = token
  const ctx = await request.newContext({ baseURL: BACKEND_URL, extraHTTPHeaders: headers })
  try {
    return await readJson(await ctx.post('/api/integration/results', { data: rawBody }))
  } finally {
    await ctx.dispose()
  }
}

/** Отправка структурированного сообщения callback; сериализация — JSON.stringify. */
export async function postCallback(
  message: Record<string, unknown>,
  token: string | null = SERVICE_TOKEN,
): Promise<JsonResult> {
  return postRawCallback(JSON.stringify(message), token)
}

// ---------------------------------------------------------------------------
// Реестр входящих ошибок (оператор/руководитель)
// ---------------------------------------------------------------------------

export interface InboundErrorFilter {
  status?: InboundErrorStatus
  errorClass?: InboundErrorClass
  businessTaskId?: string
  query?: string
  size?: number
  sort?: string
}

function filterQuery(filter: InboundErrorFilter): string {
  const params = new URLSearchParams()
  if (filter.status) params.set('status', filter.status)
  if (filter.errorClass) params.set('errorClass', filter.errorClass)
  if (filter.businessTaskId) params.set('businessTaskId', filter.businessTaskId)
  if (filter.query) params.set('query', filter.query)
  params.set('size', String(filter.size ?? 100))
  if (filter.sort) params.set('sort', filter.sort)
  return params.toString()
}

/** Страница общего реестра входящих ошибок с фильтрами контракта. */
export async function listInboundErrors(
  ctx: APIRequestContext,
  filter: InboundErrorFilter = {},
): Promise<Paged<InboundErrorListItem>> {
  return getJson<Paged<InboundErrorListItem>>(ctx, `/api/operator/inbound-errors?${filterQuery(filter)}`)
}

/** Карточка входящей ошибки с ожиданием 200. */
export async function getInboundError(
  ctx: APIRequestContext,
  publicId: string,
): Promise<InboundErrorDetails> {
  return getJson<InboundErrorDetails>(ctx, `/api/operator/inbound-errors/${publicId}`)
}

/**
 * Единственная запись реестра по businessTaskId и классу; падает, если записей
 * не ровно одна. businessTaskId/resultId уникальны на прогон, поэтому запись
 * однозначно принадлежит текущему сценарию.
 */
export async function findInboundError(
  ctx: APIRequestContext,
  businessTaskId: string,
  errorClass: InboundErrorClass,
): Promise<InboundErrorListItem> {
  const page = await listInboundErrors(ctx, { businessTaskId, errorClass })
  expect(
    page.totalElements,
    `реестр: ровно одна запись ${errorClass} для ${businessTaskId}`,
  ).toBe(1)
  return page.content[0]
}

/** Reprocess сохранённого сообщения; статус не проверяется. */
export async function reprocessInboundError(
  ctx: APIRequestContext,
  publicId: string,
  idempotencyKey: string,
): Promise<JsonResult> {
  return sendJson(ctx, 'POST', `/api/operator/inbound-errors/${publicId}/reprocess`, {
    headers: { 'Idempotency-Key': idempotencyKey },
  })
}

/** Ручное разрешение с причиной (reason === undefined — запрос без тела). */
export async function resolveInboundError(
  ctx: APIRequestContext,
  publicId: string,
  idempotencyKey: string,
  reason?: string,
): Promise<JsonResult> {
  return sendJson(ctx, 'POST', `/api/operator/inbound-errors/${publicId}/resolve`, {
    data: reason === undefined ? undefined : { reason },
    headers: { 'Idempotency-Key': idempotencyKey },
  })
}

// ---------------------------------------------------------------------------
// Независимые SQL-проверки основной БД (только SELECT)
// ---------------------------------------------------------------------------

export interface InboundErrorRow {
  status: InboundErrorStatus
  errorClass: InboundErrorClass
  authPassed: boolean
  businessTaskId: string | null
  resultId: string | null
  linkedBusinessTaskId: string | null
  resolvedByLogin: string | null
  resolvedAtEpoch: number | null
  resolveReason: string | null
  resolveReasonNorm: string | null
  sanitizedPayloadText: string
  diagnostic: string
}

/**
 * Разделитель полей SQL-выборки: управляющий символ US (0x1F). jsonb::text
 * экранирует управляющие символы, поэтому в очищенном payload он не встречается.
 */
const FIELD_SEPARATOR = '\u001f'

/** Строка реестра по публичному идентификатору; null, если записи нет. */
export async function getInboundErrorRow(publicId: string): Promise<InboundErrorRow | null> {
  const raw = await queryScalar(
    'main-db',
    `SELECT e.status || chr(31) || e.error_class || chr(31) || e.auth_passed || chr(31)
            || COALESCE(e.business_task_id::text, '') || chr(31)
            || COALESCE(e.result_id::text, '') || chr(31)
            || COALESCE(e.linked_business_task_id::text, '') || chr(31)
            || COALESCE(u.login, '') || chr(31)
            || COALESCE(extract(epoch from e.resolved_at)::text, '') || chr(31)
            || COALESCE(e.resolve_reason, '') || chr(31)
            || COALESCE(e.resolve_reason_norm, '') || chr(31)
            || e.sanitized_payload::text || chr(31)
            || e.diagnostic
     FROM inbound_errors e LEFT JOIN users u ON u.id = e.resolved_by
     WHERE e.public_id = ${sqlLiteral(publicId)}`,
  )
  if (raw === null) return null
  const [
    status,
    errorClass,
    authPassed,
    businessTaskId,
    resultId,
    linkedBusinessTaskId,
    resolvedByLogin,
    resolvedAt,
    resolveReason,
    resolveReasonNorm,
    sanitizedPayloadText,
    ...diagnosticParts
  ] = raw.split(FIELD_SEPARATOR)
  return {
    status: status as InboundErrorStatus,
    errorClass: errorClass as InboundErrorClass,
    authPassed: authPassed === 't' || authPassed === 'true',
    businessTaskId: businessTaskId === '' ? null : businessTaskId,
    resultId: resultId === '' ? null : resultId,
    linkedBusinessTaskId: linkedBusinessTaskId === '' ? null : linkedBusinessTaskId,
    resolvedByLogin: resolvedByLogin === '' ? null : resolvedByLogin,
    resolvedAtEpoch: resolvedAt === '' ? null : Number(resolvedAt),
    resolveReason: resolveReason === '' ? null : resolveReason,
    resolveReasonNorm: resolveReasonNorm === '' ? null : resolveReasonNorm,
    sanitizedPayloadText,
    diagnostic: diagnosticParts.join(FIELD_SEPARATOR),
  }
}

/** Публичный id записи, чей очищенный payload содержит уникальный маркер прогона. */
export async function findInboundErrorIdByPayloadMarker(marker: string): Promise<string | null> {
  return queryScalar(
    'main-db',
    `SELECT public_id FROM inbound_errors
     WHERE sanitized_payload::text LIKE '%' || ${sqlLiteral(marker)} || '%'
     ORDER BY id DESC LIMIT 1`,
  )
}

/** Число попыток обработки ошибки (по исходу, если задан). */
export async function countInboundAttempts(publicId: string, outcome?: 'SUCCESS' | 'FAILED'): Promise<number> {
  return queryCount(
    'main-db',
    `inbound_error_attempts a JOIN inbound_errors e ON e.id = a.inbound_error_id
     WHERE e.public_id = ${sqlLiteral(publicId)}${outcome ? ` AND a.outcome = '${outcome}'` : ''}`,
  )
}

/** Число ключей идемпотентности действий над ошибкой (reprocess/resolve). */
export async function countInboundActionKeys(publicId: string): Promise<number> {
  return queryCount(
    'main-db',
    `action_keys k JOIN inbound_errors e ON e.id = k.subject_error_id
     WHERE e.public_id = ${sqlLiteral(publicId)}`,
  )
}

/** Число получений конкретного resultId основным приложением (любое задание). */
export async function countReceivedResultsByResultId(resultId: string): Promise<number> {
  return queryCount('main-db', `received_results WHERE result_id = ${sqlLiteral(resultId)}`)
}

/** Число событий истории задания RESULT_RECEIVED для конкретного resultId сообщения. */
export async function countResultReceivedHistory(businessTaskId: string, resultId: string): Promise<number> {
  return queryCount(
    'main-db',
    `task_history h JOIN received_results rr ON rr.id = h.received_result_id
     WHERE h.business_task_id = ${sqlLiteral(businessTaskId)}
     AND h.event_type = 'RESULT_RECEIVED' AND rr.result_id = ${sqlLiteral(resultId)}`,
  )
}

/** Актуальный указатель задания ссылается на получение с заданным resultId. */
export async function isActualResult(businessTaskId: string, resultId: string): Promise<boolean> {
  const scalar = await queryScalar(
    'main-db',
    `SELECT count(*) FROM tasks t JOIN received_results rr ON rr.id = t.latest_received_result_id
     WHERE t.business_task_id = ${sqlLiteral(businessTaskId)} AND rr.result_id = ${sqlLiteral(resultId)}`,
  )
  return scalar === '1'
}

// ---------------------------------------------------------------------------
// Консоль владельца: внешний аудит
// ---------------------------------------------------------------------------

/** Страница внешнего аудита (консоль владельца). */
export async function listOwnerAudit(
  owner: APIRequestContext,
  filter: { action?: AuditEntry['action']; size?: number } = {},
): Promise<Paged<AuditEntry>> {
  const params = new URLSearchParams()
  if (filter.action) params.set('action', filter.action)
  params.set('size', String(filter.size ?? 100))
  return getJson<Paged<AuditEntry>>(owner, `/management/api/audit?${params.toString()}`)
}

/** Активный пресет эмулятора из его независимой БД. */
export async function getActivePresetFromDb(): Promise<string> {
  const scalar = await queryScalar('emulator-db', 'SELECT active_preset FROM scenario_state WHERE id = 1')
  if (scalar === null) throw new Error('Активный пресет эмулятора не найден')
  return scalar
}
