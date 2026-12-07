import { fireEvent, render, screen } from '@testing-library/react'
import { describe, expect, it, vi } from 'vitest'
import { managementApi, MANAGEMENT_API_PREFIX } from '../api/client'
import { EmptyBlock, ErrorBlock, LoadingBlock } from '../components/QueryStateView'
import { useManagementQuery } from '../hooks/useManagementQuery'

/**
 * Тестовый harness для проверки общих состояний чтения (loading/empty/error/retry)
 * без функциональных route-страниц: использует тот же useManagementQuery и
 * QueryStateView, на которых будут построены экраны следующих пакетов.
 */
interface HarnessItem {
  businessTaskId: string
  title: string
}

function QueryStateHarness({ fetcher }: { fetcher: () => Promise<unknown> }) {
  const { state, reload } = useManagementQuery(fetcher, [])
  if (state.status === 'loading') {
    return <LoadingBlock />
  }
  if (state.status === 'error') {
    return <ErrorBlock error={state.error} onRetry={reload} />
  }
  const items = (state.data as { content: HarnessItem[] }).content
  if (items.length === 0) {
    return <EmptyBlock label="Записей нет." />
  }
  return (
    <ul>
      {items.map((item) => (
        <li key={item.businessTaskId}>{item.title}</li>
      ))}
    </ul>
  )
}

function jsonResponse(body: unknown, status = 200): Response {
  return new Response(JSON.stringify(body), {
    status,
    headers: { 'Content-Type': 'application/json' },
  })
}

const TASK_ID = '11111111-2222-3333-4444-555555555555'
const EMPTY_TASKS_PAGE = { content: [], page: 0, size: 20, totalElements: 0, totalPages: 0 }
const TASKS_PAGE = {
  content: [{ businessTaskId: TASK_ID, title: 'Тестовое задание' }],
  page: 0,
  size: 20,
  totalElements: 1,
  totalPages: 1,
}

function listTasksThroughClient() {
  return managementApi.listTasks({ page: 0, size: 20 })
}

describe('состояния чтения управляющего API (тестовый harness)', () => {
  it('loading затем success: данные прочитаны через клиент /management/api/', async () => {
    const fetchMock = vi.fn((_input: RequestInfo | URL) => Promise.resolve(jsonResponse(TASKS_PAGE)))
    vi.stubGlobal('fetch', fetchMock)

    render(<QueryStateHarness fetcher={listTasksThroughClient} />)

    expect(screen.getByRole('status')).toHaveTextContent('Загрузка')
    expect(await screen.findByText('Тестовое задание')).toBeInTheDocument()
    expect(screen.queryByRole('alert')).not.toBeInTheDocument()
    expect(String(fetchMock.mock.calls[0][0])).toBe(`${MANAGEMENT_API_PREFIX}/tasks?page=0&size=20`)
  })

  it('пустая страница показывает empty-состояние', async () => {
    vi.stubGlobal('fetch', vi.fn((_input: RequestInfo | URL) => Promise.resolve(jsonResponse(EMPTY_TASKS_PAGE))))

    render(<QueryStateHarness fetcher={listTasksThroughClient} />)

    expect(await screen.findByText('Записей нет.')).toBeInTheDocument()
    expect(screen.queryByRole('list')).not.toBeInTheDocument()
  })

  it('сетевой сбой показывает ошибку без подмены пустыми данными; повтор чтения восстанавливает список', async () => {
    let calls = 0
    const fetchMock = vi.fn((_input: RequestInfo | URL) => {
      calls += 1
      if (calls === 1) {
        return Promise.reject(new TypeError('fetch failed'))
      }
      return Promise.resolve(jsonResponse(TASKS_PAGE))
    })
    vi.stubGlobal('fetch', fetchMock)

    render(<QueryStateHarness fetcher={listTasksThroughClient} />)

    const alert = await screen.findByRole('alert')
    expect(alert).toHaveTextContent('Сетевой сбой')
    expect(screen.queryByText('Записей нет.')).not.toBeInTheDocument()
    expect(screen.queryByRole('list')).not.toBeInTheDocument()

    fireEvent.click(screen.getByRole('button', { name: 'Повторить' }))

    expect(await screen.findByText('Тестовое задание')).toBeInTheDocument()
    expect(screen.queryByRole('alert')).not.toBeInTheDocument()
    expect(fetchMock).toHaveBeenCalledTimes(2)
  })

  it('ошибка API показывает стабильный код и позволяет повторить чтение', async () => {
    const fetchMock = vi.fn((_input: RequestInfo | URL) =>
      Promise.resolve(
        jsonResponse(
          {
            timestamp: '2026-12-07T00:00:00Z',
            status: 401,
            code: 'UNAUTHORIZED',
            message: 'Сессия отсутствует, просрочена или недействительна',
            path: '/management/api/tasks',
          },
          401,
        ),
      ),
    )
    vi.stubGlobal('fetch', fetchMock)

    render(<QueryStateHarness fetcher={listTasksThroughClient} />)

    const alert = await screen.findByRole('alert')
    expect(alert).toHaveTextContent('UNAUTHORIZED')
    expect(alert).toHaveTextContent('HTTP 401')

    fireEvent.click(screen.getByRole('button', { name: 'Повторить' }))

    expect(await screen.findByRole('alert')).toBeInTheDocument()
    expect(fetchMock).toHaveBeenCalledTimes(2)
  })
})
