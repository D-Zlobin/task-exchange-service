import { useEffect } from 'react'
import { useLocation, useNavigate, useSearchParams } from 'react-router-dom'
import { LoadingState } from '../components/LoadingState'
import { InitiatorDraftForm } from '../features/initiator-draft/InitiatorDraftForm'
import { parseCorrectedCopyState } from '../features/initiator-draft/corrected-copy'
import { newDraftId } from '../features/initiator-draft/use-initiator-draft'

/**
 * Страница создания задания инициатора. `draftId` черновика хранится в query
 * (`/tasks/new?draftId=…`): у нового черновика всегда новый draftId и новый
 * ключ идемпотентности, разные вкладки не разделяют незавершённый черновик.
 * Исправленная копия передаёт исходные поля навигационным state — ключ
 * исходного черновика никогда не переиспользуется.
 */
export function InitiatorTaskNewPage() {
  const [searchParams, setSearchParams] = useSearchParams()
  const location = useLocation()
  const navigate = useNavigate()
  const draftId = searchParams.get('draftId')

  useEffect(() => {
    if (!draftId) {
      setSearchParams({ draftId: newDraftId() }, { replace: true })
    }
  }, [draftId, setSearchParams])

  if (!draftId) {
    return (
      <main className="initiator-draft-page">
        <h1>Новое задание</h1>
        <LoadingState label="Подготовка черновика…" />
      </main>
    )
  }

  return (
    <main className="initiator-draft-page">
      <h1>Новое задание</h1>
      <InitiatorDraftForm
        key={draftId}
        draftId={draftId}
        initialCorrectedCopy={parseCorrectedCopyState(location.state)}
        onCreateAnother={(nextDraftId) =>
          navigate(`/tasks/new?draftId=${encodeURIComponent(nextDraftId)}`, { replace: true })
        }
        onDraftDeleted={() => navigate('/tasks', { replace: true })}
      />
    </main>
  )
}
