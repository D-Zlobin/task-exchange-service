import type { ActualOutcome, ErrorClass, ExchangeState } from './api'
import { ACTUAL_OUTCOME_LABELS, ERROR_CLASS_LABELS, EXCHANGE_STATE_LABELS } from './labels'

/** Состояние обмена: «Требует действия» выделяется, ожидание — нейтрально. */
export function ExchangeStateBadge({ state }: { state: ExchangeState }) {
  const modifier =
    state === 'ACTION_REQUIRED'
      ? 'operator-badge--action'
      : state === 'MANUALLY_CLOSED'
        ? 'operator-badge--closed'
        : state === 'PROCESSING_COMPLETED'
          ? 'operator-badge--success'
          : 'operator-badge--pending'
  return <span className={`operator-badge ${modifier}`}>{EXCHANGE_STATE_LABELS[state]}</span>
}

export function ActualOutcomeBadge({ outcome }: { outcome: ActualOutcome }) {
  const modifier =
    outcome === 'SUCCESS'
      ? 'operator-badge--success'
      : outcome === 'FAILURE'
        ? 'operator-badge--failure'
        : 'operator-badge--pending'
  return <span className={`operator-badge ${modifier}`}>{ACTUAL_OUTCOME_LABELS[outcome]}</span>
}

/** Класс последней ошибки: временная и постоянная различаются цветом. */
export function ErrorClassBadge({ errorClass }: { errorClass: ErrorClass }) {
  const modifier = errorClass === 'PERMANENT_CONTENT' ? 'operator-badge--failure' : 'operator-badge--action'
  return <span className={`operator-badge ${modifier}`}>{ERROR_CLASS_LABELS[errorClass]}</span>
}
