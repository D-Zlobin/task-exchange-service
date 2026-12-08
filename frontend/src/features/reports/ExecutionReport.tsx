import { useSearchParams } from 'react-router-dom'
import { EmptyState } from '../../components/EmptyState'
import { ErrorState } from '../../components/ErrorState'
import { LoadingState } from '../../components/LoadingState'
import { formatUtcAsLocal } from '../../api/datetime'
import { useApiQuery } from '../../api/use-api-query'
import {
  fetchExecutionReport,
  type ExecutionReportFilter,
  type ExecutionReportItem,
  type ExecutionReportPage,
  type ExecutionReportScope,
} from './api'
import { CsvExport } from './CsvExport'
import {
  buildExecutionReportSearch,
  localInputValueToUtcIso,
  parseExecutionReportParams,
  utcIsoToLocalInputValue,
  type ExecutionReportUrlParams,
} from './report-params'
import './reports.css'

export interface ExecutionReportProps {
  /**
   * Область отчёта: mine — собственные задания инициатора, all — общий отчёт
   * оператора и руководителя. Задаётся страницей по роли, из адреса не
   * читается.
   */
  scope: ExecutionReportScope
  /** Фильтр по инициатору показывается только в общем отчёте. */
  showInitiatorFilter: boolean
  title: string
  description?: string
}

interface ReportFiltersProps {
  params: ExecutionReportUrlParams
  showInitiatorFilter: boolean
  onApply: (patch: Partial<ExecutionReportUrlParams>) => void
}

function ReportFilters({ params, showInitiatorFilter, onApply }: ReportFiltersProps) {
  return (
    <form
      className="task-list__filters"
      key={`${params.initiator}-${params.from}-${params.to}`}
      onSubmit={(event) => {
        event.preventDefault()
        const form = new FormData(event.currentTarget)
        onApply({
          initiator: showInitiatorFilter ? String(form.get('initiator') ?? '').trim() : '',
          from: localInputValueToUtcIso(String(form.get('from') ?? '')),
          to: localInputValueToUtcIso(String(form.get('to') ?? '')),
          page: 0,
        })
      }}
    >
      {showInitiatorFilter ? (
        <div className="task-list__field">
          <label htmlFor="report-initiator">Инициатор</label>
          <input id="report-initiator" name="initiator" defaultValue={params.initiator} />
        </div>
      ) : null}
      <div className="task-list__field">
        <label htmlFor="report-from">Период от (локальное время)</label>
        <input
          id="report-from"
          name="from"
          type="datetime-local"
          defaultValue={utcIsoToLocalInputValue(params.from)}
        />
      </div>
      <div className="task-list__field">
        <label htmlFor="report-to">Период до (локальное время)</label>
        <input
          id="report-to"
          name="to"
          type="datetime-local"
          defaultValue={utcIsoToLocalInputValue(params.to)}
        />
      </div>
      <button type="submit" className="task-list__button">
        Применить
      </button>
    </form>
  )
}

function ExecutionReportItemView({ item }: { item: ExecutionReportItem }) {
  return (
    <li className="task-list__item execution-report__item">
      <div className="task-list__item-main">
        <span className="task-list__item-title">{item.title}</span>
        <span className="task-list__item-time">
          Задание {item.businessTaskId} · Инициатор {item.initiatorLogin}
        </span>
        <span className="task-list__item-time">
          Фактический успех: {formatUtcAsLocal(item.occurredAt)} · Получен:{' '}
          {formatUtcAsLocal(item.succeededAt)}
        </span>
        {item.manualClosePreceded ? (
          <span className="execution-report__close">
            Закрыто оператором до успеха
            {item.manualClosedAt ? ` — ${formatUtcAsLocal(item.manualClosedAt)}` : ''}
            {item.manualCloseReason ? ` · Причина: ${item.manualCloseReason}` : ''}
          </span>
        ) : null}
      </div>
      {item.manualClosePreceded ? (
        <span className="operator-badge operator-badge--closed">Было ручное закрытие</span>
      ) : null}
    </li>
  )
}

function ReportResults({
  filter,
  page,
  hasActiveFilters,
  onPageChange,
}: {
  filter: ExecutionReportFilter
  page: number
  hasActiveFilters: boolean
  onPageChange: (page: number) => void
}) {
  const query = useApiQuery({ queryFn: () => fetchExecutionReport({ ...filter, page }) })

  if (query.status === 'loading') {
    return <LoadingState label="Формирование отчёта…" />
  }
  if (query.status === 'error') {
    return <ErrorState error={query.error!} onRetry={query.refetch} retryLabel="Повторить загрузку" />
  }

  const data: ExecutionReportPage = query.data!
  if (data.content.length === 0) {
    return (
      <EmptyState
        title="Фактических успехов не найдено"
        description={
          hasActiveFilters
            ? 'Попробуйте изменить период или фильтр по инициатору.'
            : 'Задания появятся в отчёте после подтверждённого успешного фактического результата.'
        }
      />
    )
  }

  return (
    <>
      <p className="task-list__meta" role="status">
        Показано {data.content.length} из {data.totalElements}
      </p>
      <ul className="task-list__items" aria-label="Задания отчёта фактического успеха">
        {data.content.map((item) => (
          <ExecutionReportItemView key={item.businessTaskId} item={item} />
        ))}
      </ul>
      <nav className="task-list__pagination" aria-label="Страницы отчёта">
        <button type="button" disabled={data.page <= 0} onClick={() => onPageChange(data.page - 1)}>
          Назад
        </button>
        <span>
          Страница {data.page + 1} из {Math.max(data.totalPages, 1)}
        </span>
        <button
          type="button"
          disabled={data.page + 1 >= data.totalPages}
          onClick={() => onPageChange(data.page + 1)}
        >
          Вперёд
        </button>
      </nav>
    </>
  )
}

/**
 * Общий компонент отчёта фактического успеха для инициатора (scope=mine),
 * оператора и руководителя (scope=all). Одна логика отображения: только
 * задания с актуальным подтверждённым успешным результатом; приём и ручное
 * закрытие успехом не считаются, а предшествующее закрытие показывается с
 * датой и причиной. Фильтры живут в query-строке адреса; CSV выгружается с
 * теми же областью и фильтрами. Смена фильтра или страницы пересоздаёт
 * контейнер данных, поэтому устаревшая выдача не показывается поверх нового
 * запроса.
 */
export function ExecutionReport({ scope, showInitiatorFilter, title, description }: ExecutionReportProps) {
  const [searchParams, setSearchParams] = useSearchParams()
  const urlParams = parseExecutionReportParams(searchParams)
  const filter: ExecutionReportFilter = {
    scope,
    // Инициатор не получает фильтр по инициатору: даже подставленное в адрес
    // значение не отправляется на сервер.
    initiator: showInitiatorFilter ? urlParams.initiator : '',
    from: urlParams.from,
    to: urlParams.to,
  }

  const applyParams = (patch: Partial<ExecutionReportUrlParams>) => {
    setSearchParams(buildExecutionReportSearch({ ...urlParams, ...patch }), { replace: true })
  }

  return (
    <section className="task-list execution-report" aria-label={title}>
      <div className="task-list__header">
        <h1>{title}</h1>
      </div>
      {description ? <p className="task-list__meta">{description}</p> : null}
      <p className="task-list__meta">
        В отчёт включаются только задания с актуальным подтверждённым успешным фактическим
        результатом; приём задания и ручное закрытие успехом не считаются.
      </p>
      <ReportFilters params={urlParams} showInitiatorFilter={showInitiatorFilter} onApply={applyParams} />
      <CsvExport filter={filter} />
      <ReportResults
        key={searchParams.toString()}
        filter={filter}
        page={urlParams.page}
        hasActiveFilters={filter.initiator !== '' || filter.from !== '' || filter.to !== ''}
        onPageChange={(nextPage) => applyParams({ page: nextPage })}
      />
    </section>
  )
}