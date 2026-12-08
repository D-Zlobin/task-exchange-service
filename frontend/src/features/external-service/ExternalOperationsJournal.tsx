import { useState } from 'react'
import { Link, useSearchParams } from 'react-router-dom'
import { formatUtcAsLocal } from '../../api/datetime'
import {
  fetchExternalOperations,
  type ExternalOperation,
  type ExternalOperationsParams,
  type OperationOutcome,
} from './api'
import { OperationOutcomeBadge } from './badges'
import {
  BUSINESS_TASK_ID_FILTER_ERROR,
  BusinessTaskIdFilterField,
} from './BusinessTaskIdFilterField'
import { ExternalJournalResults } from './ExternalJournalResults'
import { OPERATION_OUTCOME_LABELS } from './labels'
import {
  buildExternalOperationsSearch,
  isBusinessTaskIdFilter,
  OPERATION_OUTCOMES,
  parseExternalOperationsParams,
} from './list-params'
import { EXTERNAL_TASK_DETAILS_PATH } from './paths'
import './external-service.css'

interface ExternalOperationsFiltersProps {
  params: ExternalOperationsParams
  onApply: (patch: Partial<ExternalOperationsParams>) => void
}

function ExternalOperationsFilters({ params, onApply }: ExternalOperationsFiltersProps) {
  const [businessTaskIdError, setBusinessTaskIdError] = useState<string | null>(null)
  return (
    <form
      className="task-list__filters"
      key={params.businessTaskId}
      onSubmit={(event) => {
        event.preventDefault()
        const form = new FormData(event.currentTarget)
        const businessTaskId = String(form.get('businessTaskId') ?? '').trim()
        if (businessTaskId !== '' && !isBusinessTaskIdFilter(businessTaskId)) {
          setBusinessTaskIdError(BUSINESS_TASK_ID_FILTER_ERROR)
          return
        }
        setBusinessTaskIdError(null)
        onApply({ businessTaskId, page: 0 })
      }}
    >
      <BusinessTaskIdFilterField
        id="external-operations-task"
        defaultValue={params.businessTaskId}
        error={businessTaskIdError}
      />
      <div className="task-list__field">
        <label htmlFor="external-operations-outcome">Исход операции</label>
        <select
          id="external-operations-outcome"
          name="outcome"
          value={params.outcome}
          onChange={(event) =>
            onApply({ outcome: (event.target.value || '') as OperationOutcome | '', page: 0 })
          }
        >
          <option value="">Все исходы</option>
          {OPERATION_OUTCOMES.map((outcome) => (
            <option key={outcome} value={outcome}>
              {OPERATION_OUTCOME_LABELS[outcome]}
            </option>
          ))}
        </select>
      </div>
      <div className="task-list__field">
        <label htmlFor="external-operations-sort">Сортировка</label>
        <select
          id="external-operations-sort"
          name="sort"
          value={params.sort}
          onChange={(event) =>
            onApply({ sort: event.target.value as ExternalOperationsParams['sort'], page: 0 })
          }
        >
          <option value="receivedAt,desc">Сначала новые</option>
          <option value="receivedAt,asc">Сначала старые</option>
          <option value="operationId,asc">По operation_id</option>
        </select>
      </div>
      <button type="submit" className="task-list__button">
        Найти
      </button>
    </form>
  )
}

function ExternalOperationItemView({ operation }: { operation: ExternalOperation }) {
  return (
    <>
      <div className="external-journal__item-head">
        <OperationOutcomeBadge outcome={operation.outcome} />
        <time className="task-list__item-time">Получена {formatUtcAsLocal(operation.receivedAt)}</time>
      </div>
      <p className="external-journal__line">
        operation_id: <span className="external-journal__id">{operation.operationId}</span>
      </p>
      <p className="external-journal__line">
        Задание:{' '}
        <Link to={`${EXTERNAL_TASK_DETAILS_PATH}/${operation.businessTaskId}`}>
          <span className="external-journal__id">{operation.businessTaskId}</span>
        </Link>
      </p>
      {operation.correlationId ? (
        <p className="external-journal__line">
          correlation ID: <span className="external-journal__id">{operation.correlationId}</span>
        </p>
      ) : null}
      {operation.rejectionReason ? (
        <p className="external-journal__error">Причина отказа: {operation.rejectionReason}</p>
      ) : null}
    </>
  )
}

/**
 * Внешний журнал входящих операций (GET /api/external-service/operations):
 * отдельная запись с operation_id на каждую доставку, включая повторы одного
 * businessTaskId. Фильтры контракта (задание, исход, сортировка, пагинация)
 * живут в query-строке адреса. Только чтение; ошибка чтения не подменяется
 * пустым журналом.
 */
export function ExternalOperationsJournal() {
  const [searchParams, setSearchParams] = useSearchParams()
  const params = parseExternalOperationsParams(searchParams)

  const applyParams = (patch: Partial<ExternalOperationsParams>) => {
    setSearchParams(buildExternalOperationsSearch({ ...params, ...patch }), { replace: true })
  }

  return (
    <section className="task-list" aria-label="Внешние операции">
      <div className="task-list__header">
        <h1>Внешние операции</h1>
      </div>
      <p className="task-list__meta">
        Каждая доставка из основного приложения журналируется эмулятором отдельной операцией.
        operation_id совпадает с записью во внутренней истории задания.
      </p>
      <ExternalOperationsFilters params={params} onApply={applyParams} />
      <ExternalJournalResults
        key={searchParams.toString()}
        fetchPage={() => fetchExternalOperations(params)}
        renderItem={(operation) => <ExternalOperationItemView operation={operation} />}
        itemKey={(operation) => operation.operationId}
        listLabel="Внешние операции"
        loadingLabel="Загрузка операций…"
        emptyTitle="Операций пока нет"
        emptyDescription="Операции появятся после первой доставки задания в эмулятор."
        hasFilters={params.businessTaskId !== '' || params.outcome !== ''}
        onPageChange={(nextPage) => applyParams({ page: nextPage })}
      />
    </section>
  )
}
