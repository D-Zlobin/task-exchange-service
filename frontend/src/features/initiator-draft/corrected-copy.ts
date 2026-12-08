import type { CorrectedCopyInitial } from './use-initiator-draft'

/**
 * Навигационный state исправленной копии (маршрут `/tasks/new` со state).
 * Страница создания открывает по нему новый черновик: draftId и ключ
 * идемпотентности всегда новые, исходные поля только заполняют форму.
 */

export function buildCorrectedCopyState(
  correctedFromTaskId: string,
  title: string,
  description: string,
): CorrectedCopyInitial {
  return { correctedFromTaskId, title, description }
}

export function parseCorrectedCopyState(value: unknown): CorrectedCopyInitial | null {
  if (typeof value !== 'object' || value === null) {
    return null
  }
  const state = value as Record<string, unknown>
  if (
    typeof state.correctedFromTaskId === 'string' &&
    state.correctedFromTaskId.length > 0 &&
    typeof state.title === 'string' &&
    typeof state.description === 'string'
  ) {
    return {
      correctedFromTaskId: state.correctedFromTaskId,
      title: state.title,
      description: state.description,
    }
  }
  return null
}
