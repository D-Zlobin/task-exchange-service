import { apiGet } from '../../api/client'
import type { components } from '../../api/schema'

export type UserStatus = components['schemas']['UserStatus']
export type ExchangeState = components['schemas']['ExchangeState']
export type TaskListItem = components['schemas']['TaskListItem']
export type TaskPage = components['schemas']['TaskPage']
export type TaskDetails = components['schemas']['TaskDetails']
export type ActualOutcome = components['schemas']['ActualOutcome']
export type HistoryEntry = components['schemas']['HistoryEntry']
export type HistoryPage = components['schemas']['HistoryPage']

/** Размер страницы списка и истории; совпадает с серверным default. */
export const TASK_LIST_PAGE_SIZE = 20
export const TASK_HISTORY_PAGE_SIZE = 20

export type TaskListSort = 'createdAt,desc' | 'createdAt,asc'

export interface TaskListParams {
  /** Поисковая строка по названию и описанию. */
  query: string
  /** Пустая строка — без фильтра по статусу. */
  status: UserStatus | ''
  sort: TaskListSort
  /** Номер страницы, zero-based. */
  page: number
}

/**
 * Собственный реестр инициатора. Сервер принудительно применяет `scope=mine`,
 * клиент передаёт его явно для читаемого адреса; поиск и фильтр — только
 * разрешённые инициатору представления.
 */
export function fetchTaskList(params: TaskListParams): Promise<TaskPage> {
  return apiGet('/api/tasks', {
    query: {
      scope: 'mine',
      query: params.query || undefined,
      status: params.status || undefined,
      sort: params.sort,
      page: params.page,
      size: TASK_LIST_PAGE_SIZE,
    },
  })
}

export interface ManagerTaskListParams {
  /** Поисковая строка по названию и описанию. */
  query: string
  /** Пустая строка — без фильтра по состоянию обмена. */
  exchangeState: ExchangeState | ''
  /** Пустая строка — без фильтра по фактическому исполнению. */
  actualOutcome: ActualOutcome | ''
  /** Логин инициатора; пустая строка — без фильтра. */
  initiator: string
  /** Нижняя граница периода, UTC ISO из контракта; пустая строка — без фильтра. */
  from: string
  /** Верхняя граница периода, UTC ISO из контракта; пустая строка — без фильтра. */
  to: string
  sort: TaskListSort
  /** Номер страницы, zero-based. */
  page: number
}

/**
 * Общий реестр руководителя (только чтение). Используются разрешённые
 * руководителю фильтры контракта — поиск, инициатор, состояния и период;
 * фильтр пользовательского статуса остаётся инициаторским представлением и
 * здесь не применяется. Технические секреты и изменяющие действия контракт
 * этому пути не предоставляет.
 */
export function fetchManagerTaskList(params: ManagerTaskListParams): Promise<TaskPage> {
  return apiGet('/api/tasks', {
    query: {
      scope: 'all',
      query: params.query || undefined,
      exchangeState: params.exchangeState || undefined,
      actualOutcome: params.actualOutcome || undefined,
      initiator: params.initiator || undefined,
      from: params.from || undefined,
      to: params.to || undefined,
      sort: params.sort,
      page: params.page,
      size: TASK_LIST_PAGE_SIZE,
    },
  })
}

/** Карточка задания инициатора с раздельными блоками состояний. */
export function fetchTaskDetails(businessTaskId: string): Promise<TaskDetails> {
  return apiGet('/api/tasks/{id}', { pathParams: { id: businessTaskId } })
}

/**
 * Пользовательская история задания. Порядок записей определяет сервер
 * (разрешённое представление без внутренних прав повтора и управления сбоями),
 * поэтому клиент не навязывает сортировку полем, которого нет в контракте.
 */
export function fetchTaskHistory(businessTaskId: string, page: number): Promise<HistoryPage> {
  return apiGet('/api/tasks/{id}/history', {
    pathParams: { id: businessTaskId },
    query: { page, size: TASK_HISTORY_PAGE_SIZE },
  })
}
