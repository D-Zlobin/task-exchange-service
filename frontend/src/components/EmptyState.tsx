import './states.css'

export function EmptyState({
  title = 'Пока нет данных',
  description,
}: {
  title?: string
  description?: string
}) {
  return (
    <div className="state state--empty">
      <p className="state__title">{title}</p>
      {description ? <p className="state__description">{description}</p> : null}
    </div>
  )
}
