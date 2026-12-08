import { BrowserRouter, Route, Routes } from 'react-router-dom'
import { AppLayout } from './components/Layout'
import { AuthProvider } from './features/auth/OwnerAuthContext'
import AuditPage from './pages/AuditPage'
import ExecutionsPage from './pages/ExecutionsPage'
import LoginPage from './pages/LoginPage'
import NotFoundPage from './pages/NotFoundPage'
import OperationsPage from './pages/OperationsPage'
import ResultsPage from './pages/ResultsPage'
import SummaryPage from './pages/SummaryPage'
import TaskDetailPage from './pages/TaskDetailPage'
import TasksPage from './pages/TasksPage'

export function AppRoutes() {
  return (
    <Routes>
      <Route element={<AppLayout />}>
        <Route index element={<SummaryPage />} />
        <Route path="tasks" element={<TasksPage />} />
        <Route path="tasks/:businessTaskId" element={<TaskDetailPage />} />
        <Route path="operations" element={<OperationsPage />} />
        <Route path="executions" element={<ExecutionsPage />} />
        <Route path="results" element={<ResultsPage />} />
        <Route path="audit" element={<AuditPage />} />
        <Route path="*" element={<NotFoundPage />} />
      </Route>
      <Route path="/login" element={<LoginPage />} />
    </Routes>
  )
}

export default function App() {
  return (
    <BrowserRouter>
      <AuthProvider>
        <AppRoutes />
      </AuthProvider>
    </BrowserRouter>
  )
}
