import type {
  AuditAction,
  AuditActorKind,
  DeliveryStatus,
  ExecutionOutcome,
  ExternalTaskStatus,
  OperationOutcome,
  ResultOutcome,
  ResultSource,
  ScenarioPreset,
} from './api'

/** Подписи перечислений из x-enum-values утверждённого OpenAPI-контракта. */
export const SCENARIO_PRESET_LABELS: Record<ScenarioPreset, string> = {
  NORMAL: 'Обычный режим',
  UNAVAILABLE: 'Внешний API недоступен',
  THREE_TEMPORARY_FAILURES: 'Три временных сбоя',
  LOST_RESPONSE_AFTER_EXECUTION: 'Потерянный ответ после исполнения',
  PERMANENT_CONTENT_REJECTION: 'Постоянный отказ содержимого',
  EXECUTION_FAILURE: 'Ошибка исполнения',
  DELAYED_RESULT_10S: 'Отложенный результат (10 с)',
  MANUAL_RESULT_DELIVERY: 'Ручная доставка результатов',
}

/** Точное поведение пресетов по контракту эмулятора (docs/spec/04-emulator-contract.md). */
export const SCENARIO_PRESET_DESCRIPTIONS: Record<ScenarioPreset, string> = {
  NORMAL: 'Задание принимается и успешно исполняется один раз, результат автоматически доставляется без дублей.',
  UNAVAILABLE: 'Приём заданий возвращает временную ошибку 503, исполнение не начинается; консоль владельца остаётся доступной.',
  THREE_TEMPORARY_FAILURES: 'Первые три операции каждого задания получают временную ошибку 503, следующая обрабатывается по обычному режиму.',
  LOST_RESPONSE_AFTER_EXECUTION: 'Запрос обрабатывается и результат сохраняется, но синхронный ответ теряется; callback удерживается до выбора обычного режима.',
  PERMANENT_CONTENT_REJECTION: 'Задание отклоняется с ошибкой валидации 422 до исполнения.',
  EXECUTION_FAILURE: 'Задание принимается, одно бизнес-исполнение завершается ошибкой, результат с ошибкой доставляется.',
  DELAYED_RESULT_10S: 'Задание успешно исполняется, результат сохраняется сразу и автоматически доставляется через 10 секунд.',
  MANUAL_RESULT_DELIVERY: 'Результат сохраняется без callback; владелец доставляет выбранные result_id вручную в произвольном порядке.',
}

export const EXTERNAL_TASK_STATUS_LABELS: Record<ExternalTaskStatus, string> = {
  NOT_ACCEPTED: 'Не принято',
  ACCEPTED: 'Принято',
  REJECTED_CONTENT: 'Отклонено по содержимому',
  EXECUTION_SUCCEEDED: 'Исполнено успешно',
  EXECUTION_FAILED: 'Ошибка исполнения',
}

export const OPERATION_OUTCOME_LABELS: Record<OperationOutcome, string> = {
  ACCEPTED: 'Принято',
  TEMPORARY_ERROR: 'Временная ошибка',
  PERMANENT_REJECTION: 'Постоянный отказ содержимого',
}

export const EXECUTION_OUTCOME_LABELS: Record<ExecutionOutcome, string> = {
  SUCCESS: 'Успешно',
  FAILURE: 'Ошибка исполнения',
}

export const RESULT_OUTCOME_LABELS: Record<ResultOutcome, string> = {
  SUCCESS: 'Успешно',
  FAILURE: 'Ошибка исполнения',
}

export const RESULT_SOURCE_LABELS: Record<ResultSource, string> = {
  EXECUTION: 'Исполнение',
  CORRECTED: 'Исправленный результат',
}

export const DELIVERY_STATUS_LABELS: Record<DeliveryStatus, string> = {
  PENDING: 'Ожидает доставки',
  SCHEDULED_DELAY: 'Отложенная доставка',
  HELD: 'Удержан пресетом',
  DELIVERED: 'Доставлен',
}

export const AUDIT_ACTION_LABELS: Record<AuditAction, string> = {
  SCENARIO_CHANGED: 'Смена пресета',
  CORRECTED_RESULT_CREATED: 'Создан исправленный результат',
  RESULTS_RELEASED: 'Ручная доставка результатов',
  RESULT_DELIVERED: 'Автоматическая доставка результата',
}

export const AUDIT_ACTOR_KIND_LABELS: Record<AuditActorKind, string> = {
  USER: 'Владелец',
  SYSTEM: 'Система',
}
