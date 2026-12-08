import { useState } from 'react'
import { BrowserRouter, Navigate, NavLink, Route, Routes } from 'react-router-dom'
import { toApiError, type ApiError } from './api/client'
import { AuthProvider, useAuth } from './features/auth/AuthProvider'
import { RequireAuth } from './features/auth/RequireAuth'
import { RequireRole } from './features/auth/RequireRole'
import { navItemsForRole } from './features/auth/nav-items'
import { ROLE_LABELS } from './features/auth/role-labels'
import { InitiatorTaskDetailsPage } from './pages/InitiatorTaskDetailsPage'
import { InitiatorTaskNewPage } from './pages/InitiatorTaskNewPage'
import { InitiatorTasksPage } from './pages/InitiatorTasksPage'
import { LoginPage } from './pages/LoginPage'
import { OperatorProblemQueuePage } from './pages/OperatorProblemQueuePage'
import { OperatorTaskDetailsPage } from './pages/OperatorTaskDetailsPage'
import { OperatorTasksPage } from './pages/OperatorTasksPage'
import { PlaceholderPage } from './pages/PlaceholderPage'
import './app.css'

const EXTERNAL_SERVICE_ROOT = '/external-service'
const OPERATOR_AND_MANAGER = ['OPERATOR', 'MANAGER'] as const
const OPERATOR_ONLY = ['OPERATOR'] as const
const INITIATOR_ONLY = ['INITIATOR'] as const

function InboundErrorsPlaceholder() {
  return (
    <PlaceholderPage
      title="Входящие ошибки"
      description="Общий реестр и карточки входящих ошибок callback появятся позже (GET /api/operator/inbound-errors, GET /api/operator/inbound-errors/{id})."
    />
  )
}

function ExternalServicePlaceholder({ title, description }: { title: string; description: string }) {
  return <PlaceholderPage title={title} description={description} />
}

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
              <InboundErrorsPlaceholder />
            </RequireRole>
          }
        />
        <Route
          path={EXTERNAL_SERVICE_ROOT}
          element={
            <RequireRole roles={OPERATOR_AND_MANAGER}>
              <ExternalServicePlaceholder
                title="Внешний сервис: состояние"
                description="Активный пресет и независимые счётчики эмулятора появятся позже (GET /api/external-service/state)."
              />
            </RequireRole>
          }
        />
        <Route
          path={`${EXTERNAL_SERVICE_ROOT}/tasks`}
          element={
            <RequireRole roles={OPERATOR_AND_MANAGER}>
              <ExternalServicePlaceholder
                title="Внешние задания"
                description="Реестр внешних заданий эмулятора появится позже (GET /api/external-service/tasks)."
              />
            </RequireRole>
          }
        />
        <Route
          path={`${EXTERNAL_SERVICE_ROOT}/operations`}
          element={
            <RequireRole roles={OPERATOR_AND_MANAGER}>
              <ExternalServicePlaceholder
                title="Внешние операции"
                description="Журнал входящих операций с отдельной записью на каждую доставку появится позже (GET /api/external-service/operations)."
              />
            </RequireRole>
          }
        />
        <Route
          path={`${EXTERNAL_SERVICE_ROOT}/executions`}
          element={
            <RequireRole roles={OPERATOR_AND_MANAGER}>
              <ExternalServicePlaceholder
                title="Внешние исполнения"
                description="Независимый журнал бизнес-исполнений появится позже (GET /api/external-service/executions)."
              />
            </RequireRole>
          }
        />
        <Route
          path={`${EXTERNAL_SERVICE_ROOT}/results`}
          element={
            <RequireRole roles={OPERATOR_AND_MANAGER}>
              <ExternalServicePlaceholder
                title="Внешние результаты"
                description="Журнал результатов и попыток их доставки появится позже (GET /api/external-service/results)."
              />
            </RequireRole>
          }
        />
        <Route
          path={`${EXTERNAL_SERVICE_ROOT}/audit`}
          element={
            <RequireRole roles={OPERATOR_AND_MANAGER}>
              <ExternalServicePlaceholder
                title="Внешний аудит"
                description="Аудит действий владельца внешнего сервиса появится позже (GET /api/external-service/audit)."
              />
            </RequireRole>
          }
        />
        <Route
          path="/reports/executions"
          element={
            <PlaceholderPage
              title="Отчёт фактического успеха"
              description="Отчёт по фактически успешным заданиям и выгрузка CSV появятся позже (GET /api/reports/executions, GET /api/reports/executions.csv)."
            />
          }
        />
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
