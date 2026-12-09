import { randomUUID } from 'node:crypto'
import { expect, type APIRequestContext } from '@playwright/test'
import { getJson, sendJson, type JsonResult, type TaskDetails } from '../../support/api'
import { psql, queryScalar } from '../../support/db'

/**
 * Helpers пакета WP-04-16 (интеграционная приёмка исправленных результатов,
 * отчётов и внешнего аудита — оставшиеся части П05, П08, П10, П11 и П12).
 * Только реальные HTTP-вызовы основного backend и консоли владельца плюс
 * независимые проверки чтения из PostgreSQL проектного Compose; общие
 * helpers (support/api, support/db, support/delivery) не изменяются.
 * Все SQL-значения — литералы, собранные из уникальных UUID прогона.
 */

function sqlLiteral(value: string): string {
  return `'${value.replaceAll("'", "''")}'`
}

// ---------------------------------------------------------------------------
// Контрактные представления отчёта фактического успеха
// (docs/contracts/main-api.openapi.yaml, ExecutionReportItem)
// ---------------------------------------------------------------------------

export interface ExecutionReportItem {
  businessTaskId: string
  title: string
  initiatorLogin: string
  occurredAt: string
  succeededAt: string
  manualClosePreceded: boolean
  manualClosedAt: string | null
  manualCloseReason: string | null
}

export interface ExecutionReportPage {
  page: number
  size: number
  totalElements: number
  totalPages: number
  content: ExecutionReportItem[]
}

export interface ReportParams {
  scope?: 'mine' | 'all'
  initiator?: string
  from?: string
  to?: string
}

function reportQuery(params: ReportParams, extra: Record<string, string> = {}): string {
  const search = new URLSearchParams()
  if (params.scope !== undefined) search.set('scope', params.scope)
  if (params.initiator !== undefined) search.set('initiator', params.initiator)
  if (params.from !== undefined) search.set('from', params.from)
  if (params.to !== undefined) search.set('to', params.to)
  for (const [key, value] of Object.entries(extra)) search.set(key, value)
  const query = search.toString()
  return query === '' ? '' : `?${query}`
}

/** Одна страница JSON-отчёта фактического успеха с заданными фильтрами. */
export async function getExecutionsReportPage(
  ctx: APIRequestContext,
  params: ReportParams,
  page: number,
): Promise<ExecutionReportPage> {
  return getJson<ExecutionReportPage>(
    ctx,
    `/api/reports/executions${reportQuery(params, { page: String(page), size: '100' })}`,
  )
}

/**
 * Все строки отчёта с указанным businessTaskId по всем страницам фильтра.
 * Возвращает массив, чтобы отличать «отсутствует», «ровно одна строка» и
 * недопустимые дубли одного задания в отчёте.
 */
export async function findReportItems(
  ctx: APIRequestContext,
  businessTaskId: string,
  params: ReportParams,
): Promise<ExecutionReportItem[]> {
  const matches: ExecutionReportItem[] = []
  let page = 0
  for (;;) {
    const current = await getExecutionsReportPage(ctx, params, page)
    for (const item of current.content) {
      if (item.businessTaskId === businessTaskId) matches.push(item)
    }
    page += 1
    if (page >= current.totalPages) return matches
  }
}

/** Все идентификаторы заданий JSON-отчёта по фильтру (все страницы, порядок выдачи). */
export async function listReportTaskIds(
  ctx: APIRequestContext,
  params: ReportParams,
): Promise<string[]> {
  const ids: string[] = []
  let page = 0
  for (;;) {
    const current = await getExecutionsReportPage(ctx, params, page)
    for (const item of current.content) ids.push(item.businessTaskId)
    page += 1
    if (page >= current.totalPages) return ids
  }
}

/** CSV-выгрузка отчёта теми же фильтрами; возвращает сырое тело text/csv. */
export async function getExecutionsReportCsv(
  ctx: APIRequestContext,
  params: ReportParams,
): Promise<string> {
  const response = await ctx.get(`/api/reports/executions.csv${reportQuery(params)}`, {
    headers: { Accept: 'text/csv' },
  })
  expect(response.status(), `CSV отчёта → ${response.status()}`).toBe(200)
  const contentType = response.headers()['content-type'] ?? ''
  expect(contentType, 'content-type CSV-выгрузки').toContain('text/csv')
  return response.text()
}

/**
 * Идентификаторы заданий из CSV-выгрузки: первая колонка строк данных
 * (UUID не содержит запятых и кавычек, поэтому разбор первой колонки
 * устойчив к экранированию остальных полей по RFC 4180).
 */
export function csvTaskIds(csv: string): string[] {
  const lines = csv.split('\r\n').filter((line) => line.length > 0)
  expect(lines.length, 'CSV содержит заголовок').toBeGreaterThan(0)
  return lines.slice(1).map((line) => line.split(',', 1)[0])
}

// ---------------------------------------------------------------------------
// Контрактные представления консоли владельца (emulator-api.openapi.yaml)
// ---------------------------------------------------------------------------

export interface CreatedResultView {
  resultId: string
  businessTaskId: string
  outcome: 'SUCCESS' | 'FAILURE'
  source: 'CORRECTED'
  occurredAt: string
  sequence: number
}

export interface CreateCorrectedResultBody {
  outcome: 'SUCCESS' | 'FAILURE'
  payload?: Record<string, unknown>
  errorMessage?: string
  occurredAt: string
}

export interface ReleaseResultsResponse {
  deliveries: Array<{ resultId: string; deliveredAt: string }>
}

export type AuditAction =
  | 'SCENARIO_CHANGED'
  | 'CORRECTED_RESULT_CREATED'
  | 'RESULTS_RELEASED'
  | 'RESULT_DELIVERED'

export interface AuditEntry {
  auditId: number
  occurredAt: string
  actor: string
  actorKind: 'USER' | 'SYSTEM'
  action: AuditAction
  scenario: string | null
  resultIds?: string[] | null
}

interface AuditPage {
  page: number
  size: number
  totalElements: number
  totalPages: number
  content: AuditEntry[]
}

/** Создаёт исправленный результат владельцем; ожидает 201 (и для повтора ключа). */
export async function createCorrectedResult(
  owner: APIRequestContext,
  businessTaskId: string,
  body: CreateCorrectedResultBody,
  idempotencyKey: string = randomUUID(),
): Promise<{ view: CreatedResultView; raw: JsonResult }> {
  const raw = await sendJson(owner, 'POST', `/management/api/tasks/${businessTaskId}/results`, {
    data: body,
    headers: { 'Idempotency-Key': idempotencyKey },
  })
  expect(
    raw.status,
    `создание исправленного результата для ${businessTaskId} → ${raw.status} (${raw.raw})`,
  ).toBe(201)
  return { view: raw.body as CreatedResultView, raw }
}

/** Команда ручной доставки упорядоченного списка resultId; ожидает 200. */
export async function releaseResults(
  owner: APIRequestContext,
  resultIds: string[],
  idempotencyKey: string = randomUUID(),
): Promise<ReleaseResultsResponse> {
  const raw = await sendJson(owner, 'POST', '/management/api/results/release', {
    data: { resultIds },
    headers: { 'Idempotency-Key': idempotencyKey },
  })
  expect(
    raw.status,
    `release результатов [${resultIds.join(', ')}] → ${raw.status} (${raw.raw})`,
  ).toBe(200)
  return raw.body as ReleaseResultsResponse
}

export interface AuditQuery {
  /** Фильтр по типу действия (параметр action контракта). */
  action?: AuditAction
  /**
   * Нижняя граница времени записи (ISO): чтение идёт от новых записей к
   * старым и останавливается на первой записи старше границы, поэтому
   * сохранённые тома прошлых прогонов не замедляют проверку.
   */
  since: string
}

/** Внешний аудит консоли владельца: свежие записи в пределах окна `since`. */
export async function listOwnerAudit(
  owner: APIRequestContext,
  query: AuditQuery,
): Promise<AuditEntry[]> {
  return listAuditPages((page) => {
    const search = new URLSearchParams({ page: String(page), size: '100', sort: 'auditId,desc' })
    if (query.action !== undefined) search.set('action', query.action)
    return `/management/api/audit?${search.toString()}`
  }, owner, epochSeconds(query.since))
}

/** Тот же внешний аудит глазами оператора: read-only прокси основного backend. */
export async function listOperatorExternalAudit(
  operator: APIRequestContext,
  query: AuditQuery,
): Promise<AuditEntry[]> {
  return listAuditPages((page) => {
    const search = new URLSearchParams({ page: String(page), size: '100', sort: 'auditId,desc' })
    if (query.action !== undefined) search.set('action', query.action)
    return `/api/external-service/audit?${search.toString()}`
  }, operator, epochSeconds(query.since))
}

/**
 * Читает страницы аудита от новых записей к старым и возвращает записи не
 * старше sinceEpoch в хронологическом порядке (по возрастанию auditId).
 */
async function listAuditPages(
  pathForPage: (page: number) => string,
  ctx: APIRequestContext,
  sinceEpoch: number,
): Promise<AuditEntry[]> {
  const entries: AuditEntry[] = []
  let page = 0
  let reachedBoundary = false
  while (!reachedBoundary) {
    const current = await getJson<AuditPage>(ctx, pathForPage(page))
    for (const entry of current.content) {
      if (epochSeconds(entry.occurredAt) < sinceEpoch) {
        reachedBoundary = true
        break
      }
      entries.push(entry)
    }
    page += 1
    if (page >= current.totalPages) break
  }
  return entries.sort((a, b) => a.auditId - b.auditId)
}

/** Записи аудита, ссылающиеся на указанный resultId. */
export function auditEntriesForResult(entries: AuditEntry[], resultId: string): AuditEntry[] {
  return entries.filter((entry) => (entry.resultIds ?? []).includes(resultId))
}

// ---------------------------------------------------------------------------
// Действия инициатора и оператора основного приложения
// ---------------------------------------------------------------------------

/** Исправленная копия задания инициатором (correctedFromTaskId); ожидает 201. */
export async function createCorrectedCopy(
  initiator: APIRequestContext,
  correctedFromTaskId: string,
  title: string,
  description: string,
): Promise<TaskDetails> {
  const raw = await sendJson(initiator, 'POST', '/api/tasks', {
    data: { title, description, draftId: randomUUID(), correctedFromTaskId },
    headers: { 'Idempotency-Key': randomUUID() },
  })
  expect(
    raw.status,
    `создание исправленной копии от ${correctedFromTaskId} → ${raw.status} (${raw.raw})`,
  ).toBe(201)
  return raw.body as TaskDetails
}

/** Ручное закрытие оператором без проверки статуса (для позитивных и 409-проверок). */
export async function manualCloseRaw(
  operator: APIRequestContext,
  businessTaskId: string,
  reason: string,
  idempotencyKey: string = randomUUID(),
): Promise<JsonResult> {
  return sendJson(operator, 'POST', `/api/operator/tasks/${businessTaskId}/manual-close`, {
    data: { reason },
    headers: { 'Idempotency-Key': idempotencyKey },
  })
}

/** Ручной retry оператора без проверки статуса (для позитивных и 409-проверок). */
export async function retryRaw(
  operator: APIRequestContext,
  businessTaskId: string,
  idempotencyKey: string = randomUUID(),
): Promise<JsonResult> {
  return sendJson(operator, 'POST', `/api/operator/tasks/${businessTaskId}/retry`, {
    headers: { 'Idempotency-Key': idempotencyKey },
  })
}

// ---------------------------------------------------------------------------
// Независимые проверки чтения из PostgreSQL основной БД
// ---------------------------------------------------------------------------

/** Число израсходованных ключей действия оператора по точному ключу и заданию. */
export async function countActionKeys(
  action: 'RETRY' | 'MANUAL_CLOSE',
  businessTaskId: string,
  idempotencyKey: string,
): Promise<number> {
  const scalar = await queryScalar(
    'main-db',
    `SELECT count(*) FROM action_keys
     WHERE action = ${sqlLiteral(action)}
       AND subject_task_id = ${sqlLiteral(businessTaskId)}
       AND idempotency_key = ${sqlLiteral(idempotencyKey)}`,
  )
  if (scalar === null) throw new Error('count(*) по action_keys вернул пустой результат')
  return Number(scalar)
}

/** Актуальный результат задания по указателю tasks.latest_received_result_id. */
export async function getActualResultPointer(
  businessTaskId: string,
): Promise<{ resultId: string; outcome: 'SUCCESS' | 'FAILURE' } | null> {
  const scalar = await queryScalar(
    'main-db',
    `SELECT rr.result_id || '|' || rr.outcome
     FROM tasks t JOIN received_results rr ON rr.id = t.latest_received_result_id
     WHERE t.business_task_id = ${sqlLiteral(businessTaskId)}`,
  )
  if (scalar === null) return null
  const [resultId, outcome] = scalar.split('|')
  return { resultId, outcome: outcome as 'SUCCESS' | 'FAILURE' }
}

/** Число получений результатов задания основным приложением (оба канала, дубли включены). */
export async function countReceivedResults(businessTaskId: string): Promise<number> {
  const scalar = await queryScalar(
    'main-db',
    `SELECT count(*) FROM received_results WHERE business_task_id = ${sqlLiteral(businessTaskId)}`,
  )
  if (scalar === null) throw new Error('count(*) по received_results вернул пустой результат')
  return Number(scalar)
}

export async function countReceivedResultsByChannel(
  businessTaskId: string,
  channel: 'CALLBACK' | 'RECONCILIATION',
): Promise<number> {
  const scalar = await queryScalar(
    'main-db',
    `SELECT count(*) FROM received_results
     WHERE business_task_id = ${sqlLiteral(businessTaskId)} AND source = ${sqlLiteral(channel)}`,
  )
  if (scalar === null) throw new Error('count(*) по received_results вернул пустой результат')
  return Number(scalar)
}

export interface ResultReceiptSnapshot {
  totalReceipts: number
  callbackIds: string[]
  reconciliationIds: string[]
  callbackHistoryEvents: number
  resultHistoryEvents: number
}

export async function getResultReceiptSnapshot(businessTaskId: string): Promise<ResultReceiptSnapshot> {
  const scalar = await queryScalar(
    'main-db',
    `SELECT
       (SELECT count(*) FROM received_results WHERE business_task_id = ${sqlLiteral(businessTaskId)}) || '|' ||
       COALESCE((SELECT string_agg(result_id::text, ',' ORDER BY receive_sequence)
         FROM received_results WHERE business_task_id = ${sqlLiteral(businessTaskId)} AND source = 'CALLBACK'), '') || '|' ||
       COALESCE((SELECT string_agg(result_id::text, ',' ORDER BY receive_sequence)
         FROM received_results WHERE business_task_id = ${sqlLiteral(businessTaskId)} AND source = 'RECONCILIATION'), '') || '|' ||
       (SELECT count(*) FROM task_history WHERE business_task_id = ${sqlLiteral(businessTaskId)}
         AND event_type = 'RESULT_RECEIVED' AND detail->>'source' = 'CALLBACK') || '|' ||
       (SELECT count(*) FROM task_history WHERE business_task_id = ${sqlLiteral(businessTaskId)}
         AND event_type IN ('RESULT_RECEIVED', 'RESULT_RECOVERED'))`,
  )
  if (scalar === null) throw new Error('snapshot получений вернул пустой результат')
  const [total, callbacks, reconciliations, callbackHistory, resultHistory] = scalar.split('|', -1)
  return {
    totalReceipts: Number(total),
    callbackIds: callbacks === '' ? [] : callbacks.split(','),
    reconciliationIds: reconciliations === '' ? [] : reconciliations.split(','),
    callbackHistoryEvents: Number(callbackHistory),
    resultHistoryEvents: Number(resultHistory),
  }
}

/** Запись ручного закрытия: причина, логин оператора и время (epoch, секунды). */
export async function getManualClosureRow(
  businessTaskId: string,
): Promise<{ closedBy: string; closedAtEpoch: number; reason: string } | null> {
  const scalar = await queryScalar(
    'main-db',
    `SELECT u.login || '|' || extract(epoch from mc.closed_at)::text || '|' || mc.reason
     FROM manual_closures mc JOIN users u ON u.id = mc.closed_by
     WHERE mc.business_task_id = ${sqlLiteral(businessTaskId)}`,
  )
  if (scalar === null) return null
  const [closedBy, closedAt, ...reasonParts] = scalar.split('|')
  return { closedBy, closedAtEpoch: Number(closedAt), reason: reasonParts.join('|') }
}

/** События истории задания одного типа в хронологическом порядке (время epoch, секунды). */
export async function listHistoryEvents(
  businessTaskId: string,
  eventType: string,
): Promise<Array<{ atEpoch: number; actor: string | null }>> {
  const stdout = await psql(
    'main-db',
    `SELECT extract(epoch from h.occurred_at)::text || '|' || COALESCE(u.login, '')
     FROM task_history h LEFT JOIN users u ON u.id = h.actor_id
     WHERE h.business_task_id = ${sqlLiteral(businessTaskId)}
       AND h.event_type = ${sqlLiteral(eventType)}
     ORDER BY h.occurred_at, h.id`,
  )
  return stdout
    .split('\n')
    .filter((line) => line.length > 0)
    .map((line) => {
      const [at, actor] = line.split('|')
      return { atEpoch: Number(at), actor: actor === '' ? null : actor }
    })
}

/** Общее число событий истории задания (все типы). */
export async function countAllHistoryEvents(businessTaskId: string): Promise<number> {
  const scalar = await queryScalar(
    'main-db',
    `SELECT count(*) FROM task_history WHERE business_task_id = ${sqlLiteral(businessTaskId)}`,
  )
  if (scalar === null) throw new Error('count(*) по task_history вернул пустой результат')
  return Number(scalar)
}

/** Эпоха (секунды, с дробной частью) из ISO-строки контракта. */
export function epochSeconds(iso: string): number {
  const ms = Date.parse(iso)
  expect(Number.isNaN(ms), `время "${iso}" разбирается как date-time`).toBe(false)
  return ms / 1000
}
