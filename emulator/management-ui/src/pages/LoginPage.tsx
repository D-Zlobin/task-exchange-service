import { useState, type FormEvent } from 'react'
import { Navigate } from 'react-router-dom'
import { ManagementApiError, ManagementNetworkError } from '../api/client'
import { ErrorBlock, LoadingBlock } from '../components/QueryStateView'
import { useOwnerAuth } from '../features/auth/OwnerAuthContext'

function describeLoginError(cause: unknown): string {
  if (cause instanceof ManagementApiError) {
    if (cause.status === 401) {
      return 'Неверный логин или пароль. Проверьте учётные данные владельца и повторите попытку.'
    }
    return `Ошибка управляющего API (${cause.code}, HTTP ${cause.status}): ${cause.message}.`
  }
  if (cause instanceof ManagementNetworkError) {
    return 'Сетевой сбой: эмулятор не ответил. Проверьте доступность эмулятора и повторите попытку.'
  }
  return 'Не удалось выполнить вход. Повторите попытку.'
}

export default function LoginPage() {
  const auth = useOwnerAuth()
  const [login, setLogin] = useState('')
  const [password, setPassword] = useState('')
  const [error, setError] = useState<string | null>(null)
  const [pending, setPending] = useState(false)

  if (auth.state.status === 'loading') {
    return <LoadingBlock label="Проверка сессии владельца…" />
  }
  if (auth.state.status === 'error') {
    return <ErrorBlock error={auth.state.error} onRetry={auth.reload} />
  }
  if (auth.state.status === 'authenticated') {
    return <Navigate to="/" replace />
  }

  const handleSubmit = async (event: FormEvent<HTMLFormElement>) => {
    event.preventDefault()
    setError(null)
    setPending(true)
    try {
      await auth.login(login.trim(), password)
    } catch (cause) {
      setPassword('')
      setError(describeLoginError(cause))
    } finally {
      setPending(false)
    }
  }

  return (
    <section className="login-card">
      <h1>Вход владельца</h1>
      <p className="page-note">
        Независимый вход в консоль эмулятора по отдельному логину и паролю владельца. Серверная
        сессия создаётся эмулятором (cookie <code>EMULATOR_OWNER_SESSION</code>, HttpOnly); основное
        приложение, его backend и БД для работы консоли не требуются. Пароль не сохраняется и
        очищается после каждой попытки входа.
      </p>
      <form onSubmit={(event) => void handleSubmit(event)}>
        <label className="field">
          <span>Логин владельца</span>
          <input
            name="login"
            type="text"
            autoComplete="username"
            value={login}
            onChange={(event) => setLogin(event.target.value)}
            required
          />
        </label>
        <label className="field">
          <span>Пароль</span>
          <input
            name="password"
            type="password"
            autoComplete="current-password"
            value={password}
            onChange={(event) => setPassword(event.target.value)}
            required
          />
        </label>
        {error !== null && (
          <p className="form-error" role="alert">
            {error}
          </p>
        )}
        <button type="submit" className="button" disabled={pending}>
          {pending ? 'Вход…' : 'Войти'}
        </button>
      </form>
    </section>
  )
}
