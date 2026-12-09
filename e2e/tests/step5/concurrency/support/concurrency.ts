import { randomUUID } from 'node:crypto'
import { expect, type APIRequestContext } from '@playwright/test'
import { sendJson, type TaskDetails } from '../../../support/api'
import { psql, queryCount, queryScalar } from '../../../support/db'
import {
  getLastRunFinishedAt,
  waitFor,
  type ExchangeState,
} from '../../../support/delivery'

/**
 * Helpers пакета WP-05-08 (П14 — конкурентность на итоговом состоянии):
 * структурированные запросы чтения к обеим PostgreSQL проектного Compose
 * (журнал операций с триггерами, полная строка очереди с ручным триггером,
 * получения результатов с receive_sequence, ключи действий, сводки прогона)
 * и создание задания с явным ключом идемпотентности для гонок. Общие helpers
 * (support/api, support/db, support/delivery, integration/support) не
 * изменяются; все SQL-значения — литералы из уникальных UUID прогона.
 */

function sqlLiteral(value: string): string {
  return `'${value.replaceAll("'", "''")}'`
}

// ---------------------------------------------------------------------------
// Создание задания с явным ключом (для последующих проверок creation_keys)
// ---------------------------------------------------------------------------

export interface CreatedTask {
  details: TaskDetails
  key: string
}

/** Создаёт задание инициатором с заданным ключом идемпотентности; ожидает 201. */
export async function createTaskWithKey(
  initiator: APIRequestContext,
  title: string,
  description: string,
  idempotencyKey: string = randomUUID(),
): Promise<CreatedTask> {
  const result = await sendJson(initiator, 'POST', '/api/tasks', {
    data: { title, description, draftId: randomUUID() },
    headers: { 'Idempotency-Key': idempotencyKey },
  })
  expect(result.status, `создание задания "${title}" → ${result.status} (${result.raw})`).toBe(201)
  return { details: result.body as TaskDetails, key: idempotencyKey }
}

// ---------------------------------------------------------------------------
// Журнал операций доставки основной БД (delivery_operations)
// ---------------------------------------------------------------------------

export interface OperationJournalRow {
  operationId: string
  attemptNo: number
  trigger: 'SCHEDULER' | 'MANUAL_RETRY'
  operatorLogin: string | null
  sentAtEpoch: number
  correlationId: string
  responseStatus: string | null
}

/** Все физические операции задания в порядке attempt_no. */
export async function listOperationJournal(businessTaskId: string): Promise<OperationJournalRow[]> {
  const stdout = await psql(
    'main-db',
    `SELECT d.operation_id || '|' || d.attempt_no || '|' || d.trigger || '|'
            || COALESCE(u.login, '') || '|' || extract(epoch from d.sent_at)::text || '|'
            || d.correlation_id || '|' || COALESCE(d.response_status, '')
     FROM delivery_operations d LEFT JOIN users u ON u.id = d.operator_id
     WHERE d.business_task_id = ${sqlLiteral(businessTaskId)}
     ORDER BY d.attempt_no`,
  )
  return stdout
    .split('\n')
    .filter((line) => line.length > 0)
    .map((line) => {
      const [operationId, attemptNo, trigger, operatorLogin, sentAt, correlationId, responseStatus] =
        line.split('|')
      return {
        operationId,
        attemptNo: Number(attemptNo),
        trigger: trigger as OperationJournalRow['trigger'],
        operatorLogin: operatorLogin === '' ? null : operatorLogin,
        sentAtEpoch: Number(sentAt),
        correlationId,
        responseStatus: responseStatus === '' ? null : responseStatus,
      }
    })
}

/** Момент последней физической отправки задания (epoch, секунды); null — отправок не было. */
export async function getMaxOperationSentAtEpoch(businessTaskId: string): Promise<number | null> {
  const scalar = await queryScalar(
    'main-db',
    `SELECT extract(epoch from max(sent_at))::text FROM delivery_operations
     WHERE business_task_id = ${sqlLiteral(businessTaskId)}`,
  )
  return scalar === null ? null : Number(scalar)
}

// ---------------------------------------------------------------------------
// Полная строка очереди (включая сохранённый ручной триггер V5)
// ---------------------------------------------------------------------------

export interface QueueRowFull {
  exchangeState: ExchangeState
  attemptCount: number
  nextAttemptAtEpoch: number | null
  pendingTrigger: 'MANUAL_RETRY' | null
  pendingOperatorId: string | null
}

/** Строка очереди доставки со служебными колонками ручного триггера; null, если записи нет. */
export async function getQueueRowFull(businessTaskId: string): Promise<QueueRowFull | null> {
  const raw = await queryScalar(
    'main-db',
    `SELECT exchange_state || '|' || attempt_count || '|'
            || COALESCE(extract(epoch from next_attempt_at)::text, '') || '|'
            || COALESCE(pending_trigger, '') || '|'
            || COALESCE(pending_operator_id::text, '')
     FROM delivery_queue WHERE business_task_id = ${sqlLiteral(businessTaskId)}`,
  )
  if (raw === null) return null
  const [exchangeState, attemptCount, nextAttempt, pendingTrigger, pendingOperatorId] = raw.split('|')
  return {
    exchangeState: exchangeState as ExchangeState,
    attemptCount: Number(attemptCount),
    nextAttemptAtEpoch: nextAttempt === '' ? null : Number(nextAttempt),
    pendingTrigger: pendingTrigger === '' ? null : (pendingTrigger as 'MANUAL_RETRY'),
    pendingOperatorId: pendingOperatorId === '' ? null : pendingOperatorId,
  }
}

// ---------------------------------------------------------------------------
// Получения результатов с внутренними идентификаторами (received_results)
// ---------------------------------------------------------------------------

export interface ReceiptRowFull {
  id: number
  resultId: string
  source: 'CALLBACK' | 'RECONCILIATION'
  receiveSequence: number
  reconciliationRunId: string | null
  outcome: 'SUCCESS' | 'FAILURE'
}

/** Все получения результатов задания в монотонном порядке БД (оба канала, дубли включены). */
export async function listReceiptsFull(businessTaskId: string): Promise<ReceiptRowFull[]> {
  const stdout = await psql(
    'main-db',
    `SELECT id || '|' || result_id || '|' || source || '|' || receive_sequence || '|'
            || COALESCE(reconciliation_run_id::text, '') || '|' || outcome
     FROM received_results WHERE business_task_id = ${sqlLiteral(businessTaskId)}
     ORDER BY receive_sequence`,
  )
  return stdout
    .split('\n')
    .filter((line) => line.length > 0)
    .map((line) => {
      const [id, resultId, source, receiveSequence, runId, outcome] = line.split('|')
      return {
        id: Number(id),
        resultId,
        source: source as ReceiptRowFull['source'],
        receiveSequence: Number(receiveSequence),
        reconciliationRunId: runId === '' ? null : runId,
        outcome: outcome as ReceiptRowFull['outcome'],
      }
    })
}

/** Указатель актуального результата (tasks.latest_received_result_id); null — результата нет. */
export async function getActualPointerReceiptId(businessTaskId: string): Promise<number | null> {
  const scalar = await queryScalar(
    'main-db',
    `SELECT latest_received_result_id FROM tasks
     WHERE business_task_id = ${sqlLiteral(businessTaskId)}`,
  )
  return scalar === null ? null : Number(scalar)
}

// ---------------------------------------------------------------------------
// Ключи действий и сводки прогона
// ---------------------------------------------------------------------------

/** Общее число израсходованных ключей действия по заданию (все ключи оператора). */
export async function countActionKeysForTask(
  businessTaskId: string,
  action: 'RETRY' | 'MANUAL_CLOSE',
): Promise<number> {
  const scalar = await queryScalar(
    'main-db',
    `SELECT count(*) FROM action_keys
     WHERE action = ${sqlLiteral(action)} AND subject_task_id = ${sqlLiteral(businessTaskId)}`,
  )
  if (scalar === null) throw new Error('count(*) по action_keys вернул пустой результат')
  return Number(scalar)
}

/** Задание, привязанное к ключу создания инициатора; null — ключ не расходован. */
export async function getCreationKeyTaskId(
  initiatorId: string,
  idempotencyKey: string,
): Promise<string | null> {
  return queryScalar(
    'main-db',
    `SELECT business_task_id FROM creation_keys
     WHERE initiator_id = ${sqlLiteral(initiatorId)} AND idempotency_key = ${sqlLiteral(idempotencyKey)}`,
  )
}

/** Число заданий прогона по префиксу названия (фрагмент — литерал без спецсимволов LIKE). */
export async function countRunTasks(titleFragment: string): Promise<number> {
  return queryCount('main-db', `tasks WHERE title LIKE ${sqlLiteral(`${titleFragment}%`)}`)
}

/** Названия прогона, встречающиеся больше одного раза (контроль дублей заданий). */
export async function listDuplicateRunTitles(titleFragment: string): Promise<string[]> {
  const stdout = await psql(
    'main-db',
    `SELECT title FROM tasks WHERE title LIKE ${sqlLiteral(`${titleFragment}%`)}
     GROUP BY title HAVING count(*) > 1`,
  )
  return stdout.split('\n').filter((line) => line.length > 0)
}

// ---------------------------------------------------------------------------
// Синхронизация с плановой сверкой
// ---------------------------------------------------------------------------

/**
 * Ждёт завершения свежего планового запуска сверки (epoch, секунды): окно до
 * следующего тика (~5 с) позволяет ручному запуску первым увидеть результат.
 * Паттерн синхронизации — как в delivery-resilience (WP-03-14, тест 9).
 */
export async function waitFreshScheduledRun(timeoutMs = 20_000): Promise<number> {
  const previous = await getLastRunFinishedAt('SCHEDULED')
  return waitFor(
    'свежий плановый запуск сверки',
    async () => {
      const latest = await getLastRunFinishedAt('SCHEDULED')
      return latest !== null && (previous === null || latest > previous) ? latest : null
    },
    { timeoutMs, intervalMs: 200 },
  )
}
