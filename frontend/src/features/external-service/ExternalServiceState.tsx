import { Link } from 'react-router-dom'
import { LoadingState } from '../../components/LoadingState'
import { DEFAULT_POLLING_INTERVAL_MS, useApiQuery } from '../../api/use-api-query'
import { fetchExternalServiceState } from './api'
import { ScenarioPresetBadge } from './badges'
import { SCENARIO_PRESET_DESCRIPTIONS } from './labels'
import { ExternalReadErrorState } from './ExternalReadErrorState'
import {
  EXTERNAL_AUDIT_PATH,
  EXTERNAL_EXECUTIONS_PATH,
  EXTERNAL_OPERATIONS_PATH,
  EXTERNAL_RESULTS_PATH,
  EXTERNAL_TASK_LIST_PATH,
} from './paths'
import './external-service.css'

const JOURNAL_LINKS: Array<{ to: string; label: string }> = [
  { to: EXTERNAL_TASK_LIST_PATH, label: 'Внешние задания' },
  { to: EXTERNAL_OPERATIONS_PATH, label: 'Операции' },
  { to: EXTERNAL_EXECUTIONS_PATH, label: 'Исполнения' },
  { to: EXTERNAL_RESULTS_PATH, label: 'Результаты' },
  { to: EXTERNAL_AUDIT_PATH, label: 'Аудит' },
]

/**
 * Состояние внешнего сервиса (GET /api/external-service/state): активный
 * пресет и независимые счётчики эмулятора. Данные read-only: управляющие
 * действия владельца выполняются только в независимой консоли эмулятора.
 * Недоступность эмулятора показывается явной ошибкой чтения со временем
 * последней успешной попытки, а не нулевыми счётчиками.
 */
export function ExternalServiceStateView() {
  const query = useApiQuery({
    queryFn: fetchExternalServiceState,
    pollingIntervalMs: DEFAULT_POLLING_INTERVAL_MS,
  })

  if (query.status === 'loading') {
    return <LoadingState label="Загрузка состояния внешнего сервиса…" />
  }
  if (query.status === 'error') {
    return <ExternalReadErrorState error={query.error!} onRetry={query.refetch} />
  }

  const state = query.data!
  return (
    <div className="task-card">
      <section className="task-block" aria-label="Активный пресет">
        <h2>Активный пресет</h2>
        <p className="external-state__preset">
          <ScenarioPresetBadge preset={state.activeScenario} />
          <span className="external-journal__id">{state.activeScenario}</span>
        </p>
        <p className="external-state__preset-description">
          {SCENARIO_PRESET_DESCRIPTIONS[state.activeScenario]}
        </p>
      </section>
      <section className="task-block" aria-label="Независимые счётчики">
        <h2>Независимые счётчики эмулятора</h2>
        <div className="external-state__counters">
          <div className="external-state__counter">
            <p className="external-state__counter-value">{state.tasksReceived}</p>
            <p className="external-state__counter-label">Принято заданий</p>
          </div>
          <div className="external-state__counter">
            <p className="external-state__counter-value">{state.operationsReceived}</p>
            <p className="external-state__counter-label">Получено операций</p>
          </div>
          <div className="external-state__counter">
            <p className="external-state__counter-value">{state.executionsCompleted}</p>
            <p className="external-state__counter-label">Фактически исполнено</p>
          </div>
          <div className="external-state__counter">
            <p className="external-state__counter-value">{state.resultsPendingDelivery}</p>
            <p className="external-state__counter-label">Ожидает доставки результатов</p>
          </div>
        </div>
        <p className="external-card__readonly">
          Счётчики ведёт эмулятор самостоятельно, без данных основной БД: число операций может
          превышать число исполнений, потому что повторные доставки одного задания не исполняются
          повторно.
        </p>
      </section>
      <section className="task-block" aria-label="Журналы внешнего сервиса">
        <h2>Журналы внешнего сервиса</h2>
        <ul className="external-state__nav">
          {JOURNAL_LINKS.map((link) => (
            <li key={link.to}>
              <Link to={link.to}>{link.label}</Link>
            </li>
          ))}
        </ul>
        <p className="external-card__readonly">
          Все представления только для чтения. Идентификаторы operation_id, result_id и audit_id
          совпадают с записями внутренней истории задания и позволяют сопоставить обмен.
        </p>
      </section>
    </div>
  )
}
