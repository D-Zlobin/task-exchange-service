import { act, fireEvent, screen } from '@testing-library/react'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { meAuthenticated, stubFetchRoutes, errorBody } from '../auth-helpers'
import { jsonResponse } from '../fetch-mock'
import { renderAppAt } from '../render-app'
import {
  INITIATOR,
  TASK_ID_1,
  listRequestUrls,
  taskListRoute,
} from '../initiator-tasks/helpers'
import {
  OPERATOR,
  operatorRequestUrls,
  operatorTaskDetails,
  operatorTaskDetailsRoute,
  operatorTaskOperationsRoute,
  operatorTaskResultsRoute,
} from '../operator-tasks/helpers'

beforeEach(() => {
  localStorage.clear()
})

afterEach(() => {
  vi.useRealTimers()
  vi.unstubAllGlobals()
})

/**
 * Ошибки сессии на чтении данных (П02, П19): истёкшая серверная сессия
 * (401 UNAUTHORIZED) на любом чтении показывается явным блоком ошибки из
 * контракта, а не подменяется пустым списком, не оставляет устаревшие данные
 * и не сбрасывает шапку сессии. Клиент не подделывает анонимность.
 */
describe('S06-WP06-04: истёкшая сессия на чтении данных (П02)', () => {
  it('S06-WP06-04-09: 401 на реестре инициатора — явная ошибка, повтор перечитывает тот же запрос', async () => {
    const fetchMock = stubFetchRoutes(
      meAuthenticated(INITIATOR),
      taskListRoute(() => jsonResponse(errorBody(401, 'UNAUTHORIZED', 'Требуется вход в систему', '/api/tasks'), 401)),
    )

    renderAppAt('/tasks')

    const alert = await screen.findByRole('alert')
    expect(alert).toHaveTextContent('Требуется вход в систему')
    expect(alert).toHaveTextContent('Код ошибки: UNAUTHORIZED')
    expect(screen.queryByText('Пока нет данных')).not.toBeInTheDocument()
    expect(screen.queryByRole('link', { name: 'Выгрузка реестра' })).not.toBeInTheDocument()
    // Шапка не сбрасывает сессию по ошибке чтения: пользователь остаётся виден.
    expect(screen.getByText(INITIATOR.displayName!)).toBeInTheDocument()

    fireEvent.click(screen.getByRole('button', { name: 'Повторить загрузку' }))

    await screen.findByRole('alert')
    expect(listRequestUrls(fetchMock).filter((url) => url.startsWith('/api/tasks?'))).toHaveLength(2)
    expect(screen.getByRole('alert')).toHaveTextContent('Код ошибки: UNAUTHORIZED')
  })

  it('S06-WP06-04-10: 401 при опросе карточки оператора заменяет данные явной ошибкой без подмены', async () => {
    vi.useFakeTimers()
    let detailReads = 0
    const fetchMock = stubFetchRoutes(
      meAuthenticated(OPERATOR),
      operatorTaskDetailsRoute(TASK_ID_1, () => {
        detailReads += 1
        if (detailReads === 1) {
          return jsonResponse(operatorTaskDetails())
        }
        return jsonResponse(
          errorBody(401, 'UNAUTHORIZED', 'Требуется вход в систему', `/api/operator/tasks/${TASK_ID_1}`),
          401,
        )
      }),
      operatorTaskOperationsRoute(TASK_ID_1),
      operatorTaskResultsRoute(TASK_ID_1),
    )

    renderAppAt(`/operator/tasks/${TASK_ID_1}`)

    await act(async () => {
      await vi.advanceTimersByTimeAsync(0)
    })
    expect(screen.getAllByText('Выгрузка реестра').length).toBeGreaterThan(0)

    await act(async () => {
      await vi.advanceTimersByTimeAsync(5000)
    })

    const alert = screen.getByRole('alert')
    expect(alert).toHaveTextContent('Требуется вход в систему')
    expect(alert).toHaveTextContent('Код ошибки: UNAUTHORIZED')
    // Устаревшая карточка не остаётся на экране рядом с ошибкой.
    expect(screen.queryAllByText('Выгрузка реестра')).toHaveLength(0)
    expect(screen.getByText(OPERATOR.displayName!)).toBeInTheDocument()
    expect(
      operatorRequestUrls(fetchMock).filter((url) => url === `/api/operator/tasks/${TASK_ID_1}`),
    ).toHaveLength(2)
  })
})
