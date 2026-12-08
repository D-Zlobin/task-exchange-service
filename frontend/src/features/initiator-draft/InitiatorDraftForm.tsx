import { Link } from 'react-router-dom'
import { ErrorState } from '../../components/ErrorState'
import { LoadingState } from '../../components/LoadingState'
import { useInitiatorDraft, type CorrectedCopyInitial } from './use-initiator-draft'
import './initiator-draft.css'

export interface InitiatorDraftFormProps {
  draftId: string
  /** Исходные поля исправленной копии; применяются, только если черновик ещё не сохранён. */
  initialCorrectedCopy?: CorrectedCopyInitial | null
  /** «Создать ещё»: вызывается с новым draftId, страница открывает новый черновик. */
  onCreateAnother?: (nextDraftId: string) => void
  /** Черновик удалён; страница уходит с формы (обычно в реестр). */
  onDraftDeleted?: () => void
}

/**
 * Форма создания задания инициатора с восстанавливаемым черновиком. Ключ
 * идемпотентности живёт только в localStorage и никогда не отображается;
 * заблокированная кнопка — только UX, от дублей защищает серверный ключ.
 */
export function InitiatorDraftForm({
  draftId,
  initialCorrectedCopy,
  onCreateAnother,
  onDraftDeleted,
}: InitiatorDraftFormProps) {
  const draft = useInitiatorDraft({ draftId, initialCorrectedCopy, onDeleted: onDraftDeleted })

  if (draft.meStatus === 'loading') {
    return <LoadingState label="Проверка сессии…" />
  }
  if (draft.meStatus === 'error' && draft.meError) {
    return <ErrorState error={draft.meError} onRetry={draft.refetchMe} retryLabel="Повторить" />
  }
  if (!draft.draft) {
    return <LoadingState label="Подготовка черновика…" />
  }

  if (draft.createdTask) {
    return (
      <div className="draft-result" role="status">
        <h2>Задание создано</h2>
        <p>
          Черновик удалён, задание «{draft.createdTask.title}» сохранено на сервере
          {draft.createdTask.correctedFromTaskId ? ' как исправленная копия' : ''}.
        </p>
        <p>
          <Link to={`/tasks/${draft.createdTask.businessTaskId}`}>Перейти к заданию</Link>
        </p>
        <button
          type="button"
          className="draft-form__button"
          onClick={() => onCreateAnother?.(draft.startAnother())}
        >
          Создать ещё
        </button>
      </div>
    )
  }

  const fieldError = (field: string) =>
    draft.submitError?.fieldErrors?.find((entry) => entry.field === field)?.message

  return (
    <form
      className="draft-form"
      onSubmit={(event) => {
        event.preventDefault()
        draft.submit()
      }}
    >
      {draft.draft.correctedFromTaskId ? (
        <p className="draft-form__notice" role="note">
          Исправленная копия задания {draft.draft.correctedFromTaskId}. Проверьте и исправьте
          поля, затем создайте задание — оно получит новый идентификатор.
        </p>
      ) : null}

      <div className="draft-form__field">
        <label htmlFor={`draft-title-${draftId}`}>Название</label>
        <input
          id={`draft-title-${draftId}`}
          name="title"
          type="text"
          value={draft.draft.title}
          onChange={(event) => draft.updateDraft({ title: event.target.value })}
        />
        {fieldError('title') ? (
          <p className="draft-form__field-error" role="alert">
            {fieldError('title')}
          </p>
        ) : null}
      </div>

      <div className="draft-form__field">
        <label htmlFor={`draft-description-${draftId}`}>Описание</label>
        <textarea
          id={`draft-description-${draftId}`}
          name="description"
          rows={6}
          value={draft.draft.description}
          onChange={(event) => draft.updateDraft({ description: event.target.value })}
        />
        {fieldError('description') ? (
          <p className="draft-form__field-error" role="alert">
            {fieldError('description')}
          </p>
        ) : null}
      </div>

      {draft.submitError ? (
        <div className="draft-form__error" role="alert">
          <p>{draft.submitError.message}</p>
          {draft.submitError.kind === 'network' || draft.submitOutcome === 'ambiguous' ? (
            <p>Черновик сохранён: повторная отправка использует тот же ключ защиты от дублей.</p>
          ) : null}
        </div>
      ) : null}

      {draft.deleteWarning ? (
        <div className="draft-form__warning" role="alert">
          <p>
            Отправка ещё не подтверждена: задание могло быть создано, а ответ сервера потерян.
            Всё равно удалить черновик?
          </p>
          <button type="button" className="draft-form__danger" onClick={draft.confirmDelete}>
            Удалить, несмотря на риск
          </button>
          <button type="button" className="draft-form__button" onClick={draft.cancelDelete}>
            Отмена
          </button>
        </div>
      ) : (
        <div className="draft-form__actions">
          <button type="submit" className="draft-form__button" disabled={draft.submitting}>
            {draft.submitting ? 'Отправка…' : 'Создать задание'}
          </button>
          <button
            type="button"
            className="draft-form__danger"
            onClick={draft.requestDelete}
          >
            Удалить черновик
          </button>
        </div>
      )}
    </form>
  )
}
