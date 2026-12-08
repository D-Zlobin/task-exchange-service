/**
 * Подсветка записи журнала результатов по ссылке из внешнего аудита (WP-04-14).
 * Контракт GET /management/api/results не имеет фильтра по resultId, а endpoint
 * детальной записи не существует, поэтому сопоставление выполняется в SPA:
 * журнал читает параметр highlightResultId, последовательно перечитывает
 * страницы с действующими фильтрами и сортировкой, переключается на страницу
 * с искомым resultId и подсвечивает его строки. Подсветка — только отображение,
 * данные журнала она не изменяет.
 */
export const HIGHLIGHT_RESULT_ID_PARAM = 'highlightResultId'

export function resultHighlightPath(resultId: string): string {
  return `/results?${HIGHLIGHT_RESULT_ID_PARAM}=${encodeURIComponent(resultId)}`
}

export function readHighlightResultId(searchParams: URLSearchParams): string {
  return searchParams.get(HIGHLIGHT_RESULT_ID_PARAM)?.trim() ?? ''
}
