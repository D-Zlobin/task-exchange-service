import { Navigate } from 'react-router-dom'
import { useAuth } from '../features/auth/AuthProvider'
import { ReconciliationView } from '../features/reconciliation/ReconciliationView'
import { ErrorState } from '../components/ErrorState'
import { LoadingState } from '../components/LoadingState'

/**
 * Экран сверки (/reconciliation): последний запуск с курсором, числом
 * прочитанных результатов и расхождениями, история запусков с пагинацией.
 * Ручной запуск (POST /api/operator/reconciliation/run) видит только
 * оператор; руководитель читает историю без изменяющих действий — скрытие
 * кнопки не заменяет серверную матрицу ролей. Экран рендерится после
 * подтверждения сессии, чтобы действие не мелькало и не пропадало. Маршрут
 * подключает координатор в App.tsx; сверка не связана с release результатов
 * владельца.
 */
export function ReconciliationPage() {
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

  return (
    <main>
      <ReconciliationView canRunManually={auth.user.role === 'OPERATOR'} />
    </main>
  )
}