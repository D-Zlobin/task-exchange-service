import type { ActualOutcome, ExchangeState, HistoryEntry, UserStatus } from './api'

/** Подписи перечислений из x-enum-values утверждённого OpenAPI-контракта. */
export const USER_STATUS_LABELS: Record<UserStatus, string> = {
  SENDING: 'Отправляется',
  DONE: 'Выполнено',
  ACTION_REQUIRED: 'Требуется моё действие',
  CLOSED_BY_OPERATOR: 'Закрыто оператором',
}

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

export const HISTORY_EVENT_LABELS: Record<HistoryEntry['type'], string> = {
  TASK_CREATED: 'Задание создано',
  CORRECTED_COPY_CREATED: 'Создана исправленная копия',
  ACCEPTANCE_CONFIRMED: 'Приём подтверждён',
  RESULT_RECEIVED: 'Получен результат',
  EXECUTION_ERROR: 'Ошибка исполнения',
  CONTENT_ERROR: 'Постоянная ошибка содержимого',
  MANUAL_RETRY: 'Ручной повтор оператором',
  MANUAL_CLOSE: 'Ручное закрытие оператором',
}
