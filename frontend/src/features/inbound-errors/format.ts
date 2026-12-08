/** Безопасный показ очищенного payload: JSON отображается как текст без HTML-интерпретации. */
export function formatSanitizedPayload(payload: Record<string, unknown>): string {
  try {
    return JSON.stringify(payload, null, 2)
  } catch {
    return String(payload)
  }
}
