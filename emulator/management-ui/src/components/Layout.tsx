import { Link, Navigate, NavLink, Outlet } from 'react-router-dom'
import { ErrorBlock, LoadingBlock } from './QueryStateView'
import { useOwnerAuth } from '../features/auth/OwnerAuthContext'

const NAV_ITEMS: { to: string; label: string; end?: boolean }[] = [
  { to: '/', label: 'Сводка', end: true },
  { to: '/tasks', label: 'Внешние задания' },
  { to: '/operations', label: 'Операции' },
  { to: '/executions', label: 'Исполнения' },
  { to: '/results', label: 'Результаты' },
  { to: '/audit', label: 'Аудит' },
]

/**
 * Общая защищённая оболочка консоли: все маршруты владельца доступны только с
 * действительной серверной сессией. Анонимный посетитель перенаправляется на
 * публичную страницу входа, сбой начального чтения показывается с повтором.
 */
export function AppLayout() {
  const auth = useOwnerAuth()

  if (auth.state.status !== 'authenticated') {
    return (
      <div className="app-shell">
        <main className="app-main">
          {auth.state.status === 'loading' && <LoadingBlock label="Проверка сессии владельца…" />}
          {auth.state.status === 'error' && (
            <ErrorBlock error={auth.state.error} onRetry={auth.reload} />
          )}
          {auth.state.status === 'anonymous' && <Navigate to="/login" replace />}
        </main>
      </div>
    )
  }

  const { owner } = auth.state

  return (
    <div className="app-shell">
      <header className="app-header">
        <Link to="/" className="app-header__title">
          Консоль владельца эмулятора
        </Link>
        <nav>
          {NAV_ITEMS.map((item) => (
            <NavLink
              key={item.to}
              to={item.to}
              end={item.end}
              className={({ isActive }) => (isActive ? 'nav-link nav-link--active' : 'nav-link')}
            >
              {item.label}
            </NavLink>
          ))}
        </nav>
        <div className="app-header__user-area">
          <span className="app-header__user">
            Владелец: <strong>{owner.login}</strong>
          </span>
          <button type="button" className="button" onClick={() => void auth.logout()}>
            Выйти
          </button>
        </div>
      </header>
      <main className="app-main">
        <Outlet />
      </main>
    </div>
  )
}
