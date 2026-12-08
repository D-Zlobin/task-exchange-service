import { fireEvent, screen, within } from '@testing-library/react'
import { describe, expect, it } from 'vitest'
import { resultHighlightPath } from '../../features/result-release/highlight'
import {
  apiErrorResponse,
  auditEntry,
  consoleDataHandler,
  currentLocation,
  jsonResponse,
  pageOf,
  renderConsole,
  requestedUrls,
  resultEntry,
  stubFetch,
} from '../console-harness'

const RESULT_A = '10000000-0000-4000-8000-00000000000a'
const RESULT_B = '10000000-0000-4000-8000-00000000000b'

const AUDIT_PAGE = pageOf([
  auditEntry(4, {
    action: 'RESULT_DELIVERED',
    actor: 'SYSTEM',
    actorKind: 'SYSTEM',
    scenario: null,
    resultIds: [RESULT_A],
    occurredAt: '2026-12-08T10:20:00Z',
  }),
  auditEntry(3, {
    action: 'RESULTS_RELEASED',
    scenario: null,
    resultIds: [RESULT_B, RESULT_A, RESULT_B],
    occurredAt: '2026-12-08T10:19:00Z',
  }),
  auditEntry(2, {
    action: 'CORRECTED_RESULT_CREATED',
    scenario: null,
    resultIds: [RESULT_B],
    occurredAt: '2026-12-08T10:18:00Z',
  }),
  auditEntry(1, {
    action: 'SCENARIO_CHANGED',
    scenario: 'MANUAL_RESULT_DELIVERY',
    occurredAt: '2026-12-08T10:17:00Z',
  }),
])

function renderAudit(data: Parameters<typeof consoleDataHandler>[0], path = '/audit') {
  const calls = stubFetch(consoleDataHandler(data))
  renderConsole(path)
  return calls
}

function auditListCalls(calls: { url: string }[]): string[] {
  return requestedUrls(calls).filter((url) => url.startsWith('/management/api/audit'))
}

function rowOf(text: string): HTMLElement {
  const row = screen.getAllByRole('row').find((item) => item.textContent?.includes(text))
  if (!row) throw new Error(`Строка аудита с «${text}» не найдена`)
  return row
}

describe('внешний аудит действий в консоли владельца (WP-04-14)', () => {
  it('показывает записи всех типов с автором USER/SYSTEM, временем, пресетом и ссылками на результаты', async () => {
    renderAudit({ audit: AUDIT_PAGE })

    expect(
      await screen.findByRole('heading', { name: 'Внешний аудит действий' }),
    ).toBeInTheDocument()
    const table = await screen.findByRole('table')
    const body = within(table)

    // все четыре типа записей журнала
    expect(body.getByText('Смена пресета')).toBeInTheDocument()
    expect(body.getByText('Создан исправленный результат')).toBeInTheDocument()
    expect(body.getByText('Ручная доставка результатов')).toBeInTheDocument()
    expect(body.getByText('Автоматическая доставка результата')).toBeInTheDocument()

    // авторы: владелец (USER) и система (SYSTEM) различимы
    expect(body.getAllByText('Владелец')).toHaveLength(3)
    expect(body.getByText('Система')).toBeInTheDocument()
    expect(body.getByText('SYSTEM')).toBeInTheDocument()
    expect(body.getAllByText('owner')).toHaveLength(3)

    // время действия в UTC
    expect(body.getByText('2026-12-08 10:20:00 UTC')).toBeInTheDocument()

    // пресет показан у смены пресета, у остальных действий — прочерк
    const scenarioRow = rowOf('#1')
    expect(within(scenarioRow).getByText('Ручная доставка результатов владельцем')).toBeInTheDocument()
    expect(within(scenarioRow).getByText('MANUAL_RESULT_DELIVERY')).toBeInTheDocument()
    expect(within(rowOf('#2')).getByText('—', { selector: 'td' })).toBeInTheDocument()

    // resultIds ведут в журнал результатов с подсветкой записи
    const createdLinks = within(rowOf('#2')).getAllByRole('link', { name: RESULT_B })
    expect(createdLinks).toHaveLength(1)
    expect(createdLinks[0]).toHaveAttribute('href', resultHighlightPath(RESULT_B))
    expect(within(rowOf('#4')).getByRole('link', { name: RESULT_A })).toHaveAttribute(
      'href',
      resultHighlightPath(RESULT_A),
    )

    // ручная доставка сохраняет порядок команды, намеренный повтор помечен дублем
    const releaseLinks = within(rowOf('#3')).getAllByRole('link')
    expect(releaseLinks.map((link) => link.textContent)).toEqual([RESULT_B, RESULT_A, RESULT_B])
    expect(within(rowOf('#3')).getByText('— дубль')).toBeInTheDocument()
  })

  it('фильтр по действию отправляется параметром action и сбрасывает страницу', async () => {
    const calls = renderAudit({ audit: AUDIT_PAGE })

    await screen.findByRole('table')
    expect(auditListCalls(calls)[0]).toContain('sort=occurredAt%2Cdesc')
    expect(auditListCalls(calls)[0]).toContain('size=10')

    fireEvent.change(screen.getByLabelText('Действие'), { target: { value: 'RESULTS_RELEASED' } })

    const urls = auditListCalls(calls)
    expect(urls[urls.length - 1]).toContain('action=RESULTS_RELEASED')
    expect(urls[urls.length - 1]).toContain('page=0')
  })

  it('фильтр действия предустанавливается из URL', async () => {
    const calls = renderAudit({ audit: AUDIT_PAGE }, '/audit?action=SCENARIO_CHANGED')

    await screen.findByRole('table')
    expect(screen.getByLabelText('Действие')).toHaveValue('SCENARIO_CHANGED')
    expect(auditListCalls(calls)[0]).toContain('action=SCENARIO_CHANGED')
  })

  it('сортировка по контрактным полям и пагинация отправляются параметрами', async () => {
    const items = Array.from({ length: 11 }, (_, index) => auditEntry(index + 1))
    const calls = renderAudit({
      audit: pageOf(items, { size: 10, totalElements: 11, totalPages: 2 }),
    })

    await screen.findByRole('table')
    fireEvent.click(screen.getByRole('button', { name: /Запись/ }))
    expect(auditListCalls(calls).some((url) => url.includes('sort=auditId%2Casc'))).toBe(true)

    await screen.findByRole('table')
    fireEvent.click(screen.getByRole('button', { name: /Автор/ }))
    expect(auditListCalls(calls).some((url) => url.includes('sort=actor%2Casc'))).toBe(true)

    await screen.findByRole('table')
    fireEvent.click(screen.getByRole('button', { name: 'Вперёд' }))
    expect(await screen.findByText(/Страница 2 из 2/)).toBeInTheDocument()
    expect(auditListCalls(calls).some((url) => url.includes('page=1'))).toBe(true)
  })

  it('пустой журнал честно сообщает об отсутствии действий', async () => {
    renderAudit({ audit: pageOf([]) })

    expect(
      await screen.findByText(/действий владельца и автоматических доставок ещё не зафиксировано/),
    ).toBeInTheDocument()
    expect(screen.queryByRole('table')).not.toBeInTheDocument()
  })

  it('пустая выборка по фильтру отличима от пустого журнала', async () => {
    renderAudit({ audit: pageOf([]) }, '/audit?action=RESULT_DELIVERED')

    expect(await screen.findByText(/По заданным фильтрам записи аудита не найдены/)).toBeInTheDocument()
  })

  it('ошибка чтения не подменяется пустым журналом; повтор восстанавливает записи', async () => {
    let attempts = 0
    stubFetch(async (url) => {
      if (url === '/management/api/me') {
        return jsonResponse({ login: 'owner' })
      }
      if (url.startsWith('/management/api/audit')) {
        attempts += 1
        if (attempts === 1) {
          return Promise.reject(new TypeError('fetch failed'))
        }
        return jsonResponse(AUDIT_PAGE)
      }
      return apiErrorResponse(404, 'NOT_FOUND', url, url)
    })
    renderConsole('/audit')

    expect(await screen.findByRole('alert')).toHaveTextContent('Сетевой сбой')
    expect(screen.queryByText(/ещё не зафиксировано/)).not.toBeInTheDocument()

    fireEvent.click(screen.getByRole('button', { name: 'Повторить' }))

    expect(await screen.findByRole('table')).toBeInTheDocument()
    expect(attempts).toBe(2)
  })

  it('аудит доступен только для чтения: нет изменяющих элементов и запросов', async () => {
    const calls = renderAudit({ audit: AUDIT_PAGE })

    await screen.findByRole('table')
    expect(screen.queryByRole('textbox')).not.toBeInTheDocument()
    expect(screen.queryByRole('checkbox')).not.toBeInTheDocument()
    for (const button of screen.getAllByRole('button')) {
      expect(button.textContent).not.toMatch(/создать|редакт|изменить|удалить|доставить|выпустить/i)
    }
    expect(calls.length).toBeGreaterThan(0)
    for (const call of calls) {
      expect(call.init?.method ?? 'GET').toBe('GET')
    }
    expect(screen.getByText(/основной backend авторство\s+подменить не может/)).toBeInTheDocument()
  })

  it('ссылка resultId открывает журнал результатов и подсвечивает запись', async () => {
    stubFetch(
      consoleDataHandler({
        audit: pageOf([
          auditEntry(1, { action: 'CORRECTED_RESULT_CREATED', scenario: null, resultIds: [RESULT_A] }),
        ]),
        results: pageOf([resultEntry(1, RESULT_A)]),
      }),
    )
    renderConsole('/audit')

    const table = await screen.findByRole('table')
    fireEvent.click(within(table).getByRole('link', { name: RESULT_A }))

    expect(currentLocation()).toBe(`/results?highlightResultId=${RESULT_A}`)
    expect(
      await screen.findByRole('heading', { name: 'Журнал результатов и доставок' }),
    ).toBeInTheDocument()
    expect(await screen.findByText(/подсвечены в журнале/)).toBeInTheDocument()
    const resultRow = screen
      .getAllByRole('row')
      .find((item) => item.textContent?.includes(RESULT_A))
    expect(resultRow).toBeDefined()
    expect(resultRow?.className).toContain('data-table__row--highlighted')
  })
})
