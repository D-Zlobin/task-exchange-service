import { fireEvent, screen } from '@testing-library/react'
import { describe, expect, it } from 'vitest'
import {
  consoleDataHandler,
  executionEntry,
  OPERATION_ID_1,
  OPERATION_ID_2,
  OPERATION_ID_3,
  operationEntry,
  pageOf,
  renderConsole,
  requestedUrls,
  stubFetch,
  TASK_ID_A,
  taskDetail,
} from '../console-harness'

/**
 * S06-WP06-05-02. Кросс-страничная согласованность независимого учёта
 * (docs/spec/04-emulator-contract.md §«Правила контракта»: каждый входящий запрос
 * создаёт отдельную запись операции; бизнес-исполнение одного business_task_id
 * выполняется не более одного раза; счётчик исполнений эмулятора независим —
 * П15.2–П15.3, П16.4): карточка задания, журнал операций и журнал исполнений
 * в одном сеансе показывают согласованную картину — три операции с разными
 * operationId относятся к одному businessTaskId и ровно одному фактическому
 * исполнению.
 */

const THREE_OPERATIONS_ONE_EXECUTION = pageOf([
  operationEntry(OPERATION_ID_1, TASK_ID_A, { receivedAt: '2026-12-08T10:15:30Z' }),
  operationEntry(OPERATION_ID_2, TASK_ID_A, {
    receivedAt: '2026-12-08T10:16:30Z',
    outcome: 'TEMPORARY_ERROR',
  }),
  operationEntry(OPERATION_ID_3, TASK_ID_A, {
    receivedAt: '2026-12-08T10:17:30Z',
    outcome: 'ACCEPTED',
  }),
])

const ONE_EXECUTION = pageOf([executionEntry(7, TASK_ID_A, { occurredAt: '2026-12-08T10:16:00Z' })])

describe('S06-WP06-05-02: одно бизнес-исполнение при нескольких операциях (контракт §правила, П15.2–П15.3)', () => {
  it('карточка задания, журнал операций и журнал исполнений согласованы: 3 операции → 1 исполнение в одном сеансе', async () => {
    const calls = stubFetch(
      consoleDataHandler({
        taskDetail: taskDetail(TASK_ID_A, { operationsTotal: 3, executionsTotal: 1 }),
        operations: THREE_OPERATIONS_ONE_EXECUTION,
        executions: ONE_EXECUTION,
      }),
    )
    renderConsole(`/tasks/${TASK_ID_A}`)

    // Карточка: внешние счётчики задания показывают 3 операции и 1 исполнение
    await screen.findByRole('heading', { name: 'Карточка внешнего задания' })
    await screen.findByText('Описание внешнего задания')
    const card = document.querySelector('.state-view') as HTMLElement
    expect(card).toHaveTextContent('3')
    expect(card).toHaveTextContent('1')
    expect(card).toHaveTextContent('Успешное исполнение')
    expect(card).toHaveTextContent('#7')
    expect(requestedUrls(calls)).toContain(`/management/api/tasks/${TASK_ID_A}`)

    // Журнал операций: три записи с разными operationId одного businessTaskId
    fireEvent.click(screen.getByRole('link', { name: 'Операции по этому businessTaskId' }))
    expect(await screen.findByRole('heading', { name: 'Журнал входящих операций' })).toBeInTheDocument()
    expect(await screen.findByRole('table')).toBeInTheDocument()
    expect(screen.getByLabelText('Фильтр по businessTaskId')).toHaveValue(TASK_ID_A)
    const operationRows = document.querySelectorAll('tbody tr')
    expect(operationRows).toHaveLength(3)
    for (const row of operationRows) {
      expect(row).toHaveTextContent(TASK_ID_A)
    }
    expect(screen.getByText(OPERATION_ID_1)).toBeInTheDocument()
    expect(screen.getByText(OPERATION_ID_2)).toBeInTheDocument()
    expect(screen.getByText(OPERATION_ID_3)).toBeInTheDocument()
    expect(
      screen.getByText(/несколько строк журнала с разными operationId ссылаются на один и тот же businessTaskId и одно фактическое исполнение/),
    ).toBeInTheDocument()

    // Журнал исполнений: ровно одна запись с фактическим исходом
    fireEvent.click(screen.getByRole('link', { name: 'Исполнения' }))
    expect(await screen.findByRole('heading', { name: 'Журнал бизнес-исполнений' })).toBeInTheDocument()
    expect(await screen.findByRole('table')).toBeInTheDocument()
    const executionRows = document.querySelectorAll('tbody tr')
    expect(executionRows).toHaveLength(1)
    expect(executionRows[0]).toHaveTextContent(TASK_ID_A)
    expect(executionRows[0]).toHaveTextContent('#7')
    expect(executionRows[0]).toHaveTextContent('Успешное исполнение')
    expect(
      screen.getByText(/на один businessTaskId приходится не более одной записи/),
    ).toBeInTheDocument()

    // Все чтения сеанса — только под /management/api/
    expect(requestedUrls(calls).every((url) => url.startsWith('/management/api/'))).toBe(true)
  })
})
