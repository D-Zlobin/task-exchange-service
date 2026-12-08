import type { UserStatus } from './api'
import { USER_STATUS_LABELS } from './labels'
import './initiator-tasks.css'

/**
 * Пользовательский статус задания. Зелёный цвет только у DONE (подтверждённый
 * приём); ACTION_REQUIRED заметен поверх любых других отметок, начальное
 * состояние SENDING не выглядит как успех.
 */
export function TaskStatusBadge({ status }: { status: UserStatus }) {
  const tone =
    status === 'DONE'
      ? 'task-status--done'
      : status === 'ACTION_REQUIRED'
        ? 'task-status--action'
        : status === 'CLOSED_BY_OPERATOR'
          ? 'task-status--closed'
          : 'task-status--sending'
  return <span className={`task-status ${tone}`}>{USER_STATUS_LABELS[status]}</span>
}
