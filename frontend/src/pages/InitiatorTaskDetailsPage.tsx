import { useParams } from 'react-router-dom'
import { PlaceholderPage } from './PlaceholderPage'
import { useAuth } from '../features/auth/AuthProvider'
import { InitiatorTaskDetails } from '../features/initiator-tasks/InitiatorTaskDetails'

/**
 * /tasks/:businessTaskId для инициатора — карточка собственного задания с
 * историей. Оператор и руководитель пока получают честную заглушку без
 * запроса карточки: их представления появятся позже, данные инициатора
 * не раскрываются.
 */
export function InitiatorTaskDetailsPage() {
  const { businessTaskId } = useParams<{ businessTaskId: string }>()
  const auth = useAuth()

  if (auth.user?.role !== 'INITIATOR') {
    return (
      <PlaceholderPage
        title="Карточка задания"
        description="Техническая карточка задания оператора (GET /api/operator/tasks/{id}) и общая карточка руководителя появятся позже. Карточка инициатора чужим ролям не показывается."
      />
    )
  }

  if (!businessTaskId) {
    return (
      <PlaceholderPage
        title="Карточка задания"
        description="В адресе отсутствует идентификатор задания. Откройте задание из реестра."
      />
    )
  }

  return (
    <main>
      <InitiatorTaskDetails businessTaskId={businessTaskId} />
    </main>
  )
}
