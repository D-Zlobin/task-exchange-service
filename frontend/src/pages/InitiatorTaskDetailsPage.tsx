import { useParams } from 'react-router-dom'
import { PlaceholderPage } from './PlaceholderPage'
import { useAuth } from '../features/auth/AuthProvider'
import { InitiatorTaskDetails } from '../features/initiator-tasks/InitiatorTaskDetails'
import { ManagerTaskDetails } from '../features/initiator-tasks/ManagerTaskDetails'

/**
 * /tasks/:businessTaskId: инициатор получает карточку собственного задания с
 * действием исправленной копии, руководитель — общую карточку любого задания
 * только для чтения с полной значимой историей. Оператор видит честную
 * заглушку: его техническая карточка работает по адресу
 * /operator/tasks/:businessTaskId; данные инициатора не раскрываются.
 */
export function InitiatorTaskDetailsPage() {
  const { businessTaskId } = useParams<{ businessTaskId: string }>()
  const auth = useAuth()
  const role = auth.user?.role

  if (role !== 'INITIATOR' && role !== 'MANAGER') {
    return (
      <PlaceholderPage
        title="Карточка задания"
        description="Техническая карточка задания оператора доступна по адресу /operator/tasks/{id}; руководитель открывает общую карточку на этом адресе под своей ролью. Карточка инициатора чужим ролям не показывается."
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
      {role === 'MANAGER' ? (
        <ManagerTaskDetails businessTaskId={businessTaskId} />
      ) : (
        <InitiatorTaskDetails businessTaskId={businessTaskId} />
      )}
    </main>
  )
}
