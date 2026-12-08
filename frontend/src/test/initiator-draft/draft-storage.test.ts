import { beforeEach, describe, expect, it, vi } from 'vitest'
import {
  deleteDraft,
  draftStorageKey,
  loadDraft,
  saveDraft,
  type StoredDraft,
} from '../../features/initiator-draft/draft-storage'

function draft(overrides: Partial<StoredDraft> = {}): StoredDraft {
  return {
    title: 'Название',
    description: 'Описание',
    idempotencyKey: 'key-1',
    correctedFromTaskId: null,
    updatedAt: '2026-12-08T10:00:00Z',
    ...overrides,
  }
}

describe('initiator-draft: хранилище черновиков', () => {
  beforeEach(() => {
    localStorage.clear()
    vi.unstubAllGlobals()
  })

  it('ключ хранения привязан к логину и draftId', () => {
    expect(draftStorageKey('initiator', 'draft-1')).toBe('secreate.initiator-draft.v1.initiator.draft-1')
    expect(draftStorageKey('operator', 'draft-1')).not.toBe(draftStorageKey('initiator', 'draft-1'))
    expect(draftStorageKey('initiator', 'draft-1')).not.toBe(draftStorageKey('initiator', 'draft-2'))
  })

  it('сохраняет и восстанавливает поля и ключ черновика', () => {
    saveDraft('initiator', 'draft-1', draft({ title: 'Заголовок', idempotencyKey: 'k-42' }))

    expect(loadDraft('initiator', 'draft-1')).toEqual(
      draft({ title: 'Заголовок', idempotencyKey: 'k-42' }),
    )
  })

  it('черновики разных логинов и разные черновики не пересекаются', () => {
    saveDraft('initiator', 'draft-1', draft({ title: 'Инициатор 1' }))
    saveDraft('initiator', 'draft-2', draft({ title: 'Инициатор 2' }))
    saveDraft('operator', 'draft-1', draft({ title: 'Оператор' }))

    expect(loadDraft('initiator', 'draft-1')?.title).toBe('Инициатор 1')
    expect(loadDraft('initiator', 'draft-2')?.title).toBe('Инициатор 2')
    expect(loadDraft('operator', 'draft-1')?.title).toBe('Оператор')
  })

  it('удаление затрагивает только указанный черновик', () => {
    saveDraft('initiator', 'draft-1', draft())
    saveDraft('initiator', 'draft-2', draft())
    saveDraft('operator', 'draft-1', draft())

    deleteDraft('initiator', 'draft-1')

    expect(loadDraft('initiator', 'draft-1')).toBeNull()
    expect(loadDraft('initiator', 'draft-2')).not.toBeNull()
    expect(loadDraft('operator', 'draft-1')).not.toBeNull()
  })

  it('отсутствующий или повреждённый черновик читается как null', () => {
    expect(loadDraft('initiator', 'missing')).toBeNull()

    localStorage.setItem(draftStorageKey('initiator', 'broken'), '{не json')
    expect(loadDraft('initiator', 'broken')).toBeNull()

    localStorage.setItem(draftStorageKey('initiator', 'invalid'), JSON.stringify({ title: 42 }))
    expect(loadDraft('initiator', 'invalid')).toBeNull()
  })
})
