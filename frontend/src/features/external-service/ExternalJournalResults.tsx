import type { ReactNode } from 'react'
import { EmptyState } from '../../components/EmptyState'
import { LoadingState } from '../../components/LoadingState'
import { DEFAULT_POLLING_INTERVAL_MS, useApiQuery } from '../../api/use-api-query'
import type { ExternalPage } from '../../api/types'
import { ExternalReadErrorState } from './ExternalReadErrorState'

export interface ExternalJournalResultsProps<T> {
  /** Чтение текущей страницы журнала; ошибка не подменяется пустой выдачей. */
  fetchPage: () => Promise<ExternalPage<T>>
  renderItem: (item: T) => ReactNode
  itemKey: (item: T) => string
  /** Доступное имя списка записей. */
  listLabel: string
  loadingLabel: string
  emptyTitle: string
  /** Пояснение пустого журнала без фильтров; с фильтрами предлагается их изменить. */
  emptyDescription: string
  hasFilters: boolean
  onPageChange: (page: number) => void
}

/**
 * Общий каркас read-only журналов внешнего сервиса (WP-04-11): загрузка,
 * явная ошибка чтения с временем последней успешной попытки, пустое состояние
 * и пагинация. Переиспользуется всеми журналами оператора и руководителя
 * (WP-04-12), чтобы правила отображения не дублировались. Родитель
 * пересоздаёт компонент по ключу query-строки, поэтому устаревшая выдача не
 * показывается поверх нового запроса.
 */
export function ExternalJournalResults<T>({
  fetchPage,
  renderItem,
  itemKey,
  listLabel,
  loadingLabel,
  emptyTitle,
  emptyDescription,
  hasFilters,
  onPageChange,
}: ExternalJournalResultsProps<T>) {
  const query = useApiQuery({
    queryFn: fetchPage,
    pollingIntervalMs: DEFAULT_POLLING_INTERVAL_MS,
  })

  if (query.status === 'loading') {
    return <LoadingState label={loadingLabel} />
  }
  if (query.status === 'error') {
    return <ExternalReadErrorState error={query.error!} onRetry={query.refetch} />
  }

  const page = query.data!
  if (page.content.length === 0) {
    return (
      <EmptyState
        title={emptyTitle}
        description={hasFilters ? 'Попробуйте изменить поисковую строку или фильтры.' : emptyDescription}
      />
    )
  }

  return (
    <>
      <p className="task-list__meta" role="status">
        Показано {page.content.length} из {page.totalElements}
      </p>
      <ul className="external-journal__items" aria-label={listLabel}>
        {page.content.map((item) => (
          <li key={itemKey(item)} className="external-journal__item">
            {renderItem(item)}
          </li>
        ))}
      </ul>
      <nav className="task-list__pagination" aria-label={`Страницы: ${listLabel}`}>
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
