import { Navigate, useLocation } from 'react-router-dom'
import type { ReactNode } from 'react'
import { useAuth } from './AuthProvider'
import { AccessDeniedPage } from './AccessDeniedPage'
import { LoadingState } from '../../components/LoadingState'
import { ErrorState } from '../../components/ErrorState'

/**
 * Допуск маршрута только перечисленным ролям. Используется внутри RequireAuth:
 * сессия уже проверена, здесь решается только вопрос роли. Прямой переход по
 * адресу чужой роли показывает экран запрета.
 */
export function RequireRole({ roles, children }: { roles: readonly string[]; children: ReactNode }) {
  const auth = useAuth()
  const location = useLocation()

  if (auth.status === 'loading') {
    return <LoadingState label="Проверка сессии…" />
  }
  if (auth.status === 'error') {
    return <ErrorState error={auth.error!} onRetry={auth.reload} retryLabel="Повторить проверку" />
  }
  if (!auth.user) {
    return <Navigate to="/login" replace state={{ from: location.pathname + location.search }} />
  }
  if (!roles.includes(auth.user.role)) {
    return <AccessDeniedPage />
  }
  return <>{children}</>
}
