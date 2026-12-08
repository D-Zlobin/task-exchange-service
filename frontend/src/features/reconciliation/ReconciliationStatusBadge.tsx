import type { ReconciliationStatus } from './api'
import { RECONCILIATION_STATUS_LABELS } from './labels'

const STATUS_MODIFIER: Record<ReconciliationStatus, string> = {
  RUNNING: 'pending',
  COMPLETED: 'success',
  FAILED: 'failure',
}

/** Статус запуска сверки; классы бейджей общие с техническим реестром. */
export function ReconciliationStatusBadge({ status }: { status: ReconciliationStatus }) {
  return (
    <span className={`operator-badge operator-badge--${STATUS_MODIFIER[status]}`}>
      {RECONCILIATION_STATUS_LABELS[status]}
    </span>
  )
}