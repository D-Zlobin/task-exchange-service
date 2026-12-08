import { managementApi, type EmulatorStateView } from '../api/client'
import { ErrorBlock, LoadingBlock } from '../components/QueryStateView'
import { Badge } from '../features/owner-registry/Badge'
import { useManagementQuery } from '../hooks/useManagementQuery'

function StatCard({ label, value }: { label: string; value: string | number }) {
  return (
    <div className="stat-card">
      <div className="stat-card__label">{label}</div>
      <div className="stat-card__value">{value}</div>
    </div>
  )
}

export function SummaryCards({ state }: { state: EmulatorStateView }) {
  return (
    <div className="stat-grid">
      <StatCard label="Принято заданий (уникальных businessTaskId)" value={state.tasksReceived} />
      <StatCard label="Получено входящих операций (включая повторы)" value={state.operationsReceived} />
      <StatCard label="Фактически исполнено бизнес-заданий" value={state.executionsCompleted} />
      <StatCard label="Результатов ожидает доставки" value={state.resultsPendingDelivery} />
      <div className="stat-card">
        <div className="stat-card__label">Активный пресет</div>
        <div className="stat-card__value stat-card__value--preset">
          <Badge tone="info">{state.activeScenario}</Badge>
        </div>
      </div>
    </div>
  )
}

/**
 * Сводная панель: только чтение GET /management/api/state. Счётчики —
 * независимые факты эмулятора; управление пресетом на этом экране
 * отсутствует, значение показано как есть.
 */
export default function SummaryPage() {
  const { state, reload } = useManagementQuery(() => managementApi.getState(), [])

  if (state.status === 'loading') {
    return (
      <section>
        <h1>Сводная панель эмулятора</h1>
        <LoadingBlock label="Загрузка сводки эмулятора…" />
      </section>
    )
  }
  if (state.status === 'error') {
    return (
      <section>
        <h1>Сводная панель эмулятора</h1>
        <ErrorBlock error={state.error} onRetry={reload} />
      </section>
    )
  }

  return (
    <section>
      <h1>Сводная панель эмулятора</h1>
      <p className="page-note">
        Независимые счётчики эмулятора (не основной БД): задания учитываются по уникальным
        businessTaskId, операции — по каждой доставке с новым operationId, исполнение одного
        businessTaskId — не более одного раза.
      </p>
      <SummaryCards state={state.data} />
    </section>
  )
}
