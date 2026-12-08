import type { BadgeTone } from '../owner-registry/labels'
import type { DeliveryStatus, ResultOutcome, ResultSource } from '../../api/client'

export const RESULT_OUTCOME_LABELS: Record<ResultOutcome, string> = {
  SUCCESS: 'Успешный исход',
  FAILURE: 'Ошибка исполнения',
}

export const RESULT_OUTCOME_TONES: Record<ResultOutcome, BadgeTone> = {
  SUCCESS: 'success',
  FAILURE: 'danger',
}

export const RESULT_SOURCE_LABELS: Record<ResultSource, string> = {
  EXECUTION: 'Исполнение',
  CORRECTED: 'Исправленный владельцем',
}

export const RESULT_SOURCE_TONES: Record<ResultSource, BadgeTone> = {
  EXECUTION: 'info',
  CORRECTED: 'warning',
}

export const DELIVERY_STATUS_LABELS: Record<DeliveryStatus, string> = {
  PENDING: 'Ожидает доставки',
  SCHEDULED_DELAY: 'Отложена автоматическая доставка',
  HELD: 'Удержан пресетом до NORMAL',
  DELIVERED: 'Доставлен',
}

export const DELIVERY_STATUS_TONES: Record<DeliveryStatus, BadgeTone> = {
  PENDING: 'warning',
  SCHEDULED_DELAY: 'info',
  HELD: 'info',
  DELIVERED: 'success',
}
