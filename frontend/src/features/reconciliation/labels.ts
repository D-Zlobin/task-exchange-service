import type { DiscrepancyType, ReconciliationStatus } from './api'

export const RECONCILIATION_STATUS_LABELS: Record<ReconciliationStatus, string> = {
  RUNNING: 'Выполняется',
  COMPLETED: 'Завершена',
  FAILED: 'Завершилась ошибкой',
}

export const DISCREPANCY_TYPE_LABELS: Record<DiscrepancyType, string> = {
  MISSING_INBOUND_RESULT: 'Результат эмулятора не записан основным приложением',
  OUTCOME_MISMATCH: 'Расхождение фактического исхода между системами',
  EXECUTION_COUNT_MISMATCH: 'Расхождение числа бизнес-исполнений и операций доставки',
}