import { PlaceholderPage } from './PlaceholderPage'
import { useAuth } from '../features/auth/AuthProvider'
import { ManagerDashboard } from '../features/manager-dashboard/ManagerDashboard'

/**
 * /dashboard — сводная панель руководителя (GET /api/dashboard). Остальные
 * роли получают честную заглушку без запроса показателей; сам маршрут в
 * App.tsx подключает координатор интеграции.
 */
export function ManagerDashboardPage() {
  const auth = useAuth()

  if (auth.user?.role !== 'MANAGER') {
    return (
      <PlaceholderPage
        title="Сводная панель"
        description="Сводные показатели доступны только руководителю (GET /api/dashboard). Данные другим ролям здесь не запрашиваются."
      />
    )
  }

  return (
    <main>
      <ManagerDashboard />
    </main>
  )
}
