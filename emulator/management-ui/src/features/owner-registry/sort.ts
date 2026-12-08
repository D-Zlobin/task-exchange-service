export type SortDirection = 'asc' | 'desc'

export interface SortSpec {
  field: string
  direction: SortDirection
}

export const TASK_SORT_FIELDS = ['createdAt', 'businessTaskId', 'status'] as const
export const OPERATION_SORT_FIELDS = ['receivedAt', 'operationId', 'businessTaskId'] as const
export const EXECUTION_SORT_FIELDS = ['occurredAt', 'executionId', 'businessTaskId'] as const
export const AUDIT_SORT_FIELDS = ['occurredAt', 'auditId', 'actor'] as const

export function parseSort(raw: string | null | undefined, allowedFields: readonly string[]): SortSpec {
  const [field = '', direction = ''] = (raw ?? '').split(',')
  if (allowedFields.includes(field) && (direction === 'asc' || direction === 'desc')) {
    return { field, direction }
  }
  const [fallback] = allowedFields
  return { field: fallback, direction: 'desc' }
}

export function formatSort(spec: SortSpec): string {
  return `${spec.field},${spec.direction}`
}

export function toggleSort(current: SortSpec, field: string): SortSpec {
  if (current.field !== field) {
    return { field, direction: 'asc' }
  }
  return { field, direction: current.direction === 'asc' ? 'desc' : 'asc' }
}
