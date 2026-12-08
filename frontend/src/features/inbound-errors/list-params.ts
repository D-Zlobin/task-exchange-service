import type { InboundErrorClass, InboundErrorListParams, InboundErrorListSort, InboundErrorStatus } from './api'

export const INBOUND_ERROR_STATUSES: readonly InboundErrorStatus[] = ['OPEN', 'RESOLVED']

export const INBOUND_ERROR_CLASSES: readonly InboundErrorClass[] = [
  'MALFORMED_PAYLOAD',
  'UNKNOWN_BUSINESS_TASK',
  'TEMPORARILY_UNPROCESSABLE',
  'UNAUTHENTICATED',
]

export const DEFAULT_INBOUND_ERROR_SORT: InboundErrorListSort = 'receivedAt,desc'

const UUID_PATTERN = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i

export function isInboundErrorStatus(value: string): value is InboundErrorStatus {
  return (INBOUND_ERROR_STATUSES as readonly string[]).includes(value)
}

export function isInboundErrorClass(value: string): value is InboundErrorClass {
  return (INBOUND_ERROR_CLASSES as readonly string[]).includes(value)
}

export function isInboundErrorListSort(value: string): value is InboundErrorListSort {
  return value === 'receivedAt,desc' || value === 'receivedAt,asc'
}

/** Фильтр по заданию принимает только UUID контракта; остальное не отправляется. */
export function isBusinessTaskIdFilter(value: string): boolean {
  return UUID_PATTERN.test(value)
}

/**
 * Восстанавливает параметры реестра входящих ошибок из query-строки адреса.
 * Недопустимые значения опускаются к значениям по умолчанию, чтобы сломанный
 * адрес не превращался в ошибку сервера.
 */
export function parseInboundErrorListParams(searchParams: URLSearchParams): InboundErrorListParams {
  const rawStatus = searchParams.get('status') ?? ''
  const rawErrorClass = searchParams.get('errorClass') ?? ''
  const businessTaskId = searchParams.get('businessTaskId')?.trim() ?? ''
  const query = searchParams.get('query')?.trim() ?? ''
  const rawSort = searchParams.get('sort') ?? DEFAULT_INBOUND_ERROR_SORT
  const rawPage = Number(searchParams.get('page') ?? '0')
  return {
    status: isInboundErrorStatus(rawStatus) ? rawStatus : '',
    errorClass: isInboundErrorClass(rawErrorClass) ? rawErrorClass : '',
    businessTaskId: isBusinessTaskIdFilter(businessTaskId) ? businessTaskId : '',
    query,
    sort: isInboundErrorListSort(rawSort) ? rawSort : DEFAULT_INBOUND_ERROR_SORT,
    page: Number.isInteger(rawPage) && rawPage >= 0 ? rawPage : 0,
  }
}

/** Собирает query-строку реестра; значения по умолчанию в адрес не пишутся. */
export function buildInboundErrorListSearch(params: InboundErrorListParams): URLSearchParams {
  const next = new URLSearchParams()
  if (params.status) {
    next.set('status', params.status)
  }
  if (params.errorClass) {
    next.set('errorClass', params.errorClass)
  }
  if (params.businessTaskId) {
    next.set('businessTaskId', params.businessTaskId)
  }
  if (params.query) {
    next.set('query', params.query)
  }
  if (params.sort !== DEFAULT_INBOUND_ERROR_SORT) {
    next.set('sort', params.sort)
  }
  if (params.page > 0) {
    next.set('page', String(params.page))
  }
  return next
}
