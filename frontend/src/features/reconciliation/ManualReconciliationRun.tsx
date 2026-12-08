import { useState } from 'react'
import { toApiError, type ApiError } from '../../api/client'
import { formatUtcAsLocal } from '../../api/datetime'
import { runReconciliationNow, type ReconciliationRun } from './api'
import { RECONCILIATION_STATUS_LABELS } from './labels'

/**
 * Ручной запуск сверки вне расписания (POST /api/operator/reconciliation/run).
 * Действие доступно только оператору — руководителю блок не показывается.
 * Повторный клик до ответа сервера не отправляет второй запрос; конфликт
 * параллельного запуска (409) и прочие ошибки показываются явно и не ломают
 * экран. Запуск сверки — не ручная доставка результатов владельцем: она
 * выполняется в его консоли и здесь не дублируется.
 */
export function ManualReconciliationRun({ onCompleted }: { onCompleted: () => void }) {
  const [running, setRunning] = useState(false)
  const [error, setError] = useState<ApiError | null>(null)
  const [completedRun, setCompletedRun] = useState<ReconciliationRun | null>(null)

  async function handleRun() {
    if (running) {
      return
    }
    setRunning(true)
    setError(null)
    try {
      const run = await runReconciliationNow()
      setCompletedRun(run)
      onCompleted()
    } catch (failure) {
      setError(toApiError(failure))
    } finally {
      setRunning(false)
    }
  }

  return (
    <section className="reconciliation-manual" aria-label="Ручной запуск сверки">
      <div className="reconciliation-manual__controls">
        <button
          type="button"
          className="task-list__button"
          onClick={() => void handleRun()}
          disabled={running}
        >
          {running ? 'Сверка выполняется…' : 'Запустить сверку'}
        </button>
        <p className="task-list__meta">
          Ручной запуск читает журнал результатов эмулятора и восстанавливает пропущенные результаты.
          Это действие оператора основного приложения, а не ручная доставка результата владельцем
          внешнего сервиса.
        </p>
      </div>
      {error ? (
        <div className="reconciliation-manual__error" role="alert">
          <p className="reconciliation-manual__error-title">Не удалось запустить сверку</p>
          <p className="reconciliation-manual__error-message">
            {error.kind === 'network' ? 'Проверьте соединение и повторите попытку.' : error.message}
          </p>
          {error.code ? <p className="state__code">Код ошибки: {error.code}</p> : null}
        </div>
      ) : null}
      {completedRun ? (
        <p className="reconciliation-manual__completed" role="status">
          Запуск от {formatUtcAsLocal(completedRun.startedAt)}:{' '}
          {RECONCILIATION_STATUS_LABELS[completedRun.status]}; прочитано результатов:{' '}
          {completedRun.fetchedResults}; расхождений: {completedRun.discrepancies.length}.
        </p>
      ) : null}
    </section>
  )
}