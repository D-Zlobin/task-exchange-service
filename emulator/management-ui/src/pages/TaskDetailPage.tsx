import { Link, useParams } from 'react-router-dom'
import { managementApi } from '../api/client'
import { EmptyBlock, ErrorBlock, LoadingBlock } from '../components/QueryStateView'
import { Badge } from '../features/owner-registry/Badge'
import { formatUtcDateTime } from '../features/owner-registry/format'
import {
  EXECUTION_OUTCOME_LABELS,
  EXECUTION_OUTCOME_TONES,
  TASK_STATUS_LABELS,
  TASK_STATUS_TONES,
} from '../features/owner-registry/labels'
import { useManagementQuery } from '../hooks/useManagementQuery'

/**
 * Карточка внешнего задания: внешний приём и фактический исход бизнес-исполнения
 * по GET /management/api/tasks/{businessTaskId}. Внутренний статус очереди основного
 * приложения контрактом не предоставляется и на экране не показывается. Экран
 * доступен только для чтения.
 */
export default function TaskDetailPage() {
  const { businessTaskId } = useParams<{ businessTaskId: string }>()

  if (!businessTaskId) {
    return (
      <section>
        <h1>Карточка внешнего задания</h1>
        <EmptyBlock label="В адресе отсутствует businessTaskId задания." />
      </section>
    )
  }

  return <TaskDetailView businessTaskId={businessTaskId} />
}

function TaskDetailView({ businessTaskId }: { businessTaskId: string }) {
  const { state, reload } = useManagementQuery(
    () => managementApi.getTask(businessTaskId),
    [businessTaskId],
  )

  if (state.status === 'loading') {
    return (
      <section>
        <h1>Карточка внешнего задания</h1>
        <LoadingBlock label="Загрузка карточки задания…" />
      </section>
    )
  }
  if (state.status === 'error') {
    return (
      <section>
        <h1>Карточка внешнего задания</h1>
        <ErrorBlock error={state.error} onRetry={reload} />
      </section>
    )
  }

  const task = state.data
  return (
    <section>
      <h1>Карточка внешнего задания</h1>
      <p className="page-note">
        <Link to="/tasks">← К реестру внешних заданий</Link>
      </p>
      <dl className="state-view">
        <dt>BusinessTaskId</dt>
        <dd>
          <code>{task.businessTaskId}</code>
        </dd>
        <dt>Название</dt>
        <dd>{task.title}</dd>
        <dt>Описание</dt>
        <dd>{task.description}</dd>
        <dt>Запись создана в эмуляторе</dt>
        <dd>{formatUtcDateTime(task.createdAt)}</dd>
        <dt>Состояние приёма (внешнее)</dt>
        <dd>
          <Badge tone={TASK_STATUS_TONES[task.status]}>{TASK_STATUS_LABELS[task.status]}</Badge>
        </dd>
        <dt>Входящих операций</dt>
        <dd>{task.operationsTotal}</dd>
        <dt>Фактических исполнений</dt>
        <dd>{task.executionsTotal}</dd>
        <dt>Фактический исход исполнения</dt>
        <dd>
          {task.execution ? (
            <>
              <Badge tone={EXECUTION_OUTCOME_TONES[task.execution.outcome]}>
                {EXECUTION_OUTCOME_LABELS[task.execution.outcome]}
              </Badge>{' '}
              · наступил {formatUtcDateTime(task.execution.occurredAt)} · запись исполнения{' '}
              <code>#{task.execution.executionId}</code>
            </>
          ) : (
            'Бизнес-исполнение ещё не выполнялось — записи о фактическом исходе нет.'
          )}
        </dd>
      </dl>
      <p className="page-note">
        Связь журналов: каждая повторная доставка создаёт отдельную операцию с новым operationId,
        поэтому операций по заданию может быть несколько, а фактическое бизнес-исполнение
        фиксируется не более одного раза.
      </p>
      <p className="page-note">
        <Link to={`/operations?businessTaskId=${task.businessTaskId}`}>
          Операции по этому businessTaskId
        </Link>
        {' · '}
        <Link to={`/executions?businessTaskId=${task.businessTaskId}`}>
          Исполнение по этому businessTaskId
        </Link>
        {' · '}
        <Link to={`/results?businessTaskId=${task.businessTaskId}`}>
          Результаты этого businessTaskId и создание исправленного результата
        </Link>
      </p>
      <p className="page-note page-note--technical">
        Связанный endpoint: <code>GET /management/api/tasks/{'{businessTaskId}'}</code>
      </p>
    </section>
  )
}
