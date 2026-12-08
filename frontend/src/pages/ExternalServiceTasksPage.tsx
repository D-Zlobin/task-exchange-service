import { ExternalTaskList } from '../features/external-service/ExternalTaskList'

/**
 * Реестр внешних заданий (/external-service/tasks, GET
 * /api/external-service/tasks) с поиском по businessTaskId, фильтром по
 * внешнему состоянию, сортировкой и пагинацией. Только чтение; маршрут
 * доступен ролям OPERATOR и MANAGER.
 */
export function ExternalServiceTasksPage() {
  return (
    <main>
      <ExternalTaskList />
    </main>
  )
}
