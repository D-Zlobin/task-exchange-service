/** Безопасный показ payload: JSON отображается как текст без HTML-интерпретации. */
export function formatPayload(payload: Record<string, unknown>): string {
  try {
    return JSON.stringify(payload, null, 2)
  } catch {
    return String(payload)
  }
}
