import { useState, type FormEvent } from 'react'
import { useSearchParams } from 'react-router-dom'
import { managementApi, type OperationOutcome } from '../api/client'
import { EmptyBlock, ErrorBlock, LoadingBlock } from '../components/QueryStateView'
import { Badge } from '../features/owner-registry/Badge'
import { formatUtcDateTime } from '../features/owner-registry/format'
import {
  OPERATION_OUTCOME_LABELS,
  OPERATION_OUTCOME_TONES,
} from '../features/owner-registry/labels'
import { Pagination } from '../features/owner-registry/Pagination'
import { SortableTh } from '../features/owner-registry/SortableTh'
import { formatSort, OPERATION_SORT_FIELDS, parseSort } from '../features/owner-registry/sort'
import { useManagementQuery } from '../hooks/useManagementQuery'

export const OPERATIONS_PAGE_SIZE = 10

const OUTCOMES = Object.keys(OPERATION_OUTCOME_LABELS) as OperationOutcome[]

/**
 * Журнал входящих операций (read-only). Каждая физическая доставка — отдельная
 * запись с новым operationId, поэтому по одному businessTaskId здесь может быть
 * несколько строк, а фактическое исполнение при этом остаётся одним. Начальные
 * фильтры можно передать через query string (например, из карточки задания).
 */
export default function OperationsPage() {
  const [searchParams] = useSearchParams()
  const [businessTaskIdDraft, setBusinessTaskIdDraft] = useState(
    () => searchParams.get('businessTaskId') ?? '',
  )
  const [businessTaskId, setBusinessTaskId] = useState(() => searchParams.get('businessTaskId') ?? '')
  const [outcome, setOutcome] = useState<OperationOutcome | ''>(() => {
    const raw = searchParams.get('outcome')
    return OUTCOMES.includes(raw as OperationOutcome) ? (raw as OperationOutcome) : ''
  })
  const [sort, setSort] = useState(() => parseSort(searchParams.get('sort'), OPERATION_SORT_FIELDS))
  const [page, setPage] = useState(0)

  const { state, reload } = useManagementQuery(
    () =>
      managementApi.listOperations({
        businessTaskId: businessTaskId || undefined,
        outcome: outcome || undefined,
        page,
        size: OPERATIONS_PAGE_SIZE,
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
    setOutcome(nextOutcome === '' ? '' : (nextOutcome as OperationOutcome))
    setPage(0)
  }

  function applySort(next: Parameters<typeof setSort>[0]) {
    setSort(next)
    setPage(0)
  }

  const filtersActive = businessTaskId !== '' || outcome !== ''

  return (
    <section>
      <h1>Журнал входящих операций</h1>
      <p className="page-note">
        Отдельная запись с уникальным operationId создаётся на каждую доставку, включая повторы
        одного businessTaskId: поэтому несколько строк журнала с разными operationId ссылаются на
        один и тот же businessTaskId и одно фактическое исполнение. Журнал доступен только для
        чтения и не редактируется.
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
          <span>Исход операции</span>
          <select name="outcome" value={outcome} onChange={(event) => applyOutcome(event.target.value)}>
            <option value="">Все исходы</option>
            {OUTCOMES.map((item) => (
              <option key={item} value={item}>
                {OPERATION_OUTCOME_LABELS[item]}
              </option>
            ))}
          </select>
        </label>
        <button type="submit" className="button">
          Применить
        </button>
      </form>

      {state.status === 'loading' && <LoadingBlock label="Загрузка журнала операций…" />}
      {state.status === 'error' && <ErrorBlock error={state.error} onRetry={reload} />}
      {state.status === 'success' && state.data.content.length === 0 && (
        <EmptyBlock
          label={
            filtersActive
              ? 'По заданным фильтрам операции не найдены.'
              : 'Журнал операций пуст: эмулятор ещё не получил ни одной входящей операции.'
          }
        />
      )}
      {state.status === 'success' && state.data.content.length > 0 && (
        <>
          <div className="table-wrap">
            <table className="data-table">
              <thead>
                <tr>
                  <SortableTh field="operationId" label="OperationId" sort={sort} onSortChange={applySort} />
                  <SortableTh
                    field="businessTaskId"
                    label="BusinessTaskId"
                    sort={sort}
                    onSortChange={applySort}
                  />
                  <SortableTh field="receivedAt" label="Получена" sort={sort} onSortChange={applySort} />
                  <th>Исход</th>
                  <th>Причина отказа</th>
                </tr>
              </thead>
              <tbody>
                {state.data.content.map((operation) => (
                  <tr key={operation.operationId}>
                    <td>
                      <code>{operation.operationId}</code>
                    </td>
                    <td>
                      <code>{operation.businessTaskId}</code>
                    </td>
                    <td>{formatUtcDateTime(operation.receivedAt)}</td>
                    <td>
                      <Badge tone={OPERATION_OUTCOME_TONES[operation.outcome]}>
                        {OPERATION_OUTCOME_LABELS[operation.outcome]}
                      </Badge>
                    </td>
                    <td>{operation.rejectionReason ?? '—'}</td>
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
        Связанный endpoint: <code>GET /management/api/operations</code>
      </p>
    </section>
  )
}
