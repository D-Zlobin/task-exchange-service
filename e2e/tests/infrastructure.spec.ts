import { expect, test } from '@playwright/test'
import {
  compose,
  containerStartedAt,
  logsSince,
  waitHealthy,
  waitHttpGone,
} from './support/compose'
import {
  BACKEND_URL,
  CONSOLE_URL,
  EMULATOR_URL,
  MAIN_UI_URL,
  followNavLink,
  httpGet,
  newTrackedPage,
  openRoute,
} from './support/browser'

const ALL_SERVICES = ['main-db', 'emulator-db', 'backend', 'emulator', 'frontend']

const MAIN_SPA_ROUTES: Array<{ route: string; heading?: string | RegExp }> = [
  { route: '/', heading: 'Реестр заданий' }, // «/» перенаправляет на «/tasks»
  { route: '/login', heading: 'Вход' },
  { route: '/tasks', heading: 'Реестр заданий' },
  { route: '/tasks/BT-E2E-DEEP-1', heading: /Карточка задания/ }, // deep-link с параметром
  { route: '/inbound-errors', heading: 'Входящие ошибки' },
  { route: '/external-service', heading: 'Внешний сервис: состояние' },
  { route: '/external-service/tasks', heading: 'Внешние задания' },
  { route: '/external-service/operations', heading: 'Внешние операции' },
  { route: '/external-service/executions', heading: 'Внешние исполнения' },
  { route: '/external-service/results', heading: 'Внешние результаты' },
  { route: '/external-service/audit', heading: 'Внешний аудит' },
  { route: '/reports/executions', heading: 'Отчёт фактического успеха' },
  { route: '/no/such/deep/route', heading: 'Страница не найдена' }, // SPA fallback → 404-заглушка
]

const CONSOLE_ROUTES: Array<{ route: string; heading: string }> = [
  { route: '/', heading: 'Сводная панель эмулятора' },
  { route: '/tasks', heading: 'Внешние задания' },
  { route: '/tasks/BT-E2E-DEEP-1', heading: 'Карточка внешнего задания' },
  { route: '/operations', heading: 'Журнал входящих операций' },
  { route: '/executions', heading: 'Журнал бизнес-исполнений' },
  { route: '/results', heading: 'Журнал результатов и доставок' },
  { route: '/audit', heading: 'Внешний аудит действий' },
  { route: '/login', heading: 'Вход владельца' },
]

async function expectHealthUp(url: string): Promise<void> {
  const { status, body } = await httpGet(`${url}/actuator/health`)
  expect(status, `HTTP health ${url}`).toBe(200)
  expect(JSON.parse(body).status, `Тело health ${url}`).toBe('UP')
}

test.beforeAll(async () => {
  await waitHealthy(ALL_SERVICES)
})

test('1. Health основного backend и эмулятора', async () => {
  await expectHealthUp(BACKEND_URL)
  await expectHealthUp(EMULATOR_URL)
  const { status, body } = await httpGet(`${EMULATOR_URL}/actuator/health/readiness`)
  expect(status, 'HTTP readiness эмулятора').toBe(200)
  expect(JSON.parse(body).status, 'Readiness эмулятора включает проверку БД').toBe('UP')
})

test('2. Placeholder и deep-link маршруты основного SPA без ошибок страницы', async ({
  browser,
}) => {
  const tracked = await newTrackedPage(browser)
  await tracked.page.goto(MAIN_UI_URL)
  await expect(tracked.page).toHaveTitle('Секрет — интерфейс в разработке')
  for (const { route, heading } of MAIN_SPA_ROUTES) {
    await openRoute(tracked, MAIN_UI_URL, route, heading)
    await expect(
      tracked.page.locator('main, #root').first(),
      `Содержимое маршрута ${route}`,
    ).not.toBeEmpty()
  }
  tracked.assertClean('основной SPA')
  await tracked.page.close()
})

test('3. Маршруты-заглушки независимой консоли владельца без ошибок страницы', async ({
  browser,
}) => {
  const tracked = await newTrackedPage(browser)
  await tracked.page.goto(CONSOLE_URL)
  await expect(tracked.page).toHaveTitle('Консоль владельца эмулятора')
  for (const { route, heading } of CONSOLE_ROUTES) {
    await openRoute(tracked, CONSOLE_URL, route, heading)
    await expect(
      tracked.page.locator('main, #root').first(),
      `Содержимое маршрута консоли ${route}`,
    ).not.toBeEmpty()
  }
  tracked.assertClean('консоль владельца')
  await tracked.page.close()
})

test('4. Консоль и эмулятор работают при остановленных основных сервисах и БД', async ({
  browser,
}) => {
  await compose(['stop', 'backend', 'frontend', 'main-db'])
  await waitHttpGone(`${BACKEND_URL}/actuator/health`)
  await waitHttpGone(MAIN_UI_URL)

  await expectHealthUp(EMULATOR_URL)
  const readiness = await httpGet(`${EMULATOR_URL}/actuator/health/readiness`)
  expect(JSON.parse(readiness.body).status, 'Readiness эмулятора без основной БД').toBe('UP')

  const tracked = await newTrackedPage(browser)
  await tracked.page.goto(CONSOLE_URL)
  await expect(tracked.page.getByRole('heading', { level: 1 })).toHaveText(
    'Сводная панель эмулятора',
  )
  await followNavLink(tracked, 'Операции')
  await expect(
    tracked.page.getByRole('heading', { level: 1, name: 'Журнал входящих операций' }),
  ).toBeVisible()
  tracked.assertClean('консоль при остановленных основных сервисах')
  await tracked.page.close()
})

test('5. Restart эмулятора: схема и готовность сохранены, повторной миграции нет', async ({
  browser,
}) => {
  const startedAt = await containerStartedAt('emulator')
  await compose(['restart', 'emulator'])
  await waitHealthy(['emulator'])

  const logs = await logsSince('emulator', startedAt)
  expect(
    logs,
    'Flyway после restart должен подтвердить актуальную схему',
  ).toContain('Flyway schema is up to date')
  expect(
    logs.match(/Migrating schema/) ?? [],
    'После restart не должно быть повторного применения миграций (том БД сохранён)',
  ).toHaveLength(0)

  await expectHealthUp(EMULATOR_URL)
  const readiness = await httpGet(`${EMULATOR_URL}/actuator/health/readiness`)
  expect(JSON.parse(readiness.body).status, 'Readiness эмулятора после restart').toBe('UP')

  const tracked = await newTrackedPage(browser)
  await tracked.page.goto(CONSOLE_URL)
  await expect(tracked.page.getByRole('heading', { level: 1 })).toHaveText(
    'Сводная панель эмулятора',
  )
  tracked.assertClean('консоль после restart эмулятора')
  await tracked.page.close()
})

test('6. Возврат основных сервисов и повторный smoke без ручной очистки', async ({
  browser,
}) => {
  await compose(['up', '-d'])
  await waitHealthy(ALL_SERVICES)

  await expectHealthUp(BACKEND_URL)
  await expectHealthUp(EMULATOR_URL)

  const tracked = await newTrackedPage(browser)
  await tracked.page.goto(MAIN_UI_URL)
  await expect(tracked.page).toHaveTitle('Секрет — интерфейс в разработке')
  await openRoute(tracked, MAIN_UI_URL, '/tasks', 'Реестр заданий')
  await tracked.page.goto(CONSOLE_URL)
  await expect(tracked.page.getByRole('heading', { level: 1 })).toHaveText(
    'Сводная панель эмулятора',
  )
  tracked.assertClean('повторный smoke')
  await tracked.page.close()
})
