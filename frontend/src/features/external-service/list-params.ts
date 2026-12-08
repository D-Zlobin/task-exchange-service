import type {
  AuditAction,
  DeliveryStatus,
  ExecutionOutcome,
  ExternalAuditParams,
  ExternalAuditSort,
  ExternalExecutionsParams,
  ExternalExecutionsSort,
  ExternalOperationsParams,
  ExternalOperationsSort,
  ExternalResultsParams,
  ExternalResultsSort,
  ExternalTaskListParams,
  ExternalTaskListSort,
  ExternalTaskStatus,
  OperationOutcome,
  ResultOutcome,
  ResultSource,
} from './api'

export const EXTERNAL_TASK_STATUSES: readonly ExternalTaskStatus[] = [
  'NOT_ACCEPTED',
  'ACCEPTED',
  'REJECTED_CONTENT',
  'EXECUTION_SUCCEEDED',
  'EXECUTION_FAILED',
]

export const OPERATION_OUTCOMES: readonly OperationOutcome[] = [
  'ACCEPTED',
  'TEMPORARY_ERROR',
  'PERMANENT_REJECTION',
]

export const EXECUTION_OUTCOMES: readonly ExecutionOutcome[] = ['SUCCESS', 'FAILURE']

export const RESULT_OUTCOMES: readonly ResultOutcome[] = ['SUCCESS', 'FAILURE']

export const RESULT_SOURCES: readonly ResultSource[] = ['EXECUTION', 'CORRECTED']

export const DELIVERY_STATUSES: readonly DeliveryStatus[] = [
  'PENDING',
  'SCHEDULED_DELAY',
  'HELD',
  'DELIVERED',
]

export const AUDIT_ACTIONS: readonly AuditAction[] = [
  'SCENARIO_CHANGED',
  'CORRECTED_RESULT_CREATED',
  'RESULTS_RELEASED',
  'RESULT_DELIVERED',
]

export const DEFAULT_TASK_LIST_SORT: ExternalTaskListSort = 'createdAt,desc'
export const DEFAULT_OPERATIONS_SORT: ExternalOperationsSort = 'receivedAt,desc'
export const DEFAULT_EXECUTIONS_SORT: ExternalExecutionsSort = 'occurredAt,desc'
export const DEFAULT_RESULTS_SORT: ExternalResultsSort = 'sequence,desc'
export const DEFAULT_AUDIT_SORT: ExternalAuditSort = 'occurredAt,desc'

const EXTERNAL_TASK_LIST_SORTS: readonly ExternalTaskListSort[] = [
  'createdAt,desc',
  'createdAt,asc',
  'businessTaskId,asc',
]
const EXTERNAL_OPERATIONS_SORTS: readonly ExternalOperationsSort[] = [
  'receivedAt,desc',
  'receivedAt,asc',
  'operationId,asc',
]
const EXTERNAL_EXECUTIONS_SORTS: readonly ExternalExecutionsSort[] = [
  'occurredAt,desc',
  'occurredAt,asc',
  'executionId,asc',
]
const EXTERNAL_RESULTS_SORTS: readonly ExternalResultsSort[] = [
  'sequence,desc',
  'sequence,asc',
  'occurredAt,desc',
]
const EXTERNAL_AUDIT_SORTS: readonly ExternalAuditSort[] = ['occurredAt,desc', 'occurredAt,asc', 'auditId,desc']

const UUID_PATTERN = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i

/** Фильтр по заданию принимает только UUID контракта; остальное не отправляется. */
export function isBusinessTaskIdFilter(value: string): boolean {
  return UUID_PATTERN.test(value)
}

function parseEnum<T extends string>(value: string, allowed: readonly T[]): T | '' {
  return (allowed as readonly string[]).includes(value) ? (value as T) : ''
}

function parseSort<T extends string>(value: string, allowed: readonly T[], fallback: T): T {
  return (allowed as readonly string[]).includes(value) ? (value as T) : fallback
}

function parsePage(searchParams: URLSearchParams): number {
  const rawPage = Number(searchParams.get('page') ?? '0')
  return Number.isInteger(rawPage) && rawPage >= 0 ? rawPage : 0
}

function buildSearch(
  entries: Array<[string, string | number]>,
  sort: string,
  defaultSort: string,
  page: number,
): URLSearchParams {
  const next = new URLSearchParams()
  for (const [key, value] of entries) {
    if (value !== '') {
      next.set(key, String(value))
    }
  }
  if (sort !== defaultSort) {
    next.set('sort', sort)
  }
  if (page > 0) {
    next.set('page', String(page))
  }
  return next
}

/**
 * Восстанавливает параметры внешних реестров из query-строки адреса.
 * Недопустимые значения опускаются к значениям по умолчанию, чтобы сломанный
 * адрес не превращался в ошибку сервера. Сборщики search не пишут значения
 * по умолчанию в адрес.
 */
export function parseExternalTaskListParams(searchParams: URLSearchParams): ExternalTaskListParams {
  return {
    query: searchParams.get('query')?.trim() ?? '',
    status: parseEnum(searchParams.get('status') ?? '', EXTERNAL_TASK_STATUSES),
    sort: parseSort(searchParams.get('sort') ?? DEFAULT_TASK_LIST_SORT, EXTERNAL_TASK_LIST_SORTS, DEFAULT_TASK_LIST_SORT),
    page: parsePage(searchParams),
  }
}

export function buildExternalTaskListSearch(params: ExternalTaskListParams): URLSearchParams {
  return buildSearch(
    [
      ['query', params.query],
      ['status', params.status],
    ],
    params.sort,
    DEFAULT_TASK_LIST_SORT,
    params.page,
  )
}

function parseBusinessTaskId(searchParams: URLSearchParams): string {
  const businessTaskId = searchParams.get('businessTaskId')?.trim() ?? ''
  return isBusinessTaskIdFilter(businessTaskId) ? businessTaskId : ''
}

export function parseExternalOperationsParams(searchParams: URLSearchParams): ExternalOperationsParams {
  return {
    businessTaskId: parseBusinessTaskId(searchParams),
    outcome: parseEnum(searchParams.get('outcome') ?? '', OPERATION_OUTCOMES),
    sort: parseSort(searchParams.get('sort') ?? DEFAULT_OPERATIONS_SORT, EXTERNAL_OPERATIONS_SORTS, DEFAULT_OPERATIONS_SORT),
    page: parsePage(searchParams),
  }
}

export function buildExternalOperationsSearch(params: ExternalOperationsParams): URLSearchParams {
  return buildSearch(
    [
      ['businessTaskId', params.businessTaskId],
      ['outcome', params.outcome],
    ],
    params.sort,
    DEFAULT_OPERATIONS_SORT,
    params.page,
  )
}

export function parseExternalExecutionsParams(searchParams: URLSearchParams): ExternalExecutionsParams {
  return {
    businessTaskId: parseBusinessTaskId(searchParams),
    outcome: parseEnum(searchParams.get('outcome') ?? '', EXECUTION_OUTCOMES),
    sort: parseSort(searchParams.get('sort') ?? DEFAULT_EXECUTIONS_SORT, EXTERNAL_EXECUTIONS_SORTS, DEFAULT_EXECUTIONS_SORT),
    page: parsePage(searchParams),
  }
}

export function buildExternalExecutionsSearch(params: ExternalExecutionsParams): URLSearchParams {
  return buildSearch(
    [
      ['businessTaskId', params.businessTaskId],
      ['outcome', params.outcome],
    ],
    params.sort,
    DEFAULT_EXECUTIONS_SORT,
    params.page,
  )
}

export function parseExternalResultsParams(searchParams: URLSearchParams): ExternalResultsParams {
  return {
    businessTaskId: parseBusinessTaskId(searchParams),
    outcome: parseEnum(searchParams.get('outcome') ?? '', RESULT_OUTCOMES),
    source: parseEnum(searchParams.get('source') ?? '', RESULT_SOURCES),
    deliveryStatus: parseEnum(searchParams.get('deliveryStatus') ?? '', DELIVERY_STATUSES),
    sort: parseSort(searchParams.get('sort') ?? DEFAULT_RESULTS_SORT, EXTERNAL_RESULTS_SORTS, DEFAULT_RESULTS_SORT),
    page: parsePage(searchParams),
  }
}

export function buildExternalResultsSearch(params: ExternalResultsParams): URLSearchParams {
  return buildSearch(
    [
      ['businessTaskId', params.businessTaskId],
      ['outcome', params.outcome],
      ['source', params.source],
      ['deliveryStatus', params.deliveryStatus],
    ],
    params.sort,
    DEFAULT_RESULTS_SORT,
    params.page,
  )
}

export function parseExternalAuditParams(searchParams: URLSearchParams): ExternalAuditParams {
  return {
    action: parseEnum(searchParams.get('action') ?? '', AUDIT_ACTIONS),
    sort: parseSort(searchParams.get('sort') ?? DEFAULT_AUDIT_SORT, EXTERNAL_AUDIT_SORTS, DEFAULT_AUDIT_SORT),
    page: parsePage(searchParams),
  }
}

export function buildExternalAuditSearch(params: ExternalAuditParams): URLSearchParams {
  return buildSearch([['action', params.action]], params.sort, DEFAULT_AUDIT_SORT, params.page)
}
