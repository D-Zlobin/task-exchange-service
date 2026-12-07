import { useCallback, useEffect, useRef, useState } from 'react'

export type ManagementQueryState<T> =
  | { status: 'loading' }
  | { status: 'success'; data: T }
  | { status: 'error'; error: unknown }

export interface ManagementQuery<T> {
  state: ManagementQueryState<T>
  /** Повторное чтение: после сбоя данные не подменяются пустыми, пока чтение не удалось. */
  reload: () => void
}

export function useManagementQuery<T>(
  fetcher: () => Promise<T>,
  deps: readonly unknown[],
): ManagementQuery<T> {
  const [state, setState] = useState<ManagementQueryState<T>>({ status: 'loading' })
  const [reloadCount, setReloadCount] = useState(0)
  const fetcherRef = useRef(fetcher)
  fetcherRef.current = fetcher

  useEffect(() => {
    let cancelled = false
    setState({ status: 'loading' })
    fetcherRef
      .current()
      .then((data) => {
        if (!cancelled) setState({ status: 'success', data })
      })
      .catch((error: unknown) => {
        if (!cancelled) setState({ status: 'error', error })
      })
    return () => {
      cancelled = true
    }
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [reloadCount, ...deps])

  const reload = useCallback(() => setReloadCount((count) => count + 1), [])
  return { state, reload }
}
