import { apiGet } from '../../api/client'
import type { components } from '../../api/schema'

export type ExchangeState = components['schemas']['ExchangeState']
export type ActualOutcome = components['schemas']['ActualOutcome']
export type ErrorClass = components['schemas']['ErrorClass']
export type OperationOutcome = components['schemas']['OperationOutcome']
export type ResultOutcome = components['schemas']['ResultOutcome']
export type ResultChannel = components['schemas']['ResultChannel']
export type OperatorTaskListItem = components['schemas']['OperatorTaskListItem']
export type OperatorTaskPage = components['schemas']['OperatorTaskPage']
export type OperatorTaskDetails = components['schemas']['OperatorTaskDetails']
export type DeliveryOperation = components['schemas']['DeliveryOperation']
export type DeliveryOperationPage = components['schemas']['DeliveryOperationPage']
export type InboundResult = components['schemas']['InboundResult']
export type InboundResultPage = components['schemas']['InboundResultPage']

/** Размер страницы реестра и журналов карточки; совпадает с серверным default. */
export const OPERATOR_TASK_LIST_PAGE_SIZE = 20
export const OPERATOR_SECTION_PAGE_SIZE = 20

export type OperatorTaskListSort = 'createdAt,desc' | 'createdAt,asc'

export interface OperatorTaskListParams {
  /** Поисковая строка по названию и описанию. */
  query: string
  /** Пустая строка — без фильтра по состоянию обмена. */
  exchangeState: ExchangeState | ''
  /** Пустая строка — без фильтра по фактическому исполнению. */
  actualOutcome: ActualOutcome | ''
  /** Пустая строка — без фильтра по классу последней ошибки. */
  errorClass: ErrorClass | ''
  /** Логин инициатора; пустая строка — без фильтра. */
  initiator: string
  /** Нижняя граница периода, UTC ISO из контракта; пустая строка — без фильтра. */
  from: string
  /** Верхняя граница периода, UTC ISO из контракта; пустая строка — без фильтра. */
  to: string
  sort: OperatorTaskListSort
  /** Номер страницы, zero-based. */
  page: number
}

/**
 * Общий технический реестр оператора и очередь проблем (те же фильтры
 * `exchangeState=ACTION_REQUIRED` и `errorClass`). Бизнес-поля в ответе
 * только для чтения; клиент не подменяет ошибку чтения пустым реестром.
 */
export function fetchOperatorTaskList(params: OperatorTaskListParams): Promise<OperatorTaskPage> {
  return apiGet('/api/operator/tasks', {
    query: {
      query: params.query || undefined,
      exchangeState: params.exchangeState || undefined,
      actualOutcome: params.actualOutcome || undefined,
      errorClass: params.errorClass || undefined,
      initiator: params.initiator || undefined,
      from: params.from || undefined,
      to: params.to || undefined,
      sort: params.sort,
      page: params.page,
      size: OPERATOR_TASK_LIST_PAGE_SIZE,
    },
  })
}

/** Техническая карточка задания: состояния, следующая попытка и число отправок. */
export function fetchOperatorTaskDetails(businessTaskId: string): Promise<OperatorTaskDetails> {
  return apiGet('/api/operator/tasks/{id}', { pathParams: { id: businessTaskId } })
}

/**
 * Журнал операций доставки: новый `operation_id` на каждую физическую
 * отправку, correlation ID, запрос, ответ или ошибка и длительность.
 */
export function fetchOperatorTaskOperations(
  businessTaskId: string,
  page: number,
): Promise<DeliveryOperationPage> {
  return apiGet('/api/operator/tasks/{id}/operations', {
    pathParams: { id: businessTaskId },
    query: { page, size: OPERATOR_SECTION_PAGE_SIZE },
  })
}

/**
 * Хронология входящих результатов в порядке получения, включая дубли и
 * сообщения с более ранним `occurredAt`; порядок определяет сервер, клиент
 * не навязывает сортировку полем, которого нет в контракте.
 */
export function fetchOperatorTaskResults(
  businessTaskId: string,
  page: number,
): Promise<InboundResultPage> {
  return apiGet('/api/operator/tasks/{id}/results', {
    pathParams: { id: businessTaskId },
    query: { page, size: OPERATOR_SECTION_PAGE_SIZE },
  })
}
