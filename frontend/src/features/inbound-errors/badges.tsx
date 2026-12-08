import type { InboundErrorClass, InboundErrorStatus } from './api'
import { INBOUND_ERROR_CLASS_LABELS, INBOUND_ERROR_STATUS_LABELS } from './labels'

/** Состояние ошибки: открытая требует разбора, решённая нейтральна. */
export function InboundErrorStatusBadge({ status }: { status: InboundErrorStatus }) {
  const modifier = status === 'OPEN' ? 'inbound-badge--action' : 'inbound-badge--closed'
  return <span className={`inbound-badge ${modifier}`}>{INBOUND_ERROR_STATUS_LABELS[status]}</span>
}

/** Класс ошибки: неаутентифицированное сообщение выделяется как отказ. */
export function InboundErrorClassBadge({ errorClass }: { errorClass: InboundErrorClass }) {
  const modifier =
    errorClass === 'UNAUTHENTICATED'
      ? 'inbound-badge--failure'
      : errorClass === 'TEMPORARILY_UNPROCESSABLE'
        ? 'inbound-badge--pending'
        : 'inbound-badge--action'
  return <span className={`inbound-badge ${modifier}`}>{INBOUND_ERROR_CLASS_LABELS[errorClass]}</span>
}
