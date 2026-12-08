import { apiGet, apiPostJson } from '../../api/client'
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

export type ManualCloseRequest = components['schemas']['ManualCloseRequest']

/**
 * Новый ключ идемпотентности намеренного действия оператора. Пока исход
 * предыдущей попытки не подтверждён, UI переиспользует её ключ; подтверждённое
 * действие завершает ключ, и следующее намеренное действие получает новый.
 */
export function newOperatorActionKey(): string {
  return crypto.randomUUID()
}

/**
 * Ручной retry: сервер планирует немедленную новую операцию доставки с новым
 * `operation_id` и возвращает обновлённое техническое состояние. Тело запроса
 * отсутствует по контракту; повтор с тем же ключом не создаёт вторую операцию.
 */
export function retryOperatorTask(
  businessTaskId: string,
  idempotencyKey: string,
): Promise<OperatorTaskDetails> {
  return apiPostJson('/api/operator/tasks/{id}/retry', undefined, {
    pathParams: { id: businessTaskId },
    headers: { 'Idempotency-Key': idempotencyKey },
  })
}

/**
 * Ручное закрытие («Считать выполненным») с обязательной причиной. Закрытие
 * снимает задание с активной отправки, но не создаёт факт внешнего успеха;
 * повтор с тем же ключом и причиной возвращает текущее состояние.
 */
export function closeOperatorTaskManually(
  businessTaskId: string,
  idempotencyKey: string,
  reason: string,
): Promise<OperatorTaskDetails> {
  const body: ManualCloseRequest = { reason }
  return apiPostJson('/api/operator/tasks/{id}/manual-close', body, {
    pathParams: { id: businessTaskId },
    headers: { 'Idempotency-Key': idempotencyKey },
  })
}

export interface OperatorActionAvailability {
  allowed: boolean
  /** Объяснение недоступности состоянием задания; null, когда действие разрешено. */
  explanation: string | null
}

const RETRY_CLOSED_EXPLANATION =
  'Повтор недоступен: задание закрыто оператором и не может быть отправлено повторно.'
const RETRY_SUCCESS_EXPLANATION =
  'Повтор недоступен: актуальный фактический результат задания — успех.'
const CLOSE_SUCCESS_EXPLANATION =
  'Закрытие недоступно: актуальный фактический результат задания — успех, ручное решение не требуется.'

/**
 * Серверная матрица ручного retry (domain §4.2): разрешён, пока задание не
 * закрыто вручную и его актуальный фактический результат не успешен. UI
 * зеркалит её для объяснения недоступности; окончательное решение принимает
 * сервер (409 INVALID_STATE_TRANSITION при гонке).
 */
export function retryAvailability(task: OperatorTaskDetails): OperatorActionAvailability {
  if (task.manuallyClosed) {
    return { allowed: false, explanation: RETRY_CLOSED_EXPLANATION }
  }
  if (task.actualOutcome === 'SUCCESS') {
    return { allowed: false, explanation: RETRY_SUCCESS_EXPLANATION }
  }
  return { allowed: true, explanation: null }
}

/**
 * Серверная матрица ручного закрытия (domain §4.2): разрешено, пока актуальный
 * фактический результат не успешен; повторное закрытие с той же причиной —
 * идемпотентный ответ без нового события, с другой — конфликт сервера.
 */
export function manualCloseAvailability(task: OperatorTaskDetails): OperatorActionAvailability {
  if (task.actualOutcome === 'SUCCESS') {
    return { allowed: false, explanation: CLOSE_SUCCESS_EXPLANATION }
  }
  return { allowed: true, explanation: null }
}
