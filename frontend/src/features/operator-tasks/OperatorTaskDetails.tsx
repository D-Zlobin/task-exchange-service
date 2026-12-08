import { useState } from 'react'
import { Link } from 'react-router-dom'
import { ErrorState } from '../../components/ErrorState'
import { LoadingState } from '../../components/LoadingState'
import { formatUtcAsLocal } from '../../api/datetime'
import { DEFAULT_POLLING_INTERVAL_MS, useApiQuery } from '../../api/use-api-query'
import { fetchOperatorTaskDetails, type OperatorTaskDetails as OperatorTaskDetailsData } from './api'
import { ERROR_CLASS_LABELS } from './labels'
import { ActualOutcomeBadge, ExchangeStateBadge } from './badges'
import { OPERATOR_TASK_DETAILS_PATH } from './paths'
import { OperatorTaskActions } from './OperatorTaskActions'
import { OperatorOperationsSection } from './OperatorOperationsSection'
import { OperatorResultsSection } from './OperatorResultsSection'
import './operator-tasks.css'

/** Исходные бизнес-поля доступны оператору только для чтения и не редактируются. */
function BusinessFieldsBlock({ task }: { task: OperatorTaskDetailsData }) {
  return (
    <section className="task-block" aria-label="Бизнес-поля задания">
      <h2>Бизнес-поля (только чтение)</h2>
      <dl className="operator-card__facts">
        <dt>Название</dt>
        <dd>{task.title}</dd>
        <dt>Описание</dt>
        <dd className="task-card__description">{task.description}</dd>
        <dt>Идентификатор задания</dt>
        <dd>{task.businessTaskId}</dd>
        <dt>Инициатор</dt>
        <dd>{task.initiatorLogin}</dd>
        <dt>Создано</dt>
        <dd>{formatUtcAsLocal(task.createdAt)}</dd>
        {task.correctedFromTaskId ? (
          <>
            <dt>Исправленная копия задания</dt>
            <dd>
              <Link to={`${OPERATOR_TASK_DETAILS_PATH}/${task.correctedFromTaskId}`}>
                {task.correctedFromTaskId}
              </Link>
            </dd>
          </>
        ) : null}
      </dl>
    </section>
  )
}

function ExchangeStateBlock({ task }: { task: OperatorTaskDetailsData }) {
  return (
    <section className="task-block" aria-label="Состояние обмена">
      <h2>Состояние обмена</h2>
      <p className="task-card__meta">
        <ExchangeStateBadge state={task.exchangeState} />
        <ActualOutcomeBadge outcome={task.actualOutcome} />
        {task.lastErrorClass ? (
          <span className="operator-badge operator-badge--failure">
            {ERROR_CLASS_LABELS[task.lastErrorClass]}
          </span>
        ) : null}
      </p>
      {task.lastErrorMessage ? (
        <p className="operator-journal__error" role="alert">
          Последняя ошибка: {task.lastErrorMessage}
        </p>
      ) : null}
      <dl className="operator-card__facts">
        <dt>Число отправок</dt>
        <dd>{task.attemptCount}</dd>
        <dt>Следующая попытка</dt>
        <dd>{task.nextAttemptAt ? formatUtcAsLocal(task.nextAttemptAt) : 'Не запланирована'}</dd>
        <dt>Приём подтверждён</dt>
        <dd>
          {task.acceptConfirmed
            ? `Да${task.acceptConfirmedAt ? `, ${formatUtcAsLocal(task.acceptConfirmedAt)}` : ''}`
            : 'Нет'}
        </dd>
      </dl>
      {task.manuallyClosed ? (
        <div className="task-block__error" role="alert">
          <p className="task-block__value">Закрыто оператором</p>
          <p className="task-block__detail">
            {task.manuallyClosed.closedBy}, {formatUtcAsLocal(task.manuallyClosed.closedAt)}
          </p>
          <p className="task-block__detail">Причина: {task.manuallyClosed.reason}</p>
        </div>
      ) : null}
    </section>
  )
}

/**
 * Техническая карточка задания оператора. Состояния обмена и фактического
 * исполнения раздельны; журналы операций и результатов читаются реальными
 * запросами, ошибка чтения не подменяется пустым журналом. Ручные действия
 * retry/close (WP-03-12) работают по серверной матрице разрешений; после
 * каждого определённого ответа сервера карточка и журналы перечитываются.
 */
export function OperatorTaskDetails({ businessTaskId }: { businessTaskId: string }) {
  const details = useApiQuery({
    queryFn: () => fetchOperatorTaskDetails(businessTaskId),
    pollingIntervalMs: DEFAULT_POLLING_INTERVAL_MS,
  })
  // Смена токена перечитывает журналы карточки после действия оператора:
  // источником истины остаётся сервер, а не тело ответа на действие.
  const [refreshToken, setRefreshToken] = useState(0)

  if (details.status === 'loading') {
    return <LoadingState label="Загрузка задания…" />
  }
  if (details.status === 'error') {
    return (
      <ErrorState error={details.error!} onRetry={details.refetch} retryLabel="Повторить загрузку" />
    )
  }

  const task = details.data!
  const handleActionCompleted = () => {
    details.refetch()
    setRefreshToken((token) => token + 1)
  }
  return (
    <article className="task-card" aria-label="Техническая карточка задания">
      <header className="task-card__header">
        <h1>{task.title}</h1>
        <p className="task-card__meta">Задание {task.businessTaskId}</p>
      </header>
      <div className="task-card__blocks">
        <BusinessFieldsBlock task={task} />
        <ExchangeStateBlock task={task} />
      </div>
      <OperatorTaskActions task={task} onCompleted={handleActionCompleted} />
      <OperatorOperationsSection businessTaskId={businessTaskId} refreshToken={refreshToken} />
      <OperatorResultsSection businessTaskId={businessTaskId} refreshToken={refreshToken} />
    </article>
  )
}
