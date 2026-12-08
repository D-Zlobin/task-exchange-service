import { useEffect, useRef, useState } from 'react'
import {
  isAbortError,
  managementApi,
  type ReleaseResultsResponse,
} from '../../api/client'
import { describeError } from '../../components/QueryStateView'
import { formatUtcDateTime } from '../owner-registry/format'
import { createReleaseIdempotencyKey } from './idempotency'
import { moveOrderEntry, removeOrderEntry, sameOrder } from './release-order'

interface ResultReleaseSectionProps {
  /** Упорядоченная очередь resultId: доставка выполняется строго в этом порядке. */
  order: string[]
  onOrderChange: (next: string[]) => void
  /** Перечитать журнал результатов после окончательного подтверждения доставки. */
  onReleased: () => void
}

/**
 * Ручная доставка выбранных результатов (WP-03-08). Журнал доступен только для
 * чтения: секция не редактирует содержимое записанных результатов и не создаёт
 * исправленные результаты. Каждая новая команда получает новый криптографически
 * случайный Idempotency-Key; повтор той же незавершённой команды (двойной клик
 * или повторная отправка после ошибки без изменения очереди) использует прежний
 * ключ и не создаёт вторую команду. После окончательного подтверждения очередь
 * сохраняется, а следующая намеренная команда получает новый ключ — так
 * воспроизводится намеренный дубль одного resultId в отдельной команде.
 */
export function ResultReleaseSection({ order, onOrderChange, onReleased }: ResultReleaseSectionProps) {
  const [confirming, setConfirming] = useState(false)
  const [submitting, setSubmitting] = useState(false)
  const [submitError, setSubmitError] = useState<unknown | null>(null)
  const [releaseResult, setReleaseResult] = useState<ReleaseResultsResponse | null>(null)
  const mountedRef = useRef(true)
  const submittingRef = useRef(false)
  const abortRef = useRef<AbortController | null>(null)
  /** Незавершённая команда: ключ + точный снимок очереди, для которой он выдан. */
  const pendingCommandRef = useRef<{ key: string; resultIds: string[] } | null>(null)

  useEffect(() => {
    mountedRef.current = true
    return () => {
      mountedRef.current = false
      abortRef.current?.abort()
    }
  }, [])

  const requestRelease = () => {
    if (submittingRef.current || order.length === 0) return
    setSubmitError(null)
    setConfirming(true)
  }

  const confirmRelease = async () => {
    if (submittingRef.current || order.length === 0) return
    const snapshot = [...order]
    let command = pendingCommandRef.current
    if (command === null || !sameOrder(command.resultIds, snapshot)) {
      command = { key: createReleaseIdempotencyKey(), resultIds: snapshot }
      pendingCommandRef.current = command
    }
    submittingRef.current = true
    setSubmitting(true)
    setSubmitError(null)
    const controller = new AbortController()
    abortRef.current = controller
    try {
      const response = await managementApi.releaseResults(command.resultIds, command.key, {
        signal: controller.signal,
      })
      if (!mountedRef.current) return
      pendingCommandRef.current = null
      setReleaseResult(response)
      setConfirming(false)
      onReleased()
    } catch (error: unknown) {
      if (isAbortError(error) || !mountedRef.current) return
      setSubmitError(error)
    } finally {
      submittingRef.current = false
      if (mountedRef.current) setSubmitting(false)
    }
  }

  const cancelConfirm = () => {
    if (submittingRef.current) return
    setConfirming(false)
    setSubmitError(null)
  }

  const clearOrder = () => {
    if (submittingRef.current) return
    onOrderChange([])
    setConfirming(false)
    setSubmitError(null)
    setReleaseResult(null)
  }

  return (
    <section aria-labelledby="result-release-heading">
      <h2 id="result-release-heading">Ручная доставка выбранных результатов</h2>
      <p className="page-note">
        Команда отправляется в <code>POST /management/api/results/release</code> и доставляет выбранные
        результаты в основное приложение строго в порядке очереди. Повтор одного resultId допустим и
        воспроизводит дубль; если хотя бы один resultId неизвестен или не подлежит доставке, команда
        отклоняется целиком (HTTP 422) без частичной доставки. Каждая новая команда получает новый
        криптографически случайный Idempotency-Key; повтор той же незавершённой команды использует
        прежний ключ и не создаёт вторую доставку. Содержимое уже записанных результатов не редактируется
        и исправленные результаты здесь не создаются.
      </p>

      {order.length === 0 ? (
        <p className="state-block state-block--empty">
          Очередь доставки пуста: отметьте ожидающие (PENDING) результаты в таблице выше, чтобы добавить
          их в команду ручной доставки.
        </p>
      ) : (
        <>
          <ol aria-label="Очередь ручной доставки">
            {order.map((resultId, index) => (
              <li key={`${resultId}-${index}`}>
                <code>{resultId}</code>
                {order.indexOf(resultId) !== index && (
                  <span className="badge badge--warning">дубль в этой команде</span>
                )}{' '}
                <button
                  type="button"
                  onClick={() => onOrderChange(moveOrderEntry(order, index, -1))}
                  disabled={index === 0 || submitting}
                  aria-label={`Переместить выше позицию ${index + 1}`}
                >
                  Выше
                </button>{' '}
                <button
                  type="button"
                  onClick={() => onOrderChange(moveOrderEntry(order, index, 1))}
                  disabled={index === order.length - 1 || submitting}
                  aria-label={`Переместить ниже позицию ${index + 1}`}
                >
                  Ниже
                </button>{' '}
                <button
                  type="button"
                  onClick={() => onOrderChange(removeOrderEntry(order, index))}
                  disabled={submitting}
                  aria-label={`Убрать из очереди позицию ${index + 1}`}
                >
                  Убрать
                </button>
              </li>
            ))}
          </ol>
          <p>
            <button type="button" className="button" onClick={requestRelease} disabled={submitting}>
              Подготовить команду доставки ({order.length})
            </button>{' '}
            <button type="button" className="button" onClick={clearOrder} disabled={submitting}>
              Очистить очередь
            </button>
          </p>
        </>
      )}

      {confirming && (
        <div role="alertdialog" aria-label="Подтверждение ручной доставки результатов" className="state-block">
          <p>Подтвердите ручную доставку результатов в следующем порядке:</p>
          <ol aria-label="Порядок доставки команды">
            {order.map((resultId, index) => (
              <li key={`${resultId}-${index}`}>
                <code>{resultId}</code>
              </li>
            ))}
          </ol>
          <p>
            Доставка выполнится строго в указанном порядке. Намеренный повтор одного resultId допустим
            внутри команды и между отдельными командами. Команда получит Idempotency-Key; повтор той же
            незавершённой команды использует прежний ключ, а после этого подтверждения следующая
            намеренная команда получит новый ключ.
          </p>
          {submitting && (
            <p className="state-block state-block--empty" role="status">
              Доставка результатов…
            </p>
          )}
          {submitError !== null && (
            <p className="form-error" role="alert">
              {describeError(submitError)} Очередь и выбор сохранены; повторная отправка той же команды
              использует прежний Idempotency-Key.
            </p>
          )}
          <p>
            <button type="button" className="button" onClick={() => void confirmRelease()} disabled={submitting}>
              Подтвердить доставку
            </button>{' '}
            <button type="button" className="button" onClick={cancelConfirm} disabled={submitting}>
              Отмена
            </button>
          </p>
        </div>
      )}

      {releaseResult !== null && !confirming && (
        <div className="state-block" role="status">
          <p>
            Доставлено результатов: {releaseResult.deliveries.length}. Доставка выполнена строго в
            заданном порядке; журнал результатов перечитан, статусы доставки и число попыток обновлены.
          </p>
          <ul aria-label="Исход доставки по результатам">
            {releaseResult.deliveries.map((delivery, index) => (
              <li key={`${delivery.resultId}-${index}`}>
                <code>{delivery.resultId}</code> — доставлен {formatUtcDateTime(delivery.deliveredAt)}
              </li>
            ))}
          </ul>
          <p>
            Очередь сохранена: её повторная отправка после этого подтверждения — намеренно новая команда
            с новым Idempotency-Key, которая воспроизводит дубли в основном приложении.
          </p>
        </div>
      )}
    </section>
  )
}
