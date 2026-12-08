import { createContext, useCallback, useContext, useEffect, useMemo, useState } from 'react'
import { toApiError, type ApiError } from '../../api/client'
import { fetchCurrentUser, loginUser, logoutUser, type UserInfo } from './auth-api'

export type AuthStatus = 'loading' | 'error' | 'ready'

export interface AuthContextValue {
  status: AuthStatus
  /** Текущий пользователь; null — анонимный посетитель. */
  user: UserInfo | null
  /** Ошибка начальной загрузки /api/me; анонимность ей не считается. */
  error: ApiError | null
  /** Повторная загрузка текущего пользователя после ошибки. */
  reload: () => void
  /** Вход; при ошибке promise отклоняется, состояние сессии не меняется. */
  login: (credentials: { login: string; password: string }) => Promise<void>
  /** Выход; при ошибке promise отклоняется, сессия считается живой. */
  logout: () => Promise<void>
}

const AuthContext = createContext<AuthContextValue | null>(null)

/**
 * Состояние серверной сессии: начальная загрузка GET /api/me, вход и выход.
 * Пароль не сохраняется ни в состоянии, ни в localStorage — только передаётся
 * в запрос входа. Источником истины о сессии остаётся сервер.
 */
export function AuthProvider({ children }: { children: React.ReactNode }) {
  const [reloadSeq, setReloadSeq] = useState(0)
  const [state, setState] = useState<{ status: AuthStatus; user: UserInfo | null; error: ApiError | null }>({
    status: 'loading',
    user: null,
    error: null,
  })

  useEffect(() => {
    let cancelled = false
    setState({ status: 'loading', user: null, error: null })
    fetchCurrentUser().then(
      (user) => {
        if (!cancelled) {
          setState({ status: 'ready', user, error: null })
        }
      },
      (raw: unknown) => {
        if (!cancelled) {
          setState({ status: 'error', user: null, error: toApiError(raw) })
        }
      },
    )
    return () => {
      cancelled = true
    }
  }, [reloadSeq])

  const reload = useCallback(() => setReloadSeq((seq) => seq + 1), [])

  const login = useCallback(async (credentials: { login: string; password: string }) => {
    const user = await loginUser(credentials)
    setState({ status: 'ready', user, error: null })
  }, [])

  const logout = useCallback(async () => {
    await logoutUser()
    setState({ status: 'ready', user: null, error: null })
  }, [])

  const value = useMemo<AuthContextValue>(
    () => ({ status: state.status, user: state.user, error: state.error, reload, login, logout }),
    [state, reload, login, logout],
  )

  return <AuthContext.Provider value={value}>{children}</AuthContext.Provider>
}

export function useAuth(): AuthContextValue {
  const context = useContext(AuthContext)
  if (!context) {
    throw new Error('useAuth используется вне AuthProvider')
  }
  return context
}
