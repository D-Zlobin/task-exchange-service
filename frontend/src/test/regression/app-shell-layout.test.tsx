import { readFileSync } from 'node:fs'
import { screen, within } from '@testing-library/react'
import { afterEach, describe, expect, it, vi } from 'vitest'
import { meAuthenticated, stubFetchRoutes } from '../auth-helpers'
import { renderAppAt } from '../render-app'
import {
  INITIATOR,
  TASK_ID_1,
  taskDetailsRoute,
  taskHistoryRoute,
  taskListRoute,
} from '../initiator-tasks/helpers'
import {
  OPERATOR,
  operatorTaskDetailsRoute,
  operatorTaskListRoute,
  operatorTaskOperationsRoute,
  operatorTaskResultsRoute,
} from '../operator-tasks/helpers'
import { MANAGER } from '../inbound-errors/helpers'
import { dashboardRoute } from '../manager-dashboard/helpers'

function expectNoFixedWidthInlineStyles(scope: ParentNode) {
  const styled = Array.from(scope.querySelectorAll('[style]'))
  const fixed = styled.filter((element) =>
    /(?:^|;)\s*(?:min-)?width\s*:/.test(element.getAttribute('style') ?? ''),
  )
  expect(fixed).toEqual([])
}

afterEach(() => {
  vi.unstubAllGlobals()
})

/**
 * Регресс разметки оболочки на минимальной ширине 1280px (П17.9).
 * Полноценная геометрия — зона Playwright; здесь контракт уровня
 * компонентной разметки: оболочка текучая (обёртки с flex-wrap и max-width,
 * без фиксированных инлайн-ширин), один навигационный ориентир, контент
 * всегда внутри `.app-content`.
 */
describe('S06-WP06-04: разметка оболочки на минимальной ширине (П17.9)', () => {
  it('S06-WP06-04-01: у каждой роли ровно один ориентир навигации и контент внутри .app-content', async () => {
    const cases = [
      {
        user: INITIATOR,
        path: '/tasks',
        heading: 'Реестр заданий',
        routes: [taskListRoute()],
      },
      {
        user: OPERATOR,
        path: '/operator/tasks',
        heading: 'Технический реестр заданий',
        routes: [operatorTaskListRoute()],
      },
      {
        user: MANAGER,
        path: '/dashboard',
        heading: 'Сводная панель',
        routes: [dashboardRoute()],
      },
    ]
    for (const { user, path, heading, routes } of cases) {
      vi.unstubAllGlobals()
      stubFetchRoutes(meAuthenticated(user), ...routes)
      const view = renderAppAt(path)

      const navigation = await screen.findByRole('navigation', { name: 'Основные разделы' })
      const links = within(navigation).getAllByRole('link')
      expect(links.length).toBeGreaterThan(0)
      for (const link of links) {
        link.focus()
        expect(document.activeElement).toBe(link)
      }
      const contentRegions = document.querySelectorAll('.app-content')
      expect(contentRegions).toHaveLength(1)
      expect(contentRegions[0].contains(screen.getByRole('heading', { name: heading }))).toBe(true)
      view.unmount()
    }
  })

  it('S06-WP06-04-02: ключевые страницы обеих веток не фиксируют ширину инлайн-стилями', async () => {
    const initiatorList = {
      path: '/tasks',
      routes: [meAuthenticated(INITIATOR), taskListRoute()],
    }
    const initiatorDetails = {
      path: `/tasks/${TASK_ID_1}`,
      routes: [meAuthenticated(INITIATOR), taskDetailsRoute(TASK_ID_1), taskHistoryRoute(TASK_ID_1)],
    }
    const operatorList = {
      path: '/operator/tasks',
      routes: [meAuthenticated(OPERATOR), operatorTaskListRoute()],
    }
    const operatorDetails = {
      path: `/operator/tasks/${TASK_ID_1}`,
      routes: [
        meAuthenticated(OPERATOR),
        operatorTaskDetailsRoute(TASK_ID_1),
        operatorTaskOperationsRoute(TASK_ID_1),
        operatorTaskResultsRoute(TASK_ID_1),
      ],
    }
    for (const page of [initiatorList, initiatorDetails, operatorList, operatorDetails]) {
      vi.unstubAllGlobals()
      stubFetchRoutes(...page.routes)
      const view = renderAppAt(page.path)
      await screen.findAllByRole('heading')
      expectNoFixedWidthInlineStyles(view.container.ownerDocument.body)
      view.unmount()
    }
  })

  it('S06-WP06-04-03: инварианты текучей раскладки в таблицах стилей оболочки и реестров', () => {
    // Команды профиля документированы с cwd = frontend.
    const appCss = readFileSync('src/app.css', 'utf8')
    const initiatorCss = readFileSync('src/features/initiator-tasks/initiator-tasks.css', 'utf8')

    // Навигация и пользовательский блок переносятся на узкой ширине.
    expect(appCss).toMatch(/\.app-nav\s*\{[^}]*flex-wrap:\s*wrap/)
    expect(appCss).toMatch(/\.app-header__user\s*\{[^}]*flex-wrap:\s*wrap/)
    // Контент ограничен сверху текучим max-width, а не фиксированной min-width.
    expect(appCss).not.toMatch(/min-width\s*:/)
    expect(initiatorCss).not.toMatch(/min-width\s*:/)
    expect(appCss).toMatch(/max-width:\s*22rem/)
    expect(initiatorCss).toMatch(/max-width:\s*56rem/)
    // Длинные технические блоки скроллятся по горизонтали вместо разрыва раскладки.
    expect(initiatorCss).toMatch(/overflow-x:\s*auto/)
    // Панель фильтров переносится вместо обрезки.
    expect(initiatorCss).toMatch(/\.task-list__filters\s*\{[^}]*flex-wrap:\s*wrap/)
    expect(initiatorCss).toMatch(/\.task-list__header\s*\{[^}]*flex-wrap:\s*wrap/)
  })
})
