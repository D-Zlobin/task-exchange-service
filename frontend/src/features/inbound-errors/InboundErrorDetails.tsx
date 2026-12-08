import { useAuth } from '../auth/AuthProvider'
import { ErrorState } from '../../components/ErrorState'
import { LoadingState } from '../../components/LoadingState'
import { formatUtcAsLocal } from '../../api/datetime'
import { DEFAULT_POLLING_INTERVAL_MS, useApiQuery } from '../../api/use-api-query'
import { fetchInboundErrorDetails, type InboundErrorDetails as InboundErrorDetailsData } from './api'
import { InboundErrorClassBadge, InboundErrorStatusBadge } from './badges'
import { formatSanitizedPayload } from './format'
import { INBOUND_ERROR_HISTORY_ACTION_LABELS } from './labels'
import { InboundErrorActions } from './InboundErrorActions'
import './inbound-errors.css'

function DiagnosticsBlock({ error }: { error: InboundErrorDetailsData }) {
  return (
    <section className="task-block" aria-label="Диагностика ошибки">
      <h2>Диагностика</h2>
      <p className="task-card__meta">
        <InboundErrorStatusBadge status={error.status} />
        <InboundErrorClassBadge errorClass={error.errorClass} />
      </p>
      <p className="inbound-journal__line">{error.message}</p>
      <p className="inbound-journal__line">{error.diagnostics}</p>
      {!error.reprocessable ? (
        <p className="inbound-card__notice" role="note">
          Сообщение не прошло техническую аутентификацию: повторная обработка в обход проверки
          запрещена. Его можно только просмотреть и закрыть с причиной; внешний сервис должен
          отправить корректно аутентифицированное сообщение заново.
        </p>
      ) : null}
      <dl className="inbound-card__facts">
        <dt>Получено</dt>
        <dd>{formatUtcAsLocal(error.receivedAt)}</dd>
      </dl>
    </section>
  )
}

function LinkedIdsBlock({ error }: { error: InboundErrorDetailsData }) {
  return (
    <section className="task-block" aria-label="Связанные идентификаторы">
      <h2>Связанные идентификаторы</h2>
      <dl className="inbound-card__facts">
        <dt>Идентификатор ошибки</dt>
        <dd>{error.id}</dd>
        <dt>Задание</dt>
        <dd>{error.businessTaskId ?? 'Не определено'}</dd>
        <dt>Операция</dt>
        <dd>{error.operationId ?? 'Не определена'}</dd>
        <dt>Результат</dt>
        <dd>{error.resultId ?? 'Не определён'}</dd>
        <dt>Связано с заданием после обработки</dt>
        <dd>{error.linkedBusinessTaskId ?? 'Не связано'}</dd>
      </dl>
    </section>
  )
}

function SanitizedPayloadBlock({ error }: { error: InboundErrorDetailsData }) {
  return (
    <section className="task-block" aria-label="Очищенный payload">
      <h2>Очищенный payload</h2>
      {error.sanitizedPayload ? (
        <pre className="task-block__payload">{formatSanitizedPayload(error.sanitizedPayload)}</pre>
      ) : (
        <p className="task-list__item-time">Payload не сохранён.</p>
      )}
    </section>
  )
}

function ProcessingHistoryBlock({ error }: { error: InboundErrorDetailsData }) {
  return (
    <section className="task-history" aria-label="История обработки">
      <h2>История обработки</h2>
      {error.processingHistory.length === 0 ? (
        <p className="task-list__item-time">Событий обработки пока нет.</p>
      ) : (
        <ul className="inbound-journal__items" aria-label="События обработки">
          {error.processingHistory.map((entry, index) => (
            <li key={`${entry.at}-${index}`} className="inbound-journal__item">
              <div className="inbound-journal__item-head">
                <span className="inbound-badge inbound-badge--pending">
                  {INBOUND_ERROR_HISTORY_ACTION_LABELS[entry.action]}
                </span>
                <time className="task-list__item-time">{formatUtcAsLocal(entry.at)}</time>
              </div>
              <p className="inbound-journal__line">Автор: {entry.actor}</p>
              {entry.message ? <p className="inbound-journal__line">{entry.message}</p> : null}
              {entry.reason ? <p className="inbound-journal__line">Причина: {entry.reason}</p> : null}
            </li>
          ))}
        </ul>
      )}
    </section>
  )
}

/**
 * Карточка входящей ошибки (WP-04-06): очищенный payload в виде форматированного
 * JSON, диагностика, связанные идентификаторы и полная история обработки.
 * Секреты, заголовки аутентификации и stack trace контрактом не возвращаются и
 * не отображаются. Оператор получает действия reprocess/resolve; руководитель
 * видит те же данные строго в режиме чтения, без изменяющих запросов.
 */
export function InboundErrorDetails({ errorId }: { errorId: string }) {
  const auth = useAuth()
  const details = useApiQuery({
    queryFn: () => fetchInboundErrorDetails(errorId),
    pollingIntervalMs: DEFAULT_POLLING_INTERVAL_MS,
  })

  if (details.status === 'loading') {
    return <LoadingState label="Загрузка входящей ошибки…" />
  }
  if (details.status === 'error') {
    return (
      <ErrorState error={details.error!} onRetry={details.refetch} retryLabel="Повторить загрузку" />
    )
  }

  const error = details.data!
  const isOperator = auth.user?.role === 'OPERATOR'
  return (
    <article className="task-card" aria-label="Карточка входящей ошибки">
      <header className="task-card__header">
        <h1>Входящая ошибка</h1>
        <p className="task-card__meta">Запись {error.id}</p>
      </header>
      <div className="task-card__blocks">
        <DiagnosticsBlock error={error} />
        <LinkedIdsBlock error={error} />
      </div>
      <SanitizedPayloadBlock error={error} />
      {isOperator ? (
        <InboundErrorActions error={error} onCompleted={details.refetch} />
      ) : (
        <p className="inbound-card__readonly">
          Представление только для чтения: повторная обработка и разрешение входящих ошибок
          доступны только оператору.
        </p>
      )}
      <ProcessingHistoryBlock error={error} />
    </article>
  )
}
