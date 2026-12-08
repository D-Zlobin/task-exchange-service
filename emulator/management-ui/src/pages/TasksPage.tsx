import { useEffect, useState, type FormEvent } from 'react'
import { Link, useSearchParams } from 'react-router-dom'
import { DEFAULT_SORT, managementApi, type ExternalTaskStatus } from '../api/client'
import { EmptyBlock, ErrorBlock, LoadingBlock } from '../components/QueryStateView'
import { Badge } from '../features/owner-registry/Badge'
import { formatUtcDateTime } from '../features/owner-registry/format'
import { TASK_STATUS_LABELS, TASK_STATUS_TONES } from '../features/owner-registry/labels'
import { Pagination } from '../features/owner-registry/Pagination'
import { SortableTh } from '../features/owner-registry/SortableTh'
import { formatSort, parseSort, TASK_SORT_FIELDS } from '../features/owner-registry/sort'
import { useManagementQuery } from '../hooks/useManagementQuery'

export const TASKS_PAGE_SIZE = 10

const TASK_STATUSES = Object.keys(TASK_STATUS_LABELS) as ExternalTaskStatus[]

function parsePage(raw: string | null): number {
  const page = Number.parseInt(raw ?? '', 10)
  return Number.isInteger(page) && page >= 0 ? page : 0
}

/**
 * Реестр внешних заданий. Состояние поиска, фильтра, сортировки и страницы
 * хранится в URL — задания можно найти, отфильтровать по внешнему состоянию и
 * вернуться к той же выборке по прямой ссылке. Журнал доступен только для
 * чтения: никаких изменяющих элементов управления.
 */
export default function TasksPage() {
  const [searchParams, setSearchParams] = useSearchParams()
  const query = searchParams.get('query') ?? ''
  const rawStatus = searchParams.get('status')
  const status = TASK_STATUSES.includes(rawStatus as ExternalTaskStatus)
    ? (rawStatus as ExternalTaskStatus)
    : null
  const sort = parseSort(searchParams.get('sort'), TASK_SORT_FIELDS)
  const page = parsePage(searchParams.get('page'))

  const [queryDraft, setQueryDraft] = useState(query)
  useEffect(() => {
    setQueryDraft(query)
  }, [query])

  const { state, reload } = useManagementQuery(
    () =>
      managementApi.listTasks({
        query: query || undefined,
        status: status ?? undefined,
        page,
        size: TASKS_PAGE_SIZE,
        sort: formatSort(sort),
      }),
    [query, status, sort.field, sort.direction, page],
  )

  function updateParams(next: {
    query?: string | null
    status?: string | null
    sort?: string
    page?: number
  }) {
    const params = new URLSearchParams(searchParams)
    const apply = (key: string, value: string | null | undefined) => {
      if (value === undefined) return
      if (value === null || value === '') {
        params.delete(key)
      } else {
        params.set(key, value)
      }
    }
    apply('query', next.query)
    apply('status', next.status)
    apply('sort', next.sort)
    const nextPage = next.page ?? parsePage(params.get('page'))
    if (nextPage === 0) {
      params.delete('page')
    } else {
      params.set('page', String(nextPage))
    }
    setSearchParams(params)
  }

  function applySearch(event: FormEvent<HTMLFormElement>) {
    event.preventDefault()
    updateParams({ query: queryDraft.trim() || null, page: 0 })
  }

  function applyStatus(nextStatus: string) {
    updateParams({ status: nextStatus === '' ? null : nextStatus, page: 0 })
  }

  const filtersActive = query !== '' || status !== null

  return (
    <section>
      <h1>Внешние задания</h1>
      <p className="page-note">
        Реестр заданий эмулятора: одна строка на уникальный businessTaskId; столбцы «Операций» и
        «Исполнений» показывают, сколько раз задание передавалось и сколько раз оно фактически
        исполнялось (не более одного). Только для чтения.
      </p>

      <form className="filter-bar" onSubmit={applySearch}>
        <label className="field">
          <span>Поиск по businessTaskId</span>
          <input
            type="search"
            name="query"
            value={queryDraft}
            onChange={(event) => setQueryDraft(event.target.value)}
            placeholder="Часть UUID"
          />
        </label>
        <label className="field">
          <span>Внешнее состояние</span>
          <select
            name="status"
            value={status ?? ''}
            onChange={(event) => applyStatus(event.target.value)}
          >
            <option value="">Все состояния</option>
            {TASK_STATUSES.map((item) => (
              <option key={item} value={item}>
                {TASK_STATUS_LABELS[item]}
              </option>
            ))}
          </select>
        </label>
        <button type="submit" className="button">
          Найти
        </button>
      </form>

      {state.status === 'loading' && <LoadingBlock label="Загрузка реестра заданий…" />}
      {state.status === 'error' && <ErrorBlock error={state.error} onRetry={reload} />}
      {state.status === 'success' && state.data.content.length === 0 && (
        <EmptyBlock
          label={
            filtersActive
              ? 'По заданным поиску и фильтру задания не найдены.'
              : 'Внешние задания пока отсутствуют: эмулятор ещё не получил ни одного businessTaskId.'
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
                    field="businessTaskId"
                    label="BusinessTaskId"
                    sort={sort}
                    onSortChange={(next) => updateParams({ sort: formatSort(next), page: 0 })}
                  />
                  <th>Название</th>
                  <SortableTh
                    field="status"
                    label="Состояние"
                    sort={sort}
                    onSortChange={(next) => updateParams({ sort: formatSort(next), page: 0 })}
                  />
                  <th>Операций</th>
                  <th>Исполнений</th>
                  <SortableTh
                    field="createdAt"
                    label="Создано"
                    sort={sort}
                    onSortChange={(next) => updateParams({ sort: formatSort(next), page: 0 })}
                  />
                </tr>
              </thead>
              <tbody>
                {state.data.content.map((task) => (
                  <tr key={task.businessTaskId}>
                    <td>
                      <Link to={`/tasks/${task.businessTaskId}`}>{task.businessTaskId}</Link>
                    </td>
                    <td>{task.title}</td>
                    <td>
                      <Badge tone={TASK_STATUS_TONES[task.status]}>
                        {TASK_STATUS_LABELS[task.status]}
                      </Badge>
                    </td>
                    <td>{task.operationsTotal}</td>
                    <td>{task.executionsTotal}</td>
                    <td>{formatUtcDateTime(task.createdAt)}</td>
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
            onPageChange={(nextPage) => updateParams({ page: nextPage })}
          />
        </>
      )}
      <p className="page-note page-note--technical">
        Связанный endpoint: <code>GET /management/api/tasks</code> (по умолчанию{' '}
        <code>sort={DEFAULT_SORT.tasks}</code>).
      </p>
    </section>
  )
}
