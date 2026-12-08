import { useRef, useState } from 'react'
import { toApiError, type ApiError } from '../../api/client'
import {
  newInboundErrorActionKey,
  reprocessAvailability,
  reprocessInboundError,
  resolveAvailability,
  resolveInboundError,
  type InboundErrorDetails,
} from './api'
import './inbound-errors.css'

/** Исход попытки неизвестен: сеть или 5xx — сервер мог применить действие. */
function isAmbiguous(error: ApiError): boolean {
  return error.kind === 'network' || (error.status !== null && error.status >= 500)
}

/** Отказ валидации причины до отправки: ключ не расходуется, запрос не уходит. */
function validateReason(reason: string): string | null {
  const trimmed = reason.trim()
  if (trimmed.length === 0 || trimmed.length > 1000) {
    return 'Укажите причину решения: от 1 до 1000 символов после обрезки пробелов.'
  }
  return null
}

export interface InboundErrorActionsProps {
  error: InboundErrorDetails
  /**
   * Вызывается после каждого определённого ответа сервера (успех или 4xx):
   * карточка перечитывается, источником истины остаётся сервер.
   */
  onCompleted: () => void
}

/**
 * Действия оператора «Повторить обработку» и «Отметить решённой» по серверной
 * матрице разрешений (WP-04-06). Двойной клик блокируется состоянием отправки
 * и не создаёт вторую команду; при неизвестном исходе (сеть/5xx) повтор
 * использует тот же ключ идемпотентности, а подтверждённое действие освобождает
 * ключ — намеренно новая команда получает новый. Успешный reprocess
 * автоматически закрывает ошибку; неаутентифицированное сообщение в обход
 * проверки не обрабатывается. Решение всегда требует причину; изменённая
 * причина — новая команда с новым ключом, конфликт показывается без потери
 * введённой причины.
 */
export function InboundErrorActions({ error, onCompleted }: InboundErrorActionsProps) {
  const [reprocessSubmitting, setReprocessSubmitting] = useState(false)
  const [reprocessError, setReprocessError] = useState<ApiError | null>(null)
  const [reprocessSucceeded, setReprocessSucceeded] = useState(false)
  const [reprocessAttemptFailed, setReprocessAttemptFailed] = useState(false)
  const reprocessKeyRef = useRef<string | null>(null)

  const [resolveOpen, setResolveOpen] = useState(false)
  const [reason, setReason] = useState('')
  const [resolveSubmitting, setResolveSubmitting] = useState(false)
  const [resolveError, setResolveError] = useState<ApiError | null>(null)
  const [reasonError, setReasonError] = useState<string | null>(null)
  const resolveKeyRef = useRef<{ key: string; reason: string } | null>(null)

  const reprocess = reprocessAvailability(error)
  const resolve = resolveAvailability(error)

  async function handleReprocess() {
    if (reprocessSubmitting || !reprocess.allowed) {
      return
    }
    const key = reprocessKeyRef.current ?? newInboundErrorActionKey()
    reprocessKeyRef.current = key
    setReprocessSubmitting(true)
    setReprocessError(null)
    setReprocessSucceeded(false)
    setReprocessAttemptFailed(false)
    try {
      const updated = await reprocessInboundError(error.id, key)
      reprocessKeyRef.current = null
      setReprocessSucceeded(updated.status === 'RESOLVED')
      setReprocessAttemptFailed(updated.status !== 'RESOLVED')
      onCompleted()
    } catch (raw) {
      const failure = toApiError(raw)
      setReprocessError(failure)
      if (!isAmbiguous(failure)) {
        // Определённый отказ (4xx): сервер ничего не изменил, а его состояние
        // могло измениться параллельно — перечитываем карточку.
        reprocessKeyRef.current = null
        onCompleted()
      }
    } finally {
      setReprocessSubmitting(false)
    }
  }

  function openResolveForm() {
    setResolveOpen(true)
    setResolveError(null)
    setReasonError(null)
  }

  function cancelResolveForm() {
    setResolveOpen(false)
    setReason('')
    setResolveError(null)
    setReasonError(null)
    resolveKeyRef.current = null
  }

  async function handleResolveSubmit() {
    if (resolveSubmitting || !resolve.allowed) {
      return
    }
    const validationFailure = validateReason(reason)
    if (validationFailure) {
      setReasonError(validationFailure)
      return
    }
    const trimmedReason = reason.trim()
    // Ключ привязан к причине: изменённая причина — новое намеренное действие
    // с новым ключом, повтор той же неподтверждённой команды — прежний ключ.
    const pending = resolveKeyRef.current
    const key = pending && pending.reason === trimmedReason ? pending.key : newInboundErrorActionKey()
    resolveKeyRef.current = { key, reason: trimmedReason }
    setResolveSubmitting(true)
    setResolveError(null)
    setReasonError(null)
    try {
      await resolveInboundError(error.id, key, trimmedReason)
      resolveKeyRef.current = null
      setResolveOpen(false)
      setReason('')
      onCompleted()
    } catch (raw) {
      const failure = toApiError(raw)
      setResolveError(failure)
      if (!isAmbiguous(failure)) {
        resolveKeyRef.current = null
        onCompleted()
      }
    } finally {
      setResolveSubmitting(false)
    }
  }

  return (
    <section className="task-block inbound-actions" aria-label="Действия оператора">
      <h2>Действия оператора</h2>
      <div className="inbound-actions__buttons">
        <button
          type="button"
          className="task-list__button"
          onClick={() => void handleReprocess()}
          disabled={!reprocess.allowed || reprocessSubmitting}
        >
          {reprocessSubmitting ? 'Отправка…' : 'Повторить обработку'}
        </button>
        <button
          type="button"
          className="task-list__button"
          onClick={openResolveForm}
          disabled={!resolve.allowed || resolveOpen}
        >
          Отметить решённой
        </button>
      </div>
      {reprocess.explanation ? <p className="inbound-actions__note">{reprocess.explanation}</p> : null}
      {resolve.explanation ? <p className="inbound-actions__note">{resolve.explanation}</p> : null}
      {reprocessSucceeded ? (
        <p className="inbound-actions__success" role="status">
          Обработка повторена успешно: ошибка закрыта автоматически и связана с заданием.
        </p>
      ) : null}
      {reprocessAttemptFailed ? (
        <p className="inbound-actions__error" role="alert">
          Повторная обработка не выполнена: ошибка остаётся открытой. Проверьте диагностику последней попытки,
          устраните причину и повторите действие с новым ключом.
        </p>
      ) : null}
      {reprocessError ? (
        <div className="inbound-actions__error" role="alert">
          <p>
            {reprocessError.kind === 'network'
              ? 'Сбой связи с сервером: исход повторной обработки неизвестен.'
              : reprocessError.message}
          </p>
          {isAmbiguous(reprocessError) ? (
            <p>Повтор действия использует тот же ключ защиты от дублей: вторая обработка не будет создана.</p>
          ) : null}
        </div>
      ) : null}

      {resolveOpen ? (
        <form
          className="inbound-actions__form"
          aria-label="Ручное разрешение входящей ошибки"
          onSubmit={(event) => {
            event.preventDefault()
            void handleResolveSubmit()
          }}
        >
          <p className="inbound-actions__notice" role="note">
            Ручное разрешение закрывает ошибку без обработки сообщения: фактическое состояние
            задания при этом не изменяется. Повтор с той же причиной не создаст новое событие,
            разрешение с другой причиной после решения будет отклонено как конфликт.
          </p>
          <div className="inbound-actions__field">
            <label htmlFor={`resolve-reason-${error.id}`}>Причина решения (обязательно)</label>
            <textarea
              id={`resolve-reason-${error.id}`}
              name="reason"
              rows={3}
              value={reason}
              onChange={(event) => setReason(event.target.value)}
            />
            {reasonError ? (
              <p className="inbound-actions__field-error" role="alert">
                {reasonError}
              </p>
            ) : null}
          </div>
          {resolveError ? (
            <div className="inbound-actions__error" role="alert">
              <p>
                {resolveError.kind === 'network'
                  ? 'Сбой связи с сервером: исход разрешения неизвестен.'
                  : resolveError.message}
              </p>
              {isAmbiguous(resolveError) ? (
                <p>Повтор действия использует тот же ключ защиты от дублей: решение не будет продублировано.</p>
              ) : null}
            </div>
          ) : null}
          <div className="inbound-actions__buttons">
            <button type="submit" className="task-list__button" disabled={resolveSubmitting}>
              {resolveSubmitting ? 'Отправка…' : 'Подтвердить решение'}
            </button>
            <button type="button" className="task-list__button" onClick={cancelResolveForm} disabled={resolveSubmitting}>
              Отмена
            </button>
          </div>
        </form>
      ) : null}
    </section>
  )
}
