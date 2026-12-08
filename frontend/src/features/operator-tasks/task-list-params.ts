import type {
  ActualOutcome,
  ErrorClass,
  ExchangeState,
  OperatorTaskListParams,
  OperatorTaskListSort,
} from './api'

export const OPERATOR_EXCHANGE_STATES: readonly ExchangeState[] = [
  'PENDING_SEND',
  'PENDING_RETRY',
  'PENDING_RESULT',
  'ACTION_REQUIRED',
  'MANUALLY_CLOSED',
  'PROCESSING_COMPLETED',
]

export const OPERATOR_ACTUAL_OUTCOMES: readonly ActualOutcome[] = [
  'NOT_CONFIRMED',
  'SUCCESS',
  'FAILURE',
]

export const OPERATOR_ERROR_CLASSES: readonly ErrorClass[] = ['TEMPORARY', 'PERMANENT_CONTENT']

export const DEFAULT_SORT: OperatorTaskListSort = 'createdAt,desc'

export function isExchangeState(value: string): value is ExchangeState {
  return (OPERATOR_EXCHANGE_STATES as readonly string[]).includes(value)
}

export function isActualOutcome(value: string): value is ActualOutcome {
  return (OPERATOR_ACTUAL_OUTCOMES as readonly string[]).includes(value)
}

export function isErrorClass(value: string): value is ErrorClass {
  return (OPERATOR_ERROR_CLASSES as readonly string[]).includes(value)
}

export function isOperatorTaskListSort(value: string): value is OperatorTaskListSort {
  return value === 'createdAt,desc' || value === 'createdAt,asc'
}

/**
 * Восстанавливает параметры технического реестра из query-строки адреса.
 * Недопустимые значения опускаются к значениям по умолчанию, чтобы сломанный
 * адрес не превращался в ошибку сервера.
 */
export function parseOperatorTaskListParams(searchParams: URLSearchParams): OperatorTaskListParams {
  const query = searchParams.get('query')?.trim() ?? ''
  const rawExchangeState = searchParams.get('exchangeState') ?? ''
  const rawActualOutcome = searchParams.get('actualOutcome') ?? ''
  const rawErrorClass = searchParams.get('errorClass') ?? ''
  const initiator = searchParams.get('initiator')?.trim() ?? ''
  const from = searchParams.get('from')?.trim() ?? ''
  const to = searchParams.get('to')?.trim() ?? ''
  const rawSort = searchParams.get('sort') ?? DEFAULT_SORT
  const rawPage = Number(searchParams.get('page') ?? '0')
  return {
    query,
    exchangeState: isExchangeState(rawExchangeState) ? rawExchangeState : '',
    actualOutcome: isActualOutcome(rawActualOutcome) ? rawActualOutcome : '',
    errorClass: isErrorClass(rawErrorClass) ? rawErrorClass : '',
    initiator,
    from: isUtcDateTime(from) ? from : '',
    to: isUtcDateTime(to) ? to : '',
    sort: isOperatorTaskListSort(rawSort) ? rawSort : DEFAULT_SORT,
    page: Number.isInteger(rawPage) && rawPage >= 0 ? rawPage : 0,
  }
}

/** Собирает query-строку реестра; значения по умолчанию в адрес не пишутся. */
export function buildOperatorTaskListSearch(params: OperatorTaskListParams): URLSearchParams {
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
  if (params.errorClass) {
    next.set('errorClass', params.errorClass)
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
  if (params.sort !== DEFAULT_SORT) {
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

/**
 * Переводит локальное значение поля `datetime-local` в UTC ISO контракта.
 * Пустое и нераспознанное значения дают пустую строку — фильтр просто
 * не отправляется, а сломанный ввод не превращается в ошибку сервера.
 */
export function localInputValueToUtcIso(value: string): string {
  if (!value) {
    return ''
  }
  const date = new Date(value)
  return Number.isNaN(date.getTime()) ? '' : date.toISOString()
}

/** Показывает UTC ISO контракта в значении поля `datetime-local` локального пояса. */
export function utcIsoToLocalInputValue(iso: string): string {
  const date = new Date(iso)
  if (!iso || Number.isNaN(date.getTime())) {
    return ''
  }
  const pad = (part: number) => String(part).padStart(2, '0')
  return `${date.getFullYear()}-${pad(date.getMonth() + 1)}-${pad(date.getDate())}T${pad(date.getHours())}:${pad(date.getMinutes())}`
}
