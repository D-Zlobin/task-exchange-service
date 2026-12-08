import { Link } from 'react-router-dom'
import { LoadingState } from '../../components/LoadingState'
import { formatUtcAsLocal } from '../../api/datetime'
import { DEFAULT_POLLING_INTERVAL_MS, useApiQuery } from '../../api/use-api-query'
import { fetchExternalTaskDetails, type ExternalTaskDetails as ExternalTaskDetailsData } from './api'
import { ExecutionOutcomeBadge, ExternalTaskStatusBadge } from './badges'
import { ExternalReadErrorState } from './ExternalReadErrorState'
import {
  EXTERNAL_EXECUTIONS_PATH,
  EXTERNAL_OPERATIONS_PATH,
  EXTERNAL_RESULTS_PATH,
} from './paths'
import './external-service.css'

function ExternalTaskFacts({ task }: { task: ExternalTaskDetailsData }) {
  return (
    <section className="task-block" aria-label="Бизнес-поля задания">
      <h2>Бизнес-поля (только чтение)</h2>
      <dl className="external-card__facts">
        <dt>Название</dt>
        <dd>{task.title}</dd>
        <dt>Описание</dt>
        <dd className="task-card__description">{task.description}</dd>
        <dt>Идентификатор задания</dt>
        <dd className="external-journal__id">{task.businessTaskId}</dd>
        <dt>Создано в эмуляторе</dt>
        <dd>{formatUtcAsLocal(task.createdAt)}</dd>
        <dt>Внешнее состояние</dt>
        <dd>
          <ExternalTaskStatusBadge status={task.status} />
        </dd>
        <dt>Операций по заданию</dt>
        <dd>{task.operationsTotal}</dd>
        <dt>Бизнес-исполнений</dt>
        <dd>{task.executionsTotal}</dd>
      </dl>
    </section>
  )
}

function ExternalTaskExecution({ task }: { task: ExternalTaskDetailsData }) {
  return (
    <section className="task-block" aria-label="Факт бизнес-исполнения">
      <h2>Факт бизнес-исполнения</h2>
      {task.execution ? (
        <dl className="external-card__facts">
          <dt>Исход</dt>
          <dd>
            <ExecutionOutcomeBadge outcome={task.execution.outcome} />
          </dd>
          <dt>Время исхода</dt>
          <dd>{formatUtcAsLocal(task.execution.occurredAt)}</dd>
          <dt>Запись исполнения</dt>
          <dd className="external-journal__id">{task.execution.executionId}</dd>
        </dl>
      ) : (
        <p className="external-card__readonly">
          Бизнес-исполнение ещё не выполнялось: задание принято или ожидает обработки.
        </p>
      )}
      <p className="external-card__readonly">
        Исполнение фиксирует эмулятор независимо от основной БД; повторные доставки того же
        задания не увеличивают счётчик исполнений.
      </p>
    </section>
  )
}

function ExternalTaskCrossLinks({
  task,
  internalTaskPath,
}: {
  task: ExternalTaskDetailsData
  internalTaskPath: string | null
}) {
  const filter = `?businessTaskId=${task.businessTaskId}`
  return (
    <section className="task-block" aria-label="Сопоставление с журналами">
      <h2>Сопоставление с журналами</h2>
      <ul className="external-card__links">
        <li>
          <Link to={`${EXTERNAL_OPERATIONS_PATH}${filter}`}>Операции задания</Link>
        </li>
        <li>
          <Link to={`${EXTERNAL_EXECUTIONS_PATH}${filter}`}>Исполнения задания</Link>
        </li>
        <li>
          <Link to={`${EXTERNAL_RESULTS_PATH}${filter}`}>Результаты задания</Link>
        </li>
        {internalTaskPath ? (
          <li>
            <Link to={internalTaskPath}>Внутренняя карточка задания</Link>
          </li>
        ) : null}
      </ul>
      <p className="external-card__readonly">
        operation_id, result_id и audit_id в журналах совпадают с идентификаторами внутренней
        истории задания.
      </p>
    </section>
  )
}

/**
 * Внешняя карточка задания (GET /api/external-service/tasks/{businessTaskId}):
 * бизнес-поля только для чтения, независимый факт бизнес-исполнения и ссылки
 * на отфильтрованные журналы для сопоставления с внутренней историей.
 * Внутренний статус очереди основного приложения здесь не показывается.
 * Изменяющих действий нет; `internalTaskPath` задаёт страница по роли
 * (оператор — техническая карточка, руководитель — общая read-only).
 */
export function ExternalTaskDetails({
  businessTaskId,
  internalTaskPath = null,
}: {
  businessTaskId: string
  internalTaskPath?: string | null
}) {
  const details = useApiQuery({
    queryFn: () => fetchExternalTaskDetails(businessTaskId),
    pollingIntervalMs: DEFAULT_POLLING_INTERVAL_MS,
  })

  if (details.status === 'loading') {
    return <LoadingState label="Загрузка внешнего задания…" />
  }
  if (details.status === 'error') {
    return <ExternalReadErrorState error={details.error!} onRetry={details.refetch} />
  }

  const task = details.data!
  return (
    <article className="task-card" aria-label="Внешняя карточка задания">
      <header className="task-card__header">
        <h1>{task.title}</h1>
        <p className="task-card__meta">
          Задание <span className="external-journal__id">{task.businessTaskId}</span>
        </p>
      </header>
      <div className="task-card__blocks">
        <ExternalTaskFacts task={task} />
        <ExternalTaskExecution task={task} />
        <ExternalTaskCrossLinks task={task} internalTaskPath={internalTaskPath} />
      </div>
    </article>
  )
}
