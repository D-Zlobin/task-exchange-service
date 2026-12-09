import { expect, type APIRequestContext } from '@playwright/test'
import { getJson, type ExternalOperationEntry } from '../../../support/api'
import { psql, queryScalar } from '../../../support/db'
import {
  createTask,
  getQueueRow,
  listEmulatorOperations,
  listEmulatorResults,
  retryTaskAsOperator,
  setScenario,
  waitFor,
  waitForActualOutcome,
  waitForOperatorTask,
  type DeliveryOperationEntry,
  type InboundResultEntry,
} from '../../../support/delivery'
import {
  createCorrectedResult,
  epochSeconds,
  manualCloseRaw,
  releaseResults,
  type AuditEntry,
} from '../../../integration/support/corrected-results'
import { settleReconciliation } from '../../../full-journey/support/journey'

/**
 * Helpers пакета WP-05-02 (П16 — история и сопоставление систем): построение
 * полной цепочки «временная и постоянная ошибки, повторы, ручные действия
 * оператора, результат и исправленный результат владельца, ручное закрытие»
 * через реальные HTTP API и независимые SELECT-проверки обеих PostgreSQL.
 * Бизнес-состояние меняется только через API; SQL — только чтение. Каждое
 * сравнение систем включает в сообщение конкретные идентификаторы и значения
 * обеих сторон, чтобы расхождение фиксировалось как дефект звена, а не общий
 * «интеграционный сбой». Общие helpers (support/*) и пакетные helpers волн 4C/4D
 * (integration/support/corrected-results, full-journey/support/journey)
 * переиспользуются без изменений.
 */

function sqlLiteral(value: string): string {
  return `'${value.replaceAll("'", "''")}'`
}

/** Разделитель полей SQL-выборки: управляющий символ US (0x1F), как в WP-04-15. */
const SEP = '\u001f'

export interface PageOf<T> {
  page: number
  size: number
  totalElements: number
  totalPages: number
  content: T[]
}

function splitRows(stdout: string, fields: number): string[][] {
  return stdout
    .split('\n')
    .filter((line) => line.length > 0)
    .map((line) => {
      const parts = line.split(SEP)
      if (parts.length !== fields) {
        throw new Error(`Ожидалось ${fields} полей, получено ${parts.length}: ${line}`)
      }
      return parts
    })
}

function nullable(value: string): string | null {
  return value === '' ? null : value
}

// ---------------------------------------------------------------------------
// Независимые SELECT-чтения обеих PostgreSQL (только литералы UUID прогона)
// ---------------------------------------------------------------------------

export interface MainOperationRow {
  attemptNo: number
  operationId: string
  correlationId: string
  trigger: 'SCHEDULER' | 'MANUAL_RETRY'
  operatorLogin: string | null
  sentAtEpoch: number
  errorClass: string | null
}

/** Журнал операций доставки основной БД в порядке attempt_no. */
export async function listMainOperationRows(businessTaskId: string): Promise<MainOperationRow[]> {
  const stdout = await psql(
    'main-db',
    `SELECT o.attempt_no || chr(31) || o.operation_id || chr(31) || o.correlation_id || chr(31)
            || o.trigger || chr(31) || COALESCE(u.login, '') || chr(31)
            || extract(epoch from o.sent_at)::text || chr(31) || COALESCE(o.error_class, '')
     FROM delivery_operations o LEFT JOIN users u ON u.id = o.operator_id
     WHERE o.business_task_id = ${sqlLiteral(businessTaskId)}
     ORDER BY o.attempt_no`,
  )
  return splitRows(stdout, 7).map(([attemptNo, operationId, correlationId, trigger, operator, sentAt, errorClass]) => ({
    attemptNo: Number(attemptNo),
    operationId,
    correlationId,
    trigger: trigger as MainOperationRow['trigger'],
    operatorLogin: nullable(operator),
    sentAtEpoch: Number(sentAt),
    errorClass: nullable(errorClass),
  }))
}

export interface EmulatorOperationRow {
  operationId: string
  correlationId: string | null
  outcome: 'ACCEPTED' | 'TEMPORARY_ERROR' | 'PERMANENT_REJECTION'
  receivedAtEpoch: number
  errorMessage: string | null
}

/** Журнал входящих операций эмулятора в порядке получения (id). */
export async function listEmulatorOperationRows(businessTaskId: string): Promise<EmulatorOperationRow[]> {
  const stdout = await psql(
    'emulator-db',
    `SELECT io.operation_id || chr(31) || COALESCE(io.correlation_id::text, '') || chr(31)
            || io.outcome || chr(31) || extract(epoch from io.received_at)::text || chr(31)
            || COALESCE(io.error_message, '')
     FROM incoming_operation io JOIN external_task t ON t.id = io.task_id
     WHERE t.business_task_id = ${sqlLiteral(businessTaskId)}
     ORDER BY io.id`,
  )
  return splitRows(stdout, 5).map(([operationId, correlationId, outcome, receivedAt, errorMessage]) => ({
    operationId,
    correlationId: nullable(correlationId),
    outcome: outcome as EmulatorOperationRow['outcome'],
    receivedAtEpoch: Number(receivedAt),
    errorMessage: nullable(errorMessage),
  }))
}

export interface MainReceiptRow {
  receiveSeq: number
  resultId: string
  operationId: string | null
  resultOrigin: 'EXECUTION' | 'CORRECTED'
  correlationId: string | null
  outcome: 'SUCCESS' | 'FAILURE'
  source: 'CALLBACK' | 'RECONCILIATION'
  occurredAtEpoch: number
  receivedAtEpoch: number
}

/** Получения результатов задания основным приложением в порядке receive_sequence. */
export async function listMainReceiptRows(businessTaskId: string): Promise<MainReceiptRow[]> {
  const stdout = await psql(
    'main-db',
    `SELECT receive_sequence || chr(31) || result_id || chr(31) || COALESCE(operation_id::text, '') || chr(31)
            || result_origin || chr(31) || COALESCE(correlation_id::text, '') || chr(31)
            || outcome || chr(31) || source || chr(31)
            || extract(epoch from occurred_at)::text || chr(31) || extract(epoch from received_at)::text
     FROM received_results WHERE business_task_id = ${sqlLiteral(businessTaskId)}
     ORDER BY receive_sequence`,
  )
  return splitRows(stdout, 9).map(([receiveSeq, resultId, operationId, resultOrigin, correlationId, outcome, source, occurredAt, receivedAt]) => ({
    receiveSeq: Number(receiveSeq),
    resultId,
    operationId: nullable(operationId),
    resultOrigin: resultOrigin as MainReceiptRow['resultOrigin'],
    correlationId: nullable(correlationId),
    outcome: outcome as MainReceiptRow['outcome'],
    source: source as MainReceiptRow['source'],
    occurredAtEpoch: Number(occurredAt),
    receivedAtEpoch: Number(receivedAt),
  }))
}

export interface EmulatorResultRow {
  seq: number
  resultId: string
  operationId: string | null
  correlationId: string | null
  source: 'EXECUTION' | 'CORRECTED'
  outcome: 'SUCCESS' | 'FAILURE'
  occurredAtEpoch: number
  deliveryMode: 'AUTOMATIC' | 'MANUAL'
  deliveryStatus: 'PENDING' | 'SCHEDULED_DELAY' | 'HELD' | 'DELIVERED'
}

/** Журнал результатов эмулятора в порядке монотонного seq. */
export async function listEmulatorResultRows(businessTaskId: string): Promise<EmulatorResultRow[]> {
  const stdout = await psql(
    'emulator-db',
    `SELECT r.seq || chr(31) || r.result_id || chr(31) || COALESCE(io.operation_id::text, '') || chr(31)
            || COALESCE(r.correlation_id::text, '') || chr(31) || r.source || chr(31) || r.outcome || chr(31)
            || extract(epoch from r.occurred_at)::text || chr(31) || r.delivery_mode || chr(31) || r.delivery_status
     FROM result r JOIN external_task t ON t.id = r.task_id
     LEFT JOIN incoming_operation io ON io.id = r.origin_operation_id
     WHERE t.business_task_id = ${sqlLiteral(businessTaskId)}
     ORDER BY r.seq`,
  )
  return splitRows(stdout, 9).map(([seq, resultId, operationId, correlationId, source, outcome, occurredAt, deliveryMode, deliveryStatus]) => ({
    seq: Number(seq),
    resultId,
    operationId: nullable(operationId),
    correlationId: nullable(correlationId),
    source: source as EmulatorResultRow['source'],
    outcome: outcome as EmulatorResultRow['outcome'],
    occurredAtEpoch: Number(occurredAt),
    deliveryMode: deliveryMode as EmulatorResultRow['deliveryMode'],
    deliveryStatus: deliveryStatus as EmulatorResultRow['deliveryStatus'],
  }))
}

export interface HistoryRow {
  eventType: string
  occurredAtEpoch: number
  actorKind: 'USER' | 'SYSTEM'
  actorLogin: string | null
  reason: string | null
  operationId: string | null
  resultId: string | null
}

/** Внутренняя append-only история задания (task_history) в хронологическом порядке. */
export async function listHistoryRows(businessTaskId: string): Promise<HistoryRow[]> {
  const stdout = await psql(
    'main-db',
    `SELECT h.event_type || chr(31) || extract(epoch from h.occurred_at)::text || chr(31)
            || h.actor_kind || chr(31) || COALESCE(u.login, '') || chr(31)
            || COALESCE(h.reason, '') || chr(31) || COALESCE(h.operation_id::text, '') || chr(31)
            || COALESCE(rr.result_id::text, '')
     FROM task_history h
     LEFT JOIN users u ON u.id = h.actor_id
     LEFT JOIN received_results rr ON rr.id = h.received_result_id
     WHERE h.business_task_id = ${sqlLiteral(businessTaskId)}
     ORDER BY h.occurred_at, h.id`,
  )
  return splitRows(stdout, 7).map(([eventType, occurredAt, actorKind, actorLogin, reason, operationId, resultId]) => ({
    eventType,
    occurredAtEpoch: Number(occurredAt),
    actorKind: actorKind as HistoryRow['actorKind'],
    actorLogin: nullable(actorLogin),
    reason: nullable(reason),
    operationId: nullable(operationId),
    resultId: nullable(resultId),
  }))
}

export interface AuditRow {
  auditId: number
  occurredAtEpoch: number
  action: string
  actorKind: 'USER' | 'SYSTEM'
  actor: string
  presetTo: string | null
  resultId: string | null
}

/** Внешний аудит эмулятора не старше sinceEpoch (по id), с resultId через result_seq. */
export async function listAuditRowsSince(sinceEpoch: number): Promise<AuditRow[]> {
  const stdout = await psql(
    'emulator-db',
    `SELECT a.id || chr(31) || extract(epoch from a.occurred_at)::text || chr(31)
            || a.action || chr(31) || a.actor_kind || chr(31)
            || COALESCE(o.login, 'SYSTEM') || chr(31) || COALESCE(a.preset_to, '') || chr(31)
            || COALESCE(r.result_id::text, '')
     FROM external_audit a
     LEFT JOIN owner_account o ON o.id = a.actor_owner_account_id
     LEFT JOIN result r ON r.seq = a.result_seq
     WHERE extract(epoch from a.occurred_at) >= ${Math.floor(sinceEpoch)}
     ORDER BY a.id`,
  )
  return splitRows(stdout, 7).map(([auditId, occurredAt, action, actorKind, actor, presetTo, resultId]) => ({
    auditId: Number(auditId),
    occurredAtEpoch: Number(occurredAt),
    action,
    actorKind: actorKind as AuditRow['actorKind'],
    actor,
    presetTo: nullable(presetTo),
    resultId: nullable(resultId),
  }))
}

/** Число записей внешнего аудита, ссылающихся на конкретный resultId (через result_seq). */
export async function countAuditRowsForResult(resultId: string): Promise<number> {
  const scalar = await queryScalar(
    'emulator-db',
    `SELECT count(*) FROM external_audit a JOIN result r ON r.seq = a.result_seq
     WHERE r.result_id = ${sqlLiteral(resultId)}`,
  )
  if (scalar === null) throw new Error('count(*) по external_audit вернул пустой результат')
  return Number(scalar)
}

// ---------------------------------------------------------------------------
// Read-only прокси внешних журналов основного backend (оператор/руководитель)
// ---------------------------------------------------------------------------

/** Внешние операции задания через прокси основного backend. */
export async function listProxyOperations(
  ctx: APIRequestContext,
  businessTaskId: string,
): Promise<ExternalOperationEntry[]> {
  const page = await getJson<PageOf<ExternalOperationEntry>>(
    ctx,
    `/api/external-service/operations?businessTaskId=${businessTaskId}&size=100`,
  )
  return page.content
}

/**
 * Статус ответа без разбора тела: формат тела 405 консоли эмулятора контрактом
 * не специфицирован (как rawStatus в WP-04-15).
 */
export async function rawStatus(
  ctx: APIRequestContext,
  method: 'POST' | 'PUT' | 'PATCH' | 'DELETE',
  path: string,
): Promise<number> {
  const response = await ctx.fetch(path, {
    method,
    headers: { Accept: 'application/json', 'Content-Type': 'application/json' },
    data: JSON.stringify({ probe: 'WP-05-02' }),
  })
  try {
    return response.status()
  } finally {
    await response.dispose()
  }
}

// ---------------------------------------------------------------------------
// Построение полной цепочки П16 через реальные API
// ---------------------------------------------------------------------------

export interface P16Chain {
  businessTaskId: string
  title: string
  /** Операции TEMPORARY_ERROR автоматических повторов (SCHEDULER), в порядке попыток. */
  temporaryOperationIds: string[]
  /** Автоматическая операция с постоянным отказом (SCHEDULER). */
  permanentAutoOperationId: string
  /** Операция ручного retry №1 с постоянным отказом (MANUAL_RETRY). */
  permanentManualOperationId: string
  /** Операция ручного retry №2, принятая эмулятором (MANUAL_RETRY). */
  acceptedOperationId: string
  /** Первичный успешный результат исполнения (source EXECUTION). */
  primaryResultId: string
  primaryOccurredAt: string
  /** Исправленный результат владельца с более ранним occurredAt (source CORRECTED). */
  correctedResultId: string
  correctedErrorMessage: string
  closeReason: string
  /** Нижняя граница окна аудита/истории прогона (ISO). */
  windowStart: string
}

/**
 * Полный сценарий П16.1 на одном задании: временные ошибки и автоматические
 * повторы (UNAVAILABLE) → постоянный отказ (PERMANENT_CONTENT_REJECTION) →
 * ручной retry оператора в том же пресете → ручной retry в
 * MANUAL_RESULT_DELIVERY с приёмом → ручная доставка результата владельцем →
 * исправленный результат владельца с более ранним occurredAt и его доставка →
 * ручное закрытие оператора с причиной. Возвращает все идентификаторы цепочки.
 */
export async function runP16Scenario(params: {
  initiator: APIRequestContext
  operator: APIRequestContext
  owner: APIRequestContext
  title: string
  temporaryFailures: number
}): Promise<P16Chain> {
  const { initiator, operator, owner, title, temporaryFailures } = params
  const windowStart = new Date(Date.now() - 60_000).toISOString()

  // Временные ошибки и автоматические повторы.
  await setScenario(owner, 'UNAVAILABLE')
  const task = await createTask(initiator, title, `${title} — цепочка П16`)
  const businessTaskId = task.businessTaskId
  await waitFor(
    `ровно ${temporaryFailures} временные операции задания ${businessTaskId} в журнале эмулятора`,
    async () => {
      const operations = await listEmulatorOperations(owner, businessTaskId)
      const temporary = operations.filter((entry) => entry.outcome === 'TEMPORARY_ERROR')
      if (temporary.length > temporaryFailures) {
        throw new Error(
          `Гонка пресетов: временных операций ${temporary.length} > ${temporaryFailures}: ` +
            temporary.map((entry) => entry.operationId).join(', '),
        )
      }
      return temporary.length === temporaryFailures ? temporary : null
    },
    { timeoutMs: 60_000 },
  )

  // Постоянная ошибка содержимого: автоматические повторы прекращаются.
  await setScenario(owner, 'PERMANENT_CONTENT_REJECTION')
  await waitForOperatorTask(
    operator,
    businessTaskId,
    'постоянная ошибка содержимого, автоматические повторы прекращены',
    (current) => current.exchangeState === 'ACTION_REQUIRED' && current.lastErrorClass === 'PERMANENT_CONTENT',
    60_000,
  )

  // Ручное действие оператора №1: retry в пресете постоянного отказа.
  await retryTaskAsOperator(operator, businessTaskId)
  await waitFor(
    `операция ручного retry №1 задания ${businessTaskId} отклонена постоянно`,
    async () => {
      const operations = await listEmulatorOperations(owner, businessTaskId)
      const rejections = operations.filter((entry) => entry.outcome === 'PERMANENT_REJECTION')
      return rejections.length === 2 ? rejections : null
    },
    { timeoutMs: 30_000 },
  )

  // Ручное действие оператора №2: retry в ручном пресете — приём и удержанный результат.
  await setScenario(owner, 'MANUAL_RESULT_DELIVERY')
  await retryTaskAsOperator(operator, businessTaskId)
  await waitForOperatorTask(
    operator,
    businessTaskId,
    'приём подтверждён, результат удержан ручным пресетом',
    (current) => current.acceptConfirmed && current.exchangeState === 'PENDING_RESULT',
    30_000,
  )
  const held = await waitFor(
    `эмулятор сохранил результат задания ${businessTaskId}, ожидающий ручной доставки`,
    async () => {
      const results = await listEmulatorResults(owner, businessTaskId)
      const pending = results.find((entry) => entry.source === 'EXECUTION' && entry.delivery.status === 'PENDING')
      return pending ?? null
    },
    { timeoutMs: 30_000 },
  )

  // Владелец доставляет сохранённый результат.
  const firstRelease = await releaseResults(owner, [held.resultId])
  expect(firstRelease.deliveries[0]?.resultId, 'первая команда доставляет первичный результат').toBe(held.resultId)
  await waitForActualOutcome(operator, businessTaskId, 'SUCCESS', 60_000)

  // Владелец создаёт исправленный результат с более ранним occurredAt и доставляет его.
  const correctedErrorMessage = `Исправленный исход П16: контроль качества отклонил обработку (${businessTaskId.slice(0, 8)})`
  const earlierOccurredAt = new Date(Date.parse(held.occurredAt) - 3_600_000).toISOString()
  const { view: corrected } = await createCorrectedResult(owner, businessTaskId, {
    outcome: 'FAILURE',
    errorMessage: correctedErrorMessage,
    occurredAt: earlierOccurredAt,
  })
  const correctedRelease = await releaseResults(owner, [corrected.resultId])
  expect(correctedRelease.deliveries[0]?.resultId, 'вторая команда доставляет исправленный результат').toBe(
    corrected.resultId,
  )
  await waitForActualOutcome(operator, businessTaskId, 'FAILURE', 60_000)

  // Ручное закрытие оператора с обязательной причиной.
  const closeReason = `Актуальная ошибка исполнения подтверждена, дальнейшие действия не требуются (${businessTaskId.slice(0, 8)})`
  const closeRaw = await manualCloseRaw(operator, businessTaskId, closeReason)
  expect(closeRaw.status, `ручное закрытие → ${closeRaw.status} (${closeRaw.raw})`).toBe(200)
  const queue = await getQueueRow(businessTaskId)
  expect(queue?.exchangeState, 'очередь переведена в ручное закрытие').toBe('MANUALLY_CLOSED')

  // Сверка проходит все внешние результаты: дальнейшие получения-дубли исключены.
  await settleReconciliation(operator)

  // Идентификаторы цепочки — по авторитетному журналу основной БД
  // (attempt_no и trigger), а не по порядку выдачи API.
  const dbOps = await listMainOperationRows(businessTaskId)
  const temporaryIds = dbOps
    .filter((row) => row.errorClass !== null && row.errorClass !== 'PERMANENT_CONTENT_REJECT')
    .map((row) => row.operationId)
  const permanentScheduler = dbOps.filter(
    (row) => row.errorClass === 'PERMANENT_CONTENT_REJECT' && row.trigger === 'SCHEDULER',
  )
  const permanentManual = dbOps.filter(
    (row) => row.errorClass === 'PERMANENT_CONTENT_REJECT' && row.trigger === 'MANUAL_RETRY',
  )
  const accepted = dbOps.filter((row) => row.errorClass === null)
  expect(temporaryIds, 'все временные операции зафиксированы').toHaveLength(temporaryFailures)
  expect(permanentScheduler, 'автоматическая постоянная операция одна').toHaveLength(1)
  expect(permanentManual, 'ручная постоянная операция одна').toHaveLength(1)
  expect(accepted, 'принятая операция ровно одна').toHaveLength(1)
  expect(dbOps, 'всего операций цепочки').toHaveLength(temporaryFailures + 3)

  return {
    businessTaskId,
    title,
    temporaryOperationIds: temporaryIds,
    permanentAutoOperationId: permanentScheduler[0].operationId,
    permanentManualOperationId: permanentManual[0].operationId,
    acceptedOperationId: accepted[0].operationId,
    primaryResultId: held.resultId,
    primaryOccurredAt: held.occurredAt,
    correctedResultId: corrected.resultId,
    correctedErrorMessage,
    closeReason,
    windowStart,
  }
}

// ---------------------------------------------------------------------------
// Сопоставление цепочки между системами (П16.3–4): каждое расхождение
// фиксируется с конкретными ID и значениями обеих систем
// ---------------------------------------------------------------------------

const TEMPORARY_ERROR_CLASSES = new Set(['TEMPORARY_UNAVAILABLE', 'TIMEOUT', 'LOST_RESPONSE', 'TEMPORARY_REJECT'])

/**
 * Цепочка операций: журнал оператора (API), журнал эмулятора (API консоли) и
 * обе PostgreSQL. Порядок и триггеры — по attempt_no основной БД.
 */
export function expectOperationChainConsistent(input: {
  businessTaskId: string
  mainApiOps: DeliveryOperationEntry[]
  emulatorApiOps: ExternalOperationEntry[]
  mainDbOps: MainOperationRow[]
  emulatorDbOps: EmulatorOperationRow[]
  expectedTriggers: Array<'SCHEDULER' | 'MANUAL_RETRY'>
}): void {
  const { businessTaskId, mainApiOps, emulatorApiOps, mainDbOps, emulatorDbOps, expectedTriggers } = input
  const ctx = `задание ${businessTaskId}`
  expect(mainDbOps.length, `${ctx}: число операций основной БД`).toBe(expectedTriggers.length)
  expect(emulatorDbOps.length, `${ctx}: число операций БД эмулятора`).toBe(expectedTriggers.length)
  expect(mainApiOps.length, `${ctx}: число операций API оператора`).toBe(expectedTriggers.length)
  expect(emulatorApiOps.length, `${ctx}: число операций API консоли`).toBe(expectedTriggers.length)

  const mainApiById = new Map(mainApiOps.map((entry) => [entry.operationId, entry]))
  const emulatorApiById = new Map(emulatorApiOps.map((entry) => [entry.operationId, entry]))
  const emulatorDbById = new Map(emulatorDbOps.map((entry) => [entry.operationId, entry]))

  mainDbOps.forEach((db, index) => {
    const label = `${ctx}, попытка ${db.attemptNo} (operationId ${db.operationId})`
    expect(db.attemptNo, `${label}: порядковый номер попытки непрерывен`).toBe(index + 1)
    expect(db.trigger, `${label}: триггер отправки`).toBe(expectedTriggers[index])
    if (db.trigger === 'MANUAL_RETRY') {
      expect(db.operatorLogin, `${label}: автор ручного retry`).toBe('operator')
    } else {
      expect(db.operatorLogin, `${label}: у автоматической отправки нет автора`).toBeNull()
    }

    const api = mainApiById.get(db.operationId)
    expect(api, `${label}: операция присутствует в API оператора`).toBeTruthy()
    expect(api!.correlationId, `${label}: correlationId API оператора совпадает с БД`).toBe(db.correlationId)

    const emuDb = emulatorDbById.get(db.operationId)
    expect(emuDb, `${label}: операция отсутствует в БД эмулятора — различие систем`).toBeTruthy()
    expect(
      emuDb!.correlationId,
      `${label}: correlationId эмулятора (${emuDb!.correlationId}) ≠ основной БД (${db.correlationId})`,
    ).toBe(db.correlationId)
    expect(
      emuDb!.receivedAtEpoch,
      `${label}: эмулятор получил операцию раньше её отправки (received ${emuDb!.receivedAtEpoch} < sent ${db.sentAtEpoch})`,
    ).toBeGreaterThanOrEqual(db.sentAtEpoch - 1)

    const emuApi = emulatorApiById.get(db.operationId)
    expect(emuApi, `${label}: операция отсутствует в API консоли владельца`).toBeTruthy()
    expect(emuApi!.correlationId, `${label}: correlationId API консоли совпадает с БД эмулятора`).toBe(
      emuDb!.correlationId,
    )

    // Исход согласован во всех четырёх представлениях.
    if (db.errorClass === null) {
      expect(api!.outcome, `${label}: исход API оператора`).toBe('ACCEPTED')
      expect(emuDb!.outcome, `${label}: исход БД эмулятора`).toBe('ACCEPTED')
    } else if (TEMPORARY_ERROR_CLASSES.has(db.errorClass)) {
      expect(api!.outcome, `${label}: исход API оператора (errorClass ${db.errorClass})`).toBe('TEMPORARY_ERROR')
      expect(emuDb!.outcome, `${label}: исход БД эмулятора (errorClass ${db.errorClass})`).toBe('TEMPORARY_ERROR')
    } else {
      expect(db.errorClass, `${label}: неизвестный класс ошибки`).toBe('PERMANENT_CONTENT_REJECT')
      expect(api!.outcome, `${label}: исход API оператора`).toBe('PERMANENT_REJECTION')
      expect(emuDb!.outcome, `${label}: исход БД эмулятора`).toBe('PERMANENT_REJECTION')
      expect(emuDb!.errorMessage, `${label}: причина постоянного отказа сохранена эмулятором`).toBeTruthy()
      expect(emuApi!.rejectionReason, `${label}: причина отказа в API консоли`).toBe(emuDb!.errorMessage)
    }
    expect(emuApi!.outcome, `${label}: исход API консоли совпадает с БД эмулятора`).toBe(emuDb!.outcome)
  })

  // operationId и correlationId уникальны на каждую физическую отправку.
  expect(new Set(mainDbOps.map((row) => row.operationId)).size, `${ctx}: operationId уникальны`).toBe(
    mainDbOps.length,
  )
  expect(new Set(mainDbOps.map((row) => row.correlationId)).size, `${ctx}: correlationId уникальны`).toBe(
    mainDbOps.length,
  )
}

/**
 * Цепочка результатов: каждый результат связан с заданием, породившей операцией
 * и её correlation ID; все четыре представления (API оператора, API консоли,
 * обе БД) согласованы по resultId/operationId/outcome/source.
 */
export function expectResultChainConsistent(input: {
  businessTaskId: string
  expected: Array<{
    resultId: string
    outcome: 'SUCCESS' | 'FAILURE'
    source: 'EXECUTION' | 'CORRECTED'
    operationId: string | null
  }>
  mainApiResults: InboundResultEntry[]
  emulatorApiResults: Array<{
    resultId: string
    operationId: string | null
    outcome: string
    source: string
    delivery: { status: string; attempts: number }
  }>
  mainDbReceipts: MainReceiptRow[]
  emulatorDbResults: EmulatorResultRow[]
  mainDbOps: MainOperationRow[]
}): void {
  const { businessTaskId, expected, mainApiResults, emulatorApiResults, mainDbReceipts, emulatorDbResults, mainDbOps } =
    input
  const ctx = `задание ${businessTaskId}`
  const expectedIds = expected.map((entry) => entry.resultId).sort()

  expect(
    emulatorDbResults.map((row) => row.resultId).sort(),
    `${ctx}: набор resultId БД эмулятора`,
  ).toEqual(expectedIds)
  expect(
    [...new Set(mainDbReceipts.map((row) => row.resultId))].sort(),
    `${ctx}: набор resultId получений основной БД`,
  ).toEqual(expectedIds)
  expect(
    [...new Set(mainApiResults.map((row) => row.resultId))].sort(),
    `${ctx}: набор resultId API оператора`,
  ).toEqual(expectedIds)
  expect(
    emulatorApiResults.map((row) => row.resultId).sort(),
    `${ctx}: набор resultId API консоли`,
  ).toEqual(expectedIds)

  for (const expectedResult of expected) {
    const label = `${ctx}, результат ${expectedResult.resultId}`
    const emuDb = emulatorDbResults.find((row) => row.resultId === expectedResult.resultId)!
    expect(emuDb.source, `${label}: source БД эмулятора`).toBe(expectedResult.source)
    expect(emuDb.outcome, `${label}: исход БД эмулятора`).toBe(expectedResult.outcome)
    expect(emuDb.operationId, `${label}: operationId БД эмулятора`).toBe(expectedResult.operationId)
    expect(emuDb.deliveryStatus, `${label}: результат доставлен`).toBe('DELIVERED')

    if (expectedResult.source === 'EXECUTION') {
      const operation = mainDbOps.find((row) => row.operationId === expectedResult.operationId)
      expect(operation, `${label}: породившая операция ${expectedResult.operationId} есть в основной БД`).toBeTruthy()
      expect(
        emuDb.correlationId,
        `${label}: correlationId результата эмулятора (${emuDb.correlationId}) ≠ correlationId операции (${operation!.correlationId})`,
      ).toBe(operation!.correlationId)
    } else {
      expect(emuDb.correlationId, `${label}: у исправленного результата нет correlationId операции`).toBeNull()
    }

    const emuApi = emulatorApiResults.find((row) => row.resultId === expectedResult.resultId)
    expect(emuApi, `${label}: результат присутствует в API консоли`).toBeTruthy()
    expect(emuApi!.operationId, `${label}: operationId API консоли`).toBe(expectedResult.operationId)
    expect(emuApi!.outcome, `${label}: исход API консоли`).toBe(expectedResult.outcome)
    expect(emuApi!.delivery.attempts, `${label}: попытки доставки зафиксированы`).toBeGreaterThanOrEqual(1)

    const receipts = mainDbReceipts.filter((row) => row.resultId === expectedResult.resultId)
    expect(receipts.length, `${label}: результат получен основным приложением`).toBeGreaterThanOrEqual(1)
    expect(
      receipts.some((row) => row.source === 'CALLBACK'),
      `${label}: ручная доставка владельца пришла callback-каналом`,
    ).toBe(true)
    for (const receipt of receipts) {
      const receiptLabel = `${label}, получение #${receipt.receiveSeq} (${receipt.source})`
      expect(receipt.outcome, `${receiptLabel}: исход`).toBe(expectedResult.outcome)
      expect(receipt.resultOrigin, `${receiptLabel}: origin`).toBe(expectedResult.source)
      expect(receipt.operationId, `${receiptLabel}: operationId`).toBe(expectedResult.operationId)
      expect(
        receipt.correlationId,
        `${receiptLabel}: correlationId получения (${receipt.correlationId}) ≠ correlationId результата эмулятора (${emuDb.correlationId})`,
      ).toBe(emuDb.correlationId)
      expect(
        receipt.receivedAtEpoch,
        `${receiptLabel}: получение раньше наступления исхода`,
      ).toBeGreaterThanOrEqual(receipt.occurredAtEpoch - 1)
    }

    for (const apiEntry of mainApiResults.filter((row) => row.resultId === expectedResult.resultId)) {
      const apiLabel = `${label}, API оператора получение #${apiEntry.receiveSeq} (${apiEntry.channel})`
      expect(apiEntry.outcome, `${apiLabel}: исход`).toBe(expectedResult.outcome)
      expect(apiEntry.operationId, `${apiLabel}: operationId`).toBe(expectedResult.operationId)
      expect(apiEntry.businessTaskId, `${apiLabel}: businessTaskId`).toBe(businessTaskId)
    }
  }

  // Порядок получения монотонен; первичный результат получен раньше исправленного.
  const seqs = mainDbReceipts.map((row) => row.receiveSeq)
  expect([...seqs].sort((a, b) => a - b), `${ctx}: receive_sequence возрастает`).toEqual(seqs)
  const firstReceiptOf = (resultId: string) =>
    Math.min(...mainDbReceipts.filter((row) => row.resultId === resultId).map((row) => row.receiveSeq))
  const execution = expected.find((entry) => entry.source === 'EXECUTION')!
  const corrected = expected.find((entry) => entry.source === 'CORRECTED')!
  expect(
    firstReceiptOf(execution.resultId),
    `${ctx}: первичный результат ${execution.resultId} получен раньше исправленного ${corrected.resultId}`,
  ).toBeLessThan(firstReceiptOf(corrected.resultId))
}

/**
 * Внутренняя история задания (task_history): каждая операция и каждый результат
 * связаны событиями; ручные изменения имеют автора, время и причину.
 */
export function expectHistoryRowsConsistent(input: {
  businessTaskId: string
  rows: HistoryRow[]
  chain: P16Chain
  operatorLogin: string
  initiatorLogin: string
}): void {
  const { businessTaskId, rows, chain, operatorLogin, initiatorLogin } = input
  const ctx = `история задания ${businessTaskId}`
  expect(rows.length, `${ctx}: история не пуста`).toBeGreaterThan(0)
  expect(rows[0].eventType, `${ctx}: первое событие — создание`).toBe('TASK_CREATED')
  expect(rows[0].actorLogin, `${ctx}: автор создания`).toBe(initiatorLogin)

  const allOperationIds = [
    ...chain.temporaryOperationIds,
    chain.permanentAutoOperationId,
    chain.permanentManualOperationId,
    chain.acceptedOperationId,
  ]
  const sentRows = rows.filter((row) => row.eventType === 'OPERATION_SENT')
  expect(
    sentRows.map((row) => row.operationId).sort(),
    `${ctx}: OPERATION_SENT на каждую из ${allOperationIds.length} операций`,
  ).toEqual([...allOperationIds].sort())

  for (const operationId of chain.temporaryOperationIds) {
    const failure = rows.find((row) => row.eventType === 'TEMPORARY_FAILURE' && row.operationId === operationId)
    expect(failure, `${ctx}: TEMPORARY_FAILURE связано с операцией ${operationId}`).toBeTruthy()
  }
  for (const operationId of [chain.permanentAutoOperationId, chain.permanentManualOperationId]) {
    const failure = rows.find((row) => row.eventType === 'PERMANENT_FAILURE' && row.operationId === operationId)
    expect(failure, `${ctx}: PERMANENT_FAILURE связано с операцией ${operationId}`).toBeTruthy()
  }
  expect(
    rows.some((row) => row.eventType === 'ACCEPTED' && row.operationId === chain.acceptedOperationId),
    `${ctx}: ACCEPTED связано с операцией ${chain.acceptedOperationId}`,
  ).toBe(true)

  // Ручные изменения: автор, время и причина.
  const retries = rows.filter((row) => row.eventType === 'RETRY_REQUESTED')
  expect(retries, `${ctx}: два ручных retry`).toHaveLength(2)
  for (const retry of retries) {
    expect(retry.actorKind, `${ctx}: retry ${retry.occurredAtEpoch} — действие пользователя`).toBe('USER')
    expect(retry.actorLogin, `${ctx}: автор retry ${retry.occurredAtEpoch}`).toBe(operatorLogin)
  }
  const closures = rows.filter((row) => row.eventType === 'MANUALLY_CLOSED')
  expect(closures, `${ctx}: одно ручное закрытие`).toHaveLength(1)
  expect(closures[0].actorLogin, `${ctx}: автор закрытия`).toBe(operatorLogin)
  expect(closures[0].reason, `${ctx}: причина закрытия`).toBe(chain.closeReason)

  // Каждый результат связан событием получения; дубли сверки допустимы только для этих resultId.
  const receiptEvents = rows.filter((row) => row.eventType === 'RESULT_RECEIVED' || row.eventType === 'RESULT_RECOVERED')
  const receiptResultIds = new Set(receiptEvents.map((row) => row.resultId))
  expect(receiptResultIds, `${ctx}: события получений ссылаются на оба результата`).toEqual(
    new Set([chain.primaryResultId, chain.correctedResultId]),
  )

  // Ключевые порядки: создание → первая операция → retry №1 → принятая операция →
  // первичный результат → исправленный → закрытие.
  const indexOf = (predicate: (row: HistoryRow) => boolean, label: string) => {
    const index = rows.findIndex(predicate)
    expect(index, `${ctx}: событие ${label} присутствует`).toBeGreaterThanOrEqual(0)
    return index
  }
  const created = indexOf((row) => row.eventType === 'TASK_CREATED', 'TASK_CREATED')
  const firstSent = indexOf(
    (row) => row.eventType === 'OPERATION_SENT' && row.operationId === chain.temporaryOperationIds[0],
    'первая OPERATION_SENT',
  )
  const firstRetry = indexOf((row) => row.eventType === 'RETRY_REQUESTED', 'первый RETRY_REQUESTED')
  const accepted = indexOf(
    (row) => row.eventType === 'ACCEPTED' && row.operationId === chain.acceptedOperationId,
    'ACCEPTED',
  )
  const primaryReceipt = indexOf(
    (row) => row.resultId === chain.primaryResultId,
    'получение первичного результата',
  )
  const correctedReceipt = indexOf(
    (row) => row.resultId === chain.correctedResultId,
    'получение исправленного результата',
  )
  const closed = indexOf((row) => row.eventType === 'MANUALLY_CLOSED', 'MANUALLY_CLOSED')
  expect(created, `${ctx}: создание предшествует первой операции`).toBeLessThan(firstSent)
  expect(firstRetry, `${ctx}: retry №1 после первых автоматических ошибок`).toBeGreaterThan(firstSent)
  expect(accepted, `${ctx}: принятие после ручного retry №2`).toBeGreaterThan(firstRetry)
  expect(primaryReceipt, `${ctx}: первичный результат после принятия`).toBeGreaterThan(accepted)
  expect(correctedReceipt, `${ctx}: исправленный результат после первичного`).toBeGreaterThan(primaryReceipt)
  expect(closed, `${ctx}: закрытие после исправленного результата`).toBeGreaterThan(correctedReceipt)

  // Хронология не убывает.
  for (let index = 1; index < rows.length; index++) {
    expect(
      rows[index].occurredAtEpoch,
      `${ctx}: событие ${rows[index].eventType} #${index} не раньше предыдущего`,
    ).toBeGreaterThanOrEqual(rows[index - 1].occurredAtEpoch)
  }
}

/**
 * Внешний аудит: смена пресета, создание и доставка результатов с автором и
 * временем; представления владельца и read-only прокси совпадают по auditId.
 */
export function expectAuditConsistent(input: {
  viewer: string
  entries: AuditEntry[]
  expectedScenarios: string[]
  chain: P16Chain
  windowStartEpoch: number
}): void {
  const { viewer, entries, expectedScenarios, chain, windowStartEpoch } = input
  const ctx = `внешний аудит (${viewer})`

  // Сценарные смены пресета — последние expectedScenarios.length записей
  // SCENARIO_CHANGED окна: более ранние записи окна принадлежат восстановлению
  // окружения соседних тестов и в сценарий не входят.
  const scenarioChanges = entries.filter((entry) => entry.action === 'SCENARIO_CHANGED')
  expect(
    scenarioChanges.length,
    `${ctx}: не меньше ${expectedScenarios.length} смен пресета в окне`,
  ).toBeGreaterThanOrEqual(expectedScenarios.length)
  const ownChanges = scenarioChanges.slice(-expectedScenarios.length)
  expect(
    ownChanges.map((entry) => entry.scenario),
    `${ctx}: последовательность смен пресета сценария (auditIds ${ownChanges.map((entry) => entry.auditId).join(', ')})`,
  ).toEqual(expectedScenarios)
  for (const entry of ownChanges) {
    expect(entry.actor, `${ctx}: автор смены пресета → ${entry.scenario} (auditId ${entry.auditId})`).toBe('owner')
    expect(entry.actorKind, `${ctx}: вид автора смены пресета (auditId ${entry.auditId})`).toBe('USER')
  }

  const created = entries.filter(
    (entry) => entry.action === 'CORRECTED_RESULT_CREATED' && (entry.resultIds ?? []).includes(chain.correctedResultId),
  )
  expect(created, `${ctx}: одно создание исправленного результата ${chain.correctedResultId}`).toHaveLength(1)
  expect(created[0].actor, `${ctx}: автор создания (auditId ${created[0].auditId})`).toBe('owner')
  expect(created[0].actorKind, `${ctx}: вид автора создания`).toBe('USER')

  const released = entries.filter(
    (entry) =>
      entry.action === 'RESULTS_RELEASED' &&
      (entry.resultIds ?? []).some((id) => id === chain.primaryResultId || id === chain.correctedResultId),
  )
  expect(released, `${ctx}: две команды ручной доставки результатов сценария`).toHaveLength(2)
  expect(released[0].resultIds, `${ctx}: первая доставка — первичный результат`).toEqual([chain.primaryResultId])
  expect(released[1].resultIds, `${ctx}: вторая доставка — исправленный результат`).toEqual([chain.correctedResultId])
  for (const entry of released) {
    expect(entry.actor, `${ctx}: автор доставки (auditId ${entry.auditId})`).toBe('owner')
    expect(entry.actorKind, `${ctx}: вид автора доставки`).toBe('USER')
  }

  // Автоматических доставок (SYSTEM) удержанных результатов в ручном пресете нет.
  const automatic = entries.filter(
    (entry) =>
      entry.action === 'RESULT_DELIVERED' &&
      (entry.resultIds ?? []).some((id) => id === chain.primaryResultId || id === chain.correctedResultId),
  )
  expect(automatic, `${ctx}: автоматических доставок результатов сценария нет`).toHaveLength(0)

  // Все записи окна имеют время не раньше начала сценария.
  for (const entry of entries) {
    expect(
      epochSeconds(entry.occurredAt),
      `${ctx}: запись ${entry.auditId} (${entry.action}) внутри окна сценария`,
    ).toBeGreaterThanOrEqual(windowStartEpoch)
  }
}
