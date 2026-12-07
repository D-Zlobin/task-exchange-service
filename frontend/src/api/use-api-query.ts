import { useCallback, useEffect, useRef, useState } from 'react'
import { toApiError, type ApiError } from './client'

export type QueryStatus = 'loading' | 'success' | 'error'

export interface UseApiQueryOptions<T> {
  queryFn: () => Promise<T>
  /** Интервал короткого периодического опроса, мс; без значения опрос выключен. */
  pollingIntervalMs?: number
  enabled?: boolean
}

export interface UseApiQueryResult<T> {
  status: QueryStatus
  /** Последние успешно полученные данные; сохраняются при ошибке опроса. */
  data: T | undefined
  error: ApiError | null
  /** Повторное чтение по действию пользователя. */
  refetch: () => void
}

/** Короткий одинаковый интервал опроса открытого представления и реестров. */
export const DEFAULT_POLLING_INTERVAL_MS = 5000

interface InternalState<T> {
  status: QueryStatus
  data: T | undefined
  error: ApiError | null
}

export function useApiQuery<T>(options: UseApiQueryOptions<T>): UseApiQueryResult<T> {
  const { pollingIntervalMs, enabled = true } = options
  const [state, setState] = useState<InternalState<T>>({ status: 'loading', data: undefined, error: null })
  const queryFnRef = useRef(options.queryFn)
  queryFnRef.current = options.queryFn
  const requestSeq = useRef(0)
  const inFlight = useRef(false)

  const run = useCallback(() => {
    const seq = ++requestSeq.current
    inFlight.current = true
    queryFnRef.current().then(
      (data) => {
        inFlight.current = false
        if (seq === requestSeq.current) {
          setState({ status: 'success', data, error: null })
        }
      },
      (raw: unknown) => {
        inFlight.current = false
        if (seq === requestSeq.current) {
          const error = toApiError(raw)
          setState((previous) => ({ status: 'error', data: previous.data, error }))
        }
      },
    )
  }, [])

  useEffect(() => {
    if (!enabled) {
      return undefined
    }
    setState({ status: 'loading', data: undefined, error: null })
    run()
    return undefined
  }, [enabled, run])

  useEffect(() => {
    if (!enabled || !pollingIntervalMs || pollingIntervalMs <= 0) {
      return undefined
    }
    const timer = setInterval(() => {
      if (!inFlight.current) {
        run()
      }
    }, pollingIntervalMs)
    return () => clearInterval(timer)
  }, [enabled, pollingIntervalMs, run])

  const refetch = useCallback(() => run(), [run])

  return { status: state.status, data: state.data, error: state.error, refetch }
}
