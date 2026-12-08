import { Link } from 'react-router-dom'

/** Честный экран запрета: без имитации данных и с путём в разрешённые разделы. */
export function AccessDeniedPage() {
  return (
    <main className="state state--error access-denied" role="alert">
      <p className="state__title">Доступ к этому разделу запрещён</p>
      <p className="state__description">
        Вашей роли не назначен этот раздел. Разрешения проверяются на сервере;
        выберите один из пунктов навигации.
      </p>
      <Link className="access-denied__link" to="/tasks">
        Перейти в реестр заданий
      </Link>
    </main>
  )
}
