import { fireEvent, render, screen } from '@testing-library/react'
import { afterEach, describe, expect, it, vi } from 'vitest'
import { apiGet } from '../api/client'
import type { Page } from '../api/types'
import { useApiQuery } from '../api/use-api-query'
import { EmptyState } from '../components/EmptyState'
import { ErrorState } from '../components/ErrorState'
import { LoadingState } from '../components/LoadingState'
import { jsonResponse } from './fetch-mock'

interface Item {
  businessTaskId: string
  title: string
}

type TaskListPage = Page<Item>

function TasksDemo({ scope }: { scope: string }) {
  const { status, data, error, refetch } = useApiQuery<TaskListPage>({
    queryFn: () => apiGet('/api/tasks', { query: { scope } }),
  })
  if (status === 'loading') {
    return <LoadingState />
  }
  if (error && !data) {
    return <ErrorState error={error} onRetry={refetch} />
  }
  if (!data || data.content.length === 0) {
    return <EmptyState />
  }
  return (
    <ul>
      {data.content.map((task) => (
        <li key={task.businessTaskId}>{task.title}</li>
      ))}
    </ul>
  )
}

const page: TaskListPage = {
  content: [
    { businessTaskId: '11111111-2222-3333-4444-555555555555', title: 'Первое задание' },
    { businessTaskId: '22222222-3333-4444-5555-666666666666', title: 'Второе задание' },
  ],
  page: 0,
  size: 20,
  totalElements: 2,
  totalPages: 1,
}

afterEach(() => {
  vi.unstubAllGlobals()
})

describe('useApiQuery: состояния чтения', () => {
  it('показывает загрузку, затем данные', async () => {
    const fetchMock = vi.fn().mockResolvedValue(jsonResponse(page))
    vi.stubGlobal('fetch', fetchMock)

    render(<TasksDemo scope="mine" />)

    expect(screen.getByRole('status')).toHaveTextContent('Загрузка')
    expect(await screen.findByText('Первое задание')).toBeInTheDocument()
    expect(screen.getByText('Второе задание')).toBeInTheDocument()
    expect(screen.queryByRole('status')).not.toBeInTheDocument()
    expect(String(fetchMock.mock.calls[0][0])).toContain('scope=mine')
  })

  it('пустая страница показывает EmptyState', async () => {
    vi.stubGlobal(
      'fetch',
      vi.fn().mockResolvedValue(jsonResponse({ content: [], page: 0, size: 20, totalElements: 0, totalPages: 0 })),
    )

    render(<TasksDemo scope="mine" />)

    expect(await screen.findByText('Пока нет данных')).toBeInTheDocument()
  })

  it('серверная ошибка показывает ErrorState с данными контракта', async () => {
    vi.stubGlobal(
      'fetch',
      vi.fn().mockResolvedValue(
        jsonResponse(
          {
            timestamp: '2026-12-07T10:00:00Z',
            status: 401,
            code: 'UNAUTHORIZED',
            message: 'Сессия отсутствует',
            path: '/api/tasks',
          },
          401,
        ),
      ),
    )

    render(<TasksDemo scope="mine" />)

    const alert = await screen.findByRole('alert')
    expect(alert).toHaveTextContent('Сессия отсутствует')
    expect(alert).toHaveTextContent('Код ошибки: UNAUTHORIZED')
  })

  it('сетевой сбой не подменяется пустым списком; повторное чтение восстанавливает данные', async () => {
    const fetchMock = vi
      .fn()
      .mockRejectedValueOnce(new TypeError('fetch failed'))
      .mockResolvedValueOnce(jsonResponse(page))
    vi.stubGlobal('fetch', fetchMock)

    render(<TasksDemo scope="mine" />)

    const alert = await screen.findByRole('alert')
    expect(alert).toHaveTextContent('Сбой связи с сервером')
    expect(screen.queryByText('Пока нет данных')).not.toBeInTheDocument()
    expect(fetchMock).toHaveBeenCalledTimes(1)

    fireEvent.click(screen.getByRole('button', { name: 'Повторить' }))

    expect(await screen.findByText('Первое задание')).toBeInTheDocument()
    expect(fetchMock).toHaveBeenCalledTimes(2)
  })
})
