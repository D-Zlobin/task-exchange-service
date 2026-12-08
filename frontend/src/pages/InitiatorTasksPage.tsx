import { PlaceholderPage } from './PlaceholderPage'
import { useAuth } from '../features/auth/AuthProvider'
import { InitiatorTaskList } from '../features/initiator-tasks/InitiatorTaskList'

/**
 * /tasks для инициатора — реальный реестр собственных заданий. Оператор и
 * руководитель видят честную заглушку: технический реестр оператора с очередью
 * проблем работает по адресу /operator/tasks, общий реестр руководителя
 * появится позже; чужие данные инициатора здесь не запрашиваются.
 */
export function InitiatorTasksPage() {
  const auth = useAuth()

  if (auth.user?.role !== 'INITIATOR') {
    return (
      <PlaceholderPage
        title="Реестр заданий"
        description="Технический реестр оператора с очередью проблем доступен по адресу /operator/tasks; общий реестр руководителя появится позже (GET /api/tasks?scope=all). Экран инициатора чужим ролям недоступен и не показывается."
      />
    )
  }

  return (
    <main>
      <InitiatorTaskList />
    </main>
  )
}
