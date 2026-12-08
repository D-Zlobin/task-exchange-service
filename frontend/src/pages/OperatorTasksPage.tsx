import { OperatorTaskList } from '../features/operator-tasks/OperatorTaskList'

/**
 * Общий технический реестр оператора (GET /api/operator/tasks) с фильтрами
 * по состоянию обмена, фактическому результату, классу ошибки, инициатору и
 * времени. Маршрут /operator/tasks подключён в App.tsx (WP-03-12) и доступен
 * только роли OPERATOR.
 */
export function OperatorTasksPage() {
  return (
    <main>
      <OperatorTaskList title="Технический реестр заданий" />
    </main>
  )
}
