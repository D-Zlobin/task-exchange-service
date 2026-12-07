import { BrowserRouter, Navigate, NavLink, Route, Routes, useParams } from 'react-router-dom'
import { PlaceholderPage } from './pages/PlaceholderPage'
import './app.css'

const EXTERNAL_SERVICE_ROOT = '/external-service'

const navItems = [
  { to: '/login', label: 'Вход' },
  { to: '/tasks', label: 'Реестр заданий' },
  { to: '/inbound-errors', label: 'Входящие ошибки' },
  { to: EXTERNAL_SERVICE_ROOT, label: 'Внешний сервис' },
  { to: '/reports/executions', label: 'Отчёты' },
]

function TaskCardPlaceholder() {
  const { businessTaskId } = useParams<{ businessTaskId: string }>()
  return (
    <PlaceholderPage
      title="Карточка задания"
      description={`Здесь откроется задание ${businessTaskId ?? ''} с независимыми блоками статуса приёма, требуемого действия и фактического результата (GET /api/tasks/{id}, GET /api/tasks/{id}/history).`}
    />
  )
}

/**
 * Маршруты-заглушки внутренних ролей по OpenAPI-контракту. Меню статическое:
 * разрешения ролей на сервере, ролевая навигация не реализуется.
 */
export function AppRoutes() {
  return (
    <Routes>
      <Route
        path="/login"
        element={
          <PlaceholderPage
            title="Вход"
            description="Форма входа по логину и паролю и серверная сессия появятся позже (POST /api/auth/login, GET /api/me). Сейчас вход не выполняется."
          />
        }
      />
      <Route
        path="/tasks"
        element={
          <PlaceholderPage
            title="Реестр заданий"
            description="Список заданий с поиском, фильтрами, сортировкой и пагинацией появится позже (GET /api/tasks; технический реестр оператора — GET /api/operator/tasks)."
          />
        }
      />
      <Route path="/tasks/:businessTaskId" element={<TaskCardPlaceholder />} />
      <Route
        path="/inbound-errors"
        element={
          <PlaceholderPage
            title="Входящие ошибки"
            description="Общий реестр и карточки входящих ошибок callback появятся позже (GET /api/operator/inbound-errors, GET /api/operator/inbound-errors/{id})."
          />
        }
      />
      <Route
        path={EXTERNAL_SERVICE_ROOT}
        element={
          <PlaceholderPage
            title="Внешний сервис: состояние"
            description="Активный пресет и независимые счётчики эмулятора появятся позже (GET /api/external-service/state)."
          />
        }
      />
      <Route
        path={`${EXTERNAL_SERVICE_ROOT}/tasks`}
        element={
          <PlaceholderPage
            title="Внешние задания"
            description="Реестр внешних заданий эмулятора появится позже (GET /api/external-service/tasks)."
          />
        }
      />
      <Route
        path={`${EXTERNAL_SERVICE_ROOT}/operations`}
        element={
          <PlaceholderPage
            title="Внешние операции"
            description="Журнал входящих операций с отдельной записью на каждую доставку появится позже (GET /api/external-service/operations)."
          />
        }
      />
      <Route
        path={`${EXTERNAL_SERVICE_ROOT}/executions`}
        element={
          <PlaceholderPage
            title="Внешние исполнения"
            description="Независимый журнал бизнес-исполнений появится позже (GET /api/external-service/executions)."
          />
        }
      />
      <Route
        path={`${EXTERNAL_SERVICE_ROOT}/results`}
        element={
          <PlaceholderPage
            title="Внешние результаты"
            description="Журнал результатов и попыток их доставки появится позже (GET /api/external-service/results)."
          />
        }
      />
      <Route
        path={`${EXTERNAL_SERVICE_ROOT}/audit`}
        element={
          <PlaceholderPage
            title="Внешний аудит"
            description="Аудит действий владельца внешнего сервиса появится позже (GET /api/external-service/audit)."
          />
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

function AppLayout({ children }: { children: React.ReactNode }) {
  return (
    <div className="app-shell">
      <header className="app-header">
        <span className="app-header__brand">Секрет</span>
        <nav className="app-nav" aria-label="Основные разделы">
          {navItems.map((item) => (
            <NavLink
              key={item.to}
              to={item.to}
              className={({ isActive }) => (isActive ? 'app-nav__link app-nav__link--active' : 'app-nav__link')}
            >
              {item.label}
            </NavLink>
          ))}
        </nav>
      </header>
      <div className="app-content">{children}</div>
    </div>
  )
}

export default function App() {
  return (
    <BrowserRouter>
      <AppLayout>
        <AppRoutes />
      </AppLayout>
    </BrowserRouter>
  )
}
