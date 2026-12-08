import { Navigate } from 'react-router-dom'
import { useAuth } from '../features/auth/AuthProvider'
import { ExecutionReport } from '../features/reports/ExecutionReport'
import { ErrorState } from '../components/ErrorState'
import { LoadingState } from '../components/LoadingState'

/**
 * Отчёт фактического успеха (/reports/executions). Инициатор всегда получает
 * собственный отчёт (scope=mine) без фильтра по инициатору и без операторской
 * сверки; оператор и руководитель — общий отчёт (scope=all) с фильтрами
 * периода и инициатора. Область зависит от роли, поэтому отчёт рендерится
 * только после подтверждения сессии — иначе ушёл бы запрос с чужой областью.
 * Сервер принудительно применяет scope=mine для инициатора независимо от
 * параметров запроса. Маршрут подключает координатор в App.tsx.
 */
export function ExecutionReportPage() {
  const auth = useAuth()

  if (auth.status === 'loading') {
    return (
      <main>
        <LoadingState label="Проверка сессии…" />
      </main>
    )
  }
  if (auth.status === 'error') {
    return (
      <main>
        <ErrorState error={auth.error!} onRetry={auth.reload} retryLabel="Повторить проверку" />
      </main>
    )
  }
  if (!auth.user) {
    return <Navigate to="/login" replace />
  }

  const general = auth.user.role === 'OPERATOR' || auth.user.role === 'MANAGER'
  return (
    <main>
      <ExecutionReport
        scope={general ? 'all' : 'mine'}
        showInitiatorFilter={general}
        title="Отчёт фактического успеха"
        description={
          general
            ? 'Общий отчёт по всем инициаторам с фильтрами периода и инициатора.'
            : 'Отчёт по вашим заданиям с актуальным подтверждённым успешным результатом.'
        }
      />
    </main>
  )
}