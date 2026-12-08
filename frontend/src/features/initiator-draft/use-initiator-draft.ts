import { useCallback, useEffect, useRef, useState } from 'react'
import { toApiError, type ApiError } from '../../api/client'
import { useApiQuery } from '../../api/use-api-query'
import { createTask, fetchMe, type CreatedTask } from './api'
import { deleteDraft, loadDraft, saveDraft, type StoredDraft } from './draft-storage'

/** Исходные поля исправленной копии: передаются навигационным state или props. */
export interface CorrectedCopyInitial {
  correctedFromTaskId: string
  title: string
  description: string
}

export function newDraftId(): string {
  return crypto.randomUUID()
}

export function newIdempotencyKey(): string {
  return crypto.randomUUID()
}

/**
 * Исход черновика после попытки отправки: 'none' — попытки не было или ответ
 * однозначен (400/409), 'pending' — запрос в полёте, 'confirmed' — получено
 * подтверждённое 200/201, 'ambiguous' — исход неизвестен (сеть или 5xx):
 * сервер мог создать задание, поэтому удаление черновика требует предупреждения.
 */
export type SubmitOutcome = 'none' | 'pending' | 'confirmed' | 'ambiguous'

export interface UseInitiatorDraftOptions {
  draftId: string
  initialCorrectedCopy?: CorrectedCopyInitial | null
  onDeleted?: () => void
}

export interface InitiatorDraftState {
  meStatus: 'loading' | 'success' | 'error'
  meError: ApiError | null
  refetchMe: () => void
  login: string | null
  draft: StoredDraft | null
  updateDraft: (patch: Partial<Pick<StoredDraft, 'title' | 'description'>>) => void
  submitting: boolean
  submitError: ApiError | null
  submitOutcome: SubmitOutcome
  createdTask: CreatedTask | null
  submit: () => void
  deleteWarning: boolean
  requestDelete: () => void
  cancelDelete: () => void
  confirmDelete: () => void
  /** Создаёт новый draftId для «Создать ещё»: новый черновик получит новый ключ. */
  startAnother: () => string
}

export function useInitiatorDraft(options: UseInitiatorDraftOptions): InitiatorDraftState {
  const { draftId, initialCorrectedCopy, onDeleted } = options
  const meQuery = useApiQuery({ queryFn: fetchMe })
  const login = meQuery.data?.login ?? null

  const [draft, setDraft] = useState<StoredDraft | null>(null)
  const [submitting, setSubmitting] = useState(false)
  const [submitError, setSubmitError] = useState<ApiError | null>(null)
  const [submitOutcome, setSubmitOutcome] = useState<SubmitOutcome>('none')
  const [createdTask, setCreatedTask] = useState<CreatedTask | null>(null)
  const [deleteWarning, setDeleteWarning] = useState(false)

  const draftRef = useRef(draft)
  draftRef.current = draft
  const loginRef = useRef(login)
  loginRef.current = login
  const initialCorrectedCopyRef = useRef(initialCorrectedCopy)
  initialCorrectedCopyRef.current = initialCorrectedCopy
  const onDeletedRef = useRef(onDeleted)
  onDeletedRef.current = onDeleted

  // Инициализация хранилища после известного логина: восстановление сохранённого
  // черновика имеет приоритет; исходные поля копии применяются только к новому черновику.
  useEffect(() => {
    if (!login) {
      return
    }
    const stored = loadDraft(login, draftId)
    if (stored) {
      setDraft(stored)
      return
    }
    const initial = initialCorrectedCopyRef.current
    const created: StoredDraft = {
      title: initial?.title ?? '',
      description: initial?.description ?? '',
      idempotencyKey: newIdempotencyKey(),
      correctedFromTaskId: initial?.correctedFromTaskId ?? null,
      updatedAt: new Date().toISOString(),
    }
    saveDraft(login, draftId, created)
    setDraft(created)
  }, [login, draftId])

  const updateDraft = useCallback(
    (patch: Partial<Pick<StoredDraft, 'title' | 'description'>>) => {
      const current = draftRef.current
      const currentLogin = loginRef.current
      if (!current || !currentLogin) {
        return
      }
      const next: StoredDraft = { ...current, ...patch, updatedAt: new Date().toISOString() }
      saveDraft(currentLogin, draftId, next)
      setDraft(next)
    },
    [draftId],
  )

  const submit = useCallback(() => {
    const current = draftRef.current
    const currentLogin = loginRef.current
    if (!current || !currentLogin) {
      return
    }
    setSubmitting(true)
    setSubmitError(null)
    setSubmitOutcome('pending')
    createTask(current.idempotencyKey, {
      title: current.title,
      description: current.description,
      draftId,
      correctedFromTaskId: current.correctedFromTaskId ?? undefined,
    }).then(
      (task) => {
        // Подтверждённый успех: задание создано (или найдено по тому же ключу),
        // локальный черновик больше не нужен и удаляется.
        deleteDraft(currentLogin, draftId)
        setCreatedTask(task)
        setSubmitOutcome('confirmed')
        setSubmitting(false)
      },
      (raw: unknown) => {
        const error = toApiError(raw)
        // Поля и ключ остаются в хранилище для исправления и повторной отправки.
        setSubmitError(error)
        setSubmitOutcome(error.kind === 'network' || (error.status !== null && error.status >= 500) ? 'ambiguous' : 'none')
        setSubmitting(false)
      },
    )
  }, [draftId])

  const doDelete = useCallback(() => {
    const currentLogin = loginRef.current
    if (currentLogin) {
      deleteDraft(currentLogin, draftId)
    }
    onDeletedRef.current?.()
  }, [draftId])

  const requestDelete = useCallback(() => {
    if (submitOutcome === 'pending' || submitOutcome === 'ambiguous') {
      setDeleteWarning(true)
      return
    }
    doDelete()
  }, [submitOutcome, doDelete])

  const cancelDelete = useCallback(() => setDeleteWarning(false), [])
  const confirmDelete = useCallback(() => {
    setDeleteWarning(false)
    doDelete()
  }, [doDelete])

  const startAnother = useCallback(() => newDraftId(), [])

  return {
    meStatus: meQuery.status,
    meError: meQuery.error,
    refetchMe: meQuery.refetch,
    login,
    draft,
    updateDraft,
    submitting,
    submitError,
    submitOutcome,
    createdTask,
    submit,
    deleteWarning,
    requestDelete,
    cancelDelete,
    confirmDelete,
    startAnother,
  }
}
