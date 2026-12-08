import { PlaceholderPage } from './PlaceholderPage'
import { useAuth } from '../features/auth/AuthProvider'
import { InitiatorTaskList } from '../features/initiator-tasks/InitiatorTaskList'
import { ManagerTaskList } from '../features/initiator-tasks/ManagerTaskList'

/**
 * /tasks: инициатор получает реальный реестр собственных заданий, руководитель —
 * общий реестр только для чтения (GET /api/tasks?scope=all). Оператор видит
 * честную заглушку: его технический реестр с очередью проблем работает по
 * адресу /operator/tasks; чужие данные инициатора здесь не запрашиваются.
 */
export function InitiatorTasksPage() {
  const auth = useAuth()

  if (auth.user?.role === 'MANAGER') {
    return (
      <main>
        <ManagerTaskList />
      </main>
    )
  }

  if (auth.user?.role !== 'INITIATOR') {
    return (
      <PlaceholderPage
        title="Реестр заданий"
        description="Технический реестр оператора с очередью проблем доступен по адресу /operator/tasks; руководитель видит на этом адресе общий реестр под своей ролью. Экран инициатора чужим ролям недоступен и не показывается."
      />
    )
  }

  return (
    <main>
      <InitiatorTaskList />
    </main>
  )
}
