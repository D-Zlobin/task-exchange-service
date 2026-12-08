/**
 * Локальное хранилище черновика формы создания задания. Ключ привязан к логину
 * инициатора и draftId: черновики разных пользователей и разные черновики
 * (вкладки) не пересекаются. Ключ идемпотентности хранится здесь же и нигде в
 * UI не показывается. Удаляется всегда только конкретная запись текущего
 * черновика — чужие записи не трогаем.
 */

export interface StoredDraft {
  title: string
  description: string
  idempotencyKey: string
  correctedFromTaskId: string | null
  updatedAt: string
}

const STORAGE_PREFIX = 'secreate.initiator-draft.v1'

export function draftStorageKey(login: string, draftId: string): string {
  return `${STORAGE_PREFIX}.${login}.${draftId}`
}

function isValidDraft(value: unknown): value is StoredDraft {
  if (typeof value !== 'object' || value === null) {
    return false
  }
  const draft = value as Record<string, unknown>
  return (
    typeof draft.title === 'string' &&
    typeof draft.description === 'string' &&
    typeof draft.idempotencyKey === 'string' &&
    draft.idempotencyKey.length > 0 &&
    (typeof draft.correctedFromTaskId === 'string' || draft.correctedFromTaskId === null)
  )
}

export function loadDraft(login: string, draftId: string): StoredDraft | null {
  const raw = localStorage.getItem(draftStorageKey(login, draftId))
  if (raw === null) {
    return null
  }
  try {
    const parsed: unknown = JSON.parse(raw)
    if (!isValidDraft(parsed)) {
      return null
    }
    return { ...parsed, updatedAt: typeof parsed.updatedAt === 'string' ? parsed.updatedAt : '' }
  } catch {
    return null
  }
}

export function saveDraft(login: string, draftId: string, draft: StoredDraft): void {
  localStorage.setItem(draftStorageKey(login, draftId), JSON.stringify(draft))
}

/** Удаляет только запись этого черновика; записи других черновиков и логинов сохраняются. */
export function deleteDraft(login: string, draftId: string): void {
  localStorage.removeItem(draftStorageKey(login, draftId))
}
