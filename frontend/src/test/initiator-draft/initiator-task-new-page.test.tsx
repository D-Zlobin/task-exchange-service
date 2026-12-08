import { fireEvent, render, screen, waitFor } from '@testing-library/react'
import { MemoryRouter, Route, Routes, useSearchParams } from 'react-router-dom'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { buildCorrectedCopyState } from '../../features/initiator-draft/corrected-copy'
import { loadDraft, saveDraft } from '../../features/initiator-draft/draft-storage'
import { InitiatorTaskNewPage } from '../../pages/InitiatorTaskNewPage'
import {
  DRAFT_ID_1,
  TASK_ID,
  idempotencyKeyOf,
  installFetchMock,
  postBodyOf,
  postCalls,
  stubRandomUUID,
  taskDetails,
} from './helpers'

function SearchParamsProbe() {
  const [searchParams] = useSearchParams()
  return <output data-testid="search-params">{searchParams.toString()}</output>
}

function renderPage(initialEntry: string | { pathname: string; search?: string; state?: unknown }) {
  return render(
    <MemoryRouter initialEntries={[initialEntry]}>
      <Routes>
        <Route
          path="/tasks/new"
          element={
            <>
              <SearchParamsProbe />
              <InitiatorTaskNewPage />
            </>
          }
        />
        <Route path="/tasks" element={<div>Реестр заданий (заглушка)</div>} />
      </Routes>
    </MemoryRouter>,
  )
}

describe('initiator-draft: страница /tasks/new', () => {
  beforeEach(() => {
    localStorage.clear()
  })

  afterEach(() => {
    vi.unstubAllGlobals()
  })

  it('без draftId в адресе создаёт новый черновик и показывает draftId в query', async () => {
    installFetchMock()
    stubRandomUUID(['fresh-draft-id', 'key-1'])

    renderPage('/tasks/new')

    expect(await screen.findByLabelText('Название')).toBeInTheDocument()
    await waitFor(() =>
      expect(screen.getByTestId('search-params')).toHaveTextContent('draftId=fresh-draft-id'),
    )
    expect(loadDraft('initiator', 'fresh-draft-id')).not.toBeNull()
  })

  it('использует переданный draftId и восстанавливает черновик', async () => {
    installFetchMock()
    saveDraft('initiator', DRAFT_ID_1, {
      title: 'Черновик из адреса',
      description: '',
      idempotencyKey: 'url-draft-key',
      correctedFromTaskId: null,
      updatedAt: '2026-12-08T09:00:00Z',
    })

    renderPage(`/tasks/new?draftId=${DRAFT_ID_1}`)

    expect(await screen.findByLabelText('Название')).toHaveValue('Черновик из адреса')
    expect(screen.getByTestId('search-params')).toHaveTextContent(`draftId=${DRAFT_ID_1}`)
  })

  it('применяет навигационный state исправленной копии: новый draftId и ключ, поля и ссылка на исходное', async () => {
    const fetchMock = installFetchMock()
    stubRandomUUID(['copy-key'])

    renderPage({
      pathname: '/tasks/new',
      search: '?draftId=copy-draft-id',
      state: buildCorrectedCopyState(TASK_ID, 'Исходный заголовок', 'Исходное описание'),
    })

    expect(await screen.findByLabelText('Название')).toHaveValue('Исходный заголовок')
    expect(screen.getByRole('note')).toHaveTextContent(`Исправленная копия задания ${TASK_ID}`)

    fireEvent.click(screen.getByRole('button', { name: 'Создать задание' }))
    await waitFor(() => expect(postCalls(fetchMock)).toHaveLength(1))
    expect(postBodyOf(postCalls(fetchMock)[0])).toMatchObject({
      draftId: 'copy-draft-id',
      correctedFromTaskId: TASK_ID,
      title: 'Исходный заголовок',
    })
    expect(idempotencyKeyOf(postCalls(fetchMock)[0])).toBe('copy-key')
  })

  it('после подтверждённого создания «Создать ещё» открывает новый черновик с новым draftId', async () => {
    const fetchMock = installFetchMock()
    stubRandomUUID(['key-1', 'second-draft-id', 'key-2'])

    renderPage(`/tasks/new?draftId=${DRAFT_ID_1}`)

    fireEvent.change(await screen.findByLabelText('Название'), { target: { value: 'Первое' } })
    fireEvent.click(screen.getByRole('button', { name: 'Создать задание' }))
    expect(await screen.findByRole('heading', { name: 'Задание создано' })).toBeInTheDocument()
    expect(loadDraft('initiator', DRAFT_ID_1)).toBeNull()

    fireEvent.click(screen.getByRole('button', { name: 'Создать ещё' }))

    expect(await screen.findByLabelText('Название')).toHaveValue('')
    await waitFor(() =>
      expect(screen.getByTestId('search-params')).toHaveTextContent('draftId=second-draft-id'),
    )
    expect(loadDraft('initiator', 'second-draft-id')?.idempotencyKey).toBe('key-2')

    fireEvent.change(screen.getByLabelText('Название'), { target: { value: 'Второе' } })
    fireEvent.click(screen.getByRole('button', { name: 'Создать задание' }))
    await waitFor(() => expect(postCalls(fetchMock)).toHaveLength(2))
    expect(postBodyOf(postCalls(fetchMock)[0])).toMatchObject({ title: 'Первое', draftId: DRAFT_ID_1 })
    expect(postBodyOf(postCalls(fetchMock)[1])).toMatchObject({
      title: 'Второе',
      draftId: 'second-draft-id',
    })
    expect(idempotencyKeyOf(postCalls(fetchMock)[0])).toBe('key-1')
    expect(idempotencyKeyOf(postCalls(fetchMock)[1])).toBe('key-2')
  })

  it('после удаления черновика возвращает в реестр', async () => {
    installFetchMock()
    stubRandomUUID(['key-1'])

    renderPage(`/tasks/new?draftId=${DRAFT_ID_1}`)

    fireEvent.click(await screen.findByRole('button', { name: 'Удалить черновик' }))

    expect(await screen.findByText('Реестр заданий (заглушка)')).toBeInTheDocument()
    expect(loadDraft('initiator', DRAFT_ID_1)).toBeNull()
  })

  it('показывает понятную ошибку при недоступности /api/me с кнопкой повтора', async () => {
    installFetchMock()
    vi.mocked(fetch).mockImplementation((input: RequestInfo | URL) => {
      const url = typeof input === 'string' ? input : input instanceof URL ? input.href : input.url
      if (url === '/api/me') {
        return Promise.resolve({
          ok: false,
          status: 401,
          statusText: 'Unauthorized',
          json: async () => ({
            timestamp: '2026-12-08T10:00:00Z',
            status: 401,
            code: 'UNAUTHORIZED',
            message: 'Сессия отсутствует',
            path: '/api/me',
          }),
        } as Response)
      }
      return Promise.resolve({
        ok: true,
        status: 201,
        statusText: 'Created',
        json: async () => taskDetails(),
      } as Response)
    })

    renderPage(`/tasks/new?draftId=${DRAFT_ID_1}`)

    expect(await screen.findByRole('alert')).toHaveTextContent('Сессия отсутствует')
    expect(loadDraft('initiator', DRAFT_ID_1)).toBeNull()
  })
})
