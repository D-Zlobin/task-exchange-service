import { useState } from 'react'
import { useSearchParams } from 'react-router-dom'
import { EmptyState } from '../../components/EmptyState'
import { ErrorState } from '../../components/ErrorState'
import { LoadingState } from '../../components/LoadingState'
import { formatUtcAsLocal } from '../../api/datetime'
import { DEFAULT_POLLING_INTERVAL_MS, useApiQuery } from '../../api/use-api-query'
import {
  fetchLastReconciliationRun,
  fetchReconciliationRuns,
  type ReconciliationRun,
  type ReconciliationRunPage,
  type ReconciliationRunsParams,
} from './api'
import { ManualReconciliationRun } from './ManualReconciliationRun'
import { ReconciliationRunFacts } from './ReconciliationRunFacts'
import { ReconciliationStatusBadge } from './ReconciliationStatusBadge'
import {
  buildReconciliationRunsSearch,
  parseReconciliationRunsParams,
} from './run-list-params'
import './reconciliation.css'

export interface ReconciliationViewProps {
  /**
   * Право ручного запуска есть только у оператора; руководитель получает
   * read-only представление истории и расхождений без изменяющих действий.
   */
  canRunManually: boolean
}

function LastRunSection() {
  const query = useApiQuery({
    queryFn: fetchLastReconciliationRun,
    pollingIntervalMs: DEFAULT_POLLING_INTERVAL_MS,
  })

  return (
    <section className="reconciliation-section" aria-label="Последний запуск сверки">
      <h2 className="reconciliation-section__title">Последний запуск</h2>
      {query.status === 'loading' ? (
        <LoadingState label="Загрузка последнего запуска…" />
      ) : query.status === 'error' ? (
        <ErrorState error={query.error!} onRetry={query.refetch} retryLabel="Повторить загрузку" />
      ) : query.data!.content.length === 0 ? (
        <EmptyState
          title="Запусков сверки пока не было"
          description="Первый запуск появится после автоматической сверки или ручного запуска оператором."
        />
      ) : (
        <div className="reconciliation-last">
          <ReconciliationStatusBadge status={query.data!.content[0].status} />
          <ReconciliationRunFacts run={query.data!.content[0]} />
        </div>
      )}
    </section>
  )
}

function RunHistoryItem({ run }: { run: ReconciliationRun }) {
  return (
    <li className="reconciliation-history__item">
      <div className="reconciliation-history__item-head">
        <ReconciliationStatusBadge status={run.status} />
        <span className="reconciliation-history__item-time">
          Начат {formatUtcAsLocal(run.startedAt)}
        </span>
        <span className="reconciliation-history__item-time">Курсор: {run.cursor}</span>
        <span className="reconciliation-history__item-time">
          Прочитано результатов: {run.fetchedResults}
        </span>
      </div>
      <ReconciliationRunFacts run={run} />
    </li>
  )
}

function RunHistoryResults({
  page,
  onPageChange,
}: {
  page: ReconciliationRunPage
  onPageChange: (page: number) => void
}) {
  if (page.content.length === 0) {
    return (
      <EmptyState
        title="Запусков сверки пока не было"
        description="История появится после первого автоматического или ручного запуска."
      />
    )
  }
  return (
    <>
      <p className="task-list__meta" role="status">
        Показано {page.content.length} из {page.totalElements}
      </p>
      <ul className="reconciliation-history__items" aria-label="Запуски сверки">
        {page.content.map((run) => (
          <RunHistoryItem key={run.runId} run={run} />
        ))}
      </ul>
      <nav className="task-list__pagination" aria-label="Страницы истории сверок">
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

function RunHistorySection({
  params,
  onApply,
}: {
  params: ReconciliationRunsParams
  onApply: (patch: Partial<ReconciliationRunsParams>) => void
}) {
  const query = useApiQuery({
    queryFn: () => fetchReconciliationRuns(params),
    pollingIntervalMs: DEFAULT_POLLING_INTERVAL_MS,
  })

  return (
    <section className="reconciliation-section" aria-label="История запусков сверки">
      <div className="reconciliation-section__head">
        <h2 className="reconciliation-section__title">История запусков</h2>
        <div className="task-list__field">
          <label htmlFor="reconciliation-sort">Сортировка</label>
          <select
            id="reconciliation-sort"
            value={params.sort}
            onChange={(event) =>
              onApply({ sort: event.target.value as ReconciliationRunsParams['sort'], page: 0 })
            }
          >
            <option value="startedAt,desc">Сначала новые</option>
            <option value="startedAt,asc">Сначала старые</option>
          </select>
        </div>
      </div>
      {query.status === 'loading' ? (
        <LoadingState label="Загрузка истории сверок…" />
      ) : query.status === 'error' ? (
        <ErrorState error={query.error!} onRetry={query.refetch} retryLabel="Повторить загрузку" />
      ) : (
        <RunHistoryResults page={query.data!} onPageChange={(nextPage) => onApply({ page: nextPage })} />
      )}
    </section>
  )
}

/**
 * Экран сверки: последний запуск с курсором, числом прочитанных результатов и
 * расхождениями, история запусков с пагинацией и ручной запуск для оператора.
 * Сверка сопоставляет журнал результатов эмулятора с основной БД — это не
 * ручная доставка результата владельцем и не release из его консоли. Фильтры
 * живут в query-строке адреса; смена параметров пересоздаёт контейнер данных,
 * поэтому устаревшая выдача не показывается поверх нового запроса.
 */
export function ReconciliationView({ canRunManually }: ReconciliationViewProps) {
  const [searchParams, setSearchParams] = useSearchParams()
  const params = parseReconciliationRunsParams(searchParams)
  const [refreshSeq, setRefreshSeq] = useState(0)

  const applyParams = (patch: Partial<ReconciliationRunsParams>) => {
    setSearchParams(buildReconciliationRunsSearch({ ...params, ...patch }), { replace: true })
  }

  return (
    <section className="task-list reconciliation" aria-label="Сверка результатов">
      <div className="task-list__header">
        <h1>Сверка результатов</h1>
      </div>
      <p className="task-list__meta">
        Сверка читает результаты эмулятора через технический API, восстанавливает пропущенные
        результаты и фиксирует расхождения между системами. Она не заменяет и не дублирует ручную
        доставку результатов владельцем внешнего сервиса.
      </p>
      {canRunManually ? (
        <ManualReconciliationRun onCompleted={() => setRefreshSeq((seq) => seq + 1)} />
      ) : null}
      <LastRunSection key={`last-${refreshSeq}`} />
      <RunHistorySection
        key={`${searchParams.toString()}-${refreshSeq}`}
        params={params}
        onApply={applyParams}
      />
    </section>
  )
}