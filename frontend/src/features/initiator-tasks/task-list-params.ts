import type { TaskListParams, TaskListSort, UserStatus } from './api'

export const TASK_STATUSES: readonly UserStatus[] = ['SENDING', 'DONE', 'ACTION_REQUIRED', 'CLOSED_BY_OPERATOR']

export const DEFAULT_SORT: TaskListSort = 'createdAt,desc'

export function isTaskStatus(value: string): value is UserStatus {
  return (TASK_STATUSES as readonly string[]).includes(value)
}

export function isTaskListSort(value: string): value is TaskListSort {
  return value === 'createdAt,desc' || value === 'createdAt,asc'
}

/**
 * Восстанавливает параметры реестра из query-строки адреса. Недопустимые
 * значения опускаются к значениям по умолчанию, чтобы сломанный адрес не
 * превращался в ошибку сервера.
 */
export function parseTaskListParams(searchParams: URLSearchParams): TaskListParams {
  const query = searchParams.get('query')?.trim() ?? ''
  const rawStatus = searchParams.get('status') ?? ''
  const rawSort = searchParams.get('sort') ?? DEFAULT_SORT
  const rawPage = Number(searchParams.get('page') ?? '0')
  return {
    query,
    status: isTaskStatus(rawStatus) ? rawStatus : '',
    sort: isTaskListSort(rawSort) ? rawSort : DEFAULT_SORT,
    page: Number.isInteger(rawPage) && rawPage >= 0 ? rawPage : 0,
  }
}

/** Собирает query-строку реестра; значения по умолчанию в адрес не пишутся. */
export function buildTaskListSearch(params: TaskListParams): URLSearchParams {
  const next = new URLSearchParams()
  if (params.query) {
    next.set('query', params.query)
  }
  if (params.status) {
    next.set('status', params.status)
  }
  if (params.sort !== DEFAULT_SORT) {
    next.set('sort', params.sort)
  }
  if (params.page > 0) {
    next.set('page', String(params.page))
  }
  return next
}
