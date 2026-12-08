import { PlaceholderPage } from './PlaceholderPage'
import { useAuth } from '../features/auth/AuthProvider'
import { InitiatorTaskList } from '../features/initiator-tasks/InitiatorTaskList'

/**
 * /tasks для инициатора — реальный реестр собственных заданий. Оператор и
 * руководитель пока видят честную заглушку: их реестры появятся позже, чужие
 * данные инициатора и ошибки 403 здесь не показываются и не запрашиваются.
 */
export function InitiatorTasksPage() {
  const auth = useAuth()

  if (auth.user?.role !== 'INITIATOR') {
    return (
      <PlaceholderPage
        title="Реестр заданий"
        description="Реестр оператора с очередью проблем и общий реестр руководителя появятся позже (GET /api/operator/tasks, GET /api/tasks?scope=all). Экран инициатора чужим ролям недоступен и не показывается."
      />
    )
  }

  return (
    <main>
      <InitiatorTaskList />
    </main>
  )
}
