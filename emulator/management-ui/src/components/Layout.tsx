import { Link, NavLink, Outlet } from 'react-router-dom'

const NAV_ITEMS: { to: string; label: string; end?: boolean }[] = [
  { to: '/', label: 'Сводка', end: true },
  { to: '/tasks', label: 'Внешние задания' },
  { to: '/operations', label: 'Операции' },
  { to: '/executions', label: 'Исполнения' },
  { to: '/results', label: 'Результаты' },
  { to: '/audit', label: 'Аудит' },
  { to: '/login', label: 'Вход владельца' },
]

export function AppLayout() {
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
      </header>
      <main className="app-main">
        <Outlet />
      </main>
    </div>
  )
}
