import { act, render, screen } from '@testing-library/react'
import { afterEach, describe, expect, it, vi } from 'vitest'
import { useApiQuery } from '../api/use-api-query'

function Probe({ queryFn, pollingIntervalMs }: { queryFn: () => Promise<string>; pollingIntervalMs?: number }) {
  const { data } = useApiQuery({ queryFn, pollingIntervalMs })
  return <output data-testid="value">{data ?? 'empty'}</output>
}

afterEach(() => {
  vi.useRealTimers()
})

describe('useApiQuery: периодический опрос', () => {
  it('опрашивает с коротким одинаковым интервалом и очищает таймер при размонтировании', async () => {
    vi.useFakeTimers()
    const queryFn = vi.fn(async () => 'значение')

    const view = render(<Probe queryFn={queryFn} pollingIntervalMs={5000} />)

    await act(async () => {
      await vi.advanceTimersByTimeAsync(0)
    })
    expect(queryFn).toHaveBeenCalledTimes(1)

    await act(async () => {
      await vi.advanceTimersByTimeAsync(5000)
    })
    expect(queryFn).toHaveBeenCalledTimes(2)

    await act(async () => {
      await vi.advanceTimersByTimeAsync(5000)
    })
    expect(queryFn).toHaveBeenCalledTimes(3)
    expect(screen.getByTestId('value')).toHaveTextContent('значение')

    view.unmount()
    await act(async () => {
      await vi.advanceTimersByTimeAsync(15000)
    })
    expect(queryFn).toHaveBeenCalledTimes(3)
  })

  it('останавливает опрос при отключении интервала', async () => {
    vi.useFakeTimers()
    const queryFn = vi.fn(async () => 'значение')

    const view = render(<Probe queryFn={queryFn} pollingIntervalMs={5000} />)
    await act(async () => {
      await vi.advanceTimersByTimeAsync(5000)
    })
    expect(queryFn).toHaveBeenCalledTimes(2)

    view.rerender(<Probe queryFn={queryFn} pollingIntervalMs={undefined} />)
    await act(async () => {
      await vi.advanceTimersByTimeAsync(15000)
    })
    expect(queryFn).toHaveBeenCalledTimes(2)
  })
})
