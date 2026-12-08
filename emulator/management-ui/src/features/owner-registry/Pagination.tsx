export function Pagination({
  page,
  size,
  totalElements,
  totalPages,
  onPageChange,
}: {
  page: number
  size: number
  totalElements: number
  totalPages: number
  onPageChange: (page: number) => void
}) {
  const from = totalElements === 0 ? 0 : page * size + 1
  const to = Math.min((page + 1) * size, totalElements)
  return (
    <div className="pagination">
      <button
        type="button"
        className="button"
        disabled={page <= 0}
        onClick={() => onPageChange(page - 1)}
      >
        Назад
      </button>
      <span className="pagination__status">
        Страница {page + 1} из {totalPages} · записи {from}–{to} из {totalElements}
      </span>
      <button
        type="button"
        className="button"
        disabled={page + 1 >= totalPages}
        onClick={() => onPageChange(page + 1)}
      >
        Вперёд
      </button>
    </div>
  )
}
