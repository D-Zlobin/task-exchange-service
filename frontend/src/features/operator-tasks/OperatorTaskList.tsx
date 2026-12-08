import { Link, useSearchParams } from 'react-router-dom'
import { EmptyState } from '../../components/EmptyState'
import { ErrorState } from '../../components/ErrorState'
import { LoadingState } from '../../components/LoadingState'
import { formatUtcAsLocal } from '../../api/datetime'
import { DEFAULT_POLLING_INTERVAL_MS, useApiQuery } from '../../api/use-api-query'
import {
  fetchOperatorTaskList,
  type ExchangeState,
  type OperatorTaskListItem,
  type OperatorTaskListParams,
} from './api'
import { OPERATOR_TASK_DETAILS_PATH } from './paths'
import { ACTUAL_OUTCOME_LABELS, ERROR_CLASS_LABELS, EXCHANGE_STATE_LABELS } from './labels'
import { ActualOutcomeBadge, ErrorClassBadge, ExchangeStateBadge } from './badges'
import {
  buildOperatorTaskListSearch,
  localInputValueToUtcIso,
  OPERATOR_ACTUAL_OUTCOMES,
  OPERATOR_ERROR_CLASSES,
  OPERATOR_EXCHANGE_STATES,
  parseOperatorTaskListParams,
  utcIsoToLocalInputValue,
} from './task-list-params'
import './operator-tasks.css'

export interface OperatorTaskListProps {
  title: string
  description?: string
  /**
   * Предустановленный фильтр состояния обмена (очередь проблем): не
   * редактируется и в адрес не дублируется, остальные фильтры работают как
   * в общем реестре.
   */
  presetExchangeState?: ExchangeState
}

interface OperatorTaskListFiltersProps {
  params: OperatorTaskListParams
  presetExchangeState?: ExchangeState
  onApply: (patch: Partial<OperatorTaskListParams>) => void
}

function OperatorTaskListFilters({ params, presetExchangeState, onApply }: OperatorTaskListFiltersProps) {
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
        <label htmlFor="operator-list-query">Поиск по названию и описанию</label>
        <input id="operator-list-query" name="query" type="search" defaultValue={params.query} />
      </div>
      {presetExchangeState ? (
        <p className="task-list__meta operator-task-list__preset">
          Состояние обмена: {EXCHANGE_STATE_LABELS[presetExchangeState]}
        </p>
      ) : (
        <div className="task-list__field">
          <label htmlFor="operator-list-exchange-state">Состояние обмена</label>
          <select
            id="operator-list-exchange-state"
            name="exchangeState"
            value={params.exchangeState}
            onChange={(event) =>
              onApply({
                exchangeState: (event.target.value || '') as OperatorTaskListParams['exchangeState'],
                page: 0,
              })
            }
          >
            <option value="">Все состояния</option>
            {OPERATOR_EXCHANGE_STATES.map((state) => (
              <option key={state} value={state}>
                {EXCHANGE_STATE_LABELS[state]}
              </option>
            ))}
          </select>
        </div>
      )}
      <div className="task-list__field">
        <label htmlFor="operator-list-outcome">Фактический результат</label>
        <select
          id="operator-list-outcome"
          name="actualOutcome"
          value={params.actualOutcome}
          onChange={(event) =>
            onApply({
              actualOutcome: (event.target.value || '') as OperatorTaskListParams['actualOutcome'],
              page: 0,
            })
          }
        >
          <option value="">Все исходы</option>
          {OPERATOR_ACTUAL_OUTCOMES.map((outcome) => (
            <option key={outcome} value={outcome}>
              {ACTUAL_OUTCOME_LABELS[outcome]}
            </option>
          ))}
        </select>
      </div>
      <div className="task-list__field">
        <label htmlFor="operator-list-error-class">Класс ошибки</label>
        <select
          id="operator-list-error-class"
          name="errorClass"
          value={params.errorClass}
          onChange={(event) =>
            onApply({
              errorClass: (event.target.value || '') as OperatorTaskListParams['errorClass'],
              page: 0,
            })
          }
        >
          <option value="">Любой класс</option>
          {OPERATOR_ERROR_CLASSES.map((errorClass) => (
            <option key={errorClass} value={errorClass}>
              {ERROR_CLASS_LABELS[errorClass]}
            </option>
          ))}
        </select>
      </div>
      <div className="task-list__field">
        <label htmlFor="operator-list-initiator">Инициатор</label>
        <input id="operator-list-initiator" name="initiator" defaultValue={params.initiator} />
      </div>
      <div className="task-list__field">
        <label htmlFor="operator-list-from">Создано от (локальное время)</label>
        <input
          id="operator-list-from"
          name="from"
          type="datetime-local"
          defaultValue={utcIsoToLocalInputValue(params.from)}
        />
      </div>
      <div className="task-list__field">
        <label htmlFor="operator-list-to">Создано до (локальное время)</label>
        <input
          id="operator-list-to"
          name="to"
          type="datetime-local"
          defaultValue={utcIsoToLocalInputValue(params.to)}
        />
      </div>
      <div className="task-list__field">
        <label htmlFor="operator-list-sort">Сортировка</label>
        <select
          id="operator-list-sort"
          name="sort"
          value={params.sort}
          onChange={(event) =>
            onApply({ sort: event.target.value as OperatorTaskListParams['sort'], page: 0 })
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

function OperatorTaskListItemView({ task }: { task: OperatorTaskListItem }) {
  return (
    <li className="task-list__item">
      <div className="task-list__item-main">
        <Link className="task-list__item-title" to={`${OPERATOR_TASK_DETAILS_PATH}/${task.businessTaskId}`}>
          {task.title}
        </Link>
        <span className="task-list__item-time">Задание {task.businessTaskId}</span>
        <span className="task-list__item-time">
          Создано {formatUtcAsLocal(task.createdAt)} · Инициатор {task.initiatorLogin}
        </span>
        <span className="task-list__item-time">
          Отправок: {task.attemptCount}
          {task.nextAttemptAt ? ` · Следующая попытка: ${formatUtcAsLocal(task.nextAttemptAt)}` : ''}
        </span>
      </div>
      <div className="task-list__item-side operator-task-list__badges">
        <ExchangeStateBadge state={task.exchangeState} />
        <ActualOutcomeBadge outcome={task.actualOutcome} />
        {task.errorClass ? <ErrorClassBadge errorClass={task.errorClass} /> : null}
      </div>
    </li>
  )
}

function OperatorTaskListResults({
  params,
  onPageChange,
}: {
  params: OperatorTaskListParams
  onPageChange: (page: number) => void
}) {
  const query = useApiQuery({
    queryFn: () => fetchOperatorTaskList(params),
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
      params.errorClass !== '' ||
      params.initiator !== '' ||
      params.from !== '' ||
      params.to !== ''
    return (
      <EmptyState
        title="Заданий не найдено"
        description={
          hasFilters
            ? 'Попробуйте изменить поисковую строку или фильтры.'
            : 'Новые задания инициаторов появятся в этом реестре.'
        }
      />
    )
  }

  return (
    <>
      <p className="task-list__meta" role="status">
        Показано {page.content.length} из {page.totalElements}
      </p>
      <ul className="task-list__items" aria-label="Задания оператора">
        {page.content.map((task) => (
          <OperatorTaskListItemView key={task.businessTaskId} task={task} />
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
 * Общий технический реестр оператора (и очередь проблем с предустановленным
 * состоянием «Требует действия»). Фильтры живут в query-строке адреса, поэтому
 * состояние восстанавливается при перезагрузке и копировании ссылки. Смена
 * фильтра или страницы пересоздаёт контейнер данных, поэтому устаревшая
 * выдача не показывается поверх нового запроса.
 */
export function OperatorTaskList({ title, description, presetExchangeState }: OperatorTaskListProps) {
  const [searchParams, setSearchParams] = useSearchParams()
  const parsed = parseOperatorTaskListParams(searchParams)
  const params: OperatorTaskListParams = {
    ...parsed,
    exchangeState: presetExchangeState ?? parsed.exchangeState,
  }

  const applyParams = (patch: Partial<OperatorTaskListParams>) => {
    const next = { ...params, ...patch }
    if (presetExchangeState) {
      // Предустановка не дублируется в адрес: адрес содержит только фильтры
      // пользователя, состояние очереди задаёт сам компонент.
      next.exchangeState = ''
    }
    setSearchParams(buildOperatorTaskListSearch(next), { replace: true })
  }

  return (
    <section className="task-list" aria-label={title}>
      <div className="task-list__header">
        <h1>{title}</h1>
      </div>
      {description ? <p className="task-list__meta">{description}</p> : null}
      <OperatorTaskListFilters params={params} presetExchangeState={presetExchangeState} onApply={applyParams} />
      <OperatorTaskListResults
        key={`${searchParams.toString()}-${presetExchangeState ?? ''}`}
        params={params}
        onPageChange={(nextPage) => applyParams({ page: nextPage })}
      />
    </section>
  )
}
