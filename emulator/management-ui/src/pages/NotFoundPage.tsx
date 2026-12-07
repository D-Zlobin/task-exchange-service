import { Link } from 'react-router-dom'

export default function NotFoundPage() {
  return (
    <section>
      <h1>Страница не найдена</h1>
      <p className="page-note">
        Маршрут не существует в консоли владельца. <Link to="/">Перейти к сводной панели</Link>
      </p>
    </section>
  )
}
