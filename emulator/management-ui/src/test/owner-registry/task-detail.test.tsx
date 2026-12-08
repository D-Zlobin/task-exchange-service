import { fireEvent, screen } from '@testing-library/react'
import { describe, expect, it } from 'vitest'
import {
  apiErrorResponse,
  consoleDataHandler,
  jsonResponse,
  pageOf,
  renderConsole,
  requestedUrls,
  stubFetch,
  TASK_ID_A,
  taskDetail,
} from '../console-harness'

describe('карточка внешнего задания (WP-02-11)', () => {
  it('показывает внешнее состояние, счётчики операций/исполнений и фактический исход', async () => {
    const calls = stubFetch(consoleDataHandler({ taskDetail: taskDetail(TASK_ID_A) }))
    renderConsole(`/tasks/${TASK_ID_A}`)

    expect(await screen.findByText('Описание внешнего задания')).toBeInTheDocument()
    const view = document.querySelector('.state-view')
    expect(view).toHaveTextContent(TASK_ID_A)
    expect(view).toHaveTextContent('Исполнено успешно')
    expect(view).toHaveTextContent('2')
    expect(view).toHaveTextContent('1')
    expect(view).toHaveTextContent('Успешное исполнение')
    expect(view).toHaveTextContent('#7')
    expect(requestedUrls(calls)).toContain(`/management/api/tasks/${TASK_ID_A}`)
  })

  it('не показывает внутренний статус очереди основного приложения', async () => {
    stubFetch(consoleDataHandler({ taskDetail: taskDetail(TASK_ID_A) }))
    renderConsole(`/tasks/${TASK_ID_A}`)

    await screen.findByRole('heading', { name: 'Карточка внешнего задания' })
    expect(screen.queryByText(/очередь/i)).not.toBeInTheDocument()
  })

  it('при отсутствии исполнения честно сообщает, что фактического исхода ещё нет', async () => {
    stubFetch(
      consoleDataHandler({
        taskDetail: taskDetail(TASK_ID_A, {
          status: 'ACCEPTED',
          operationsTotal: 3,
          executionsTotal: 0,
          execution: null,
        }),
      }),
    )
    renderConsole(`/tasks/${TASK_ID_A}`)

    const view = await screen.findByText('Бизнес-исполнение ещё не выполнялось — записи о фактическом исходе нет.')
    expect(view).toBeInTheDocument()
  })

  it('прямая ссылка из карточки открывает журнал операций с предустановленным фильтром businessTaskId', async () => {
    const calls = stubFetch(consoleDataHandler({ taskDetail: taskDetail(TASK_ID_A) }))
    renderConsole(`/tasks/${TASK_ID_A}`)

    const link = await screen.findByRole('link', { name: 'Операции по этому businessTaskId' })
    expect(link).toHaveAttribute('href', `/operations?businessTaskId=${TASK_ID_A}`)
    fireEvent.click(link)

    expect(await screen.findByRole('heading', { name: 'Журнал входящих операций' })).toBeInTheDocument()
    expect(screen.getByLabelText('Фильтр по businessTaskId')).toHaveValue(TASK_ID_A)
    expect(requestedUrls(calls).some((url) => url.includes(`businessTaskId=${TASK_ID_A}`))).toBe(true)
  })

  it('404 показывается ошибкой без подмены пустым состоянием; повтор перечитывает карточку', async () => {
    let attempts = 0
    stubFetch(async (url) => {
      if (url === '/management/api/me') {
        return jsonResponse({ login: 'owner' })
      }
      if (url.startsWith('/management/api/tasks/')) {
        attempts += 1
        if (attempts === 1) {
          return apiErrorResponse(404, 'EXTERNAL_TASK_NOT_FOUND', 'Внешнее задание не найдено', url)
        }
        return jsonResponse(taskDetail(TASK_ID_A))
      }
      return apiErrorResponse(404, 'NOT_FOUND', url, url)
    })
    renderConsole(`/tasks/${TASK_ID_A}`)

    const alert = await screen.findByRole('alert')
    expect(alert).toHaveTextContent('EXTERNAL_TASK_NOT_FOUND')
    expect(screen.queryByText(/ещё не выполнялось/)).not.toBeInTheDocument()

    fireEvent.click(screen.getByRole('button', { name: 'Повторить' }))
    expect(await screen.findByText('Описание внешнего задания')).toBeInTheDocument()
    expect(attempts).toBe(2)
  })

  it('карточка читается ровно один раз, без дублей запросов', async () => {
    const calls = stubFetch(consoleDataHandler({ taskDetail: taskDetail(TASK_ID_A) }))
    renderConsole(`/tasks/${TASK_ID_A}`)

    await screen.findByText('Описание внешнего задания')
    expect(requestedUrls(calls).filter((url) => url.startsWith('/management/api/tasks/'))).toHaveLength(1)
  })

  it('на карточке нет редактирующих элементов управления', async () => {
    stubFetch(consoleDataHandler({ taskDetail: taskDetail(TASK_ID_A) }))
    renderConsole(`/tasks/${TASK_ID_A}`)

    await screen.findByText('Описание внешнего задания')
    expect(screen.queryByRole('combobox')).not.toBeInTheDocument()
    for (const button of screen.getAllByRole('button')) {
      expect(button.textContent).not.toMatch(/редакт|изменить|создать|повторить исполнение|достав/i)
    }
  })

  it('пустая выборка после перехода показывает пустое состояние фильтра, а не ошибку', async () => {
    stubFetch(
      consoleDataHandler({
        taskDetail: taskDetail(TASK_ID_A),
        operations: pageOf([]),
      }),
    )
    renderConsole(`/tasks/${TASK_ID_A}`)

    fireEvent.click(await screen.findByRole('link', { name: 'Операции по этому businessTaskId' }))
    expect(await screen.findByText(/По заданным фильтрам операции не найдены/)).toBeInTheDocument()
    expect(screen.queryByRole('alert')).not.toBeInTheDocument()
  })
})
