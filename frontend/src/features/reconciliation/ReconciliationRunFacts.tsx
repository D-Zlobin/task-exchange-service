import { formatUtcAsLocal } from '../../api/datetime'
import type { ReconciliationDiscrepancy, ReconciliationRun } from './api'
import { DISCREPANCY_TYPE_LABELS } from './labels'

function DiscrepancyList({ discrepancies }: { discrepancies: ReconciliationDiscrepancy[] }) {
  if (discrepancies.length === 0) {
    return <p className="task-list__meta">Расхождений не найдено.</p>
  }
  return (
    <ul className="reconciliation-discrepancies" aria-label="Расхождения сверки">
      {discrepancies.map((discrepancy, index) => (
        <li key={`${discrepancy.type}-${discrepancy.resultId ?? discrepancy.businessTaskId ?? index}`} className="reconciliation-discrepancies__item">
          <span className="reconciliation-discrepancies__type">{DISCREPANCY_TYPE_LABELS[discrepancy.type]}</span>
          {discrepancy.businessTaskId ? (
            <span className="reconciliation-discrepancies__ref">Задание {discrepancy.businessTaskId}</span>
          ) : null}
          {discrepancy.resultId ? (
            <span className="reconciliation-discrepancies__ref">Результат {discrepancy.resultId}</span>
          ) : null}
          <p className="reconciliation-discrepancies__detail">{discrepancy.detail}</p>
        </li>
      ))}
    </ul>
  )
}

/**
 * Факты запуска сверки: время, прозрачный курсор, число прочитанных
 * результатов и найденные расхождения. Расхождения показываются как есть —
 * контракт не содержит состояния «решено», и UI его не выдумывает.
 */
export function ReconciliationRunFacts({ run }: { run: ReconciliationRun }) {
  return (
    <div className="reconciliation-run-facts">
      <dl className="reconciliation-run-facts__list">
        <dt>Начат</dt>
        <dd>{formatUtcAsLocal(run.startedAt)}</dd>
        <dt>Завершён</dt>
        <dd>{run.finishedAt ? formatUtcAsLocal(run.finishedAt) : '—'}</dd>
        <dt>Курсор</dt>
        <dd>{run.cursor}</dd>
        <dt>Прочитано результатов</dt>
        <dd>{run.fetchedResults}</dd>
        <dt>Расхождений</dt>
        <dd>{run.discrepancies.length}</dd>
      </dl>
      <DiscrepancyList discrepancies={run.discrepancies} />
    </div>
  )
}