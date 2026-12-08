import { expect, test } from '@playwright/test'
import {
  ALL_SERVICES,
  compose,
  containerStartedAt,
  ensureServicesUp,
  logsSince,
  waitHttpGone,
} from './support/compose'
import {
  BACKEND_URL,
  CONSOLE_URL,
  EMULATOR_URL,
  INTERNAL_USERS,
  MAIN_UI_URL,
  followNavLink,
  httpGet,
  isConsoleHttpStatus,
  loginInternal,
  loginOwner,
  logoutInternal,
  logoutOwner,
  newTrackedPage,
  openRoute,
} from './support/browser'

const MAIN_SPA_PLACEHOLDER_ROUTES: Array<{ route: string; heading: string }> = [
  { route: '/tasks', heading: 'Реестр заданий' },
  { route: '/tasks/BT-E2E-DEEP-1', heading: 'Карточка задания' },
  { route: '/inbound-errors', heading: 'Входящие ошибки' },
  { route: '/external-service', heading: 'Внешний сервис: состояние' },
  { route: '/external-service/tasks', heading: 'Внешние задания' },
  { route: '/external-service/operations', heading: 'Внешние операции' },
  { route: '/external-service/executions', heading: 'Внешние исполнения' },
  { route: '/external-service/results', heading: 'Внешние результаты' },
  { route: '/external-service/audit', heading: 'Внешний аудит' },
  { route: '/reports/executions', heading: 'Отчёт фактического успеха' },
  { route: '/no/such/deep/route', heading: 'Страница не найдена' },
]

const CONSOLE_ROUTES: Array<{ route: string; heading: string }> = [
  { route: '/', heading: 'Сводная панель эмулятора' },
  { route: '/tasks', heading: 'Внешние задания' },
  { route: '/operations', heading: 'Журнал входящих операций' },
  { route: '/executions', heading: 'Журнал бизнес-исполнений' },
  { route: '/results', heading: 'Журнал результатов и доставок' },
  { route: '/audit', heading: 'Внешний аудит действий' },
]

async function expectHealthUp(url: string): Promise<void> {
  const { status, body } = await httpGet(`${url}/actuator/health`)
  expect(status, `HTTP health ${url}`).toBe(200)
  expect(JSON.parse(body).status, `Тело health ${url}`).toBe('UP')
}

test.beforeAll(async () => {
  await ensureServicesUp(ALL_SERVICES)
})

test.afterAll(async () => {
  await ensureServicesUp(ALL_SERVICES)
})

test('1. Health основного backend и эмулятора', async () => {
  await expectHealthUp(BACKEND_URL)
  await expectHealthUp(EMULATOR_URL)
  const { status, body } = await httpGet(`${EMULATOR_URL}/actuator/health/readiness`)
  expect(status, 'HTTP readiness эмулятора').toBe(200)
  expect(JSON.parse(body).status, 'Readiness эмулятора включает проверку БД').toBe('UP')
})

test('2. Основной SPA: защищённые deep-link маршруты требуют входа, затем отрисовываются', async ({
  browser,
}) => {
  const tracked = await newTrackedPage(browser, {
    ignoreConsoleError: isConsoleHttpStatus(401),
  })
  await tracked.page.goto(MAIN_UI_URL)
  await expect(tracked.page).toHaveTitle('Секрет — интерфейс в разработке')

  // Анонимный deep-link к защищённому маршруту перенаправляется на реальный вход.
  await tracked.page.goto(new URL('/tasks', MAIN_UI_URL).toString())
  await expect(tracked.page).toHaveURL(/\/login$/)
  await expect(
    tracked.page.getByRole('heading', { level: 1, name: 'Вход в систему' }),
  ).toBeVisible()

  // Инициатор после входа возвращается в реестр; его экраны читают реальные данные.
  await loginInternal(tracked, INTERNAL_USERS.initiator)
  await expect(tracked.page.getByRole('link', { name: 'Новое задание' })).toBeVisible()
  await openRoute(tracked, MAIN_UI_URL, '/tasks', 'Реестр заданий')
  await openRoute(tracked, MAIN_UI_URL, '/tasks/new', 'Новое задание')
  await openRoute(tracked, MAIN_UI_URL, '/tasks', 'Реестр заданий')
  await logoutInternal(tracked)
  const meAfterLogout = await tracked.page.evaluate(async () => {
    const response = await fetch('/api/me')
    return response.status
  })
  expect(meAfterLogout, 'После logout /api/me отклоняет анонимную сессию').toBe(401)

  // Операторские read-only маршруты — честные заглушки без данных инициатора.
  await loginInternal(tracked, INTERNAL_USERS.operator)
  for (const { route, heading } of MAIN_SPA_PLACEHOLDER_ROUTES) {
    await openRoute(tracked, MAIN_UI_URL, route, heading)
    await expect(
      tracked.page.locator('main, #root').first(),
      `Содержимое маршрута ${route}`,
    ).not.toBeEmpty()
  }
  tracked.assertClean('основной SPA')
  await tracked.page.close()
})

test('3. Консоль владельца: защищённые маршруты требуют независимого входа владельца', async ({
  browser,
}) => {
  const tracked = await newTrackedPage(browser, {
    ignoreConsoleError: isConsoleHttpStatus(401, 404),
  })
  await tracked.page.goto(CONSOLE_URL)
  await expect(tracked.page).toHaveTitle('Консоль владельца эмулятора')

  // Внутренняя сессия основного SPA консоли не заменяет: анонимный посетитель
  // уходит на страницу входа владельца.
  await tracked.page.goto(new URL('/operations', CONSOLE_URL).toString())
  await expect(tracked.page).toHaveURL(/\/login$/)
  await expect(
    tracked.page.getByRole('heading', { level: 1, name: 'Вход владельца' }),
  ).toBeVisible()

  await loginOwner(tracked)
  for (const { route, heading } of CONSOLE_ROUTES) {
    await openRoute(tracked, CONSOLE_URL, route, heading)
    await expect(
      tracked.page.locator('main, #root').first(),
      `Содержимое маршрута консоли ${route}`,
    ).not.toBeEmpty()
  }
  // Deep-link карточки внешнего задания отрисовывается (404 тела — явное состояние ошибки).
  await openRoute(tracked, CONSOLE_URL, '/tasks/00000000-0000-0000-0000-0000000000ff', 'Карточка внешнего задания')
  await logoutOwner(tracked)
  tracked.assertClean('консоль владельца')
  await tracked.page.close()
})

test('4. Консоль владельца и журналы работают при остановленных основных сервисах и БД', async ({
  browser,
}) => {
  await compose(['stop', 'backend', 'frontend', 'main-db'])
  try {
    await waitHttpGone(`${BACKEND_URL}/actuator/health`)
    await waitHttpGone(MAIN_UI_URL)

    await expectHealthUp(EMULATOR_URL)
    const readiness = await httpGet(`${EMULATOR_URL}/actuator/health/readiness`)
    expect(JSON.parse(readiness.body).status, 'Readiness эмулятора без основной БД').toBe('UP')

    const tracked = await newTrackedPage(browser, {
      ignoreConsoleError: isConsoleHttpStatus(401),
    })
    // Вход владельца и чтение журналов полностью обслуживаются эмулятором.
    await loginOwner(tracked)
    await followNavLink(tracked, 'Операции')
    await expect(
      tracked.page.getByRole('heading', { level: 1, name: 'Журнал входящих операций' }),
    ).toBeVisible()
    await followNavLink(tracked, 'Исполнения')
    await expect(
      tracked.page.getByRole('heading', { level: 1, name: 'Журнал бизнес-исполнений' }),
    ).toBeVisible()
    tracked.assertClean('консоль при остановленных основных сервисах')
    await tracked.page.close()
  } finally {
    await ensureServicesUp(ALL_SERVICES)
  }
  await expectHealthUp(BACKEND_URL)
  await expectHealthUp(EMULATOR_URL)
})

test('5. Restart эмулятора: схема и готовность сохранены, повторной миграции нет', async ({
  browser,
}) => {
  const startedAt = await containerStartedAt('emulator')
  await compose(['restart', 'emulator'])
  await ensureServicesUp(['emulator'])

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

  const tracked = await newTrackedPage(browser, {
    ignoreConsoleError: isConsoleHttpStatus(401),
  })
  await loginOwner(tracked)
  await expect(
    tracked.page.getByRole('heading', { level: 1, name: 'Сводная панель эмулятора' }),
  ).toBeVisible()
  tracked.assertClean('консоль после restart эмулятора')
  await tracked.page.close()
})

test('6. Возврат основных сервисов и повторный smoke без ручной очистки', async ({
  browser,
}) => {
  await ensureServicesUp(ALL_SERVICES)
  await expectHealthUp(BACKEND_URL)
  await expectHealthUp(EMULATOR_URL)

  const tracked = await newTrackedPage(browser, {
    ignoreConsoleError: isConsoleHttpStatus(401),
  })
  await tracked.page.goto(MAIN_UI_URL)
  await expect(tracked.page).toHaveTitle('Секрет — интерфейс в разработке')
  await loginInternal(tracked, INTERNAL_USERS.initiator)
  await openRoute(tracked, MAIN_UI_URL, '/tasks', 'Реестр заданий')
  await logoutInternal(tracked)
  await loginOwner(tracked)
  await expect(
    tracked.page.getByRole('heading', { level: 1, name: 'Сводная панель эмулятора' }),
  ).toBeVisible()
  tracked.assertClean('повторный smoke')
  await tracked.page.close()
})
