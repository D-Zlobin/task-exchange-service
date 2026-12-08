import type { InboundErrorClass, InboundErrorHistoryAction, InboundErrorStatus } from './api'

/** Подписи перечислений из x-enum-values утверждённого OpenAPI-контракта. */
export const INBOUND_ERROR_STATUS_LABELS: Record<InboundErrorStatus, string> = {
  OPEN: 'Открыта',
  RESOLVED: 'Решена',
}

export const INBOUND_ERROR_CLASS_LABELS: Record<InboundErrorClass, string> = {
  MALFORMED_PAYLOAD: 'Повреждённое сообщение',
  UNKNOWN_BUSINESS_TASK: 'Неизвестное задание',
  TEMPORARILY_UNPROCESSABLE: 'Временно необработанное сообщение',
  UNAUTHENTICATED: 'Неаутентифицированное сообщение',
}

export const INBOUND_ERROR_HISTORY_ACTION_LABELS: Record<InboundErrorHistoryAction, string> = {
  RECEIVED: 'Получено',
  REPROCESS_ATTEMPTED: 'Попытка повторной обработки',
  REPROCESS_SUCCEEDED: 'Повторная обработка успешна',
  RESOLVED: 'Отмечена решённой',
}
