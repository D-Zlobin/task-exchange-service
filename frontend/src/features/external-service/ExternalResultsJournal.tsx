import { useState } from 'react'
import { Link, useSearchParams } from 'react-router-dom'
import { formatUtcAsLocal } from '../../api/datetime'
import {
  fetchExternalResults,
  type DeliveryStatus,
  type ExternalResultEntry,
  type ExternalResultsParams,
  type ResultOutcome,
  type ResultSource,
} from './api'
import { DeliveryStatusBadge, ResultOutcomeBadge, ResultSourceBadge } from './badges'
import {
  BUSINESS_TASK_ID_FILTER_ERROR,
  BusinessTaskIdFilterField,
} from './BusinessTaskIdFilterField'
import { ExternalJournalResults } from './ExternalJournalResults'
import { DELIVERY_STATUS_LABELS, RESULT_OUTCOME_LABELS, RESULT_SOURCE_LABELS } from './labels'
import {
  buildExternalResultsSearch,
  DELIVERY_STATUSES,
  isBusinessTaskIdFilter,
  parseExternalResultsParams,
  RESULT_OUTCOMES,
  RESULT_SOURCES,
} from './list-params'
import { EXTERNAL_TASK_DETAILS_PATH } from './paths'
import './external-service.css'

interface ExternalResultsFiltersProps {
  params: ExternalResultsParams
  onApply: (patch: Partial<ExternalResultsParams>) => void
}

function ExternalResultsFilters({ params, onApply }: ExternalResultsFiltersProps) {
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
        id="external-results-task"
        defaultValue={params.businessTaskId}
        error={businessTaskIdError}
      />
      <div className="task-list__field">
        <label htmlFor="external-results-outcome">Исход результата</label>
        <select
          id="external-results-outcome"
          name="outcome"
          value={params.outcome}
          onChange={(event) =>
            onApply({ outcome: (event.target.value || '') as ResultOutcome | '', page: 0 })
          }
        >
          <option value="">Все исходы</option>
          {RESULT_OUTCOMES.map((outcome) => (
            <option key={outcome} value={outcome}>
              {RESULT_OUTCOME_LABELS[outcome]}
            </option>
          ))}
        </select>
      </div>
      <div className="task-list__field">
        <label htmlFor="external-results-source">Происхождение</label>
        <select
          id="external-results-source"
          name="source"
          value={params.source}
          onChange={(event) =>
            onApply({ source: (event.target.value || '') as ResultSource | '', page: 0 })
          }
        >
          <option value="">Любое происхождение</option>
          {RESULT_SOURCES.map((source) => (
            <option key={source} value={source}>
              {RESULT_SOURCE_LABELS[source]}
            </option>
          ))}
        </select>
      </div>
      <div className="task-list__field">
        <label htmlFor="external-results-delivery">Состояние доставки</label>
        <select
          id="external-results-delivery"
          name="deliveryStatus"
          value={params.deliveryStatus}
          onChange={(event) =>
            onApply({ deliveryStatus: (event.target.value || '') as DeliveryStatus | '', page: 0 })
          }
        >
          <option value="">Любое состояние</option>
          {DELIVERY_STATUSES.map((status) => (
            <option key={status} value={status}>
              {DELIVERY_STATUS_LABELS[status]}
            </option>
          ))}
        </select>
      </div>
      <div className="task-list__field">
        <label htmlFor="external-results-sort">Сортировка</label>
        <select
          id="external-results-sort"
          name="sort"
          value={params.sort}
          onChange={(event) =>
            onApply({ sort: event.target.value as ExternalResultsParams['sort'], page: 0 })
          }
        >
          <option value="sequence,desc">Сначала новые</option>
          <option value="sequence,asc">Сначала старые</option>
          <option value="occurredAt,desc">По времени исхода</option>
        </select>
      </div>
      <button type="submit" className="task-list__button">
        Найти
      </button>
    </form>
  )
}

function ExternalResultItemView({ result }: { result: ExternalResultEntry }) {
  return (
    <>
      <div className="external-journal__item-head">
        <ResultOutcomeBadge outcome={result.outcome} />
        <ResultSourceBadge source={result.source} />
        <DeliveryStatusBadge status={result.delivery.status} />
        <time className="task-list__item-time">Исход {formatUtcAsLocal(result.occurredAt)}</time>
      </div>
      <p className="external-journal__line">
        result_id: <span className="external-journal__id">{result.resultId}</span> · №{' '}
        {result.sequence} в журнале
      </p>
      <p className="external-journal__line">
        Задание:{' '}
        <Link to={`${EXTERNAL_TASK_DETAILS_PATH}/${result.businessTaskId}`}>
          <span className="external-journal__id">{result.businessTaskId}</span>
        </Link>
      </p>
      <p className="external-journal__line">
        operation_id:{' '}
        {result.operationId ? (
          <span className="external-journal__id">{result.operationId}</span>
        ) : (
          'нет (исправленный результат без новой операции)'
        )}
      </p>
      <p className="external-journal__line">
        Попыток доставки: {result.delivery.attempts}
        {result.delivery.lastAttemptAt
          ? ` · Последняя попытка: ${formatUtcAsLocal(result.delivery.lastAttemptAt)}`
          : ''}
        {result.delivery.deliveredAt
          ? ` · Доставлен: ${formatUtcAsLocal(result.delivery.deliveredAt)}`
          : ''}
      </p>
    </>
  )
}

/**
 * Журнал результатов и попыток их доставки (GET /api/external-service/results):
 * первичные и исправленные результаты, дубли и задержки с монотонным sequence.
 * Попытки доставки показываются по каждому результату; повторная доставка
 * одного result_id видна по счётчику попыток. Только чтение; ошибка чтения
 * не подменяется пустым журналом.
 */
export function ExternalResultsJournal() {
  const [searchParams, setSearchParams] = useSearchParams()
  const params = parseExternalResultsParams(searchParams)

  const applyParams = (patch: Partial<ExternalResultsParams>) => {
    setSearchParams(buildExternalResultsSearch({ ...params, ...patch }), { replace: true })
  }

  return (
    <section className="task-list" aria-label="Внешние результаты">
      <div className="task-list__header">
        <h1>Внешние результаты</h1>
      </div>
      <p className="task-list__meta">
        Результаты эмулятора и попытки их доставки в основное приложение, включая дубли,
        задержки и исправленные результаты владельца. result_id совпадает с внутренней историей
        задания.
      </p>
      <ExternalResultsFilters params={params} onApply={applyParams} />
      <ExternalJournalResults
        key={searchParams.toString()}
        fetchPage={() => fetchExternalResults(params)}
        renderItem={(result) => <ExternalResultItemView result={result} />}
        itemKey={(result) => `${result.resultId}:${result.sequence}`}
        listLabel="Внешние результаты"
        loadingLabel="Загрузка результатов…"
        emptyTitle="Результатов пока нет"
        emptyDescription="Результаты появятся после первого завершённого исполнения в эмуляторе."
        hasFilters={
          params.businessTaskId !== '' ||
          params.outcome !== '' ||
          params.source !== '' ||
          params.deliveryStatus !== ''
        }
        onPageChange={(nextPage) => applyParams({ page: nextPage })}
      />
    </section>
  )
}
