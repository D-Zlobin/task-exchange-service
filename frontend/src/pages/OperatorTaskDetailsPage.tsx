import { useParams } from 'react-router-dom'
import { EmptyState } from '../components/EmptyState'
import { OperatorTaskDetails } from '../features/operator-tasks/OperatorTaskDetails'

/**
 * Техническая карточка задания оператора (GET /api/operator/tasks/{id}):
 * бизнес-поля только для чтения, состояния обмена и фактического исполнения,
 * число отправок, следующая попытка, журнал операций и хронология результатов.
 * Маршрут подключит координатор после появления реального read API (WP-03-11).
 */
export function OperatorTaskDetailsPage() {
  const { businessTaskId } = useParams<{ businessTaskId: string }>()

  if (!businessTaskId) {
    return (
      <main>
        <EmptyState
          title="Карточка задания"
          description="В адресе отсутствует идентификатор задания. Откройте задание из реестра."
        />
      </main>
    )
  }

  return (
    <main>
      <OperatorTaskDetails businessTaskId={businessTaskId} />
    </main>
  )
}
