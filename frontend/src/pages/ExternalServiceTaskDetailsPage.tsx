import { useParams } from 'react-router-dom'
import { useAuth } from '../features/auth/AuthProvider'
import { ExternalTaskDetails } from '../features/external-service/ExternalTaskDetails'
import { internalTaskPathForRole } from '../features/external-service/paths'
import { PlaceholderPage } from './PlaceholderPage'

/**
 * Внешняя карточка задания (/external-service/tasks/:businessTaskId, GET
 * /api/external-service/tasks/{businessTaskId}). Ссылка на внутреннюю
 * карточку того же задания зависит от роли: оператор открывает техническую
 * карточку, руководитель — общую read-only; остальным ролям раздел
 * недоступен, поэтому ссылка не строится.
 */
export function ExternalServiceTaskDetailsPage() {
  const { businessTaskId } = useParams<{ businessTaskId: string }>()
  const auth = useAuth()

  if (!businessTaskId) {
    return (
      <PlaceholderPage
        title="Внешняя карточка задания"
        description="В адресе отсутствует идентификатор задания. Откройте задание из реестра внешних заданий."
      />
    )
  }

  return (
    <main>
      <ExternalTaskDetails
        businessTaskId={businessTaskId}
        internalTaskPath={auth.user ? internalTaskPathForRole(auth.user.role, businessTaskId) : null}
      />
    </main>
  )
}
