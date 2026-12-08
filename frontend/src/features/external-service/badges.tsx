import type {
  AuditAction,
  DeliveryStatus,
  ExecutionOutcome,
  ExternalTaskStatus,
  OperationOutcome,
  ResultOutcome,
  ResultSource,
  ScenarioPreset,
} from './api'
import {
  AUDIT_ACTION_LABELS,
  DELIVERY_STATUS_LABELS,
  EXECUTION_OUTCOME_LABELS,
  EXTERNAL_TASK_STATUS_LABELS,
  OPERATION_OUTCOME_LABELS,
  RESULT_OUTCOME_LABELS,
  RESULT_SOURCE_LABELS,
  SCENARIO_PRESET_LABELS,
} from './labels'

/** Активный пресет эмулятора: нейтральный для NORMAL, заметный для сбойных режимов. */
export function ScenarioPresetBadge({ preset }: { preset: ScenarioPreset }) {
  const modifier = preset === 'NORMAL' ? 'external-badge--success' : 'external-badge--action'
  return <span className={`external-badge ${modifier}`}>{SCENARIO_PRESET_LABELS[preset]}</span>
}

/** Внешнее состояние задания в эмуляторе (без внутреннего статуса очереди). */
export function ExternalTaskStatusBadge({ status }: { status: ExternalTaskStatus }) {
  const modifier =
    status === 'EXECUTION_SUCCEEDED'
      ? 'external-badge--success'
      : status === 'EXECUTION_FAILED' || status === 'REJECTED_CONTENT'
        ? 'external-badge--failure'
        : status === 'ACCEPTED'
          ? 'external-badge--pending'
          : 'external-badge--closed'
  return <span className={`external-badge ${modifier}`}>{EXTERNAL_TASK_STATUS_LABELS[status]}</span>
}

export function OperationOutcomeBadge({ outcome }: { outcome: OperationOutcome }) {
  const modifier =
    outcome === 'ACCEPTED'
      ? 'external-badge--success'
      : outcome === 'TEMPORARY_ERROR'
        ? 'external-badge--action'
        : 'external-badge--failure'
  return <span className={`external-badge ${modifier}`}>{OPERATION_OUTCOME_LABELS[outcome]}</span>
}

export function ExecutionOutcomeBadge({ outcome }: { outcome: ExecutionOutcome }) {
  const modifier = outcome === 'SUCCESS' ? 'external-badge--success' : 'external-badge--failure'
  return <span className={`external-badge ${modifier}`}>{EXECUTION_OUTCOME_LABELS[outcome]}</span>
}

export function ResultOutcomeBadge({ outcome }: { outcome: ResultOutcome }) {
  const modifier = outcome === 'SUCCESS' ? 'external-badge--success' : 'external-badge--failure'
  return <span className={`external-badge ${modifier}`}>{RESULT_OUTCOME_LABELS[outcome]}</span>
}

/** Происхождение результата: исправленный результат владельца выделяется. */
export function ResultSourceBadge({ source }: { source: ResultSource }) {
  const modifier = source === 'CORRECTED' ? 'external-badge--action' : 'external-badge--pending'
  return <span className={`external-badge ${modifier}`}>{RESULT_SOURCE_LABELS[source]}</span>
}

export function DeliveryStatusBadge({ status }: { status: DeliveryStatus }) {
  const modifier =
    status === 'DELIVERED'
      ? 'external-badge--success'
      : status === 'HELD'
        ? 'external-badge--action'
        : 'external-badge--pending'
  return <span className={`external-badge ${modifier}`}>{DELIVERY_STATUS_LABELS[status]}</span>
}

export function AuditActionBadge({ action }: { action: AuditAction }) {
  const modifier = action === 'RESULT_DELIVERED' ? 'external-badge--pending' : 'external-badge--action'
  return <span className={`external-badge ${modifier}`}>{AUDIT_ACTION_LABELS[action]}</span>
}
