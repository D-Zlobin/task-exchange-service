import { useState, type FormEvent } from 'react'
import { useSearchParams } from 'react-router-dom'
import { managementApi, type ExecutionOutcome } from '../api/client'
import { EmptyBlock, ErrorBlock, LoadingBlock } from '../components/QueryStateView'
import { Badge } from '../features/owner-registry/Badge'
import { formatUtcDateTime } from '../features/owner-registry/format'
import {
  EXECUTION_OUTCOME_LABELS,
  EXECUTION_OUTCOME_TONES,
} from '../features/owner-registry/labels'
import { Pagination } from '../features/owner-registry/Pagination'
import { SortableTh } from '../features/owner-registry/SortableTh'
import { EXECUTION_SORT_FIELDS, formatSort, parseSort } from '../features/owner-registry/sort'
import { useManagementQuery } from '../hooks/useManagementQuery'

export const EXECUTIONS_PAGE_SIZE = 10

const OUTCOMES = Object.keys(EXECUTION_OUTCOME_LABELS) as ExecutionOutcome[]

/**
 * Независимый журнал фактических бизнес-исполнений (read-only). На один
 * businessTaskId существует не более одной записи независимо от числа операций;
 * журнал нельзя редактировать ни из UI, ни через API. Начальные фильтры можно
 * передать через query string (например, из карточки задания).
 */
export default function ExecutionsPage() {
  const [searchParams] = useSearchParams()
  const [businessTaskIdDraft, setBusinessTaskIdDraft] = useState(
    () => searchParams.get('businessTaskId') ?? '',
  )
  const [businessTaskId, setBusinessTaskId] = useState(() => searchParams.get('businessTaskId') ?? '')
  const [outcome, setOutcome] = useState<ExecutionOutcome | ''>(() => {
    const raw = searchParams.get('outcome')
    return OUTCOMES.includes(raw as ExecutionOutcome) ? (raw as ExecutionOutcome) : ''
  })
  const [sort, setSort] = useState(() => parseSort(searchParams.get('sort'), EXECUTION_SORT_FIELDS))
  const [page, setPage] = useState(0)

  const { state, reload } = useManagementQuery(
    () =>
      managementApi.listExecutions({
        businessTaskId: businessTaskId || undefined,
        outcome: outcome || undefined,
        page,
        size: EXECUTIONS_PAGE_SIZE,
        sort: formatSort(sort),
      }),
    [businessTaskId, outcome, sort.field, sort.direction, page],
  )

  function applyBusinessTaskId(event: FormEvent<HTMLFormElement>) {
    event.preventDefault()
    setBusinessTaskId(businessTaskIdDraft.trim())
    setPage(0)
  }

  function applyOutcome(nextOutcome: string) {
    setOutcome(nextOutcome === '' ? '' : (nextOutcome as ExecutionOutcome))
    setPage(0)
  }

  function applySort(next: Parameters<typeof setSort>[0]) {
    setSort(next)
    setPage(0)
  }

  const filtersActive = businessTaskId !== '' || outcome !== ''

  return (
    <section>
      <h1>Журнал бизнес-исполнений</h1>
      <p className="page-note">
        Независимый счётчик фактических исполнений эмулятора: на один businessTaskId приходится не
        более одной записи, даже если задание доставлялось несколько раз с разными operationId.
        Журнал доступен только для чтения и не редактируется.
      </p>

      <form className="filter-bar" onSubmit={applyBusinessTaskId}>
        <label className="field">
          <span>Фильтр по businessTaskId</span>
          <input
            type="search"
            name="businessTaskId"
            value={businessTaskIdDraft}
            onChange={(event) => setBusinessTaskIdDraft(event.target.value)}
            placeholder="UUID задания"
          />
        </label>
        <label className="field">
          <span>Исход исполнения</span>
          <select name="outcome" value={outcome} onChange={(event) => applyOutcome(event.target.value)}>
            <option value="">Все исходы</option>
            {OUTCOMES.map((item) => (
              <option key={item} value={item}>
                {EXECUTION_OUTCOME_LABELS[item]}
              </option>
            ))}
          </select>
        </label>
        <button type="submit" className="button">
          Применить
        </button>
      </form>

      {state.status === 'loading' && <LoadingBlock label="Загрузка журнала исполнений…" />}
      {state.status === 'error' && <ErrorBlock error={state.error} onRetry={reload} />}
      {state.status === 'success' && state.data.content.length === 0 && (
        <EmptyBlock
          label={
            filtersActive
              ? 'По заданным фильтрам исполнения не найдены.'
              : 'Журнал исполнений пуст: ни одно бизнес-задание ещё не исполнялось.'
          }
        />
      )}
      {state.status === 'success' && state.data.content.length > 0 && (
        <>
          <div className="table-wrap">
            <table className="data-table">
              <thead>
                <tr>
                  <SortableTh
                    field="executionId"
                    label="ExecutionId"
                    sort={sort}
                    onSortChange={applySort}
                  />
                  <SortableTh
                    field="businessTaskId"
                    label="BusinessTaskId"
                    sort={sort}
                    onSortChange={applySort}
                  />
                  <th>Исход</th>
                  <SortableTh field="occurredAt" label="Наступил" sort={sort} onSortChange={applySort} />
                </tr>
              </thead>
              <tbody>
                {state.data.content.map((execution) => (
                  <tr key={execution.executionId}>
                    <td>
                      <code>#{execution.executionId}</code>
                    </td>
                    <td>
                      <code>{execution.businessTaskId}</code>
                    </td>
                    <td>
                      <Badge tone={EXECUTION_OUTCOME_TONES[execution.outcome]}>
                        {EXECUTION_OUTCOME_LABELS[execution.outcome]}
                      </Badge>
                    </td>
                    <td>{formatUtcDateTime(execution.occurredAt)}</td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
          <Pagination
            page={state.data.page}
            size={state.data.size}
            totalElements={state.data.totalElements}
            totalPages={state.data.totalPages}
            onPageChange={setPage}
          />
        </>
      )}
      <p className="page-note page-note--technical">
        Связанный endpoint: <code>GET /management/api/executions</code>
      </p>
    </section>
  )
}
