import { useState, type FormEvent } from 'react'
import { useSearchParams } from 'react-router-dom'
import {
  managementApi,
  type DeliveryStatus,
  type ResultOutcome,
  type ResultSource,
} from '../api/client'
import { EmptyBlock, ErrorBlock, LoadingBlock } from '../components/QueryStateView'
import { Badge } from '../features/owner-registry/Badge'
import { formatUtcDateTime } from '../features/owner-registry/format'
import {
  DELIVERY_STATUS_LABELS,
  DELIVERY_STATUS_TONES,
  RESULT_OUTCOME_LABELS,
  RESULT_OUTCOME_TONES,
  RESULT_SOURCE_LABELS,
  RESULT_SOURCE_TONES,
} from '../features/result-release/labels'
import { Pagination } from '../features/owner-registry/Pagination'
import { ResultReleaseSection } from '../features/result-release/ResultReleaseSection'
import {
  appendResultId,
  countOccurrences,
  removeResultId,
  RESULT_SORT_FIELDS,
} from '../features/result-release/release-order'
import { SortableTh } from '../features/owner-registry/SortableTh'
import { formatSort, parseSort } from '../features/owner-registry/sort'
import { useManagementQuery } from '../hooks/useManagementQuery'

export const RESULTS_PAGE_SIZE = 10

const OUTCOMES = Object.keys(RESULT_OUTCOME_LABELS) as ResultOutcome[]
const SOURCES = Object.keys(RESULT_SOURCE_LABELS) as ResultSource[]
const DELIVERY_STATUSES = Object.keys(DELIVERY_STATUS_LABELS) as DeliveryStatus[]

/**
 * Журнал исходящих результатов и их доставки (WP-03-08). Записи доступны
 * только для чтения: содержимое уже записанных результатов не редактируется и
 * исправленные результаты здесь не создаются. Ожидающие (PENDING) результаты
 * можно отметить в явный упорядоченный список и доставить вручную; порядок,
 * повторы ID и ключи идемпотентности — в ResultReleaseSection.
 */
export default function ResultsPage() {
  const [searchParams] = useSearchParams()
  const [businessTaskIdDraft, setBusinessTaskIdDraft] = useState(
    () => searchParams.get('businessTaskId') ?? '',
  )
  const [businessTaskId, setBusinessTaskId] = useState(() => searchParams.get('businessTaskId') ?? '')
  const [outcome, setOutcome] = useState<ResultOutcome | ''>(() => {
    const raw = searchParams.get('outcome')
    return OUTCOMES.includes(raw as ResultOutcome) ? (raw as ResultOutcome) : ''
  })
  const [source, setSource] = useState<ResultSource | ''>(() => {
    const raw = searchParams.get('source')
    return SOURCES.includes(raw as ResultSource) ? (raw as ResultSource) : ''
  })
  const [deliveryStatus, setDeliveryStatus] = useState<DeliveryStatus | ''>(() => {
    const raw = searchParams.get('deliveryStatus')
    return DELIVERY_STATUSES.includes(raw as DeliveryStatus) ? (raw as DeliveryStatus) : ''
  })
  const [sort, setSort] = useState(() => parseSort(searchParams.get('sort'), RESULT_SORT_FIELDS))
  const [page, setPage] = useState(0)
  const [order, setOrder] = useState<string[]>([])

  const { state, reload } = useManagementQuery(
    () =>
      managementApi.listResults({
        businessTaskId: businessTaskId || undefined,
        outcome: outcome || undefined,
        source: source || undefined,
        deliveryStatus: deliveryStatus || undefined,
        page,
        size: RESULTS_PAGE_SIZE,
        sort: formatSort(sort),
      }),
    [businessTaskId, outcome, source, deliveryStatus, sort.field, sort.direction, page],
  )

  function applyBusinessTaskId(event: FormEvent<HTMLFormElement>) {
    event.preventDefault()
    setBusinessTaskId(businessTaskIdDraft.trim())
    setPage(0)
  }

  function applySort(next: Parameters<typeof setSort>[0]) {
    setSort(next)
    setPage(0)
  }

  function toggleSelection(resultId: string) {
    setOrder((current) =>
      current.includes(resultId) ? removeResultId(current, resultId) : appendResultId(current, resultId),
    )
  }

  const filtersActive = businessTaskId !== '' || outcome !== '' || source !== '' || deliveryStatus !== ''

  return (
    <section>
      <h1>Журнал результатов и доставок</h1>
      <p className="page-note">
        Первичные и исправленные результаты, дубли, задержки и попытки доставки с монотонным sequence
        (курсор сверки). Журнал доступен только для чтения: содержимое уже записанных результатов не
        редактируется и исправленные результаты здесь не создаются. Ручная доставка выполняется командой
        с выбранными ожидающими resultId в явном порядке (см. раздел ниже).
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
          <span>Исход результата</span>
          <select
            name="outcome"
            value={outcome}
            onChange={(event) => {
              setOutcome(event.target.value === '' ? '' : (event.target.value as ResultOutcome))
              setPage(0)
            }}
          >
            <option value="">Все исходы</option>
            {OUTCOMES.map((item) => (
              <option key={item} value={item}>
                {RESULT_OUTCOME_LABELS[item]}
              </option>
            ))}
          </select>
        </label>
        <label className="field">
          <span>Происхождение</span>
          <select
            name="source"
            value={source}
            onChange={(event) => {
              setSource(event.target.value === '' ? '' : (event.target.value as ResultSource))
              setPage(0)
            }}
          >
            <option value="">Все источники</option>
            {SOURCES.map((item) => (
              <option key={item} value={item}>
                {RESULT_SOURCE_LABELS[item]}
              </option>
            ))}
          </select>
        </label>
        <label className="field">
          <span>Статус доставки</span>
          <select
            name="deliveryStatus"
            value={deliveryStatus}
            onChange={(event) => {
              setDeliveryStatus(
                event.target.value === '' ? '' : (event.target.value as DeliveryStatus),
              )
              setPage(0)
            }}
          >
            <option value="">Все статусы</option>
            {DELIVERY_STATUSES.map((item) => (
              <option key={item} value={item}>
                {DELIVERY_STATUS_LABELS[item]}
              </option>
            ))}
          </select>
        </label>
        <button type="submit" className="button">
          Применить
        </button>
      </form>

      {state.status === 'loading' && <LoadingBlock label="Загрузка журнала результатов…" />}
      {state.status === 'error' && <ErrorBlock error={state.error} onRetry={reload} />}
      {state.status === 'success' && state.data.content.length === 0 && (
        <EmptyBlock
          label={
            filtersActive
              ? 'По заданным фильтрам результаты не найдены.'
              : 'Журнал результатов пуст: эмулятор ещё не сохранил ни одного результата.'
          }
        />
      )}
      {state.status === 'success' && state.data.content.length > 0 && (
        <>
          <div className="table-wrap">
            <table className="data-table">
              <thead>
                <tr>
                  <th>Выбор</th>
                  <SortableTh field="sequence" label="Sequence" sort={sort} onSortChange={applySort} />
                  <SortableTh field="resultId" label="ResultId" sort={sort} onSortChange={applySort} />
                  <th>BusinessTaskId</th>
                  <th>Исход</th>
                  <th>Происхождение</th>
                  <SortableTh field="occurredAt" label="Наступил" sort={sort} onSortChange={applySort} />
                  <th>Статус доставки</th>
                  <th>Попытки</th>
                  <th>Последняя попытка</th>
                  <th>Доставлен</th>
                </tr>
              </thead>
              <tbody>
                {state.data.content.map((result, rowIndex) => {
                  const selectable = result.delivery.status === 'PENDING'
                  const occurrences = countOccurrences(order, result.resultId)
                  return (
                    <tr key={`${result.resultId}-${rowIndex}`}>
                      <td>
                        {selectable ? (
                          <>
                            <input
                              type="checkbox"
                              checked={occurrences > 0}
                              onChange={() => toggleSelection(result.resultId)}
                              aria-label={`Выбрать результат ${result.resultId} к ручной доставке`}
                            />{' '}
                            {occurrences > 0 && (
                              <button
                                type="button"
                                onClick={() => setOrder((current) => appendResultId(current, result.resultId))}
                                aria-label={`Повторить ID ${result.resultId} в очереди доставки`}
                                title="Добавить этот resultId ещё раз в конец очереди — для демонстрации дубля"
                              >
                                ещё раз
                              </button>
                            )}
                          </>
                        ) : (
                          '—'
                        )}
                      </td>
                      <td>{result.sequence}</td>
                      <td>
                        <code>{result.resultId}</code>
                      </td>
                      <td>
                        <code>{result.businessTaskId}</code>
                      </td>
                      <td>
                        <Badge tone={RESULT_OUTCOME_TONES[result.outcome]}>
                          {RESULT_OUTCOME_LABELS[result.outcome]}
                        </Badge>
                      </td>
                      <td>
                        <Badge tone={RESULT_SOURCE_TONES[result.source]}>
                          {RESULT_SOURCE_LABELS[result.source]}
                        </Badge>
                      </td>
                      <td>{formatUtcDateTime(result.occurredAt)}</td>
                      <td>
                        <Badge tone={DELIVERY_STATUS_TONES[result.delivery.status]}>
                          {DELIVERY_STATUS_LABELS[result.delivery.status]}
                        </Badge>
                      </td>
                      <td>{result.delivery.attempts}</td>
                      <td>
                        {result.delivery.lastAttemptAt == null
                          ? '—'
                          : formatUtcDateTime(result.delivery.lastAttemptAt)}
                      </td>
                      <td>
                        {result.delivery.deliveredAt == null
                          ? '—'
                          : formatUtcDateTime(result.delivery.deliveredAt)}
                      </td>
                    </tr>
                  )
                })}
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

      <ResultReleaseSection order={order} onOrderChange={setOrder} onReleased={reload} />

      <p className="page-note page-note--technical">
        Связанные endpoint'ы: <code>GET /management/api/results</code> и{' '}
        <code>POST /management/api/results/release</code>
      </p>
    </section>
  )
}
