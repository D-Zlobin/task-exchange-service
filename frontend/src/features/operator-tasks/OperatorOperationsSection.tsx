import { useState } from 'react'
import { EmptyState } from '../../components/EmptyState'
import { ErrorState } from '../../components/ErrorState'
import { LoadingState } from '../../components/LoadingState'
import { formatUtcAsLocal } from '../../api/datetime'
import { DEFAULT_POLLING_INTERVAL_MS, useApiQuery } from '../../api/use-api-query'
import { fetchOperatorTaskOperations, type DeliveryOperation } from './api'
import { OPERATION_OUTCOME_LABELS } from './labels'
import { formatPayload } from './format'
import './operator-tasks.css'

const OPERATION_OUTCOME_MODIFIER: Record<DeliveryOperation['outcome'], string> = {
  ACCEPTED: 'operator-badge--success',
  TEMPORARY_ERROR: 'operator-badge--action',
  PERMANENT_REJECTION: 'operator-badge--failure',
}

function OperationItem({ operation }: { operation: DeliveryOperation }) {
  const error = operation.errorMessage
  return (
    <li className="operator-journal__item">
      <div className="operator-journal__item-head">
        <span className={`operator-badge ${OPERATION_OUTCOME_MODIFIER[operation.outcome]}`}>
          {OPERATION_OUTCOME_LABELS[operation.outcome]}
        </span>
        <time className="task-list__item-time">Начата {formatUtcAsLocal(operation.startedAt)}</time>
      </div>
      <p className="operator-journal__line">operation_id: {operation.operationId}</p>
      <p className="operator-journal__line">correlation ID: {operation.correlationId}</p>
      <p className="operator-journal__line">
        Завершена {formatUtcAsLocal(operation.finishedAt)}
        {operation.durationMs !== null && operation.durationMs !== undefined
          ? ` · Длительность: ${operation.durationMs} мс`
          : ''}
      </p>
      {error ? <p className="operator-journal__error">Ошибка: {error}</p> : null}
      <details className="operator-journal__details">
        <summary>Запрос</summary>
        {operation.requestPayload ? (
          <pre className="task-block__payload">{formatPayload(operation.requestPayload)}</pre>
        ) : (
          <p className="task-list__item-time">Содержимое запроса не сохранено</p>
        )}
      </details>
      <details className="operator-journal__details">
        <summary>Ответ</summary>
        {operation.responsePayload ? (
          <pre className="task-block__payload">{formatPayload(operation.responsePayload)}</pre>
        ) : (
          <p className="task-list__item-time">
            {error ? 'Ответ не получен: операция завершилась ошибкой' : 'Содержимое ответа не сохранено'}
          </p>
        )}
      </details>
    </li>
  )
}

function OperationsPageView({
  businessTaskId,
  page,
  onPageChange,
}: {
  businessTaskId: string
  page: number
  onPageChange: (page: number) => void
}) {
  const operations = useApiQuery({
    queryFn: () => fetchOperatorTaskOperations(businessTaskId, page),
    pollingIntervalMs: DEFAULT_POLLING_INTERVAL_MS,
  })

  if (operations.status === 'loading') {
    return <LoadingState label="Загрузка операций…" />
  }
  if (operations.status === 'error') {
    return (
      <ErrorState
        error={operations.error!}
        onRetry={operations.refetch}
        retryLabel="Повторить загрузку"
      />
    )
  }

  const operationsPage = operations.data!
  if (operationsPage.content.length === 0) {
    return (
      <EmptyState
        title="Операций доставки пока нет"
        description="Каждая физическая отправка задания появится в этом журнале с новым operation_id."
      />
    )
  }

  return (
    <>
      <ul className="operator-journal__items" aria-label="Записи журнала операций">
        {operationsPage.content.map((operation) => (
          <OperationItem key={operation.operationId} operation={operation} />
        ))}
      </ul>
      <nav className="task-list__pagination" aria-label="Страницы операций">
        <button type="button" disabled={page <= 0} onClick={() => onPageChange(page - 1)}>
          Назад
        </button>
        <span>
          Страница {operationsPage.page + 1} из {Math.max(operationsPage.totalPages, 1)}
        </span>
        <button
          type="button"
          disabled={page + 1 >= operationsPage.totalPages}
          onClick={() => onPageChange(page + 1)}
        >
          Вперёд
        </button>
      </nav>
    </>
  )
}

/**
 * Журнал операций доставки технической карточки: новый `operation_id` на
 * каждую отправку, correlation ID, запрос/ответ по раскрытию и длительность.
 * Ошибка чтения показывается явно и не подменяется пустым журналом.
 * `refreshToken` перечитывает текущую страницу после действия оператора.
 */
export function OperatorOperationsSection({
  businessTaskId,
  refreshToken = 0,
}: {
  businessTaskId: string
  refreshToken?: number
}) {
  const [page, setPage] = useState(0)
  return (
    <section className="task-history" aria-label="Операции доставки">
      <h2>Операции доставки</h2>
      <OperationsPageView
        key={`${page}:${refreshToken}`}
        businessTaskId={businessTaskId}
        page={page}
        onPageChange={setPage}
      />
    </section>
  )
}
