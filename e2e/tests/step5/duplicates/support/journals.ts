import { psql } from '../../../support/db'

/**
 * Package-helpers пакета WP-05-07 (П12: дубли, исправленный результат и
 * обратный порядок на итоговом состоянии). Полные снапшоты журналов основной
 * БД для доказательства неизменности прежних записей (П12.6): каждая строка
 * читается как JSON-объект (json_build_object), поэтому сравнение не зависит
 * от разделителей и экранирования psql. Общие helpers (support/db) не
 * изменяются; SQL — только SELECT для независимой проверки, значения —
 * литералы из уникальных UUID прогона вызывающим кодом.
 */

function sqlLiteral(value: string): string {
  return `'${value.replaceAll("'", "''")}'`
}

/** Полная строка журнала получений результатов основной БД. */
export interface ReceivedResultRow {
  id: number
  resultId: string
  operationId: string | null
  resultOrigin: 'EXECUTION' | 'CORRECTED'
  externalSeq: number
  outcome: 'SUCCESS' | 'FAILURE'
  payload: Record<string, unknown> | null
  errorMessage: string | null
  occurredAtEpoch: number
  receivedAtEpoch: number
  receiveSeq: number
  source: 'CALLBACK' | 'RECONCILIATION'
  correlationId: string | null
  reconciliationRunId: string | null
}

/**
 * Все получения результатов задания в порядке receive_sequence со всеми
 * колонками: повторное чтение обязано вернуть байт-в-байт те же строки для
 * прежних записей (журнал append-only, дубли и пересечения каналов — новые
 * строки, а не изменение старых).
 */
export async function snapshotReceivedResultRows(
  businessTaskId: string,
): Promise<ReceivedResultRow[]> {
  const stdout = await psql(
    'main-db',
    `SELECT json_build_object(
       'id', id,
       'resultId', result_id,
       'operationId', operation_id,
       'resultOrigin', result_origin,
       'externalSeq', external_seq,
       'outcome', outcome,
       'payload', payload,
       'errorMessage', error_message,
       'occurredAtEpoch', extract(epoch from occurred_at),
       'receivedAtEpoch', extract(epoch from received_at),
       'receiveSeq', receive_sequence,
       'source', source,
       'correlationId', correlation_id,
       'reconciliationRunId', reconciliation_run_id
     )::text
     FROM received_results WHERE business_task_id = ${sqlLiteral(businessTaskId)}
     ORDER BY receive_sequence`,
  )
  return parseJsonLines<ReceivedResultRow>(stdout)
}

/** Полная строка истории задания с логином автора (null для системных событий). */
export interface TaskHistoryRow {
  id: number
  eventType: string
  occurredAtEpoch: number
  actorKind: string
  actorLogin: string | null
  reason: string | null
  operationId: string | null
  receivedResultId: number | null
  runId: string | null
  detail: Record<string, unknown> | null
}

/**
 * Все события истории задания в порядке id со всеми колонками: прежние
 * события не переписываются и не удаляются последующими получениями
 * результатов, история только пополняется.
 */
export async function snapshotTaskHistoryRows(businessTaskId: string): Promise<TaskHistoryRow[]> {
  const stdout = await psql(
    'main-db',
    `SELECT json_build_object(
       'id', h.id,
       'eventType', h.event_type,
       'occurredAtEpoch', extract(epoch from h.occurred_at),
       'actorKind', h.actor_kind,
       'actorLogin', u.login,
       'reason', h.reason,
       'operationId', h.operation_id,
       'receivedResultId', h.received_result_id,
       'runId', h.run_id,
       'detail', h.detail
     )::text
     FROM task_history h LEFT JOIN users u ON u.id = h.actor_id
     WHERE h.business_task_id = ${sqlLiteral(businessTaskId)}
     ORDER BY h.id`,
  )
  return parseJsonLines<TaskHistoryRow>(stdout)
}

/** Каждая непустая строка stdout — отдельный JSON-объект (jsonb::text однострочный). */
function parseJsonLines<T>(stdout: string): T[] {
  return stdout
    .split('\n')
    .filter((line) => line.length > 0)
    .map((line) => JSON.parse(line) as T)
}
