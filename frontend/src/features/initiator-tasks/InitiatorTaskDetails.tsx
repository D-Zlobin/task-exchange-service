import { Link, useNavigate } from 'react-router-dom'
import { ErrorState } from '../../components/ErrorState'
import { LoadingState } from '../../components/LoadingState'
import { formatUtcAsLocal } from '../../api/datetime'
import { DEFAULT_POLLING_INTERVAL_MS, useApiQuery } from '../../api/use-api-query'
import { buildCorrectedCopyState } from '../initiator-draft/corrected-copy'
import { newDraftId } from '../initiator-draft/use-initiator-draft'
import { fetchTaskDetails, type TaskDetails } from './api'
import { TaskStatusBadge } from './TaskStatusBadge'
import { TaskHistorySection } from './TaskHistorySection'
import './initiator-tasks.css'

function AcceptanceBlock({ task }: { task: TaskDetails }) {
  return (
    <section className="task-block" aria-label="Приём задания">
      <h2>Приём задания</h2>
      {task.acceptance.confirmed ? (
        <p className="task-block__value task-block__value--success" role="status">
          Приём подтверждён
          {task.acceptance.confirmedAt ? ` ${formatUtcAsLocal(task.acceptance.confirmedAt)}` : ''}
        </p>
      ) : (
        <div role="status">
          <p className="task-block__value">Приём ещё не подтверждён</p>
          {task.userStatus === 'DONE' && task.actualResult.outcome === 'SUCCESS' ? (
            <p className="task-block__detail">
              Ответ о приёме не был получен; зелёный статус подтверждён фактическим результатом.
            </p>
          ) : null}
        </div>
      )}
    </section>
  )
}

function RequiredActionBlock({ task, viewerRole }: { task: TaskDetails; viewerRole: TaskViewerRole }) {
  const navigate = useNavigate()
  const correctionRequired = task.requiredAction.type === 'CORRECTED_COPY_REQUIRED'

  const openCorrectedCopy = () => {
    // Новый черновик получает новый draftId и новый ключ идемпотентности;
    // исходные поля передаются только навигационным state.
    navigate(`/tasks/new?draftId=${newDraftId()}`, {
      state: buildCorrectedCopyState(task.businessTaskId, task.title, task.description),
    })
  }

  return (
    <section className="task-block" aria-label="Требуемое действие">
      <h2>Требуемое действие</h2>
      {correctionRequired ? (
        <div className="task-block__alert" role="alert">
          <p className="task-block__value">Требуется исправленная копия</p>
          {task.requiredAction.message ? (
            <p className="task-block__detail">{task.requiredAction.message}</p>
          ) : null}
          {viewerRole === 'INITIATOR' ? (
            <button type="button" className="task-list__button" onClick={openCorrectedCopy}>
              Создать исправленную копию
            </button>
          ) : (
            <p className="task-block__detail">
              Исправленную копию создаёт инициатор задания; для руководителя карточка доступна
              только для чтения.
            </p>
          )}
        </div>
      ) : (
        <p className="task-block__value" role="status">
          Действий не требуется
        </p>
      )}
    </section>
  )
}

/** Безопасный показ payload: JSON отображается как текст без HTML-интерпретации. */
function formatPayload(payload: Record<string, unknown>): string {
  try {
    return JSON.stringify(payload, null, 2)
  } catch {
    return String(payload)
  }
}

function ActualResultBlock({ task }: { task: TaskDetails }) {
  const { outcome, payload, userMessage } = task.actualResult
  return (
    <section className="task-block" aria-label="Фактический результат">
      <h2>Фактический результат</h2>
      {outcome === 'SUCCESS' ? (
        <div role="status">
          <p className="task-block__value task-block__value--success">Исполнение завершилось успешно</p>
          {payload ? (
            <pre className="task-block__payload">{formatPayload(payload)}</pre>
          ) : (
            <p className="task-block__detail">Содержимое результата отсутствует</p>
          )}
        </div>
      ) : outcome === 'FAILURE' ? (
        <div className="task-block__error" role="alert">
          <p className="task-block__value">Исполнение завершилось ошибкой</p>
          <p className="task-block__detail">{userMessage ?? 'Получен результат об ошибке исполнения.'}</p>
        </div>
      ) : (
        <p className="task-block__value" role="status">
          Фактический результат ещё не получен
        </p>
      )}
    </section>
  )
}

/**
 * Решение оператора о ручном закрытии. Остаётся на карточке даже после
 * позднего фактического результата: закрытие не отменяется и не переписывается.
 */
function ManualCloseBlock({ task }: { task: TaskDetails }) {
  const close = task.manualClose
  if (!close) {
    return null
  }
  return (
    <section className="task-block task-block--closed" aria-label="Ручное закрытие">
      <h2>Ручное закрытие</h2>
      <p className="task-block__value" role="status">
        Закрыто оператором{close.closedBy ? ` ${close.closedBy}` : ''}
        {close.closedAt ? ` ${formatUtcAsLocal(close.closedAt)}` : ''}
      </p>
      {close.reason ? <p className="task-block__detail">Причина: {close.reason}</p> : null}
    </section>
  )
}

/**
 * Роль читателя карточки задания. Инициатор получает действие исправленной
 * копии; руководитель читает ту же карточку без изменяющих действий, с
 * видимым логином инициатора.
 */
export type TaskViewerRole = 'INITIATOR' | 'MANAGER'

/**
 * Карточка задания с независимыми блоками приёма, требуемого действия и
 * фактического результата: зелёная отметка подтверждённого приёма не скрывает
 * постоянную ошибку содержимого, а отсутствие результата не выглядит как
 * успех. История читается тем же разрешённым API; изменяющие действия
 * ограничены ролью инициатора.
 */
export function TaskDetailsView({
  businessTaskId,
  viewerRole,
}: {
  businessTaskId: string
  viewerRole: TaskViewerRole
}) {
  const details = useApiQuery({
    queryFn: () => fetchTaskDetails(businessTaskId),
    pollingIntervalMs: DEFAULT_POLLING_INTERVAL_MS,
  })

  if (details.status === 'loading') {
    return <LoadingState label="Загрузка задания…" />
  }
  if (details.status === 'error') {
    return (
      <ErrorState error={details.error!} onRetry={details.refetch} retryLabel="Повторить загрузку" />
    )
  }

  const task = details.data!
  return (
    <article className="task-card">
      <header className="task-card__header">
        <h1>{task.title}</h1>
        <p className="task-card__meta">
          Создано {formatUtcAsLocal(task.createdAt)}
          {viewerRole === 'MANAGER' ? ` · Инициатор ${task.initiatorLogin}` : ''} ·{' '}
          <TaskStatusBadge status={task.userStatus} />
        </p>
        {task.correctedFromTaskId ? (
          <p className="task-card__meta">
            Исправленная копия задания{' '}
            <Link to={`/tasks/${task.correctedFromTaskId}`}>{task.correctedFromTaskId}</Link>
          </p>
        ) : null}
      </header>
      <p className="task-card__description">{task.description}</p>
      <div className="task-card__blocks">
        <AcceptanceBlock task={task} />
        <RequiredActionBlock task={task} viewerRole={viewerRole} />
        <ActualResultBlock task={task} />
        <ManualCloseBlock task={task} />
      </div>
      <TaskHistorySection businessTaskId={businessTaskId} />
    </article>
  )
}

/** Карточка собственного задания инициатора с действием исправленной копии. */
export function InitiatorTaskDetails({ businessTaskId }: { businessTaskId: string }) {
  return <TaskDetailsView businessTaskId={businessTaskId} viewerRole="INITIATOR" />
}
