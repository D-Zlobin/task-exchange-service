import { useRef, useState } from 'react'
import { toApiError, type ApiError } from '../../api/client'
import { formatUtcAsLocal } from '../../api/datetime'
import {
  closeOperatorTaskManually,
  manualCloseAvailability,
  newOperatorActionKey,
  retryAvailability,
  retryOperatorTask,
  type OperatorTaskDetails,
} from './api'
import './operator-tasks.css'

/** Исход попытки неизвестен: сеть или 5xx — сервер мог применить действие. */
function isAmbiguous(error: ApiError): boolean {
  return error.kind === 'network' || (error.status !== null && error.status >= 500)
}

/** Отказ валидации причины до отправки: ключ не расходуется, запрос не уходит. */
function validateReason(reason: string): string | null {
  const trimmed = reason.trim()
  if (trimmed.length === 0 || trimmed.length > 1000) {
    return 'Укажите причину закрытия: от 1 до 1000 символов после обрезки пробелов.'
  }
  return null
}

export interface OperatorTaskActionsProps {
  task: OperatorTaskDetails
  /**
   * Вызывается после каждого определённого ответа сервера (успех или 4xx):
   * карточка и журналы перечитываются, источником истины остаётся сервер.
   */
  onCompleted: () => void
}

/**
 * Ручные действия оператора «Повторить» и «Считать выполненным» по серверной
 * матрице разрешений. Двойной клик блокируется состоянием отправки и не
 * создаёт второй операции; при неизвестном исходе (сеть/5xx) повтор использует
 * тот же ключ идемпотентности, а подтверждённое действие освобождает ключ —
 * намеренный новый retry получает новый. Ручное закрытие требует причину и
 * явно сообщает, что факт исполнения не подделывается.
 */
export function OperatorTaskActions({ task, onCompleted }: OperatorTaskActionsProps) {
  const [retrySubmitting, setRetrySubmitting] = useState(false)
  const [retryError, setRetryError] = useState<ApiError | null>(null)
  const retryKeyRef = useRef<string | null>(null)

  const [closeOpen, setCloseOpen] = useState(false)
  const [reason, setReason] = useState('')
  const [closeSubmitting, setCloseSubmitting] = useState(false)
  const [closeError, setCloseError] = useState<ApiError | null>(null)
  const [reasonError, setReasonError] = useState<string | null>(null)
  const closeKeyRef = useRef<{ key: string; reason: string } | null>(null)

  const retry = retryAvailability(task)
  const close = manualCloseAvailability(task)

  async function handleRetry() {
    if (retrySubmitting || !retry.allowed) {
      return
    }
    const key = retryKeyRef.current ?? newOperatorActionKey()
    retryKeyRef.current = key
    setRetrySubmitting(true)
    setRetryError(null)
    try {
      await retryOperatorTask(task.businessTaskId, key)
      retryKeyRef.current = null
      onCompleted()
    } catch (raw) {
      const failure = toApiError(raw)
      setRetryError(failure)
      if (!isAmbiguous(failure)) {
        // Определённый отказ (4xx): сервер ничего не изменил, а его состояние
        // могло измениться параллельно — перечитываем карточку и журналы.
        retryKeyRef.current = null
        onCompleted()
      }
    } finally {
      setRetrySubmitting(false)
    }
  }

  function openCloseForm() {
    setCloseOpen(true)
    setCloseError(null)
    setReasonError(null)
  }

  function cancelCloseForm() {
    setCloseOpen(false)
    setReason('')
    setCloseError(null)
    setReasonError(null)
    closeKeyRef.current = null
  }

  async function handleCloseSubmit() {
    if (closeSubmitting || !close.allowed) {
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
    const pending = closeKeyRef.current
    const key = pending && pending.reason === trimmedReason ? pending.key : newOperatorActionKey()
    closeKeyRef.current = { key, reason: trimmedReason }
    setCloseSubmitting(true)
    setCloseError(null)
    setReasonError(null)
    try {
      await closeOperatorTaskManually(task.businessTaskId, key, trimmedReason)
      closeKeyRef.current = null
      setCloseOpen(false)
      setReason('')
      onCompleted()
    } catch (raw) {
      const failure = toApiError(raw)
      setCloseError(failure)
      if (!isAmbiguous(failure)) {
        closeKeyRef.current = null
        onCompleted()
      }
    } finally {
      setCloseSubmitting(false)
    }
  }

  return (
    <section className="task-block operator-actions" aria-label="Действия оператора">
      <h2>Действия оператора</h2>
      <div className="operator-actions__buttons">
        <button
          type="button"
          className="task-list__button"
          onClick={() => void handleRetry()}
          disabled={!retry.allowed || retrySubmitting}
        >
          {retrySubmitting ? 'Отправка…' : 'Повторить'}
        </button>
        <button
          type="button"
          className="task-list__button"
          onClick={openCloseForm}
          disabled={!close.allowed || closeOpen}
        >
          Считать выполненным
        </button>
      </div>
      {retry.explanation ? <p className="operator-actions__note">{retry.explanation}</p> : null}
      {close.explanation ? <p className="operator-actions__note">{close.explanation}</p> : null}
      {retryError ? (
        <div className="operator-actions__error" role="alert">
          <p>
            {retryError.kind === 'network'
              ? 'Сбой связи с сервером: исход повтора неизвестен.'
              : retryError.message}
          </p>
          {isAmbiguous(retryError) ? (
            <p>Повтор действия использует тот же ключ защиты от дублей: вторая операция не будет создана.</p>
          ) : null}
        </div>
      ) : null}

      {closeOpen ? (
        <form
          className="operator-actions__close"
          aria-label="Ручное закрытие задания"
          onSubmit={(event) => {
            event.preventDefault()
            void handleCloseSubmit()
          }}
        >
          <p className="operator-actions__notice" role="note">
            Ручное закрытие не подделывает факт исполнения: задание будет снято с отправки и
            помечено «Закрыто оператором», но фактический результат останется неподтверждённым,
            пока внешняя система не передаст реальный результат. Поздний результат будет принят
            и сохранится в истории.
          </p>
          {task.manuallyClosed ? (
            <p className="operator-actions__notice" role="note">
              Задание уже закрыто: {task.manuallyClosed.closedBy},{' '}
              {formatUtcAsLocal(task.manuallyClosed.closedAt)}. Повторное закрытие с той же
              причиной вернёт текущее состояние без нового события; закрытие с другой причиной
              будет отклонено как конфликт.
            </p>
          ) : null}
          <div className="operator-actions__field">
            <label htmlFor={`close-reason-${task.businessTaskId}`}>Причина закрытия (обязательно)</label>
            <textarea
              id={`close-reason-${task.businessTaskId}`}
              name="reason"
              rows={3}
              value={reason}
              onChange={(event) => setReason(event.target.value)}
            />
            {reasonError ? (
              <p className="operator-actions__field-error" role="alert">
                {reasonError}
              </p>
            ) : null}
          </div>
          {closeError ? (
            <div className="operator-actions__error" role="alert">
              <p>
                {closeError.kind === 'network'
                  ? 'Сбой связи с сервером: исход закрытия неизвестен.'
                  : closeError.message}
              </p>
              {isAmbiguous(closeError) ? (
                <p>Повтор действия использует тот же ключ защиты от дублей: закрытие не будет продублировано.</p>
              ) : null}
            </div>
          ) : null}
          <div className="operator-actions__buttons">
            <button type="submit" className="task-list__button" disabled={closeSubmitting}>
              {closeSubmitting ? 'Закрытие…' : 'Подтвердить закрытие'}
            </button>
            <button type="button" className="task-list__button" onClick={cancelCloseForm} disabled={closeSubmitting}>
              Отмена
            </button>
          </div>
        </form>
      ) : null}
    </section>
  )
}
