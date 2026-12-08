import { useState } from 'react'
import { Link, useSearchParams } from 'react-router-dom'
import { formatUtcAsLocal } from '../../api/datetime'
import {
  fetchExternalExecutions,
  type ExecutionOutcome,
  type ExternalExecution,
  type ExternalExecutionsParams,
} from './api'
import { ExecutionOutcomeBadge } from './badges'
import {
  BUSINESS_TASK_ID_FILTER_ERROR,
  BusinessTaskIdFilterField,
} from './BusinessTaskIdFilterField'
import { ExternalJournalResults } from './ExternalJournalResults'
import { EXECUTION_OUTCOME_LABELS } from './labels'
import {
  buildExternalExecutionsSearch,
  EXECUTION_OUTCOMES,
  isBusinessTaskIdFilter,
  parseExternalExecutionsParams,
} from './list-params'
import { EXTERNAL_TASK_DETAILS_PATH } from './paths'
import './external-service.css'

interface ExternalExecutionsFiltersProps {
  params: ExternalExecutionsParams
  onApply: (patch: Partial<ExternalExecutionsParams>) => void
}

function ExternalExecutionsFilters({ params, onApply }: ExternalExecutionsFiltersProps) {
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
        id="external-executions-task"
        defaultValue={params.businessTaskId}
        error={businessTaskIdError}
      />
      <div className="task-list__field">
        <label htmlFor="external-executions-outcome">Исход исполнения</label>
        <select
          id="external-executions-outcome"
          name="outcome"
          value={params.outcome}
          onChange={(event) =>
            onApply({ outcome: (event.target.value || '') as ExecutionOutcome | '', page: 0 })
          }
        >
          <option value="">Все исходы</option>
          {EXECUTION_OUTCOMES.map((outcome) => (
            <option key={outcome} value={outcome}>
              {EXECUTION_OUTCOME_LABELS[outcome]}
            </option>
          ))}
        </select>
      </div>
      <div className="task-list__field">
        <label htmlFor="external-executions-sort">Сортировка</label>
        <select
          id="external-executions-sort"
          name="sort"
          value={params.sort}
          onChange={(event) =>
            onApply({ sort: event.target.value as ExternalExecutionsParams['sort'], page: 0 })
          }
        >
          <option value="occurredAt,desc">Сначала новые</option>
          <option value="occurredAt,asc">Сначала старые</option>
          <option value="executionId,asc">По номеру исполнения</option>
        </select>
      </div>
      <button type="submit" className="task-list__button">
        Найти
      </button>
    </form>
  )
}

function ExternalExecutionItemView({ execution }: { execution: ExternalExecution }) {
  return (
    <>
      <div className="external-journal__item-head">
        <ExecutionOutcomeBadge outcome={execution.outcome} />
        <time className="task-list__item-time">Исход {formatUtcAsLocal(execution.occurredAt)}</time>
      </div>
      <p className="external-journal__line">
        Исполнение: <span className="external-journal__id">{execution.executionId}</span>
      </p>
      <p className="external-journal__line">
        Задание:{' '}
        <Link to={`${EXTERNAL_TASK_DETAILS_PATH}/${execution.businessTaskId}`}>
          <span className="external-journal__id">{execution.businessTaskId}</span>
        </Link>
      </p>
    </>
  )
}

/**
 * Независимый журнал бизнес-исполнений (GET /api/external-service/executions):
 * эмулятор исполняет одно задание не более одного раза, поэтому журнал
 * позволяет сверить число исполнений с числом операций доставки. Фильтры
 * контракта живут в query-строке адреса. Только чтение; журнал нельзя
 * изменить из пользовательского интерфейса.
 */
export function ExternalExecutionsJournal() {
  const [searchParams, setSearchParams] = useSearchParams()
  const params = parseExternalExecutionsParams(searchParams)

  const applyParams = (patch: Partial<ExternalExecutionsParams>) => {
    setSearchParams(buildExternalExecutionsSearch({ ...params, ...patch }), { replace: true })
  }

  return (
    <section className="task-list" aria-label="Внешние исполнения">
      <div className="task-list__header">
        <h1>Внешние исполнения</h1>
      </div>
      <p className="task-list__meta">
        Независимый журнал фактических бизнес-исполнений эмулятора: одно задание исполняется не
        более одного раза независимо от числа доставок.
      </p>
      <ExternalExecutionsFilters params={params} onApply={applyParams} />
      <ExternalJournalResults
        key={searchParams.toString()}
        fetchPage={() => fetchExternalExecutions(params)}
        renderItem={(execution) => <ExternalExecutionItemView execution={execution} />}
        itemKey={(execution) => String(execution.executionId)}
        listLabel="Внешние исполнения"
        loadingLabel="Загрузка исполнений…"
        emptyTitle="Исполнений пока нет"
        emptyDescription="Исполнения появятся после первой успешной обработки задания эмулятором."
        hasFilters={params.businessTaskId !== '' || params.outcome !== ''}
        onPageChange={(nextPage) => applyParams({ page: nextPage })}
      />
    </section>
  )
}
