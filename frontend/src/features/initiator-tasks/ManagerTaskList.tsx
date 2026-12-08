import { Link, useSearchParams } from 'react-router-dom'
import { EmptyState } from '../../components/EmptyState'
import { ErrorState } from '../../components/ErrorState'
import { LoadingState } from '../../components/LoadingState'
import { formatUtcAsLocal } from '../../api/datetime'
import { DEFAULT_POLLING_INTERVAL_MS, useApiQuery } from '../../api/use-api-query'
import { fetchManagerTaskList, type ManagerTaskListParams, type TaskListItem } from './api'
import { ACTUAL_OUTCOME_LABELS, EXCHANGE_STATE_LABELS } from './labels'
import {
  buildManagerTaskListSearch,
  localInputValueToUtcIso,
  MANAGER_ACTUAL_OUTCOMES,
  MANAGER_EXCHANGE_STATES,
  parseManagerTaskListParams,
  utcIsoToLocalInputValue,
} from './manager-task-list-params'
import { TaskStatusBadge } from './TaskStatusBadge'
import './initiator-tasks.css'

interface ManagerTaskListFiltersProps {
  params: ManagerTaskListParams
  onApply: (patch: Partial<ManagerTaskListParams>) => void
}

function ManagerTaskListFilters({ params, onApply }: ManagerTaskListFiltersProps) {
  return (
    <form
      className="task-list__filters"
      key={`${params.query}-${params.initiator}-${params.from}-${params.to}`}
      onSubmit={(event) => {
        event.preventDefault()
        const form = new FormData(event.currentTarget)
        onApply({
          query: String(form.get('query') ?? '').trim(),
          initiator: String(form.get('initiator') ?? '').trim(),
          from: localInputValueToUtcIso(String(form.get('from') ?? '')),
          to: localInputValueToUtcIso(String(form.get('to') ?? '')),
          page: 0,
        })
      }}
    >
      <div className="task-list__field">
        <label htmlFor="manager-list-query">Поиск по названию и описанию</label>
        <input id="manager-list-query" name="query" type="search" defaultValue={params.query} />
      </div>
      <div className="task-list__field">
        <label htmlFor="manager-list-exchange-state">Состояние обмена</label>
        <select
          id="manager-list-exchange-state"
          name="exchangeState"
          value={params.exchangeState}
          onChange={(event) =>
            onApply({
              exchangeState: (event.target.value || '') as ManagerTaskListParams['exchangeState'],
              page: 0,
            })
          }
        >
          <option value="">Все состояния</option>
          {MANAGER_EXCHANGE_STATES.map((state) => (
            <option key={state} value={state}>
              {EXCHANGE_STATE_LABELS[state]}
            </option>
          ))}
        </select>
      </div>
      <div className="task-list__field">
        <label htmlFor="manager-list-outcome">Фактический результат</label>
        <select
          id="manager-list-outcome"
          name="actualOutcome"
          value={params.actualOutcome}
          onChange={(event) =>
            onApply({
              actualOutcome: (event.target.value || '') as ManagerTaskListParams['actualOutcome'],
              page: 0,
            })
          }
        >
          <option value="">Все исходы</option>
          {MANAGER_ACTUAL_OUTCOMES.map((outcome) => (
            <option key={outcome} value={outcome}>
              {ACTUAL_OUTCOME_LABELS[outcome]}
            </option>
          ))}
        </select>
      </div>
      <div className="task-list__field">
        <label htmlFor="manager-list-initiator">Инициатор</label>
        <input id="manager-list-initiator" name="initiator" defaultValue={params.initiator} />
      </div>
      <div className="task-list__field">
        <label htmlFor="manager-list-from">Создано от (локальное время)</label>
        <input
          id="manager-list-from"
          name="from"
          type="datetime-local"
          defaultValue={utcIsoToLocalInputValue(params.from)}
        />
      </div>
      <div className="task-list__field">
        <label htmlFor="manager-list-to">Создано до (локальное время)</label>
        <input
          id="manager-list-to"
          name="to"
          type="datetime-local"
          defaultValue={utcIsoToLocalInputValue(params.to)}
        />
      </div>
      <div className="task-list__field">
        <label htmlFor="manager-list-sort">Сортировка</label>
        <select
          id="manager-list-sort"
          name="sort"
          value={params.sort}
          onChange={(event) =>
            onApply({ sort: event.target.value as ManagerTaskListParams['sort'], page: 0 })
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

function ManagerTaskListItemView({ task }: { task: TaskListItem }) {
  return (
    <li className="task-list__item">
      <div className="task-list__item-main">
        <Link className="task-list__item-title" to={`/tasks/${task.businessTaskId}`}>
          {task.title}
        </Link>
        <span className="task-list__item-time">
          Создано {formatUtcAsLocal(task.createdAt)} · Инициатор {task.initiatorLogin}
        </span>
        <span className="task-list__item-time">
          Обмен: {EXCHANGE_STATE_LABELS[task.exchangeState]} · Фактический результат:{' '}
          {ACTUAL_OUTCOME_LABELS[task.actualOutcome]}
        </span>
      </div>
      <div className="task-list__item-side">
        <TaskStatusBadge status={task.userStatus} />
        {task.correctedFromTaskId ? <span className="task-list__item-copy">Исправленная копия</span> : null}
      </div>
    </li>
  )
}

function ManagerTaskListResults({
  params,
  onPageChange,
}: {
  params: ManagerTaskListParams
  onPageChange: (page: number) => void
}) {
  const query = useApiQuery({
    queryFn: () => fetchManagerTaskList(params),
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
    const hasFilters =
      params.query !== '' ||
      params.exchangeState !== '' ||
      params.actualOutcome !== '' ||
      params.initiator !== '' ||
      params.from !== '' ||
      params.to !== ''
    return (
      <EmptyState
        title="Заданий не найдено"
        description={
          hasFilters
            ? 'Попробуйте изменить поисковую строку или фильтры.'
            : 'Задания инициаторов появятся в этом реестре.'
        }
      />
    )
  }

  return (
    <>
      <p className="task-list__meta" role="status">
        Показано {page.content.length} из {page.totalElements}
      </p>
      <ul className="task-list__items" aria-label="Задания общего реестра">
        {page.content.map((task) => (
          <ManagerTaskListItemView key={task.businessTaskId} task={task} />
        ))}
      </ul>
      <nav className="task-list__pagination" aria-label="Страницы реестра">
        <button type="button" disabled={page.page <= 0} onClick={() => onPageChange(page.page - 1)}>
          Назад
        </button>
        <span>
          Страница {page.page + 1} из {Math.max(page.totalPages, 1)}
        </span>
        <button
          type="button"
          disabled={page.page + 1 >= page.totalPages}
          onClick={() => onPageChange(page.page + 1)}
        >
          Вперёд
        </button>
      </nav>
    </>
  )
}

/**
 * Общий реестр руководителя: все задания всех инициаторов, только чтение.
 * Фильтры живут в query-строке адреса, поэтому состояние восстанавливается
 * при перезагрузке и копировании ссылки; ссылки показателей сводной панели
 * открывают реестр с точным фильтром. Смена фильтра или страницы пересоздаёт
 * контейнер данных, поэтому устаревшая выдача не показывается поверх нового
 * запроса. Изменяющих действий (создание, повтор, закрытие) здесь нет.
 */
export function ManagerTaskList() {
  const [searchParams, setSearchParams] = useSearchParams()
  const params = parseManagerTaskListParams(searchParams)

  const applyParams = (patch: Partial<ManagerTaskListParams>) => {
    setSearchParams(buildManagerTaskListSearch({ ...params, ...patch }), { replace: true })
  }

  return (
    <section className="task-list" aria-label="Общий реестр заданий">
      <div className="task-list__header">
        <h1>Реестр заданий</h1>
      </div>
      <p className="task-list__meta">
        Общий обзор заданий всех инициаторов, только чтение: повтор, закрытие и создание выполняют
        оператор и инициатор в своих разделах.
      </p>
      <ManagerTaskListFilters params={params} onApply={applyParams} />
      <ManagerTaskListResults
        key={searchParams.toString()}
        params={params}
        onPageChange={(nextPage) => applyParams({ page: nextPage })}
      />
    </section>
  )
}
