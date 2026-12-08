import { fireEvent, render, screen, waitFor, within } from '@testing-library/react'
import { MemoryRouter } from 'react-router-dom'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { InitiatorDraftForm } from '../../features/initiator-draft/InitiatorDraftForm'
import { loadDraft, saveDraft } from '../../features/initiator-draft/draft-storage'
import { jsonResponse } from '../fetch-mock'
import {
  DRAFT_ID_1,
  DRAFT_ID_2,
  INITIATOR,
  TASK_ID,
  errorBody,
  idempotencyKeyOf,
  installFetchMock,
  postBodyOf,
  postCalls,
  stubRandomUUID,
  taskDetails,
} from './helpers'

function renderForm(props: Partial<React.ComponentProps<typeof InitiatorDraftForm>> = {}) {
  return render(
    <MemoryRouter>
      <InitiatorDraftForm draftId={DRAFT_ID_1} {...props} />
    </MemoryRouter>,
  )
}

async function readyForm() {
  return screen.findByLabelText('Название')
}

describe('initiator-draft: форма создания задания', () => {
  beforeEach(() => {
    localStorage.clear()
  })

  afterEach(() => {
    vi.unstubAllGlobals()
  })

  it('запрашивает текущего пользователя и показывает форму инициатора', async () => {
    const fetchMock = installFetchMock()

    renderForm()
    await readyForm()

    expect(fetchMock).toHaveBeenCalledWith(
      '/api/me',
      expect.objectContaining({ credentials: 'same-origin' }),
    )
  })

  it('восстанавливает поля и ключ после remount того же draftId', async () => {
    const fetchMock = installFetchMock()
    stubRandomUUID(['key-1'])

    const first = renderForm()
    const titleInput = await readyForm()
    fireEvent.change(titleInput, { target: { value: 'Первый заголовок' } })
    fireEvent.change(screen.getByLabelText('Описание'), { target: { value: 'Первое описание' } })
    first.unmount()

    renderForm()
    expect(await readyForm()).toHaveValue('Первый заголовок')
    expect(screen.getByLabelText('Описание')).toHaveValue('Первое описание')

    fireEvent.click(screen.getByRole('button', { name: 'Создать задание' }))
    await waitFor(() => expect(postCalls(fetchMock)).toHaveLength(1))
    expect(idempotencyKeyOf(postCalls(fetchMock)[0])).toBe('key-1')
  })

  it('восстанавливает поля и ключ из хранилища после «перезапуска браузера»', async () => {
    const fetchMock = installFetchMock()
    saveDraft(INITIATOR.login, DRAFT_ID_1, {
      title: 'Сохранённое название',
      description: 'Сохранённое описание',
      idempotencyKey: 'restore-key',
      correctedFromTaskId: null,
      updatedAt: '2026-12-08T09:00:00Z',
    })

    await renderForm()
    expect(await readyForm()).toHaveValue('Сохранённое название')
    expect(screen.getByLabelText('Описание')).toHaveValue('Сохранённое описание')

    fireEvent.click(screen.getByRole('button', { name: 'Создать задание' }))
    await waitFor(() => expect(postCalls(fetchMock)).toHaveLength(1))
    expect(idempotencyKeyOf(postCalls(fetchMock)[0])).toBe('restore-key')
  })

  it('два независимых черновика имеют разные ключи, поля и записи в хранилище', async () => {
    const fetchMock = installFetchMock()
    stubRandomUUID(['key-1', 'key-2'])

    const first = render(
      <MemoryRouter>
        <InitiatorDraftForm draftId={DRAFT_ID_1} />
      </MemoryRouter>,
    )
    const second = render(
      <MemoryRouter>
        <InitiatorDraftForm draftId={DRAFT_ID_2} />
      </MemoryRouter>,
    )

    fireEvent.change(await within(first.container).findByLabelText('Название'), {
      target: { value: 'Задание первой вкладки' },
    })
    fireEvent.change(await within(second.container).findByLabelText('Название'), {
      target: { value: 'Задание второй вкладки' },
    })

    expect(loadDraft(INITIATOR.login, DRAFT_ID_1)?.idempotencyKey).toBe('key-1')
    expect(loadDraft(INITIATOR.login, DRAFT_ID_2)?.idempotencyKey).toBe('key-2')

    fireEvent.click(within(first.container).getByRole('button', { name: 'Создать задание' }))
    fireEvent.click(within(second.container).getByRole('button', { name: 'Создать задание' }))

    await waitFor(() => expect(postCalls(fetchMock)).toHaveLength(2))
    const bodies = postCalls(fetchMock).map(postBodyOf)
    expect(idempotencyKeyOf(postCalls(fetchMock)[0])).not.toBe(idempotencyKeyOf(postCalls(fetchMock)[1]))
    expect(bodies[0].draftId).not.toBe(bodies[1].draftId)
    expect(bodies.map((body) => body.title).sort()).toEqual([
      'Задание второй вкладки',
      'Задание первой вкладки',
    ])
  })

  it('сетевой сбой сохраняет черновик, retry использует тот же ключ, успех удаляет только его', async () => {
    let postCount = 0
    const fetchMock = installFetchMock(() => {
      postCount += 1
      if (postCount === 1) {
        return Promise.reject(new TypeError('fetch failed'))
      }
      return jsonResponse(taskDetails(), 201)
    })
    stubRandomUUID(['key-1'])

    await renderForm()
    const titleInput = await readyForm()
    fireEvent.change(titleInput, { target: { value: 'Устойчивое задание' } })
    fireEvent.click(screen.getByRole('button', { name: 'Создать задание' }))

    expect(await screen.findByRole('alert')).toHaveTextContent('Сетевой сбой')
    expect(screen.getByText(/Черновик сохранён: повторная отправка использует тот же ключ/)).toBeInTheDocument()
    expect(loadDraft(INITIATOR.login, DRAFT_ID_1)?.title).toBe('Устойчивое задание')

    fireEvent.click(screen.getByRole('button', { name: 'Создать задание' }))
    await waitFor(() => expect(postCalls(fetchMock)).toHaveLength(2))
    expect(idempotencyKeyOf(postCalls(fetchMock)[0])).toBe('key-1')
    expect(idempotencyKeyOf(postCalls(fetchMock)[1])).toBe('key-1')

    // Соседний черновик (другая вкладка) не затрагивается.
    saveDraft(INITIATOR.login, DRAFT_ID_2, {
      title: 'Чужой черновик',
      description: '',
      idempotencyKey: 'key-2',
      correctedFromTaskId: null,
      updatedAt: '2026-12-08T09:00:00Z',
    })

    expect(await screen.findByRole('heading', { name: 'Задание создано' })).toBeInTheDocument()
    expect(loadDraft(INITIATOR.login, DRAFT_ID_1)).toBeNull()
    expect(loadDraft(INITIATOR.login, DRAFT_ID_2)).not.toBeNull()
    expect(screen.getByRole('link', { name: 'Перейти к заданию' })).toHaveAttribute(
      'href',
      `/tasks/${TASK_ID}`,
    )
  })

  it('200 (повтор ключа) тоже подтверждает создание и удаляет черновик', async () => {
    installFetchMock(() => jsonResponse(taskDetails(), 200))

    await renderForm()
    await readyForm()
    fireEvent.click(screen.getByRole('button', { name: 'Создать задание' }))

    expect(await screen.findByRole('heading', { name: 'Задание создано' })).toBeInTheDocument()
    expect(loadDraft(INITIATOR.login, DRAFT_ID_1)).toBeNull()
  })

  it('400 валидации сохраняет поля и ключ и позволяет исправить и повторить с тем же ключом', async () => {
    stubRandomUUID(['key-1'])
    let attempts = 0
    const fetchMock = installFetchMock(() => {
      attempts += 1
      if (attempts === 1) {
        return jsonResponse(
          errorBody('VALIDATION_ERROR', 'Проверьте поля формы', [
            { field: 'title', message: 'Название обязательно' },
          ]),
          400,
        )
      }
      return jsonResponse(taskDetails(), 201)
    })

    await renderForm()
    const titleInput = await readyForm()
    fireEvent.change(titleInput, { target: { value: '   ' } })
    fireEvent.click(screen.getByRole('button', { name: 'Создать задание' }))

    const alerts = await screen.findAllByRole('alert')
    expect(alerts.map((alert) => alert.textContent).join(' ')).toContain('Название обязательно')
    expect(alerts.map((alert) => alert.textContent).join(' ')).toContain('Проверьте поля формы')
    expect(loadDraft(INITIATOR.login, DRAFT_ID_1)?.idempotencyKey).toBe('key-1')

    fireEvent.change(titleInput, { target: { value: 'Исправленное название' } })
    fireEvent.click(screen.getByRole('button', { name: 'Создать задание' }))

    await waitFor(() => expect(postCalls(fetchMock)).toHaveLength(2))
    expect(idempotencyKeyOf(postCalls(fetchMock)[0])).toBe('key-1')
    expect(idempotencyKeyOf(postCalls(fetchMock)[1])).toBe('key-1')
    expect(postBodyOf(postCalls(fetchMock)[1]).title).toBe('Исправленное название')
    expect(await screen.findByRole('heading', { name: 'Задание создано' })).toBeInTheDocument()
  })

  it('409 конфликта показывает сообщение и сохраняет черновик с прежним ключом', async () => {
    stubRandomUUID(['key-1'])
    installFetchMock(() => jsonResponse(errorBody('IDEMPOTENCY_CONFLICT', 'Ключ уже использован с другими полями'), 409))

    await renderForm()
    const titleInput = await readyForm()
    fireEvent.change(titleInput, { target: { value: 'Конфликтное название' } })
    fireEvent.click(screen.getByRole('button', { name: 'Создать задание' }))

    expect(await screen.findByRole('alert')).toHaveTextContent('Ключ уже использован с другими полями')
    expect(loadDraft(INITIATOR.login, DRAFT_ID_1)).toMatchObject({
      title: 'Конфликтное название',
      idempotencyKey: 'key-1',
    })
  })

  it('ключ идемпотентности никогда не отображается в UI', async () => {
    installFetchMock()
    stubRandomUUID(['secret-key-42'])

    await renderForm()
    const titleInput = await readyForm()
    fireEvent.change(titleInput, { target: { value: 'Без ключа на экране' } })

    expect(screen.queryByText('secret-key-42')).not.toBeInTheDocument()
    expect(titleInput).toHaveValue('Без ключа на экране')
  })

  it('«Создать ещё» после успеха открывает новый черновик с новым draftId', async () => {
    const onCreateAnother = vi.fn()
    installFetchMock()
    stubRandomUUID(['key-1', 'next-draft-id'])

    await renderForm({ onCreateAnother })
    await readyForm()
    fireEvent.click(screen.getByRole('button', { name: 'Создать задание' }))
    expect(await screen.findByRole('heading', { name: 'Задание создано' })).toBeInTheDocument()

    fireEvent.click(screen.getByRole('button', { name: 'Создать ещё' }))
    expect(onCreateAnother).toHaveBeenCalledWith('next-draft-id')
  })

  it('исправленная копия предзаполняет поля и отправляет correctedFromTaskId с новым ключом', async () => {
    stubRandomUUID(['key-1'])
    const fetchMock = installFetchMock()

    await renderForm({
      initialCorrectedCopy: {
        correctedFromTaskId: TASK_ID,
        title: 'Исходное название',
        description: 'Исходное описание',
      },
    })

    expect(await readyForm()).toHaveValue('Исходное название')
    expect(screen.getByLabelText('Описание')).toHaveValue('Исходное описание')
    expect(screen.getByRole('note')).toHaveTextContent(`Исправленная копия задания ${TASK_ID}`)

    fireEvent.click(screen.getByRole('button', { name: 'Создать задание' }))
    await waitFor(() => expect(postCalls(fetchMock)).toHaveLength(1))
    expect(postBodyOf(postCalls(fetchMock)[0])).toMatchObject({
      title: 'Исходное название',
      description: 'Исходное описание',
      correctedFromTaskId: TASK_ID,
    })
    expect(idempotencyKeyOf(postCalls(fetchMock)[0])).toBe('key-1')
  })

  it('сохранённый черновик имеет приоритет над исходными полями копии', async () => {
    installFetchMock()
    saveDraft(INITIATOR.login, DRAFT_ID_1, {
      title: 'Название из хранилища',
      description: 'Описание из хранилища',
      idempotencyKey: 'stored-key',
      correctedFromTaskId: null,
      updatedAt: '2026-12-08T09:00:00Z',
    })

    await renderForm({
      initialCorrectedCopy: { correctedFromTaskId: TASK_ID, title: 'Исходное', description: 'Исходное' },
    })

    expect(await readyForm()).toHaveValue('Название из хранилища')
    expect(screen.queryByRole('note')).not.toBeInTheDocument()
  })

  it('явное удаление без неподтверждённой отправки проходит без предупреждения', async () => {
    const onDraftDeleted = vi.fn()
    installFetchMock()

    await renderForm({ onDraftDeleted })
    await readyForm()

    fireEvent.click(screen.getByRole('button', { name: 'Удалить черновик' }))
    expect(onDraftDeleted).toHaveBeenCalledTimes(1)
    expect(loadDraft(INITIATOR.login, DRAFT_ID_1)).toBeNull()
  })

  it('удаление до ответа сервера предупреждает о возможном созданном задании', async () => {
    const onDraftDeleted = vi.fn()
    installFetchMock(
      () =>
        new Promise<Response>(() => {
          // Ответ никогда не приходит: отправка остаётся неподтверждённой.
        }),
    )

    await renderForm({ onDraftDeleted })
    await readyForm()
    fireEvent.click(screen.getByRole('button', { name: 'Создать задание' }))
    expect(await screen.findByRole('button', { name: 'Отправка…' })).toBeDisabled()

    fireEvent.click(screen.getByRole('button', { name: 'Удалить черновик' }))
    expect(await screen.findByRole('alert')).toHaveTextContent('задание могло быть создано')
    expect(onDraftDeleted).not.toHaveBeenCalled()

    fireEvent.click(screen.getByRole('button', { name: 'Удалить, несмотря на риск' }))
    expect(onDraftDeleted).toHaveBeenCalledTimes(1)
    expect(loadDraft(INITIATOR.login, DRAFT_ID_1)).toBeNull()
  })

  it('после сетевого сбоя удаление тоже предупреждает о возможном созданном задании', async () => {
    installFetchMock(() => Promise.reject(new TypeError('fetch failed')))

    await renderForm()
    await readyForm()
    fireEvent.click(screen.getByRole('button', { name: 'Создать задание' }))
    expect((await screen.findAllByRole('alert')).map((a) => a.textContent).join(' ')).toContain('Сетевой сбой')

    fireEvent.click(screen.getByRole('button', { name: 'Удалить черновик' }))
    const alerts = await screen.findAllByRole('alert')
    expect(alerts.map((alert) => alert.textContent).join(' ')).toContain('задание могло быть создано')

    fireEvent.click(screen.getByRole('button', { name: 'Отмена' }))
    expect(screen.queryByText(/задание могло быть создано/)).not.toBeInTheDocument()
    expect(loadDraft(INITIATOR.login, DRAFT_ID_1)).not.toBeNull()
  })

  it('кнопка отправки заблокирована только на время запроса (UX, не защита)', async () => {
    installFetchMock(
      () =>
        new Promise<Response>((resolve) => {
          setTimeout(() => {
            resolve({ ok: true, status: 201, statusText: 'Created', json: async () => taskDetails() } as Response)
          }, 0)
        }),
    )

    await renderForm()
    await readyForm()
    const submitButton = screen.getByRole('button', { name: 'Создать задание' })
    expect(submitButton).toBeEnabled()

    fireEvent.click(submitButton)
    expect(await screen.findByRole('button', { name: 'Отправка…' })).toBeDisabled()
    expect(await screen.findByRole('heading', { name: 'Задание создано' })).toBeInTheDocument()
  })
})
