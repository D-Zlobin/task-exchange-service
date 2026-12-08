import { Link } from 'react-router-dom'
import { ErrorState } from '../../components/ErrorState'
import { LoadingState } from '../../components/LoadingState'
import { DEFAULT_POLLING_INTERVAL_MS, useApiQuery } from '../../api/use-api-query'
import { fetchDashboard, type Dashboard } from './api'
import './manager-dashboard.css'

interface DashboardMetric {
  key: keyof Dashboard
  label: string
  description?: string
  /**
   * Адрес общего реестра с точным фильтром показателя. null — показатель
   * объединяет несколько состояний и точного фильтра реестра не имеет,
   * поэтому ссылка не подменяет его приблизительной выборкой.
   */
  to: string | null
}

/** Подписи показателей повторяют описания Dashboard из OpenAPI-контракта. */
const DASHBOARD_METRICS: readonly DashboardMetric[] = [
  { key: 'totalTasks', label: 'Всего заданий', to: '/tasks' },
  {
    key: 'pendingTasks',
    label: 'Ожидают',
    description: 'Ожидают отправки, повтора или результата',
    to: null,
  },
  { key: 'actionRequiredTasks', label: 'Требуют действия', to: '/tasks?exchangeState=ACTION_REQUIRED' },
  {
    key: 'manuallyClosedTasks',
    label: 'Закрыты оператором',
    to: '/tasks?exchangeState=MANUALLY_CLOSED',
  },
  {
    key: 'succeededTasks',
    label: 'Фактически успешны',
    description: 'Актуальный подтверждённый успешный фактический результат',
    to: '/tasks?actualOutcome=SUCCESS',
  },
  { key: 'executionErrorTasks', label: 'Ошибка исполнения', to: '/tasks?actualOutcome=FAILURE' },
]

/** Существующие read-only разделы руководителя; новых маршрутов здесь не создаётся. */
const SECTION_LINKS: readonly { to: string; label: string; description: string }[] = [
  {
    to: '/inbound-errors',
    label: 'Входящие ошибки',
    description: 'Общий реестр ошибок входящих сообщений, только чтение',
  },
  {
    to: '/external-service',
    label: 'Внешний сервис',
    description: 'Внешнее состояние, журналы и аудит, только чтение',
  },
  {
    to: '/reports/executions',
    label: 'Отчёт фактического успеха',
    description: 'Общий отчёт с фильтрами и выгрузкой CSV',
  },
]

function MetricCard({ metric, value }: { metric: DashboardMetric; value: number }) {
  const body = (
    <>
      <span className="dashboard-metric__value">{value}</span>
      <span className="dashboard-metric__label">{metric.label}</span>
      {metric.description ? <span className="dashboard-metric__hint">{metric.description}</span> : null}
    </>
  )
  return (
    <li className="dashboard-metric">
      {metric.to ? (
        <Link className="dashboard-metric__card dashboard-metric__card--link" to={metric.to}>
          {body}
        </Link>
      ) : (
        <div className="dashboard-metric__card">{body}</div>
      )}
    </li>
  )
}

function DashboardMetrics() {
  const query = useApiQuery({
    queryFn: fetchDashboard,
    pollingIntervalMs: DEFAULT_POLLING_INTERVAL_MS,
  })

  if (query.status === 'loading') {
    return <LoadingState label="Загрузка показателей…" />
  }
  if (query.status === 'error') {
    return (
      <ErrorState error={query.error!} onRetry={query.refetch} retryLabel="Повторить загрузку" />
    )
  }

  const dashboard = query.data!
  return (
    <ul className="dashboard__metrics" aria-label="Показатели обмена">
      {DASHBOARD_METRICS.map((metric) => (
        <MetricCard key={metric.key} metric={metric} value={dashboard[metric.key]} />
      ))}
    </ul>
  )
}

/**
 * Сводная панель руководителя: шесть согласованных сервером показателей и
 * переходы в существующие read-only разделы. Изменяющих действий здесь нет;
 * показатели со ссылкой ведут в общий реестр с точным фильтром, ошибка
 * чтения показывается явно и не подменяется нулевыми значениями.
 */
export function ManagerDashboard() {
  return (
    <section className="dashboard" aria-label="Сводная панель руководителя">
      <div className="dashboard__header">
        <h1>Сводная панель</h1>
        <p className="dashboard__meta">Общий обзор обмена, только чтение.</p>
      </div>
      <DashboardMetrics />
      <nav className="dashboard__sections" aria-label="Разделы наблюдения">
        {SECTION_LINKS.map((section) => (
          <Link key={section.to} className="dashboard__section" to={section.to}>
            <span className="dashboard__section-label">{section.label}</span>
            <span className="dashboard__section-description">{section.description}</span>
          </Link>
        ))}
      </nav>
    </section>
  )
}
