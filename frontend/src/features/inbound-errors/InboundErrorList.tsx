import { useState } from 'react'
import { Link, useSearchParams } from 'react-router-dom'
import { EmptyState } from '../../components/EmptyState'
import { ErrorState } from '../../components/ErrorState'
import { LoadingState } from '../../components/LoadingState'
import { formatUtcAsLocal } from '../../api/datetime'
import { DEFAULT_POLLING_INTERVAL_MS, useApiQuery } from '../../api/use-api-query'
import {
  fetchInboundErrorList,
  type InboundErrorListItem,
  type InboundErrorListParams,
} from './api'
import { InboundErrorClassBadge, InboundErrorStatusBadge } from './badges'
import { INBOUND_ERROR_CLASS_LABELS, INBOUND_ERROR_STATUS_LABELS } from './labels'
import {
  buildInboundErrorListSearch,
  INBOUND_ERROR_CLASSES,
  INBOUND_ERROR_STATUSES,
  isBusinessTaskIdFilter,
  parseInboundErrorListParams,
} from './list-params'
import { INBOUND_ERROR_DETAILS_PATH } from './paths'
import './inbound-errors.css'

interface InboundErrorListFiltersProps {
  params: InboundErrorListParams
  onApply: (patch: Partial<InboundErrorListParams>) => void
}

function InboundErrorListFilters({ params, onApply }: InboundErrorListFiltersProps) {
  const [businessTaskIdError, setBusinessTaskIdError] = useState<string | null>(null)
  return (
    <form
      className="task-list__filters"
      key={`${params.query}-${params.businessTaskId}`}
      onSubmit={(event) => {
        event.preventDefault()
        const form = new FormData(event.currentTarget)
        const businessTaskId = String(form.get('businessTaskId') ?? '').trim()
        if (businessTaskId !== '' && !isBusinessTaskIdFilter(businessTaskId)) {
          setBusinessTaskIdError('Укажите идентификатор задания в формате UUID или оставьте поле пустым.')
          return
        }
        setBusinessTaskIdError(null)
        onApply({
          query: String(form.get('query') ?? '').trim(),
          businessTaskId,
          page: 0,
        })
      }}
    >
      <div className="task-list__field">
        <label htmlFor="inbound-list-query">Поиск по идентификаторам и диагностике</label>
        <input id="inbound-list-query" name="query" type="search" defaultValue={params.query} />
      </div>
      <div className="task-list__field">
        <label htmlFor="inbound-list-status">Состояние ошибки</label>
        <select
          id="inbound-list-status"
          name="status"
          value={params.status}
          onChange={(event) =>
            onApply({ status: (event.target.value || '') as InboundErrorListParams['status'], page: 0 })
          }
        >
          <option value="">Все состояния</option>
          {INBOUND_ERROR_STATUSES.map((status) => (
            <option key={status} value={status}>
              {INBOUND_ERROR_STATUS_LABELS[status]}
            </option>
          ))}
        </select>
      </div>
      <div className="task-list__field">
        <label htmlFor="inbound-list-error-class">Класс ошибки</label>
        <select
          id="inbound-list-error-class"
          name="errorClass"
          value={params.errorClass}
          onChange={(event) =>
            onApply({
              errorClass: (event.target.value || '') as InboundErrorListParams['errorClass'],
              page: 0,
            })
          }
        >
          <option value="">Любой класс</option>
          {INBOUND_ERROR_CLASSES.map((errorClass) => (
            <option key={errorClass} value={errorClass}>
              {INBOUND_ERROR_CLASS_LABELS[errorClass]}
            </option>
          ))}
        </select>
      </div>
      <div className="task-list__field">
        <label htmlFor="inbound-list-business-task">Идентификатор задания (UUID)</label>
        <input
          id="inbound-list-business-task"
          name="businessTaskId"
          defaultValue={params.businessTaskId}
          aria-invalid={businessTaskIdError ? true : undefined}
          aria-describedby={businessTaskIdError ? 'inbound-list-business-task-error' : undefined}
        />
        {businessTaskIdError ? (
          <p id="inbound-list-business-task-error" className="inbound-actions__field-error" role="alert">
            {businessTaskIdError}
          </p>
        ) : null}
      </div>
      <div className="task-list__field">
        <label htmlFor="inbound-list-sort">Сортировка</label>
        <select
          id="inbound-list-sort"
          name="sort"
          value={params.sort}
          onChange={(event) =>
            onApply({ sort: event.target.value as InboundErrorListParams['sort'], page: 0 })
          }
        >
          <option value="receivedAt,desc">Сначала новые</option>
          <option value="receivedAt,asc">Сначала старые</option>
        </select>
      </div>
      <button type="submit" className="task-list__button">
        Найти
      </button>
    </form>
  )
}

function InboundErrorListItemView({ error }: { error: InboundErrorListItem }) {
  return (
    <li className="task-list__item">
      <div className="task-list__item-main">
        <Link className="task-list__item-title" to={`${INBOUND_ERROR_DETAILS_PATH}/${error.id}`}>
          {INBOUND_ERROR_CLASS_LABELS[error.errorClass]}
        </Link>
        <span className="task-list__item-time">Получено {formatUtcAsLocal(error.receivedAt)}</span>
        <span className="task-list__item-time">
          Задание: {error.businessTaskId ?? 'не определено'}
        </span>
        <span className="task-list__item-time">{error.message}</span>
      </div>
      <div className="task-list__item-side inbound-list__badges">
        <InboundErrorStatusBadge status={error.status} />
        <InboundErrorClassBadge errorClass={error.errorClass} />
      </div>
    </li>
  )
}

function InboundErrorListResults({
  params,
  onPageChange,
}: {
  params: InboundErrorListParams
  onPageChange: (page: number) => void
}) {
  const query = useApiQuery({
    queryFn: () => fetchInboundErrorList(params),
    pollingIntervalMs: DEFAULT_POLLING_INTERVAL_MS,
  })

  if (query.status === 'loading') {
    return <LoadingState label="Загрузка входящих ошибок…" />
  }
  if (query.status === 'error') {
    return <ErrorState error={query.error!} onRetry={query.refetch} retryLabel="Повторить загрузку" />
  }

  const page = query.data!
  if (page.content.length === 0) {
    const hasFilters =
      params.query !== '' ||
      params.status !== '' ||
      params.errorClass !== '' ||
      params.businessTaskId !== ''
    return (
      <EmptyState
        title="Входящих ошибок не найдено"
        description={
          hasFilters
            ? 'Попробуйте изменить поисковую строку или фильтры.'
            : 'Повреждённые, неизвестные и неаутентифицированные входящие сообщения появятся в этом реестре.'
        }
      />
    )
  }

  return (
    <>
      <p className="task-list__meta" role="status">
        Показано {page.content.length} из {page.totalElements}
      </p>
      <ul className="task-list__items" aria-label="Входящие ошибки">
        {page.content.map((error) => (
          <InboundErrorListItemView key={error.id} error={error} />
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
 * Общий реестр входящих ошибок оператора и руководителя (WP-04-06): записи
 * присутствуют даже без определённого `businessTaskId`, фильтры живут в
 * query-строке адреса и восстанавливаются при перезагрузке. Смена фильтра
 * или страницы пересоздаёт контейнер данных, поэтому устаревшая выдача не
 * показывается поверх нового запроса; ошибка чтения не подменяется пустым
 * реестром.
 */
export function InboundErrorList() {
  const [searchParams, setSearchParams] = useSearchParams()
  const params = parseInboundErrorListParams(searchParams)

  const applyParams = (patch: Partial<InboundErrorListParams>) => {
    const next = { ...params, ...patch }
    setSearchParams(buildInboundErrorListSearch(next), { replace: true })
  }

  return (
    <section className="task-list" aria-label="Входящие ошибки">
      <div className="task-list__header">
        <h1>Входящие ошибки</h1>
      </div>
      <p className="task-list__meta">
        Повреждённые, неизвестные, временно необработанные и неаутентифицированные входящие
        сообщения. Секреты и заголовки аутентификации не сохраняются и не отображаются.
      </p>
      <InboundErrorListFilters params={params} onApply={applyParams} />
      <InboundErrorListResults
        key={searchParams.toString()}
        params={params}
        onPageChange={(nextPage) => applyParams({ page: nextPage })}
      />
    </section>
  )
}
