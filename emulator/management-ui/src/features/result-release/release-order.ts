export const RESULT_SORT_FIELDS = ['sequence', 'occurredAt', 'resultId'] as const

/** Добавляет resultId в конец очереди доставки (в том числе повтор — для демонстрации дубля). */
export function appendResultId(order: readonly string[], resultId: string): string[] {
  return [...order, resultId]
}

/** Убирает все вхождения resultId из очереди (снятие отметки с результата). */
export function removeResultId(order: readonly string[], resultId: string): string[] {
  return order.filter((id) => id !== resultId)
}

/** Убирает один элемент очереди по позиции. */
export function removeOrderEntry(order: readonly string[], index: number): string[] {
  return order.filter((_, position) => position !== index)
}

/** Перемещает элемент очереди на одну позицию вверх или вниз; границы не меняются. */
export function moveOrderEntry(order: readonly string[], index: number, offset: -1 | 1): string[] {
  const target = index + offset
  if (index < 0 || index >= order.length || target < 0 || target >= order.length) {
    return [...order]
  }
  const next = [...order]
  const [entry] = next.splice(index, 1)
  next.splice(target, 0, entry)
  return next
}

/** Две очереди считаются одной командой, только если совпадают полностью и по порядку. */
export function sameOrder(a: readonly string[], b: readonly string[]): boolean {
  return a.length === b.length && a.every((value, index) => value === b[index])
}

export function countOccurrences(order: readonly string[], resultId: string): number {
  return order.reduce((count, id) => (id === resultId ? count + 1 : count), 0)
}
