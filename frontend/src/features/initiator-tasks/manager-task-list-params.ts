import type { ActualOutcome, ExchangeState, ManagerTaskListParams, TaskListSort } from './api'
import { localInputValueToUtcIso, utcIsoToLocalInputValue } from '../operator-tasks/task-list-params'

export { localInputValueToUtcIso, utcIsoToLocalInputValue }

export const MANAGER_EXCHANGE_STATES: readonly ExchangeState[] = [
  'PENDING_SEND',
  'PENDING_RETRY',
  'PENDING_RESULT',
  'ACTION_REQUIRED',
  'MANUALLY_CLOSED',
  'PROCESSING_COMPLETED',
]

export const MANAGER_ACTUAL_OUTCOMES: readonly ActualOutcome[] = [
  'NOT_CONFIRMED',
  'SUCCESS',
  'FAILURE',
]

export const MANAGER_DEFAULT_SORT: TaskListSort = 'createdAt,desc'

export function isExchangeState(value: string): value is ExchangeState {
  return (MANAGER_EXCHANGE_STATES as readonly string[]).includes(value)
}

export function isActualOutcome(value: string): value is ActualOutcome {
  return (MANAGER_ACTUAL_OUTCOMES as readonly string[]).includes(value)
}

export function isManagerTaskListSort(value: string): value is TaskListSort {
  return value === 'createdAt,desc' || value === 'createdAt,asc'
}

/**
 * Восстанавливает параметры общего реестра руководителя из query-строки
 * адреса. Недопустимые значения опускаются к значениям по умолчанию, чтобы
 * сломанный адрес не превращался в ошибку сервера.
 */
export function parseManagerTaskListParams(searchParams: URLSearchParams): ManagerTaskListParams {
  const query = searchParams.get('query')?.trim() ?? ''
  const rawExchangeState = searchParams.get('exchangeState') ?? ''
  const rawActualOutcome = searchParams.get('actualOutcome') ?? ''
  const initiator = searchParams.get('initiator')?.trim() ?? ''
  const from = searchParams.get('from')?.trim() ?? ''
  const to = searchParams.get('to')?.trim() ?? ''
  const rawSort = searchParams.get('sort') ?? MANAGER_DEFAULT_SORT
  const rawPage = Number(searchParams.get('page') ?? '0')
  return {
    query,
    exchangeState: isExchangeState(rawExchangeState) ? rawExchangeState : '',
    actualOutcome: isActualOutcome(rawActualOutcome) ? rawActualOutcome : '',
    initiator,
    from: isUtcDateTime(from) ? from : '',
    to: isUtcDateTime(to) ? to : '',
    sort: isManagerTaskListSort(rawSort) ? rawSort : MANAGER_DEFAULT_SORT,
    page: Number.isInteger(rawPage) && rawPage >= 0 ? rawPage : 0,
  }
}

/** Собирает query-строку реестра; значения по умолчанию в адрес не пишутся. */
export function buildManagerTaskListSearch(params: ManagerTaskListParams): URLSearchParams {
  const next = new URLSearchParams()
  if (params.query) {
    next.set('query', params.query)
  }
  if (params.exchangeState) {
    next.set('exchangeState', params.exchangeState)
  }
  if (params.actualOutcome) {
    next.set('actualOutcome', params.actualOutcome)
  }
  if (params.initiator) {
    next.set('initiator', params.initiator)
  }
  if (params.from) {
    next.set('from', params.from)
  }
  if (params.to) {
    next.set('to', params.to)
  }
  if (params.sort !== MANAGER_DEFAULT_SORT) {
    next.set('sort', params.sort)
  }
  if (params.page > 0) {
    next.set('page', String(params.page))
  }
  return next
}

function isUtcDateTime(value: string): boolean {
  return value !== '' && !Number.isNaN(new Date(value).getTime())
}
