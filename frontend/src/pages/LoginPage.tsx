import { useState } from 'react'
import { Navigate, useLocation } from 'react-router-dom'
import { toApiError, type ApiError } from '../api/client'
import { LoadingState } from '../components/LoadingState'
import { ErrorState } from '../components/ErrorState'
import { useAuth } from '../features/auth/AuthProvider'

interface LoginLocationState {
  from?: string
}

/**
 * Страница входа по логину и паролю. Уже вошедший пользователь
 * перенаправляется в приложение (на адрес возврата или в реестр). Пароль не
 * сохраняется: после каждой попытки поле очищается, в localStorage ничего
 * не пишется. Ошибку сервера (неверные данные, сбой) показываем явно.
 */
export function LoginPage() {
  const auth = useAuth()
  const location = useLocation()
  const [login, setLogin] = useState('')
  const [password, setPassword] = useState('')
  const [submitting, setSubmitting] = useState(false)
  const [error, setError] = useState<ApiError | null>(null)

  if (auth.user) {
    const from = (location.state as LoginLocationState | null)?.from
    return <Navigate to={from ?? '/tasks'} replace />
  }

  if (auth.status === 'loading') {
    return <LoadingState label="Проверка сессии…" />
  }
  if (auth.status === 'error') {
    return (
      <ErrorState
        error={auth.error!}
        onRetry={auth.reload}
        retryLabel="Повторить проверку"
      />
    )
  }

  async function handleSubmit(event: React.FormEvent<HTMLFormElement>) {
    event.preventDefault()
    if (submitting) {
      return
    }
    setSubmitting(true)
    setError(null)
    try {
      await auth.login({ login: login.trim(), password })
    } catch (failure) {
      setError(toApiError(failure))
    } finally {
      setPassword('')
      setSubmitting(false)
    }
  }

  return (
    <main className="login-page">
      <form className="login-form" onSubmit={(event) => void handleSubmit(event)} noValidate={false}>
        <h1>Вход в систему</h1>
        <p className="login-form__hint">Войдите учётной записью инициатора, оператора интеграции или руководителя.</p>
        {error ? (
          <div className="login-form__error" role="alert">
            {error.kind === 'network' ? 'Сервер недоступен. Проверьте соединение и повторите попытку.' : error.message}
          </div>
        ) : null}
        <label className="login-form__field">
          Логин
          <input
            name="login"
            type="text"
            autoComplete="username"
            value={login}
            onChange={(event) => setLogin(event.target.value)}
            required
            maxLength={64}
            disabled={submitting}
          />
        </label>
        <label className="login-form__field">
          Пароль
          <input
            name="password"
            type="password"
            autoComplete="current-password"
            value={password}
            onChange={(event) => setPassword(event.target.value)}
            required
            maxLength={128}
            disabled={submitting}
          />
        </label>
        <button className="login-form__submit" type="submit" disabled={submitting}>
          {submitting ? 'Выполняется вход…' : 'Войти'}
        </button>
      </form>
    </main>
  )
}
