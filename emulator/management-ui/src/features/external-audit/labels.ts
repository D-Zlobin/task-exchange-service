import type { AuditAction, AuditActorKind } from '../../api/client'
import type { BadgeTone } from '../owner-registry/labels'

export const AUDIT_ACTION_LABELS: Record<AuditAction, string> = {
  SCENARIO_CHANGED: 'Смена пресета',
  CORRECTED_RESULT_CREATED: 'Создан исправленный результат',
  RESULTS_RELEASED: 'Ручная доставка результатов',
  RESULT_DELIVERED: 'Автоматическая доставка результата',
}

export const AUDIT_ACTION_TONES: Record<AuditAction, BadgeTone> = {
  SCENARIO_CHANGED: 'info',
  CORRECTED_RESULT_CREATED: 'warning',
  RESULTS_RELEASED: 'success',
  RESULT_DELIVERED: 'muted',
}

export const AUDIT_ACTOR_KIND_LABELS: Record<AuditActorKind, string> = {
  USER: 'Владелец',
  SYSTEM: 'Система',
}

export const AUDIT_ACTOR_KIND_TONES: Record<AuditActorKind, BadgeTone> = {
  USER: 'info',
  SYSTEM: 'muted',
}
