import { Navigate, Outlet, useLocation } from 'react-router-dom'
import { ErrorState } from '../../components/ErrorState'
import { LoadingState } from '../../components/LoadingState'
import { useAuth } from './AuthProvider'

/**
 * Допуск только вошедшим пользователям. Анонимный посетитель перенаправляется
 * на страницу входа с адресом возврата; ошибка загрузки /api/me показывается
 * явно с возможностью повтора. Скрытие маршрутов не заменяет серверную
 * авторизацию.
 */
export function RequireAuth() {
  const auth = useAuth()
  const location = useLocation()

  if (auth.status === 'loading') {
    return <LoadingState label="Проверка сессии…" />
  }
  if (auth.status === 'error') {
    return (
      <ErrorState
        error={auth.error!}
        onRetry={auth.reload}
        retryLabel="Повторить проверку"
      />
    )
  }
  if (!auth.user) {
    return <Navigate to="/login" replace state={{ from: location.pathname + location.search }} />
  }
  return <Outlet />
}
