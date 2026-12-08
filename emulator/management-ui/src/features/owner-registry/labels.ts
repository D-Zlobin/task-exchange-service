import type {
  ExecutionOutcome,
  ExternalTaskStatus,
  OperationOutcome,
} from '../../api/client'

export type BadgeTone = 'success' | 'danger' | 'warning' | 'info' | 'muted'

export const TASK_STATUS_LABELS: Record<ExternalTaskStatus, string> = {
  NOT_ACCEPTED: 'Приём не подтверждён',
  ACCEPTED: 'Принято',
  REJECTED_CONTENT: 'Отклонено (содержимое)',
  EXECUTION_SUCCEEDED: 'Исполнено успешно',
  EXECUTION_FAILED: 'Исполнено с ошибкой',
}

export const TASK_STATUS_TONES: Record<ExternalTaskStatus, BadgeTone> = {
  NOT_ACCEPTED: 'warning',
  ACCEPTED: 'info',
  REJECTED_CONTENT: 'danger',
  EXECUTION_SUCCEEDED: 'success',
  EXECUTION_FAILED: 'danger',
}

export const OPERATION_OUTCOME_LABELS: Record<OperationOutcome, string> = {
  ACCEPTED: 'Принята',
  TEMPORARY_ERROR: 'Временная ошибка 503',
  PERMANENT_REJECTION: 'Постоянный отказ 422',
}

export const OPERATION_OUTCOME_TONES: Record<OperationOutcome, BadgeTone> = {
  ACCEPTED: 'success',
  TEMPORARY_ERROR: 'warning',
  PERMANENT_REJECTION: 'danger',
}

export const EXECUTION_OUTCOME_LABELS: Record<ExecutionOutcome, string> = {
  SUCCESS: 'Успешное исполнение',
  FAILURE: 'Ошибка исполнения',
}

export const EXECUTION_OUTCOME_TONES: Record<ExecutionOutcome, BadgeTone> = {
  SUCCESS: 'success',
  FAILURE: 'danger',
}
