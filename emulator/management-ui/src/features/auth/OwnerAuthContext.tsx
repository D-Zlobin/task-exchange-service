import { createContext, useCallback, useContext, useEffect, useState, type ReactNode } from 'react'
import { ManagementApiError, managementApi, type OwnerView } from '../../api/client'

/**
 * Состояние сессии владельца консоли. Начальное чтение GET /management/api/me:
 * 401 означает анонимного посетителя, сетевой или прочий сбой — отдельное
 * состояние ошибки с возможностью повтора без подмены анонимом.
 */
export type OwnerAuthState =
  | { status: 'loading' }
  | { status: 'anonymous' }
  | { status: 'authenticated'; owner: OwnerView }
  | { status: 'error'; error: unknown }

export interface OwnerAuth {
  state: OwnerAuthState
  /** Вход по логину и паролю владельца; при ошибке бросает, состояние не меняет. */
  login: (login: string, password: string) => Promise<void>
  /** Выход: завершает серверную сессию и локально возвращает анонимное состояние. */
  logout: () => Promise<void>
  /** Повтор начального чтения сессии после сбоя. */
  reload: () => void
}

const OwnerAuthContext = createContext<OwnerAuth | null>(null)

export function AuthProvider({ children }: { children: ReactNode }) {
  const [state, setState] = useState<OwnerAuthState>({ status: 'loading' })
  const [reloadCount, setReloadCount] = useState(0)

  useEffect(() => {
    let cancelled = false
    setState({ status: 'loading' })
    managementApi
      .getMe()
      .then((owner) => {
        if (!cancelled) setState({ status: 'authenticated', owner })
      })
      .catch((error: unknown) => {
        if (cancelled) return
        if (error instanceof ManagementApiError && error.status === 401) {
          setState({ status: 'anonymous' })
        } else {
          setState({ status: 'error', error })
        }
      })
    return () => {
      cancelled = true
    }
  }, [reloadCount])

  const login = useCallback(async (login: string, password: string) => {
    const owner = await managementApi.login({ login, password })
    setState({ status: 'authenticated', owner })
  }, [])

  const logout = useCallback(async () => {
    try {
      await managementApi.logout()
    } finally {
      setState({ status: 'anonymous' })
    }
  }, [])

  const reload = useCallback(() => setReloadCount((count) => count + 1), [])

  return (
    <OwnerAuthContext.Provider value={{ state, login, logout, reload }}>
      {children}
    </OwnerAuthContext.Provider>
  )
}

export function useOwnerAuth(): OwnerAuth {
  const context = useContext(OwnerAuthContext)
  if (context === null) {
    throw new Error('useOwnerAuth должен использоваться внутри AuthProvider')
  }
  return context
}
