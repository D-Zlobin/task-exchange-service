import { useState } from 'react'
import { BrowserRouter, Navigate, NavLink, Route, Routes } from 'react-router-dom'
import { toApiError, type ApiError } from './api/client'
import { AuthProvider, useAuth } from './features/auth/AuthProvider'
import { RequireAuth } from './features/auth/RequireAuth'
import { RequireRole } from './features/auth/RequireRole'
import { navItemsForRole } from './features/auth/nav-items'
import { ROLE_LABELS } from './features/auth/role-labels'
import { ExecutionReportPage } from './pages/ExecutionReportPage'
import { ExternalServiceAuditPage } from './pages/ExternalServiceAuditPage'
import { ExternalServiceExecutionsPage } from './pages/ExternalServiceExecutionsPage'
import { ExternalServiceOperationsPage } from './pages/ExternalServiceOperationsPage'
import { ExternalServiceResultsPage } from './pages/ExternalServiceResultsPage'
import { ExternalServiceStatePage } from './pages/ExternalServiceStatePage'
import { ExternalServiceTaskDetailsPage } from './pages/ExternalServiceTaskDetailsPage'
import { ExternalServiceTasksPage } from './pages/ExternalServiceTasksPage'
import { InboundErrorDetailsPage } from './pages/InboundErrorDetailsPage'
import { InboundErrorsPage } from './pages/InboundErrorsPage'
import { InitiatorTaskDetailsPage } from './pages/InitiatorTaskDetailsPage'
import { InitiatorTaskNewPage } from './pages/InitiatorTaskNewPage'
import { InitiatorTasksPage } from './pages/InitiatorTasksPage'
import { LoginPage } from './pages/LoginPage'
import { ManagerDashboardPage } from './pages/ManagerDashboardPage'
import { OperatorProblemQueuePage } from './pages/OperatorProblemQueuePage'
import { OperatorTaskDetailsPage } from './pages/OperatorTaskDetailsPage'
import { OperatorTasksPage } from './pages/OperatorTasksPage'
import { PlaceholderPage } from './pages/PlaceholderPage'
import { ReconciliationPage } from './pages/ReconciliationPage'
import './app.css'

const EXTERNAL_SERVICE_ROOT = '/external-service'
const OPERATOR_AND_MANAGER = ['OPERATOR', 'MANAGER'] as const
const OPERATOR_ONLY = ['OPERATOR'] as const
const INITIATOR_ONLY = ['INITIATOR'] as const
const MANAGER_ONLY = ['MANAGER'] as const

/**
 * Маршруты основного SPA. Страница входа открыта всем; остальные маршруты
 * требуют серверной сессии, а операторские разделы, входящие ошибки и внешний
 * сервис — ещё и соответствующей роли. Прямой переход по чужому адресу
 * показывает экран запрета.
 */
export function AppRoutes() {
  return (
    <Routes>
      <Route path="/login" element={<LoginPage />} />
      <Route element={<RequireAuth />}>
        <Route
          path="/dashboard"
          element={
            <RequireRole roles={MANAGER_ONLY}>
              <ManagerDashboardPage />
            </RequireRole>
          }
        />
        <Route path="/tasks" element={<InitiatorTasksPage />} />
        <Route path="/tasks/:businessTaskId" element={<InitiatorTaskDetailsPage />} />
        <Route
          path="/tasks/new"
          element={
            <RequireRole roles={INITIATOR_ONLY}>
              <InitiatorTaskNewPage />
            </RequireRole>
          }
        />
        <Route
          path="/operator/tasks"
          element={
            <RequireRole roles={OPERATOR_ONLY}>
              <OperatorTasksPage />
            </RequireRole>
          }
        />
        <Route
          path="/operator/tasks/problem-queue"
          element={
            <RequireRole roles={OPERATOR_ONLY}>
              <OperatorProblemQueuePage />
            </RequireRole>
          }
        />
        <Route
          path="/operator/tasks/:businessTaskId"
          element={
            <RequireRole roles={OPERATOR_ONLY}>
              <OperatorTaskDetailsPage />
            </RequireRole>
          }
        />
        <Route
          path="/inbound-errors"
          element={
            <RequireRole roles={OPERATOR_AND_MANAGER}>
              <InboundErrorsPage />
            </RequireRole>
          }
        />
        <Route
          path="/inbound-errors/:id"
          element={
            <RequireRole roles={OPERATOR_AND_MANAGER}>
              <InboundErrorDetailsPage />
            </RequireRole>
          }
        />
        <Route
          path="/reconciliation"
          element={
            <RequireRole roles={OPERATOR_AND_MANAGER}>
              <ReconciliationPage />
            </RequireRole>
          }
        />
        <Route
          path={EXTERNAL_SERVICE_ROOT}
          element={
            <RequireRole roles={OPERATOR_AND_MANAGER}>
              <ExternalServiceStatePage />
            </RequireRole>
          }
        />
        <Route
          path={`${EXTERNAL_SERVICE_ROOT}/tasks`}
          element={
            <RequireRole roles={OPERATOR_AND_MANAGER}>
              <ExternalServiceTasksPage />
            </RequireRole>
          }
        />
        <Route
          path={`${EXTERNAL_SERVICE_ROOT}/tasks/:businessTaskId`}
          element={
            <RequireRole roles={OPERATOR_AND_MANAGER}>
              <ExternalServiceTaskDetailsPage />
            </RequireRole>
          }
        />
        <Route
          path={`${EXTERNAL_SERVICE_ROOT}/operations`}
          element={
            <RequireRole roles={OPERATOR_AND_MANAGER}>
              <ExternalServiceOperationsPage />
            </RequireRole>
          }
        />
        <Route
          path={`${EXTERNAL_SERVICE_ROOT}/executions`}
          element={
            <RequireRole roles={OPERATOR_AND_MANAGER}>
              <ExternalServiceExecutionsPage />
            </RequireRole>
          }
        />
        <Route
          path={`${EXTERNAL_SERVICE_ROOT}/results`}
          element={
            <RequireRole roles={OPERATOR_AND_MANAGER}>
              <ExternalServiceResultsPage />
            </RequireRole>
          }
        />
        <Route
          path={`${EXTERNAL_SERVICE_ROOT}/audit`}
          element={
            <RequireRole roles={OPERATOR_AND_MANAGER}>
              <ExternalServiceAuditPage />
            </RequireRole>
          }
        />
        <Route path="/reports/executions" element={<ExecutionReportPage />} />
      </Route>
      <Route path="/" element={<Navigate to="/tasks" replace />} />
      <Route
        path="*"
        element={
          <PlaceholderPage
            title="Страница не найдена"
            description="Такого адреса нет в интерфейсе. Выберите один из разделов навигации."
          />
        }
      />
    </Routes>
  )
}

function UserBlock() {
  const auth = useAuth()
  const [logoutError, setLogoutError] = useState<ApiError | null>(null)
  const [submitting, setSubmitting] = useState(false)

  if (!auth.user) {
    return null
  }

  async function handleLogout() {
    if (submitting) {
      return
    }
    setSubmitting(true)
    setLogoutError(null)
    try {
      await auth.logout()
    } catch (failure) {
      setLogoutError(toApiError(failure))
    } finally {
      setSubmitting(false)
    }
  }

  return (
    <div className="app-header__user">
      <span className="app-header__user-name">{auth.user.displayName ?? auth.user.login}</span>
      <span className="app-header__user-role">{ROLE_LABELS[auth.user.role]}</span>
      <button
        type="button"
        className="app-header__logout"
        onClick={() => void handleLogout()}
        disabled={submitting}
      >
        {submitting ? 'Выход…' : 'Выйти'}
      </button>
      {logoutError ? (
        <span className="app-header__logout-error" role="alert">
          Не удалось выйти: {logoutError.message}
        </span>
      ) : null}
    </div>
  )
}

function AppLayout({ children }: { children: React.ReactNode }) {
  const auth = useAuth()
  const items = auth.user ? navItemsForRole(auth.user.role) : []

  return (
    <div className="app-shell">
      <header className="app-header">
        <span className="app-header__brand">Секрет</span>
        {items.length > 0 ? (
          <nav className="app-nav" aria-label="Основные разделы">
            {items.map((item) => (
              <NavLink
                key={item.to}
                to={item.to}
                className={({ isActive }) => (isActive ? 'app-nav__link app-nav__link--active' : 'app-nav__link')}
              >
                {item.label}
              </NavLink>
            ))}
          </nav>
        ) : null}
        <UserBlock />
      </header>
      <div className="app-content">{children}</div>
    </div>
  )
}

/** Оболочка приложения без роутера: для тестов с собственным MemoryRouter. */
export function AppShell() {
  return (
    <AppLayout>
      <AppRoutes />
    </AppLayout>
  )
}

export default function App() {
  return (
    <BrowserRouter>
      <AuthProvider>
        <AppShell />
      </AuthProvider>
    </BrowserRouter>
  )
}
