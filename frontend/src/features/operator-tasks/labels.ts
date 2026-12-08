import type {
  ActualOutcome,
  ErrorClass,
  ExchangeState,
  OperationOutcome,
  ResultChannel,
  ResultOutcome,
} from './api'

/** Подписи перечислений из x-enum-values утверждённого OpenAPI-контракта. */
export const EXCHANGE_STATE_LABELS: Record<ExchangeState, string> = {
  PENDING_SEND: 'Ожидает отправки',
  PENDING_RETRY: 'Ожидает повтора',
  PENDING_RESULT: 'Ожидает результат',
  ACTION_REQUIRED: 'Требует действия',
  MANUALLY_CLOSED: 'Закрыто вручную',
  PROCESSING_COMPLETED: 'Обработка завершена',
}

export const ACTUAL_OUTCOME_LABELS: Record<ActualOutcome, string> = {
  NOT_CONFIRMED: 'Не подтверждён',
  SUCCESS: 'Успешно',
  FAILURE: 'Ошибка исполнения',
}

export const ERROR_CLASS_LABELS: Record<ErrorClass, string> = {
  TEMPORARY: 'Временная ошибка',
  PERMANENT_CONTENT: 'Постоянная ошибка содержимого',
}

export const OPERATION_OUTCOME_LABELS: Record<OperationOutcome, string> = {
  ACCEPTED: 'Принято',
  TEMPORARY_ERROR: 'Временная ошибка',
  PERMANENT_REJECTION: 'Постоянный отказ содержимого',
}

export const RESULT_OUTCOME_LABELS: Record<ResultOutcome, string> = {
  SUCCESS: 'Успешно',
  FAILURE: 'Ошибка исполнения',
}

export const RESULT_CHANNEL_LABELS: Record<ResultChannel, string> = {
  CALLBACK: 'Callback',
  RECONCILIATION: 'Сверка',
}
