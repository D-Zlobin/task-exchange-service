import './placeholder-page.css'

/**
 * Заглушка маршрута: явно сообщает, что функциональность появится позже,
 * и не имитирует авторизацию или данные.
 */
export function PlaceholderPage({
  title,
  description,
}: {
  title: string
  description: string
}) {
  return (
    <main className="placeholder-page">
      <p className="placeholder-page__badge">Placeholder / Заглушка</p>
      <h1>{title}</h1>
      <p>{description}</p>
      <p className="placeholder-page__note">
        Это заглушка маршрута: функциональность появится на следующих этапах
        разработки. Авторизация и данные не подключены и не имитируются.
      </p>
    </main>
  )
}
