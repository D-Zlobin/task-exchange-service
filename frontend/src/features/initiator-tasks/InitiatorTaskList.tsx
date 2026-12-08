import { Link, useSearchParams } from 'react-router-dom'
import { EmptyState } from '../../components/EmptyState'
import { ErrorState } from '../../components/ErrorState'
import { LoadingState } from '../../components/LoadingState'
import { formatUtcAsLocal } from '../../api/datetime'
import { DEFAULT_POLLING_INTERVAL_MS, useApiQuery } from '../../api/use-api-query'
import { fetchTaskList, type TaskListParams } from './api'
import { USER_STATUS_LABELS } from './labels'
import { buildTaskListSearch, parseTaskListParams, TASK_STATUSES } from './task-list-params'
import { TaskStatusBadge } from './TaskStatusBadge'
import './initiator-tasks.css'

interface TaskListFiltersProps {
  params: TaskListParams
  onApply: (patch: Partial<TaskListParams>) => void
}

function TaskListFilters({ params, onApply }: TaskListFiltersProps) {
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
        <label htmlFor="task-list-query">Поиск по названию и описанию</label>
        <input id="task-list-query" name="query" type="search" defaultValue={params.query} />
      </div>
      <div className="task-list__field">
        <label htmlFor="task-list-status">Статус</label>
        <select
          id="task-list-status"
          name="status"
          value={params.status}
          onChange={(event) =>
            onApply({ status: (event.target.value || '') as TaskListParams['status'], page: 0 })
          }
        >
          <option value="">Все статусы</option>
          {TASK_STATUSES.map((status) => (
            <option key={status} value={status}>
              {USER_STATUS_LABELS[status]}
            </option>
          ))}
        </select>
      </div>
      <div className="task-list__field">
        <label htmlFor="task-list-sort">Сортировка</label>
        <select
          id="task-list-sort"
          name="sort"
          value={params.sort}
          onChange={(event) =>
            onApply({ sort: event.target.value as TaskListParams['sort'], page: 0 })
          }
        >
          <option value="createdAt,desc">Сначала новые</option>
          <option value="createdAt,asc">Сначала старые</option>
        </select>
      </div>
      <button type="submit" className="task-list__button">
        Найти
      </button>
    </form>
  )
}

function TaskListResults({
  params,
  onPageChange,
}: {
  params: TaskListParams
  onPageChange: (page: number) => void
}) {
  const query = useApiQuery({
    queryFn: () => fetchTaskList(params),
    pollingIntervalMs: DEFAULT_POLLING_INTERVAL_MS,
  })

  if (query.status === 'loading') {
    return <LoadingState label="Загрузка заданий…" />
  }
  if (query.status === 'error') {
    return (
      <ErrorState error={query.error!} onRetry={query.refetch} retryLabel="Повторить загрузку" />
    )
  }

  const page = query.data!
  if (page.content.length === 0) {
    const hasFilters = params.query !== '' || params.status !== ''
    return (
      <EmptyState
        title="Заданий не найдено"
        description={
          hasFilters
            ? 'Попробуйте изменить поисковую строку или фильтр по статусу.'
            : 'Создайте первое задание — оно появится в этом реестре.'
        }
      />
    )
  }

  return (
    <>
      <p className="task-list__meta" role="status">
        Показано {page.content.length} из {page.totalElements}
      </p>
      <ul className="task-list__items" aria-label="Задания инициатора">
        {page.content.map((task) => (
          <li key={task.businessTaskId} className="task-list__item">
            <div className="task-list__item-main">
              <Link className="task-list__item-title" to={`/tasks/${task.businessTaskId}`}>
                {task.title}
              </Link>
              <span className="task-list__item-time">
                Создано {formatUtcAsLocal(task.createdAt)}
              </span>
            </div>
            <div className="task-list__item-side">
              <TaskStatusBadge status={task.userStatus} />
              {task.correctedFromTaskId ? (
                <span className="task-list__item-copy">Исправленная копия</span>
              ) : null}
            </div>
          </li>
        ))}
      </ul>
      <TaskListPagination
        page={page.page}
        totalPages={page.totalPages}
        onPageChange={onPageChange}
      />
    </>
  )
}

function TaskListPagination({
  page,
  totalPages,
  onPageChange,
}: {
  page: number
  totalPages: number
  onPageChange: (page: number) => void
}) {
  return (
    <nav className="task-list__pagination" aria-label="Страницы реестра">
      <button type="button" disabled={page <= 0} onClick={() => onPageChange(page - 1)}>
        Назад
      </button>
      <span>
        Страница {page + 1} из {Math.max(totalPages, 1)}
      </span>
      <button
        type="button"
        disabled={page + 1 >= totalPages}
        onClick={() => onPageChange(page + 1)}
      >
        Вперёд
      </button>
    </nav>
  )
}

/**
 * Реестр собственных заданий инициатора. Фильтры живут в query-строке адреса,
 * поэтому состояние восстанавливается при перезагрузке и копировании ссылки.
 * Смена фильтра или страницы пересоздаёт контейнер данных, поэтому устаревшая
 * выдача не показывается поверх нового запроса.
 */
export function InitiatorTaskList() {
  const [searchParams, setSearchParams] = useSearchParams()
  const params = parseTaskListParams(searchParams)

  const applyParams = (patch: Partial<TaskListParams>) => {
    setSearchParams(buildTaskListSearch({ ...params, ...patch }), { replace: true })
  }

  return (
    <section className="task-list" aria-label="Реестр собственных заданий">
      <div className="task-list__header">
        <h1>Реестр заданий</h1>
        <Link className="task-list__button task-list__button--link" to="/tasks/new">
          Новое задание
        </Link>
      </div>
      <TaskListFilters params={params} onApply={applyParams} />
      <TaskListResults
        key={searchParams.toString()}
        params={params}
        onPageChange={(nextPage) => applyParams({ page: nextPage })}
      />
    </section>
  )
}
