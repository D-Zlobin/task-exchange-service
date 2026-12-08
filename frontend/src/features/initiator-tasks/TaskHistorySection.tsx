import { useState } from 'react'
import { EmptyState } from '../../components/EmptyState'
import { ErrorState } from '../../components/ErrorState'
import { LoadingState } from '../../components/LoadingState'
import { formatUtcAsLocal } from '../../api/datetime'
import { DEFAULT_POLLING_INTERVAL_MS, useApiQuery } from '../../api/use-api-query'
import { fetchTaskHistory, type HistoryEntry } from './api'
import { HISTORY_EVENT_LABELS } from './labels'
import './initiator-tasks.css'

function HistoryEntryItem({ entry }: { entry: HistoryEntry }) {
  return (
    <li className="task-history__item">
      <div className="task-history__item-head">
        <span className="task-history__item-type">{HISTORY_EVENT_LABELS[entry.type]}</span>
        <time className="task-history__item-time">{formatUtcAsLocal(entry.at)}</time>
      </div>
      {entry.message ? <p className="task-history__item-text">{entry.message}</p> : null}
      {entry.reason ? <p className="task-history__item-text">Причина: {entry.reason}</p> : null}
      <p className="task-history__item-author">Источник: {entry.author}</p>
    </li>
  )
}

function HistoryPageView({
  businessTaskId,
  page,
  onPageChange,
}: {
  businessTaskId: string
  page: number
  onPageChange: (page: number) => void
}) {
  const history = useApiQuery({
    queryFn: () => fetchTaskHistory(businessTaskId, page),
    pollingIntervalMs: DEFAULT_POLLING_INTERVAL_MS,
  })

  if (history.status === 'loading') {
    return <LoadingState label="Загрузка истории…" />
  }
  if (history.status === 'error') {
    return (
      <ErrorState error={history.error!} onRetry={history.refetch} retryLabel="Повторить загрузку" />
    )
  }

  const historyPage = history.data!
  if (historyPage.content.length === 0) {
    return (
      <EmptyState
        title="Записей истории пока нет"
        description="Значимые события задания появятся здесь."
      />
    )
  }

  return (
    <>
      <ul className="task-history__items">
        {historyPage.content.map((entry, index) => (
          <HistoryEntryItem key={`${entry.at}-${index}`} entry={entry} />
        ))}
      </ul>
      <nav className="task-list__pagination" aria-label="Страницы истории">
        <button type="button" disabled={page <= 0} onClick={() => onPageChange(page - 1)}>
          Назад
        </button>
        <span>
          Страница {historyPage.page + 1} из {Math.max(historyPage.totalPages, 1)}
        </span>
        <button
          type="button"
          disabled={page + 1 >= historyPage.totalPages}
          onClick={() => onPageChange(page + 1)}
        >
          Вперёд
        </button>
      </nav>
    </>
  )
}

/**
 * Пользовательская история задания: показываются только записи API в
 * человекочитаемом виде, без выдуманных событий и внутренних деталей обмена.
 * Смена страницы пересоздаёт загрузчик, поэтому чужая страница не подменяет
 * текущую при медленном ответе.
 */
export function TaskHistorySection({ businessTaskId }: { businessTaskId: string }) {
  const [page, setPage] = useState(0)
  return (
    <section className="task-history" aria-label="История задания">
      <h2>История задания</h2>
      <HistoryPageView
        key={page}
        businessTaskId={businessTaskId}
        page={page}
        onPageChange={setPage}
      />
    </section>
  )
}
