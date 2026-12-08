import { OperatorTaskList } from '../features/operator-tasks/OperatorTaskList'

/**
 * Очередь проблем оператора: задания в состоянии «Требует действия» с
 * различимыми признаками временной и постоянной ошибки (GET
 * /api/operator/tasks?exchangeState=ACTION_REQUIRED). Маршрут подключит
 * координатор после появления реального read API (WP-03-11).
 */
export function OperatorProblemQueuePage() {
  return (
    <main>
      <OperatorTaskList
        title="Очередь проблем"
        description="Задания, требующие действия оператора; класс последней ошибки показывает, временная она или постоянная."
        presetExchangeState="ACTION_REQUIRED"
      />
    </main>
  )
}
