import { useState } from 'react'
import { EmptyState } from '../../components/EmptyState'
import { ErrorState } from '../../components/ErrorState'
import { LoadingState } from '../../components/LoadingState'
import { formatUtcAsLocal } from '../../api/datetime'
import { DEFAULT_POLLING_INTERVAL_MS, useApiQuery } from '../../api/use-api-query'
import { fetchOperatorTaskResults, type InboundResult } from './api'
import { RESULT_CHANNEL_LABELS, RESULT_OUTCOME_LABELS } from './labels'
import { formatPayload } from './format'
import './operator-tasks.css'

/**
 * Помечает повторные записи одного `result_id` в пределах загруженной
 * страницы: дубли сохраняются отдельными записями и должны быть видны.
 */
function markDuplicates(results: InboundResult[]): { result: InboundResult; isDuplicate: boolean }[] {
  const seen = new Set<string>()
  return results.map((result) => {
    const isDuplicate = seen.has(result.resultId)
    seen.add(result.resultId)
    return { result, isDuplicate }
  })
}

function ResultItem({
  entry,
  isDuplicate,
  isActual,
}: {
  entry: InboundResult
  isDuplicate: boolean
  isActual: boolean
}) {
  const outcomeModifier = entry.outcome === 'SUCCESS' ? 'operator-badge--success' : 'operator-badge--failure'
  return (
    <li className="operator-journal__item">
      <div className="operator-journal__item-head">
        <span className={`operator-badge ${outcomeModifier}`}>{RESULT_OUTCOME_LABELS[entry.outcome]}</span>
        <span className="operator-badge operator-badge--pending">
          Канал: {RESULT_CHANNEL_LABELS[entry.channel]}
        </span>
        {isDuplicate ? <span className="operator-badge operator-badge--closed">Дубликат</span> : null}
        {isActual ? <span className="operator-badge operator-badge--action">Актуальный результат</span> : null}
      </div>
      <p className="operator-journal__line">
        № {entry.receiveSeq} · Получен {formatUtcAsLocal(entry.receivedAt)}
      </p>
      <p className="operator-journal__line">
        result_id: {entry.resultId} · Наступил во внешней системе {formatUtcAsLocal(entry.occurredAt)}
      </p>
      <p className="operator-journal__line">
        {entry.operationId
          ? `operation_id доставки: ${entry.operationId}`
          : 'Операция доставки отсутствует: результат получен только сверкой'}
      </p>
      <details className="operator-journal__details">
        <summary>Содержимое результата</summary>
        {entry.payload ? (
          <pre className="task-block__payload">{formatPayload(entry.payload)}</pre>
        ) : (
          <p className="task-list__item-time">Содержимое результата отсутствует</p>
        )}
      </details>
    </li>
  )
}

function ResultsPageView({
  businessTaskId,
  page,
  onPageChange,
}: {
  businessTaskId: string
  page: number
  onPageChange: (page: number) => void
}) {
  const results = useApiQuery({
    queryFn: () => fetchOperatorTaskResults(businessTaskId, page),
    pollingIntervalMs: DEFAULT_POLLING_INTERVAL_MS,
  })

  if (results.status === 'loading') {
    return <LoadingState label="Загрузка результатов…" />
  }
  if (results.status === 'error') {
    return (
      <ErrorState
        error={results.error!}
        onRetry={results.refetch}
        retryLabel="Повторить загрузку"
      />
    )
  }

  const resultsPage = results.data!
  if (resultsPage.content.length === 0) {
    return (
      <EmptyState
        title="Результаты пока не получены"
        description="Все входящие сообщения результата, включая дубли и задержанные, появятся в этой хронологии."
      />
    )
  }

  const entries = markDuplicates(resultsPage.content)
  const isLastPage = resultsPage.page + 1 >= resultsPage.totalPages
  const lastIndex = resultsPage.content.length - 1

  return (
    <>
      <p className="task-list__meta">
        Актуальным является последнее полученное сообщение; дубли и сообщения с более ранним
        наступлением сохраняются отдельными записями.
      </p>
      <ul className="operator-journal__items" aria-label="Результаты в порядке получения">
        {entries.map(({ result, isDuplicate }, index) => (
          <ResultItem
            key={`${result.resultId}-${result.receiveSeq}`}
            entry={result}
            isDuplicate={isDuplicate}
            isActual={isLastPage && index === lastIndex}
          />
        ))}
      </ul>
      <nav className="task-list__pagination" aria-label="Страницы результатов">
        <button type="button" disabled={page <= 0} onClick={() => onPageChange(page - 1)}>
          Назад
        </button>
        <span>
          Страница {resultsPage.page + 1} из {Math.max(resultsPage.totalPages, 1)}
        </span>
        <button
          type="button"
          disabled={page + 1 >= resultsPage.totalPages}
          onClick={() => onPageChange(page + 1)}
        >
          Вперёд
        </button>
      </nav>
    </>
  )
}

/**
 * Хронология входящих результатов технической карточки строго в порядке
 * получения от сервера, включая дубли и записи с более ранним `occurredAt`.
 * Ошибка чтения показывается явно и не подменяется пустым журналом.
 * `refreshToken` перечитывает текущую страницу после действия оператора.
 */
export function OperatorResultsSection({
  businessTaskId,
  refreshToken = 0,
}: {
  businessTaskId: string
  refreshToken?: number
}) {
  const [page, setPage] = useState(0)
  return (
    <section className="task-history" aria-label="Хронология результатов">
      <h2>Хронология результатов</h2>
      <ResultsPageView
        key={`${page}:${refreshToken}`}
        businessTaskId={businessTaskId}
        page={page}
        onPageChange={setPage}
      />
    </section>
  )
}
