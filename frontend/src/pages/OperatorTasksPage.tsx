import { OperatorTaskList } from '../features/operator-tasks/OperatorTaskList'

/**
 * Общий технический реестр оператора (GET /api/operator/tasks) с фильтрами
 * по состоянию обмена, фактическому результату, классу ошибки, инициатору и
 * времени. Маршрут подключит координатор после появления реального read API
 * (WP-03-11), поэтому страница пока не зарегистрирована в App.tsx.
 */
export function OperatorTasksPage() {
  return (
    <main>
      <OperatorTaskList title="Технический реестр заданий" />
    </main>
  )
}
