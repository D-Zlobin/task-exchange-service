import { randomUUID } from 'node:crypto'
import { expect, type APIRequestContext } from '@playwright/test'
import {
  getJson,
  sendJson,
  type EmulatorStateView,
  type ExternalOperationEntry,
  type TaskDetails,
} from './api'
import { psql, queryCount, queryScalar } from './db'

/**
 * Helpers набора WP-03-14 (реальные сбои, перезапуски и восстановление):
 * типизированные обёртки над реальными HTTP API основного backend и консоли
 * владельца, опрос состояний с таймаутом и структурированные запросы к обеим
 * PostgreSQL проектного Compose. Только реальные взаимодействия — никаких
 * заглушек; SQL собирается из литералов UUID прогона вызывающим кодом.
 */

export type ScenarioPreset =
  | 'NORMAL'
  | 'UNAVAILABLE'
  | 'THREE_TEMPORARY_FAILURES'
  | 'LOST_RESPONSE_AFTER_EXECUTION'
  | 'PERMANENT_CONTENT_REJECTION'
  | 'EXECUTION_FAILURE'
  | 'DELAYED_RESULT_10S'
  | 'MANUAL_RESULT_DELIVERY'

export type ExchangeState =
  | 'PENDING_SEND'
  | 'PENDING_RETRY'
  | 'PENDING_RESULT'
  | 'ACTION_REQUIRED'
  | 'MANUALLY_CLOSED'
  | 'PROCESSING_COMPLETED'

export interface OperatorTaskDetails {
  businessTaskId: string
  title: string
  description: string
  initiatorLogin: string
  createdAt: string
  correctedFromTaskId: string | null
  exchangeState: ExchangeState
  actualOutcome: 'NOT_CONFIRMED' | 'SUCCESS' | 'FAILURE'
  lastErrorClass: 'TEMPORARY' | 'PERMANENT_CONTENT' | null
  lastErrorMessage: string | null
  attemptCount: number
  nextAttemptAt: string | null
  acceptConfirmed: boolean
  acceptConfirmedAt: string | null
  manuallyClosed: { closedBy: string; closedAt: string; reason: string } | null
}

export interface DeliveryOperationEntry {
  operationId: string
  businessTaskId: string
  startedAt: string
  finishedAt: string | null
  durationMs: number | null
  outcome: 'ACCEPTED' | 'TEMPORARY_ERROR' | 'PERMANENT_REJECTION'
  requestPayload: Record<string, unknown> | null
  responsePayload: Record<string, unknown> | null
  errorMessage: string | null
  correlationId: string
}

export interface InboundResultEntry {
  resultId: string
  businessTaskId: string
  operationId: string | null
  outcome: 'SUCCESS' | 'FAILURE'
  payload: Record<string, unknown> | null
  occurredAt: string
  receivedAt: string
  receiveSeq: number
  channel: 'CALLBACK' | 'RECONCILIATION'
}

export interface ReconciliationDiscrepancy {
  type: 'MISSING_INBOUND_RESULT' | 'OUTCOME_MISMATCH' | 'EXECUTION_COUNT_MISMATCH'
  businessTaskId: string | null
  resultId: string | null
  detail: string
}

export interface ReconciliationRunView {
  runId: string
  startedAt: string
  finishedAt: string | null
  status: 'RUNNING' | 'COMPLETED' | 'FAILED'
  cursor: string
  fetchedResults: number
  discrepancies: ReconciliationDiscrepancy[]
}

export interface EmulatorResultEntry {
  sequence: number
  resultId: string
  businessTaskId: string
  operationId: string | null
  outcome: 'SUCCESS' | 'FAILURE'
  source: 'EXECUTION' | 'CORRECTED'
  occurredAt: string
  delivery: {
    status: 'PENDING' | 'SCHEDULED_DELAY' | 'HELD' | 'DELIVERED'
    attempts: number
    lastAttemptAt: string | null
    deliveredAt: string | null
  }
}

interface PageOf<T> {
  page: number
  size: number
  totalElements: number
  totalPages: number
  content: T[]
}

function sqlLiteral(value: string): string {
  return `'${value.replaceAll("'", "''")}'`
}

// ---------------------------------------------------------------------------
// Реальные HTTP-действия
// ---------------------------------------------------------------------------

/** Глобально выбирает пресет эмулятора; возвращает подтверждённое состояние. */
export async function setScenario(
  owner: APIRequestContext,
  preset: ScenarioPreset,
): Promise<EmulatorStateView> {
  const result = await sendJson(owner, 'PUT', '/management/api/scenario', {
    data: { scenario: preset },
  })
  expect(result.status, `PUT scenario ${preset} → ${result.status} (${result.raw})`).toBe(200)
  const state = result.body as EmulatorStateView
  expect(state.activeScenario, 'эмулятор подтвердил активный пресет').toBe(preset)
  return state
}

/** Создаёт задание инициатором с уникальным ключом; ожидает 201. */
export async function createTask(
  initiator: APIRequestContext,
  title: string,
  description: string,
): Promise<TaskDetails> {
  const result = await sendJson(initiator, 'POST', '/api/tasks', {
    data: { title, description, draftId: randomUUID() },
    headers: { 'Idempotency-Key': randomUUID() },
  })
  expect(result.status, `создание задания "${title}" → ${result.status} (${result.raw})`).toBe(201)
  return result.body as TaskDetails
}

/** Техническая карточка задания для оператора. */
export async function getOperatorTask(
  operator: APIRequestContext,
  businessTaskId: string,
): Promise<OperatorTaskDetails> {
  return getJson<OperatorTaskDetails>(operator, `/api/operator/tasks/${businessTaskId}`)
}

/** Все операции доставки задания (журнал оператора). */
export async function listOperatorOperations(
  operator: APIRequestContext,
  businessTaskId: string,
): Promise<DeliveryOperationEntry[]> {
  const page = await getJson<PageOf<DeliveryOperationEntry>>(
    operator,
    `/api/operator/tasks/${businessTaskId}/operations?size=100`,
  )
  return page.content
}

/** Все входящие результаты задания в порядке получения. */
export async function listOperatorResults(
  operator: APIRequestContext,
  businessTaskId: string,
): Promise<InboundResultEntry[]> {
  const page = await getJson<PageOf<InboundResultEntry>>(
    operator,
    `/api/operator/tasks/${businessTaskId}/results?size=100`,
  )
  return page.content
}

/** Ручной запуск сверки оператором; ожидает 202 и возвращает представление запуска. */
export async function runManualReconciliation(
  operator: APIRequestContext,
): Promise<ReconciliationRunView> {
  const result = await sendJson(operator, 'POST', '/api/operator/reconciliation/run')
  expect(result.status, `ручная сверка → ${result.status} (${result.raw})`).toBe(202)
  return result.body as ReconciliationRunView
}

/** Ручной retry оператора с новым ключом идемпотентности; ожидает 200. */
export async function retryTaskAsOperator(
  operator: APIRequestContext,
  businessTaskId: string,
): Promise<OperatorTaskDetails> {
  const result = await sendJson(operator, 'POST', `/api/operator/tasks/${businessTaskId}/retry`, {
    headers: { 'Idempotency-Key': randomUUID() },
  })
  expect(result.status, `ручной retry ${businessTaskId} → ${result.status} (${result.raw})`).toBe(200)
  return result.body as OperatorTaskDetails
}

/** Журнал результатов эмулятора по заданию (консоль владельца). */
export async function listEmulatorResults(
  owner: APIRequestContext,
  businessTaskId: string,
): Promise<EmulatorResultEntry[]> {
  const page = await getJson<PageOf<EmulatorResultEntry>>(
    owner,
    `/management/api/results?businessTaskId=${businessTaskId}&size=100`,
  )
  return page.content
}

/** Журнал входящих операций эмулятора по заданию (консоль владельца). */
export async function listEmulatorOperations(
  owner: APIRequestContext,
  businessTaskId: string,
): Promise<ExternalOperationEntry[]> {
  const page = await getJson<PageOf<ExternalOperationEntry>>(
    owner,
    `/management/api/operations?businessTaskId=${businessTaskId}&size=100`,
  )
  return page.content
}

// ---------------------------------------------------------------------------
// Опрос состояний
// ---------------------------------------------------------------------------

export interface WaitOptions {
  timeoutMs: number
  intervalMs?: number
}

/**
 * Опрашивает probe, пока тот не вернёт не-null. Ошибки probe (сетевые сбои
 * во время перезапусков, неготовность состояния) считаются «ещё не готово»;
 * последняя ошибка включается в сообщение таймаута.
 */
export async function waitFor<T>(
  description: string,
  probe: () => Promise<T | null>,
  { timeoutMs, intervalMs = 500 }: WaitOptions,
): Promise<T> {
  const deadline = Date.now() + timeoutMs
  let lastError: string | null = null
  for (;;) {
    try {
      const value = await probe()
      if (value !== null) return value
    } catch (error) {
      lastError = error instanceof Error ? error.message : String(error)
    }
    if (Date.now() > deadline) {
      throw new Error(
        `Таймаут ожидания (${timeoutMs} мс): ${description}` +
          (lastError ? `\nПоследняя ошибка probe: ${lastError}` : ''),
      )
    }
    await new Promise((resolve) => setTimeout(resolve, intervalMs))
  }
}

/** Ждёт техническую карточку, удовлетворяющую условию. */
export async function waitForOperatorTask(
  operator: APIRequestContext,
  businessTaskId: string,
  description: string,
  predicate: (task: OperatorTaskDetails) => boolean,
  timeoutMs: number,
): Promise<OperatorTaskDetails> {
  return waitFor(
    `карточка оператора ${businessTaskId}: ${description}`,
    async () => {
      const task = await getOperatorTask(operator, businessTaskId)
      return predicate(task) ? task : null
    },
    { timeoutMs },
  )
}

/** Ждёт завершённую обработку: обмен PROCESSING_COMPLETED и фактический исход. */
export async function waitForActualOutcome(
  operator: APIRequestContext,
  businessTaskId: string,
  outcome: 'SUCCESS' | 'FAILURE',
  timeoutMs: number,
): Promise<OperatorTaskDetails> {
  return waitForOperatorTask(
    operator,
    businessTaskId,
    `actualOutcome=${outcome}, обмен завершён`,
    (task) => task.actualOutcome === outcome && task.exchangeState === 'PROCESSING_COMPLETED',
    timeoutMs,
  )
}

// ---------------------------------------------------------------------------
// Структурированные запросы к PostgreSQL проектного Compose
// ---------------------------------------------------------------------------

export interface QueueRow {
  exchangeState: ExchangeState
  attemptCount: number
  nextAttemptAtEpoch: number | null
  lastErrorClass: string | null
  lastErrorAtEpoch: number | null
}

/** Строка очереди доставки основной БД; null, если записи нет. */
export async function getQueueRow(businessTaskId: string): Promise<QueueRow | null> {
  const raw = await queryScalar(
    'main-db',
    `SELECT exchange_state || '|' || attempt_count || '|'
            || COALESCE(extract(epoch from next_attempt_at)::text, '') || '|'
            || COALESCE(last_error_class, '') || '|'
            || COALESCE(extract(epoch from last_error_at)::text, '')
     FROM delivery_queue WHERE business_task_id = ${sqlLiteral(businessTaskId)}`,
  )
  if (raw === null) return null
  const [exchangeState, attemptCount, nextAttempt, lastErrorClass, lastErrorAt] = raw.split('|')
  return {
    exchangeState: exchangeState as ExchangeState,
    attemptCount: Number(attemptCount),
    nextAttemptAtEpoch: nextAttempt === '' ? null : Number(nextAttempt),
    lastErrorClass: lastErrorClass === '' ? null : lastErrorClass,
    lastErrorAtEpoch: lastErrorAt === '' ? null : Number(lastErrorAt),
  }
}

export interface EmulatorTaskStats {
  operations: number
  temporaryErrors: number
  permanentRejections: number
  acceptedOperations: number
  executions: number
  results: number
  temporaryFailureCount: number
}

/** Независимые счётчики журналов эмулятора по одному заданию. */
export async function getEmulatorTaskStats(businessTaskId: string): Promise<EmulatorTaskStats> {
  const id = sqlLiteral(businessTaskId)
  const scalar = await queryScalar(
    'emulator-db',
    `SELECT
       (SELECT count(*) FROM incoming_operation io JOIN external_task t ON t.id = io.task_id
         WHERE t.business_task_id = ${id}) || '|' ||
       (SELECT count(*) FROM incoming_operation io JOIN external_task t ON t.id = io.task_id
         WHERE t.business_task_id = ${id} AND io.outcome = 'TEMPORARY_ERROR') || '|' ||
       (SELECT count(*) FROM incoming_operation io JOIN external_task t ON t.id = io.task_id
         WHERE t.business_task_id = ${id} AND io.outcome = 'PERMANENT_REJECTION') || '|' ||
       (SELECT count(*) FROM incoming_operation io JOIN external_task t ON t.id = io.task_id
         WHERE t.business_task_id = ${id} AND io.outcome = 'ACCEPTED') || '|' ||
       (SELECT count(*) FROM execution e JOIN external_task t ON t.id = e.task_id
         WHERE t.business_task_id = ${id}) || '|' ||
       (SELECT count(*) FROM result r JOIN external_task t ON t.id = r.task_id
         WHERE t.business_task_id = ${id}) || '|' ||
       COALESCE((SELECT temporary_failure_count FROM external_task
         WHERE business_task_id = ${id}), 0)`,
  )
  if (scalar === null) throw new Error(`Нет статистики эмулятора для ${businessTaskId}`)
  const [operations, temporaryErrors, permanentRejections, acceptedOperations, executions, results, temporaryFailureCount] =
    scalar.split('|').map(Number)
  return {
    operations,
    temporaryErrors,
    permanentRejections,
    acceptedOperations,
    executions,
    results,
    temporaryFailureCount,
  }
}

export interface EmulatorResultDelivery {
  seq: number
  resultId: string
  outcome: 'SUCCESS' | 'FAILURE'
  deliveryMode: 'AUTOMATIC' | 'MANUAL'
  deliveryStatus: 'PENDING' | 'SCHEDULED_DELAY' | 'HELD' | 'DELIVERED'
  createdAtEpoch: number
  scheduledDeliveryAtEpoch: number | null
  deliveredAtEpoch: number | null
  deliveryAttempts: number
  successfulDeliveryAttempts: number
}

/** Первичный результат задания в эмуляторе с фактическими попытками доставки. */
export async function getEmulatorResultDelivery(
  businessTaskId: string,
): Promise<EmulatorResultDelivery | null> {
  const raw = await queryScalar(
    'emulator-db',
    `SELECT r.seq || '|' || r.result_id || '|' || r.outcome || '|' || r.delivery_mode || '|'
            || r.delivery_status || '|' || extract(epoch from r.created_at)::text || '|'
            || COALESCE(extract(epoch from r.scheduled_delivery_at)::text, '') || '|'
            || COALESCE((SELECT extract(epoch from max(da.finished_at))::text
                          FROM delivery_attempt da WHERE da.result_seq = r.seq
                            AND da.status = 'SUCCESS'), '') || '|'
            || (SELECT count(*) FROM delivery_attempt da WHERE da.result_seq = r.seq) || '|'
            || (SELECT count(*) FROM delivery_attempt da WHERE da.result_seq = r.seq
                  AND da.status = 'SUCCESS')
     FROM result r JOIN external_task t ON t.id = r.task_id
     WHERE t.business_task_id = ${sqlLiteral(businessTaskId)} AND r.source = 'EXECUTION'
     ORDER BY r.seq LIMIT 1`,
  )
  if (raw === null) return null
  const [seq, resultId, outcome, deliveryMode, deliveryStatus, createdAt, scheduledAt, deliveredAt, attempts, successful] =
    raw.split('|')
  return {
    seq: Number(seq),
    resultId,
    outcome: outcome as 'SUCCESS' | 'FAILURE',
    deliveryMode: deliveryMode as 'AUTOMATIC' | 'MANUAL',
    deliveryStatus: deliveryStatus as EmulatorResultDelivery['deliveryStatus'],
    createdAtEpoch: Number(createdAt),
    scheduledDeliveryAtEpoch: scheduledAt === '' ? null : Number(scheduledAt),
    deliveredAtEpoch: deliveredAt === '' ? null : Number(deliveredAt),
    deliveryAttempts: Number(attempts),
    successfulDeliveryAttempts: Number(successful),
  }
}

export interface ReceivedResultRow {
  resultId: string
  source: 'CALLBACK' | 'RECONCILIATION'
  reconciliationRunId: string | null
  outcome: 'SUCCESS' | 'FAILURE'
  receivedAtEpoch: number
}

/** Все получения результатов задания основным приложением (оба канала, дубли включены). */
export async function getReceivedResults(businessTaskId: string): Promise<ReceivedResultRow[]> {
  const stdout = await psql(
    'main-db',
    `SELECT result_id || '|' || source || '|' || COALESCE(reconciliation_run_id::text, '') || '|'
            || outcome || '|' || extract(epoch from received_at)::text
     FROM received_results WHERE business_task_id = ${sqlLiteral(businessTaskId)}
     ORDER BY receive_sequence`,
  )
  return stdout
    .split('\n')
    .filter((line) => line.length > 0)
    .map((line) => {
      const [resultId, source, runId, outcome, receivedAt] = line.split('|')
      return {
        resultId,
        source: source as ReceivedResultRow['source'],
        reconciliationRunId: runId === '' ? null : runId,
        outcome: outcome as ReceivedResultRow['outcome'],
        receivedAtEpoch: Number(receivedAt),
      }
    })
}

/** Текущий курсор сверки основной БД. */
export async function getReconciliationCursor(): Promise<number> {
  const scalar = await queryScalar('main-db', 'SELECT last_external_seq FROM reconciliation_cursor WHERE id = 1')
  if (scalar === null) throw new Error('Курсор сверки не найден')
  return Number(scalar)
}

/** Момент завершения последнего COMPLETED-запуска сверки заданного режима (epoch, секунды). */
export async function getLastRunFinishedAt(mode: 'SCHEDULED' | 'MANUAL'): Promise<number | null> {
  const scalar = await queryScalar(
    'main-db',
    `SELECT extract(epoch from max(finished_at))::text FROM reconciliation_runs
     WHERE mode = '${mode}' AND status = 'COMPLETED'`,
  )
  return scalar === null ? null : Number(scalar)
}

/** Режим и статус запуска сверки по runId; null, если запуск не найден. */
export async function getReconciliationRun(
  runId: string,
): Promise<{ mode: 'SCHEDULED' | 'MANUAL'; status: string; findingCount: number } | null> {
  const scalar = await queryScalar(
    'main-db',
    `SELECT mode || '|' || status || '|' || finding_count FROM reconciliation_runs
     WHERE run_id = ${sqlLiteral(runId)}`,
  )
  if (scalar === null) return null
  const [mode, status, findingCount] = scalar.split('|')
  return { mode: mode as 'SCHEDULED' | 'MANUAL', status, findingCount: Number(findingCount) }
}

/** Расхождения сверки по заданию: тип, статус и запуск. */
export async function getFindingsForTask(
  businessTaskId: string,
): Promise<Array<{ type: string; status: string; runId: string; resultId: string | null }>> {
  const stdout = await psql(
    'main-db',
    `SELECT type || '|' || status || '|' || run_id || '|' || COALESCE(result_id::text, '')
     FROM reconciliation_findings WHERE business_task_id = ${sqlLiteral(businessTaskId)}
     ORDER BY id`,
  )
  return stdout
    .split('\n')
    .filter((line) => line.length > 0)
    .map((line) => {
      const [type, status, runId, resultId] = line.split('|')
      return { type, status, runId, resultId: resultId === '' ? null : resultId }
    })
}

/**
 * Счётчики основных журналов эмулятора. Эти таблицы меняются только реальным
 * входящим обменом (новые задания/операции/исполнения/результаты), поэтому при
 * пустой очереди основного backend стабильны и на сохранённых томах: фоновые
 * повторы доставки старых результатов дописывают только delivery_command,
 * delivery_attempt и external_audit.
 */
export interface EmulatorCoreCounts {
  activePreset: string
  externalTasks: number
  operations: number
  executions: number
  results: number
}

export async function getEmulatorCoreCounts(): Promise<EmulatorCoreCounts> {
  const scalar = await queryScalar(
    'emulator-db',
    `SELECT (SELECT active_preset FROM scenario_state WHERE id = 1) || '|' ||
            (SELECT count(*) FROM external_task) || '|' ||
            (SELECT count(*) FROM incoming_operation) || '|' ||
            (SELECT count(*) FROM execution) || '|' ||
            (SELECT count(*) FROM result)`,
  )
  if (scalar === null) throw new Error('Не удалось прочитать счётчики журналов эмулятора')
  const [activePreset, externalTasks, operations, executions, results] = scalar.split('|')
  return {
    activePreset,
    externalTasks: Number(externalTasks),
    operations: Number(operations),
    executions: Number(executions),
    results: Number(results),
  }
}

/**
 * Дайджест-снапшот журналов эмулятора для проверки сохранности после restart
 * на томах с фоновым обменом. На сохранённых томах диспетчер продолжает
 * повторять недоставимые результаты прошлых прогонов и дописывает
 * delivery_command/delivery_attempt/external_audit, поэтому сравнение
 * глобальных счётчиков некорректно. Вместо этого для каждой таблицы
 * фиксируется диапазон существовавших записей (id <= maxId) и md5-дайджест их
 * содержимого: после restart все записи диапазона обязаны существовать и быть
 * байт-в-байт теми же, а новые append-only записи вне диапазона допустимы.
 * Для таблиц, которые меняет только реальный входящий обмен, дополнительно
 * проверяется отсутствие новых строк вообще.
 */
export interface JournalDigest {
  table: string
  idColumn: string
  appendOnly: boolean
  maxId: number
  rowCount: number
  digest: string
}

interface JournalTable {
  table: string
  idColumn: string
  /** Таблица дописывается фоновым обменом: новые строки вне диапазона допустимы. */
  appendOnly: boolean
  /**
   * Колонки с легальным жизненным циклом, исключаемые из дайджеста: у result
   * фоновая доставка старого результата может перевести delivery_status
   * PENDING → DELIVERED — это не потеря и не порча сохранённой записи.
   */
  excludeColumns: readonly string[]
}

const JOURNAL_TABLES: readonly JournalTable[] = [
  { table: 'external_task', idColumn: 'id', appendOnly: false, excludeColumns: [] },
  { table: 'incoming_operation', idColumn: 'id', appendOnly: false, excludeColumns: [] },
  { table: 'execution', idColumn: 'id', appendOnly: false, excludeColumns: [] },
  { table: 'result', idColumn: 'seq', appendOnly: false, excludeColumns: ['delivery_status'] },
  { table: 'delivery_command', idColumn: 'id', appendOnly: true, excludeColumns: [] },
  { table: 'delivery_attempt', idColumn: 'id', appendOnly: true, excludeColumns: [] },
  { table: 'external_audit', idColumn: 'id', appendOnly: true, excludeColumns: [] },
]

const sleepMs = (ms: number) => new Promise((resolve) => setTimeout(resolve, ms))

/** Дайджест строк table с id <= maxId одним statement (единый снапшот READ COMMITTED). */
async function digestJournalRange(
  config: JournalTable,
  maxId: number,
): Promise<{ rowCount: number; digest: string }> {
  const rowJson = [`row_to_json(t)::jsonb`, ...config.excludeColumns.map((c) => `- '${c}'`)].join(' ')
  const scalar = await queryScalar(
    'emulator-db',
    `SELECT count(*) || '|' || COALESCE(md5(string_agg(row_hash, '' ORDER BY ${config.idColumn})), '')
     FROM (SELECT ${config.idColumn}, md5((${rowJson})::text) AS row_hash
           FROM ${config.table} t WHERE ${config.idColumn} <= ${maxId}) s`,
  )
  if (scalar === null) throw new Error(`Не удалось вычислить дайджест журнала ${config.table}`)
  const separator = scalar.indexOf('|')
  return { rowCount: Number(scalar.slice(0, separator)), digest: scalar.slice(separator + 1) }
}

/**
 * Снапшот всех журналов эмулятора. Дайджест фиксированного диапазона читается
 * дважды с паузой: совпадение подряд означает, что транзакции, начавшиеся до
 * снапшота, завершились и диапазон стабилен (диспетчер доставки пишет
 * короткими транзакциями, а новые строки всегда получают id > maxId).
 */
export async function snapshotEmulatorJournals(): Promise<JournalDigest[]> {
  const snapshots: JournalDigest[] = []
  for (const config of JOURNAL_TABLES) {
    const maxScalar = await queryScalar(
      'emulator-db',
      `SELECT COALESCE(max(${config.idColumn}), 0) FROM ${config.table}`,
    )
    if (maxScalar === null) throw new Error(`Не удалось прочитать max(${config.idColumn}) журнала ${config.table}`)
    const maxId = Number(maxScalar)
    let stable = await digestJournalRange(config, maxId)
    let stabilized = false
    for (let attempt = 0; attempt < 10 && !stabilized; attempt++) {
      await sleepMs(400)
      const next = await digestJournalRange(config, maxId)
      stabilized = next.rowCount === stable.rowCount && next.digest === stable.digest
      stable = next
    }
    if (!stabilized) {
      throw new Error(`Дайджест журнала ${config.table} не стабилизировался: фоновые изменения старых записей`)
    }
    snapshots.push({
      table: config.table,
      idColumn: config.idColumn,
      appendOnly: config.appendOnly,
      maxId,
      rowCount: stable.rowCount,
      digest: stable.digest,
    })
  }
  return snapshots
}

/**
 * Проверка сохранности журналов после перезапуска: каждая запись снапшота
 * существует и не изменена (rowCount и дайджест диапазона совпадают); для
 * таблиц реального обмена также отсутствуют новые строки. Append-only записи
 * фонового обмена за пределами диапазона допустимы и не проверяются.
 */
export async function expectEmulatorJournalsPreserved(snapshots: JournalDigest[]): Promise<void> {
  for (const snapshot of snapshots) {
    const config = JOURNAL_TABLES.find((entry) => entry.table === snapshot.table)
    if (!config) throw new Error(`Неизвестный журнал снапшота: ${snapshot.table}`)
    const current = await digestJournalRange(config, snapshot.maxId)
    expect(
      current.rowCount,
      `журнал ${snapshot.table}: записи до restart не удалены`,
    ).toBe(snapshot.rowCount)
    expect(
      current.digest,
      `журнал ${snapshot.table}: записи до restart не изменены`,
    ).toBe(snapshot.digest)
    if (!snapshot.appendOnly) {
      const totalScalar = await queryScalar('emulator-db', `SELECT count(*) FROM ${snapshot.table}`)
      expect(
        Number(totalScalar),
        `журнал ${snapshot.table}: новых записей вне реального обмена нет`,
      ).toBe(snapshot.rowCount)
    }
  }
}

/** Число заданий основной БД с точным названием (контроль отсутствия дублей). */
export async function countTasksByTitle(title: string): Promise<number> {
  return queryCount('main-db', `tasks WHERE title = ${sqlLiteral(title)}`)
}

/** Число событий истории задания заданного типа. */
export async function countHistoryEvents(businessTaskId: string, eventType: string): Promise<number> {
  return queryCount(
    'main-db',
    `task_history WHERE business_task_id = ${sqlLiteral(businessTaskId)}
     AND event_type = ${sqlLiteral(eventType)}`,
  )
}
