import { Link, useSearchParams } from 'react-router-dom'
import { formatUtcAsLocal } from '../../api/datetime'
import {
  fetchExternalTaskList,
  type ExternalTaskListItem,
  type ExternalTaskListParams,
  type ExternalTaskStatus,
} from './api'
import { ExternalTaskStatusBadge } from './badges'
import { ExternalJournalResults } from './ExternalJournalResults'
import { EXTERNAL_TASK_STATUS_LABELS } from './labels'
import {
  buildExternalTaskListSearch,
  EXTERNAL_TASK_STATUSES,
  parseExternalTaskListParams,
} from './list-params'
import { EXTERNAL_TASK_DETAILS_PATH } from './paths'
import './external-service.css'

interface ExternalTaskListFiltersProps {
  params: ExternalTaskListParams
  onApply: (patch: Partial<ExternalTaskListParams>) => void
}

function ExternalTaskListFilters({ params, onApply }: ExternalTaskListFiltersProps) {
  return (
    <form
      className="task-list__filters"
      key={params.query}
      onSubmit={(event) => {
        event.preventDefault()
        const form = new FormData(event.currentTarget)
        onApply({ query: String(form.get('query') ?? '').trim(), page: 0 })
      }}
    >
      <div className="task-list__field">
        <label htmlFor="external-tasks-query">Поиск по идентификатору задания</label>
        <input id="external-tasks-query" name="query" type="search" defaultValue={params.query} />
      </div>
      <div className="task-list__field">
        <label htmlFor="external-tasks-status">Внешнее состояние</label>
        <select
          id="external-tasks-status"
          name="status"
          value={params.status}
          onChange={(event) =>
            onApply({ status: (event.target.value || '') as ExternalTaskStatus | '', page: 0 })
          }
        >
          <option value="">Все состояния</option>
          {EXTERNAL_TASK_STATUSES.map((status) => (
            <option key={status} value={status}>
              {EXTERNAL_TASK_STATUS_LABELS[status]}
            </option>
          ))}
        </select>
      </div>
      <div className="task-list__field">
        <label htmlFor="external-tasks-sort">Сортировка</label>
        <select
          id="external-tasks-sort"
          name="sort"
          value={params.sort}
          onChange={(event) =>
            onApply({ sort: event.target.value as ExternalTaskListParams['sort'], page: 0 })
          }
        >
          <option value="createdAt,desc">Сначала новые</option>
          <option value="createdAt,asc">Сначала старые</option>
          <option value="businessTaskId,asc">По идентификатору</option>
        </select>
      </div>
      <button type="submit" className="task-list__button">
        Найти
      </button>
    </form>
  )
}

function ExternalTaskListItemView({ task }: { task: ExternalTaskListItem }) {
  return (
    <>
      <div className="task-list__item-main">
        <Link className="task-list__item-title" to={`${EXTERNAL_TASK_DETAILS_PATH}/${task.businessTaskId}`}>
          {task.title}
        </Link>
        <span className="task-list__item-time">
          Задание <span className="external-journal__id">{task.businessTaskId}</span>
        </span>
        <span className="task-list__item-time">
          Создано {formatUtcAsLocal(task.createdAt)} · Операций: {task.operationsTotal} · Исполнений:{' '}
          {task.executionsTotal}
        </span>
      </div>
      <div className="task-list__item-side external-list__badges">
        <ExternalTaskStatusBadge status={task.status} />
      </div>
    </>
  )
}

/**
 * Реестр внешних заданий эмулятора (GET /api/external-service/tasks) для
 * оператора и руководителя: поиск по businessTaskId, фильтр по внешнему
 * состоянию, сортировка и пагинация контракта. Фильтры живут в query-строке
 * адреса и восстанавливаются при перезагрузке; смена фильтра или страницы
 * пересоздаёт контейнер данных, поэтому устаревшая выдача не показывается
 * поверх нового запроса. Изменяющих действий нет.
 */
export function ExternalTaskList() {
  const [searchParams, setSearchParams] = useSearchParams()
  const params = parseExternalTaskListParams(searchParams)

  const applyParams = (patch: Partial<ExternalTaskListParams>) => {
    setSearchParams(buildExternalTaskListSearch({ ...params, ...patch }), { replace: true })
  }

  return (
    <section className="task-list" aria-label="Внешние задания">
      <div className="task-list__header">
        <h1>Внешние задания</h1>
      </div>
      <p className="task-list__meta">
        Реестр заданий, принятых эмулятором, с независимыми счётчиками операций и исполнений.
        Только чтение: бизнес-поля и состояние меняются только обменом с основным приложением.
      </p>
      <ExternalTaskListFilters params={params} onApply={applyParams} />
      <ExternalJournalResults
        key={searchParams.toString()}
        fetchPage={() => fetchExternalTaskList(params)}
        renderItem={(task) => <ExternalTaskListItemView task={task} />}
        itemKey={(task) => task.businessTaskId}
        listLabel="Внешние задания"
        loadingLabel="Загрузка внешних заданий…"
        emptyTitle="Внешних заданий не найдено"
        emptyDescription="Задания появятся после первой доставки из основного приложения."
        hasFilters={params.query !== '' || params.status !== ''}
        onPageChange={(nextPage) => applyParams({ page: nextPage })}
      />
    </section>
  )
}
