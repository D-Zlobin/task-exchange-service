import { fireEvent, render, screen, waitFor, within } from '@testing-library/react'
import { MemoryRouter, Route, Routes } from 'react-router-dom'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { AuthProvider } from '../../features/auth/AuthProvider'
import { InboundErrorDetailsPage } from '../../pages/InboundErrorDetailsPage'
import { meAuthenticated, stubFetchRoutes } from '../auth-helpers'
import { jsonResponse } from '../fetch-mock'
import {
  ERROR_ID_1,
  OPERATION_ID_1,
  OPERATOR,
  TASK_ID_1,
  inboundErrorActionError,
  inboundErrorDetails,
  inboundErrorDetailsRoute,
  inboundErrorRequestUrls,
} from './helpers'

function renderDetails(initialEntry = `/inbound-errors/${ERROR_ID_1}`) {
  return render(
    <MemoryRouter initialEntries={[initialEntry]}>
      <AuthProvider>
        <Routes>
          <Route path="/inbound-errors/:id" element={<InboundErrorDetailsPage />} />
        </Routes>
      </AuthProvider>
    </MemoryRouter>,
  )
}

function detailsUrls(fetchMock: ReturnType<typeof vi.fn>): string[] {
  return inboundErrorRequestUrls(fetchMock).filter((url) => url === `/api/operator/inbound-errors/${ERROR_ID_1}`)
}

beforeEach(() => {
  localStorage.clear()
})

afterEach(() => {
  vi.useRealTimers()
  vi.unstubAllGlobals()
})

describe('inbound-errors: карточка входящей ошибки', () => {
  it('показывает диагностику, очищенный payload, связанные идентификаторы и историю обработки', async () => {
    stubFetchRoutes(
      meAuthenticated(OPERATOR),
      inboundErrorDetailsRoute(ERROR_ID_1, () =>
        jsonResponse(
          inboundErrorDetails({
            processingHistory: [
              {
                at: '2026-12-08T10:00:00Z',
                actor: 'SYSTEM',
                action: 'RECEIVED',
                message: 'Сообщение сохранено как входящая ошибка',
                reason: null,
              },
              {
                at: '2026-12-08T10:05:00Z',
                actor: 'operator',
                action: 'REPROCESS_ATTEMPTED',
                message: 'Причина ещё не устранена',
                reason: null,
              },
            ],
          }),
        ),
      ),
    )

    renderDetails()

    expect(await screen.findByRole('heading', { name: 'Входящая ошибка' })).toBeInTheDocument()

    const diagnostics = screen.getByLabelText('Диагностика ошибки')
    expect(within(diagnostics).getByText('Открыта')).toBeInTheDocument()
    expect(within(diagnostics).getByText('Повреждённое сообщение')).toBeInTheDocument()
    expect(within(diagnostics).getByText('Сообщение не прошло валидацию схемы результата')).toBeInTheDocument()
    expect(
      within(diagnostics).getByText('Поле payload.resultId отсутствует или имеет неверный тип'),
    ).toBeInTheDocument()

    const linked = screen.getByLabelText('Связанные идентификаторы')
    expect(within(linked).getByText(ERROR_ID_1)).toBeInTheDocument()
    expect(within(linked).getByText(TASK_ID_1)).toBeInTheDocument()
    expect(within(linked).getByText(OPERATION_ID_1)).toBeInTheDocument()
    expect(within(linked).getByText('Не определён')).toBeInTheDocument()
    expect(within(linked).getByText('Не связано')).toBeInTheDocument()

    const payloadBlock = screen.getByLabelText('Очищенный payload')
    const payloadPre = payloadBlock.querySelector('pre')
    expect(payloadPre).not.toBeNull()
    expect(payloadPre!.textContent).toBe(
      JSON.stringify(
        { businessTaskId: TASK_ID_1, operationId: OPERATION_ID_1, outcome: 'SUCCESS' },
        null,
        2,
      ),
    )

    const history = screen.getByLabelText('История обработки')
    const entries = within(history).getByRole('list', { name: 'События обработки' })
    expect(within(entries).getByText('Получено')).toBeInTheDocument()
    expect(within(entries).getByText('Попытка повторной обработки')).toBeInTheDocument()
    expect(within(entries).getByText('Автор: SYSTEM')).toBeInTheDocument()
    expect(within(entries).getByText('Автор: operator')).toBeInTheDocument()
    expect(within(entries).getByText('Причина ещё не устранена')).toBeInTheDocument()
  })

  it('payload рендерится строго как форматированный JSON без посторонних данных', async () => {
    const sanitizedPayload = {
      businessTaskId: TASK_ID_1,
      payload: { total: 42, note: 'значение <script> не интерпретируется' },
    }
    stubFetchRoutes(
      meAuthenticated(OPERATOR),
      inboundErrorDetailsRoute(ERROR_ID_1, () => jsonResponse(inboundErrorDetails({ sanitizedPayload }))),
    )

    const { container } = renderDetails()

    await screen.findByRole('heading', { name: 'Входящая ошибка' })
    const payloadPre = container.querySelector('.task-block__payload')
    expect(payloadPre!.textContent).toBe(JSON.stringify(sanitizedPayload, null, 2))
    // Содержимое payload — текст, а не разметка
    expect(container.querySelector('script')).toBeNull()
    expect(screen.getByText(/значение <script> не интерпретируется/)).toBeInTheDocument()
  })

  it('отсутствующий sanitizedPayload показывается явной пометкой, а не пустым блоком', async () => {
    stubFetchRoutes(
      meAuthenticated(OPERATOR),
      inboundErrorDetailsRoute(ERROR_ID_1, () => jsonResponse(inboundErrorDetails({ sanitizedPayload: null }))),
    )

    renderDetails()

    const payloadBlock = await screen.findByLabelText('Очищенный payload')
    expect(within(payloadBlock).getByText('Payload не сохранён.')).toBeInTheDocument()
  })

  it('неаутентифицированное сообщение помечается запретом обработки в обход проверки', async () => {
    stubFetchRoutes(
      meAuthenticated(OPERATOR),
      inboundErrorDetailsRoute(ERROR_ID_1, () =>
        jsonResponse(
          inboundErrorDetails({
            errorClass: 'UNAUTHENTICATED',
            reprocessable: false,
            message: 'Сообщение без успешной технической аутентификации',
          }),
        ),
      ),
    )

    renderDetails()

    const diagnostics = await screen.findByLabelText('Диагностика ошибки')
    expect(within(diagnostics).getByText('Неаутентифицированное сообщение')).toBeInTheDocument()
    expect(
      within(diagnostics).getByText(/повторная обработка в обход проверки\s+запрещена/),
    ).toBeInTheDocument()
  })

  it('ошибка чтения карточки показывается явно с серверным сообщением и повтором', async () => {
    let attempts = 0
    const fetchMock = stubFetchRoutes(
      meAuthenticated(OPERATOR),
      inboundErrorDetailsRoute(ERROR_ID_1, () => {
        attempts += 1
        return attempts === 1
          ? inboundErrorActionError(
              404,
              'NOT_FOUND',
              'Входящая ошибка не найдена',
              `/api/operator/inbound-errors/${ERROR_ID_1}`,
            )
          : jsonResponse(inboundErrorDetails())
      }),
    )

    renderDetails()

    const alert = await screen.findByRole('alert')
    expect(alert).toHaveTextContent('Входящая ошибка не найдена')
    expect(screen.queryByLabelText('Очищенный payload')).not.toBeInTheDocument()

    fireEvent.click(screen.getByRole('button', { name: 'Повторить загрузку' }))
    expect(await screen.findByLabelText('Очищенный payload')).toBeInTheDocument()
    expect(detailsUrls(fetchMock)).toHaveLength(2)
  })

  it('показывает состояние загрузки до ответа сервера', async () => {
    let resolveDetails: ((response: Response) => void) | null = null
    stubFetchRoutes(
      meAuthenticated(OPERATOR),
      inboundErrorDetailsRoute(
        ERROR_ID_1,
        () =>
          new Promise<Response>((resolve) => {
            resolveDetails = resolve
          }),
      ),
    )

    renderDetails()

    expect(await screen.findByText('Загрузка входящей ошибки…')).toBeInTheDocument()
    resolveDetails!(jsonResponse(inboundErrorDetails()))
    expect(await screen.findByRole('heading', { name: 'Входящая ошибка' })).toBeInTheDocument()
  })

  it('отсутствующий идентификатор в адресе показывает понятное пустое состояние', async () => {
    const fetchMock = stubFetchRoutes(meAuthenticated(OPERATOR))

    render(
      <MemoryRouter initialEntries={['/inbound-errors/']}>
        <AuthProvider>
          <Routes>
            <Route path="/inbound-errors/" element={<InboundErrorDetailsPage />} />
          </Routes>
        </AuthProvider>
      </MemoryRouter>,
    )

    expect(await screen.findByText('Карточка входящей ошибки')).toBeInTheDocument()
    expect(
      screen.getByText('В адресе отсутствует идентификатор ошибки. Откройте запись из реестра.'),
    ).toBeInTheDocument()
    await waitFor(() => expect(inboundErrorRequestUrls(fetchMock)).toHaveLength(0))
  })
})
