import { OperatorTaskList } from '../features/operator-tasks/OperatorTaskList'

/**
 * Очередь проблем оператора: задания в состоянии «Требует действия» с
 * различимыми признаками временной и постоянной ошибки (GET
 * /api/operator/tasks?exchangeState=ACTION_REQUIRED). Маршрут
 * /operator/tasks/problem-queue подключён в App.tsx (WP-03-12) и доступен
 * только роли OPERATOR.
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
