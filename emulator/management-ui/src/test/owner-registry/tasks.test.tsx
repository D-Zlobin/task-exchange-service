import { fireEvent, screen, within } from '@testing-library/react'
import { describe, expect, it } from 'vitest'
import {
  apiErrorResponse,
  consoleDataHandler,
  currentLocation,
  jsonResponse,
  pageOf,
  renderConsole,
  requestedUrls,
  stubFetch,
  TASK_ID_A,
  TASK_ID_B,
  taskSummary,
} from '../console-harness'

const TWO_TASKS = pageOf([
  taskSummary(TASK_ID_A, { title: 'Первое задание', status: 'EXECUTION_SUCCEEDED', operationsTotal: 3, executionsTotal: 1 }),
  taskSummary(TASK_ID_B, { title: 'Второе задание', status: 'ACCEPTED', operationsTotal: 1, executionsTotal: 0 }),
])

function renderTasks(data: Parameters<typeof consoleDataHandler>[0], path = '/tasks') {
  const calls = stubFetch(consoleDataHandler(data))
  renderConsole(path)
  return calls
}

describe('реестр внешних заданий (WP-02-11)', () => {
  it('показывает таблицу заданий с состоянием, счётчиками и ссылками на карточки', async () => {
    renderTasks({ tasks: TWO_TASKS })

    const table = await screen.findByRole('table')
    const body = within(table)
    expect(body.getByText('Первое задание')).toBeInTheDocument()
    expect(body.getByText('Второе задание')).toBeInTheDocument()
    expect(body.getByText('Исполнено успешно')).toBeInTheDocument()
    expect(body.getByText('Принято')).toBeInTheDocument()
    expect(screen.getByRole('link', { name: TASK_ID_A })).toHaveAttribute('href', `/tasks/${TASK_ID_A}`)
    expect(screen.getByRole('link', { name: TASK_ID_B })).toHaveAttribute('href', `/tasks/${TASK_ID_B}`)
  })

  it('поиск по businessTaskId обновляет URL и отправляет query-параметр', async () => {
    const calls = renderTasks({ tasks: TWO_TASKS })

    await screen.findByRole('table')
    fireEvent.change(screen.getByLabelText('Поиск по businessTaskId'), { target: { value: '1111' } })
    fireEvent.click(screen.getByRole('button', { name: 'Найти' }))

    expect(currentLocation()).toContain('query=1111')
    expect(requestedUrls(calls).some((url) => url.includes('query=1111'))).toBe(true)
  })

  it('фильтр по внешнему состоянию отправляется параметром status', async () => {
    const calls = renderTasks({ tasks: TWO_TASKS })

    await screen.findByRole('table')
    fireEvent.change(screen.getByLabelText('Внешнее состояние'), { target: { value: 'ACCEPTED' } })

    expect(currentLocation()).toContain('status=ACCEPTED')
    expect(requestedUrls(calls).some((url) => url.includes('status=ACCEPTED'))).toBe(true)
  })

  it('сортировка по заголовку столбца переключает направление и сбрасывает страницу', async () => {
    const calls = renderTasks({ tasks: TWO_TASKS })

    await screen.findByRole('table')
    fireEvent.click(screen.getByRole('button', { name: /Создано/ }))
    expect(currentLocation()).toContain('sort=createdAt%2Casc')
    expect(requestedUrls(calls).some((url) => url.includes('sort=createdAt%2Casc'))).toBe(true)

    await screen.findByRole('table')
    fireEvent.click(screen.getByRole('button', { name: /Создано/ }))
    expect(currentLocation()).toContain('sort=createdAt%2Cdesc')
    expect(requestedUrls(calls).some((url) => url.includes('sort=createdAt%2Cdesc'))).toBe(true)
  })

  it('состояние фильтров и страницы восстанавливается из URL при прямом открытии', async () => {
    const calls = renderTasks({ tasks: TWO_TASKS }, '/tasks?query=1111&status=ACCEPTED&page=1')

    await screen.findByRole('table')
    expect(screen.getByLabelText('Поиск по businessTaskId')).toHaveValue('1111')
    expect(screen.getByLabelText('Внешнее состояние')).toHaveValue('ACCEPTED')
    expect(requestedUrls(calls).some((url) => url.includes('query=1111'))).toBe(true)
    expect(requestedUrls(calls).some((url) => url.includes('status=ACCEPTED'))).toBe(true)
    expect(requestedUrls(calls).some((url) => url.includes('page=1'))).toBe(true)
  })

  it('пагинация: кнопка «Вперёд» переводит на вторую страницу, «Назад» на первой отключена', async () => {
    const items = Array.from({ length: 11 }, (_, index) =>
      taskSummary(`11111111-2222-3333-4444-55555555${String(index).padStart(4, '0')}`),
    )
    const calls = renderTasks({ tasks: pageOf(items, { size: 10, totalElements: 11, totalPages: 2 }) })

    await screen.findByRole('table')
    const forward = screen.getByRole('button', { name: 'Вперёд' })
    const back = screen.getByRole('button', { name: 'Назад' })
    expect(back).toBeDisabled()
    expect(screen.getByText(/Страница 1 из 2/)).toBeInTheDocument()

    fireEvent.click(forward)
    expect(currentLocation()).toContain('page=1')
    expect(await screen.findByText(/Страница 2 из 2/)).toBeInTheDocument()
    expect(requestedUrls(calls).some((url) => url.includes('page=1'))).toBe(true)
    expect(screen.getByRole('button', { name: 'Вперёд' })).toBeDisabled()
  })

  it('пустой реестр без фильтров честно сообщает об отсутствии заданий', async () => {
    renderTasks({ tasks: pageOf([]) })

    expect(await screen.findByText(/пока отсутствуют/)).toBeInTheDocument()
    expect(screen.queryByRole('table')).not.toBeInTheDocument()
  })

  it('пустая выборка по фильтрам не маскируется общим пустым состоянием', async () => {
    renderTasks({ tasks: pageOf([], { totalElements: 0, totalPages: 0 }) }, '/tasks?status=ACCEPTED')

    expect(await screen.findByText(/По заданным поиску и фильтру задания не найдены/)).toBeInTheDocument()
  })

  it('ошибка чтения показывает блок с повтором; повтор перечитывает реестр', async () => {
    let attempts = 0
    const calls = stubFetch(async (url) => {
      if (url === '/management/api/me') {
        return jsonResponse({ login: 'owner' })
      }
      if (url.startsWith('/management/api/tasks')) {
        attempts += 1
        if (attempts === 1) {
          return Promise.reject(new TypeError('fetch failed'))
        }
        return jsonResponse(TWO_TASKS)
      }
      return apiErrorResponse(404, 'NOT_FOUND', url, url)
    })
    renderConsole('/tasks')

    expect(await screen.findByRole('alert')).toHaveTextContent('Сетевой сбой')
    fireEvent.click(screen.getByRole('button', { name: 'Повторить' }))

    expect(await screen.findByRole('table')).toBeInTheDocument()
    expect(attempts).toBe(2)
    expect(calls.length).toBeGreaterThan(0)
  })

  it('в реестре нет редактирующих элементов: только поиск, фильтр, сортировка и пагинация', async () => {
    renderTasks({ tasks: TWO_TASKS })

    await screen.findByRole('table')
    for (const button of screen.getAllByRole('button')) {
      expect(button.textContent).not.toMatch(/редакт|удалить|создать задание|сменить пресет|достав/i)
    }
  })
})
