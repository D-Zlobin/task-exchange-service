import type { ReconciliationRunsParams, ReconciliationRunsSort } from './api'

export const DEFAULT_RUNS_SORT: ReconciliationRunsSort = 'startedAt,desc'

export function isReconciliationRunsSort(value: string): value is ReconciliationRunsSort {
  return value === 'startedAt,desc' || value === 'startedAt,asc'
}

/**
 * Восстанавливает параметры истории сверок из query-строки адреса.
 * Недопустимые значения опускаются к значениям по умолчанию, чтобы сломанный
 * адрес не превращался в ошибку сервера.
 */
export function parseReconciliationRunsParams(searchParams: URLSearchParams): ReconciliationRunsParams {
  const rawSort = searchParams.get('sort') ?? DEFAULT_RUNS_SORT
  const rawPage = Number(searchParams.get('page') ?? '0')
  return {
    sort: isReconciliationRunsSort(rawSort) ? rawSort : DEFAULT_RUNS_SORT,
    page: Number.isInteger(rawPage) && rawPage >= 0 ? rawPage : 0,
  }
}

/** Собирает query-строку истории сверок; значения по умолчанию в адрес не пишутся. */
export function buildReconciliationRunsSearch(params: ReconciliationRunsParams): URLSearchParams {
  const next = new URLSearchParams()
  if (params.sort !== DEFAULT_RUNS_SORT) {
    next.set('sort', params.sort)
  }
  if (params.page > 0) {
    next.set('page', String(params.page))
  }
  return next
}