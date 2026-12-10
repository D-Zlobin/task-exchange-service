import { randomUUID } from 'node:crypto'
import { expect, test, type Page } from '@playwright/test'
import { ALL_SERVICES, compose, ensureServicesUp, waitHttpGone } from './support/compose'
import {
  BACKEND_URL,
  CONSOLE_URL,
  EMULATOR_URL,
  INTERNAL_USERS,
  MAIN_UI_URL,
  draftStorageKey,
  isConsoleHttpStatus,
  loginInternal,
  loginOwner,
  logoutInternal,
  logoutOwner,
  newTrackedPage,
  readLocalStorageJson,
  type TrackedPage,
} from './support/browser'

/**
 * Пользовательская часть П03 и входов: внутренние роли, восстанавливаемый
 * черновик, идемпотентный повтор после потери подтверждения, намеренные
 * одинаковые задания, собственный реестр и независимая консоль владельца.
 * Все имена и идентификаторы уникальны на запуск, поэтому повторный прогон
 * не требует ручной очистки БД и localStorage.
 */

const RUN = randomUUID().slice(0, 8)
const T1 = `E2E ${RUN} lost-confirm`
const T2 = `E2E ${RUN} twin-draft`
const T5 = `E2E ${RUN} own-registry`
const EXTERNAL_TITLE = `E2E ${RUN} external`
const SERVICE_TOKEN = process.env.E2E_SERVICE_TOKEN ?? 'secreate-local-service-token'
const EXTERNAL_B6 = randomUUID()

interface TaskPageBody {
  totalElements: number
  content: Array<{ businessTaskId: string; title: string }>
}

/** Вызов основного API из браузерной сессии (cookie серверной сессии применяются автоматически). */
async function apiFromPage(
  page: Page,
  path: string,
): Promise<{ status: number; body: TaskPageBody & Record<string, unknown> }> {
  return page.evaluate(async (target) => {
    const response = await fetch(target, { headers: { Accept: 'application/json' } })
    return {
      status: response.status,
      body: (await response.json().catch(() => null)) as never,
    }
  }, path)
}

/** Серверный вход в основное приложение; возвращает сессионную cookie для независимых проверок. */
async function internalSessionCookie(user: {
  login: string
  password: string
}): Promise<string> {
  const response = await fetch(`${BACKEND_URL}/api/auth/login`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ login: user.login, password: user.password }),
  })
  expect(response.ok, `Вход ${user.login} через API`).toBe(true)
  const cookie = (response.headers.get('set-cookie') ?? '').split(';')[0]
  expect(cookie, 'Сервер выставил сессионную cookie SECREATE_SESSION').toMatch(/^SECREATE_SESSION=.+/)
  return cookie
}

/** Серверный вход владельца в эмулятор; возвращает cookie управляющей сессии. */
async function ownerSessionCookie(): Promise<string> {
  const response = await fetch(`${EMULATOR_URL}/management/api/auth/login`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ login: 'owner', password: 'owner-password' }),
  })
  expect(response.ok, 'Вход владельца через management API').toBe(true)
  const cookie = (response.headers.get('set-cookie') ?? '').split(';')[0]
  expect(cookie, 'Сервер выставил cookie сессии владельца').not.toBe('')
  return cookie
}

/** GET управляющего read-only API эмулятора с сессией владельца. */
async function managementApiGet(
  cookie: string,
  path: string,
): Promise<{ status: number; body: Record<string, unknown> & { content?: Array<Record<string, unknown>> } }> {
  const response = await fetch(`${EMULATOR_URL}${path}`, {
    headers: { Cookie: cookie, Accept: 'application/json' },
  })
  return {
    status: response.status,
    body: (await response.json().catch(() => null)) as never,
  }
}

/** Реальная внешняя доставка в эмулятор по сервисному контракту WP-02-04. */
async function submitExternalTask(
  businessTaskId: string,
  operationId: string,
  title: string,
): Promise<{ status: number; body: Record<string, unknown> }> {
  const response = await fetch(`${EMULATOR_URL}/external-api/tasks`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json', 'X-Service-Token': SERVICE_TOKEN },
    body: JSON.stringify({
      businessTaskId,
      operationId,
      title,
      description: `${title} (описание внешней доставки)`,
      correlationId: randomUUID(),
    }),
  })
  return {
    status: response.status,
    body: (await response.json().catch(() => null)) as never,
  }
}

/** Открывает /tasks/new и ждёт, пока страница создаст и применит draftId в адресе. */
async function openNewDraft(tracked: TrackedPage): Promise<string> {
  await tracked.page.goto(new URL('/tasks/new', MAIN_UI_URL).toString())
  await expect(tracked.page).toHaveURL(/\/tasks\/new\?draftId=[0-9a-f-]{36}$/)
  const url = new URL(tracked.page.url())
  const draftId = url.searchParams.get('draftId')
  expect(draftId, 'draftId черновика в адресе страницы').not.toBeNull()
  await expect(tracked.page.getByLabel('Название')).toBeVisible()
  return draftId as string
}

async function fillDraft(tracked: TrackedPage, title: string, description: string): Promise<void> {
  await tracked.page.getByLabel('Название').fill(title)
  await tracked.page.getByLabel('Описание').fill(description)
}

/** Дожидается подтверждённого создания и возвращает businessTaskId из ссылки «Перейти к заданию». */
async function waitCreatedTaskId(page: Page): Promise<string> {
  await expect(
    page.getByRole('heading', { level: 2, name: 'Задание создано' }),
  ).toBeVisible({ timeout: 30_000 })
  const href = await page
    .getByRole('link', { name: 'Перейти к заданию' })
    .getAttribute('href')
  expect(href, 'Ссылка на созданное задание').toMatch(/^\/tasks\/[0-9a-f-]{36}$/)
  return (href as string).slice('/tasks/'.length)
}

/** Сверяет независимые блоки карточки со свежим серверным состоянием после запуска доставки. */
async function expectCardWithoutFakeSuccess(tracked: TrackedPage, title: string): Promise<void> {
  await expect(tracked.page.getByRole('heading', { level: 1, name: title })).toBeVisible()
  const businessTaskId = tracked.page.url().split('/tasks/')[1]
  await expect.poll(async () => {
    const card = await apiFromPage(tracked.page, `/api/tasks/${businessTaskId}`)
    if (card.status !== 200) return false
    const accepted = (card.body.acceptance as { confirmed?: boolean }).confirmed === true
    const outcome = (card.body.actualResult as { outcome?: string }).outcome
    const acceptanceText = await tracked.page
      .getByRole('region', { name: 'Приём задания' }).textContent()
    const actionText = await tracked.page
      .getByRole('region', { name: 'Требуемое действие' }).textContent()
    const resultText = await tracked.page
      .getByRole('region', { name: 'Фактический результат' }).textContent()
    const successCount = await tracked.page.getByText('Исполнение завершилось успешно').count()
    const doneCount = await tracked.page.getByText('Выполнено', { exact: true }).count()
    const sendingCount = await tracked.page.getByText('Отправляется', { exact: true }).count()
    const actualMatches = outcome === 'SUCCESS'
      ? successCount === 1
      : outcome === 'NOT_CONFIRMED' && resultText?.includes('Фактический результат ещё не получен') && successCount === 0
    return Boolean(acceptanceText?.includes(accepted ? 'Приём подтверждён' : 'Приём ещё не подтверждён')
      && actionText?.includes('Действий не требуется')
      && actualMatches
      && (accepted || outcome === 'SUCCESS'
        ? doneCount === 1 && sendingCount === 0
        : doneCount === 0 && sendingCount === 1))
  }).toBe(true)
  await expect(
    tracked.page.getByRole('region', { name: 'История задания' }),
  ).toContainText('Задание создано')
}

test.beforeAll(async () => {
  await ensureServicesUp(ALL_SERVICES)
})

test.afterAll(async () => {
  await ensureServicesUp(ALL_SERVICES)
})

test('1. Внутренние роли: меню, прямые запрещённые переходы и выход', async ({ browser }) => {
  const tracked = await newTrackedPage(browser, {
    ignoreConsoleError: isConsoleHttpStatus(401),
  })

  // Неверный пароль даёт понятную ошибку без раскрытия существования логина.
  await tracked.page.goto(new URL('/login', MAIN_UI_URL).toString())
  await tracked.page.getByLabel('Логин', { exact: true }).fill(INTERNAL_USERS.initiator.login)
  await tracked.page.getByLabel('Пароль', { exact: true }).fill('not-the-password')
  await tracked.page.getByRole('button', { name: 'Войти', exact: true }).click()
  await expect(tracked.page.getByRole('alert')).toBeVisible()
  await expect(
    tracked.page.getByRole('heading', { level: 1, name: 'Вход в систему' }),
  ).toBeVisible()

  const menuExpectations: Array<{
    user: (typeof INTERNAL_USERS)[keyof typeof INTERNAL_USERS]
    visible: string[]
    hidden: string[]
    deniedRoutes: string[]
    allowedRoutes: Array<{ route: string; heading: string }>
  }> = [
    {
      user: INTERNAL_USERS.initiator,
      visible: ['Реестр заданий', 'Создать задание', 'Отчёты'],
      hidden: ['Входящие ошибки', 'Внешний сервис'],
      allowedRoutes: [{ route: '/tasks/new', heading: 'Новое задание' }],
      deniedRoutes: ['/inbound-errors', '/external-service'],
    },
    {
      user: INTERNAL_USERS.operator,
      visible: ['Реестр заданий', 'Входящие ошибки', 'Внешний сервис', 'Отчёты'],
      hidden: ['Создать задание'],
      allowedRoutes: [{ route: '/inbound-errors', heading: 'Входящие ошибки' }],
      deniedRoutes: ['/tasks/new'],
    },
    {
      user: INTERNAL_USERS.manager,
      visible: ['Реестр заданий', 'Входящие ошибки', 'Внешний сервис', 'Отчёты'],
      hidden: ['Создать задание'],
      allowedRoutes: [{ route: '/external-service', heading: 'Внешний сервис' }],
      deniedRoutes: ['/tasks/new'],
    },
  ]

  for (const { user, visible, hidden, deniedRoutes, allowedRoutes } of menuExpectations) {
    await loginInternal(tracked, user)
    const nav = tracked.page.getByRole('navigation', { name: 'Основные разделы' })
    for (const label of visible) {
      await expect(nav.getByRole('link', { name: label }), `Меню ${user.login}: пункт «${label}»`).toBeVisible()
    }
    for (const label of hidden) {
      await expect(
        nav.getByRole('link', { name: label }),
        `Меню ${user.login}: пункт «${label}» скрыт`,
      ).toHaveCount(0)
    }
    for (const { route, heading } of allowedRoutes) {
      await tracked.page.goto(new URL(route, MAIN_UI_URL).toString())
      await expect(
        tracked.page.getByRole('heading', { level: 1, name: heading }),
        `Разрешённый маршрут ${route} для ${user.login}`,
      ).toBeVisible()
    }
    for (const route of deniedRoutes) {
      await tracked.page.goto(new URL(route, MAIN_UI_URL).toString())
      await expect(
        tracked.page.getByText('Доступ к этому разделу запрещён'),
        `Прямой запрещённый переход ${route} для ${user.login}`,
      ).toBeVisible()
    }
    await tracked.page.goto(new URL('/tasks', MAIN_UI_URL).toString())
    await expect(
      tracked.page.getByRole('heading', { level: 1, name: 'Реестр заданий' }),
    ).toBeVisible()
    await logoutInternal(tracked)
  }
  tracked.assertClean('внутренние роли')
  await tracked.page.close()
})

test('2. Черновик инициатора восстанавливается после reload и нового контекста', async ({
  browser,
}) => {
  const tracked = await newTrackedPage(browser, {
    ignoreConsoleError: isConsoleHttpStatus(401),
  })
  await loginInternal(tracked, INTERNAL_USERS.initiator)
  const draftId = await openNewDraft(tracked)
  await fillDraft(tracked, T1, `${T1} описание`)

  const storageKey = draftStorageKey(INTERNAL_USERS.initiator.login, draftId)
  const stored = await readLocalStorageJson(tracked.page, storageKey)
  expect(stored, 'Черновик сохранён в localStorage').not.toBeNull()
  const idempotencyKey = stored?.idempotencyKey
  expect(idempotencyKey, 'Ключ идемпотентности сохранён в черновике').toMatch(/[0-9a-f-]{36}/)

  await tracked.page.reload()
  await expect(tracked.page.getByLabel('Название')).toHaveValue(T1)
  await expect(tracked.page.getByLabel('Описание')).toHaveValue(`${T1} описание`)

  const storageState = await tracked.page.context().storageState()
  const restoredContext = await browser.newContext({ storageState })
  const restoredPage = await restoredContext.newPage()
  const restoredErrors: string[] = []
  restoredPage.on('pageerror', (error) => restoredErrors.push(error.message))
  await restoredPage.goto(
    new URL(`/tasks/new?draftId=${draftId}`, MAIN_UI_URL).toString(),
  )
  await expect(restoredPage.getByLabel('Название')).toHaveValue(T1)
  await expect(restoredPage.getByLabel('Описание')).toHaveValue(`${T1} описание`)
  const restoredDraft = await readLocalStorageJson(restoredPage, storageKey)
  expect(
    restoredDraft?.idempotencyKey,
    'После перезапуска контекста ключ идемпотентности прежний',
  ).toBe(idempotencyKey)
  expect(restoredErrors, 'Ошибки страницы после восстановления контекста').toEqual([])

  await restoredContext.close()
  tracked.assertClean('восстановление черновика')
  await tracked.page.close()
})

test('3. Потеря подтверждения после commit: тот же ключ, одно задание, черновик удалён', async ({
  browser,
}) => {
  const tracked = await newTrackedPage(browser, {
    // Намеренный route.abort() после реального коммита оставляет в консоли
    // штатную запись о недозагруженном ресурсе /api/tasks.
    ignoreConsoleError: (message) => message.includes('Failed to load resource'),
  })
  await loginInternal(tracked, INTERNAL_USERS.initiator)
  const draftId = await openNewDraft(tracked)
  await fillDraft(tracked, T1, `${T1} описание`)
  const storageKey = draftStorageKey(INTERNAL_USERS.initiator.login, draftId)
  const draftBefore = await readLocalStorageJson(tracked.page, storageKey)
  const idempotencyKey = draftBefore?.idempotencyKey as string

  const seenKeys: string[] = []
  let attempts = 0
  let firstCommitStatus = 0
  await tracked.page.route(
    (url) => url.pathname === '/api/tasks',
    async (route) => {
      if (route.request().method() !== 'POST') {
        await route.continue()
        return
      }
      attempts += 1
      seenKeys.push(route.request().headers()['idempotency-key'] ?? '')
      if (attempts === 1) {
        // Реальный запрос доходит до сервера и коммитит задание, но подтверждение "теряется".
        const response = await route.fetch()
        firstCommitStatus = response.status()
        await route.abort()
        return
      }
      await route.continue()
    },
  )

  await tracked.page.getByRole('button', { name: 'Создать задание' }).click()
  await expect(
    tracked.page.getByText('повторная отправка использует тот же ключ защиты от дублей'),
  ).toBeVisible()
  expect(firstCommitStatus, 'Сервер реально закоммитил первую отправку').toBe(201)

  // Черновик восстанавливается с прежним ключом; повторная отправка получает подтверждение.
  await tracked.page.reload()
  await expect(tracked.page.getByLabel('Название')).toHaveValue(T1)
  const draftRestored = await readLocalStorageJson(tracked.page, storageKey)
  expect(draftRestored?.idempotencyKey, 'Ключ после потери ответа сохранён').toBe(idempotencyKey)

  await tracked.page.getByRole('button', { name: 'Создать задание' }).click()
  const businessTaskId = await waitCreatedTaskId(tracked.page)
  expect(seenKeys, 'Обе отправки использовали один Idempotency-Key').toEqual([
    idempotencyKey,
    idempotencyKey,
  ])
  expect(
    await readLocalStorageJson(tracked.page, storageKey),
    'Локальный черновик удалён после подтверждённого успеха',
  ).toBeNull()

  const list = await apiFromPage(
    tracked.page,
    `/api/tasks?scope=mine&query=${encodeURIComponent(T1)}`,
  )
  expect(list.status, 'Проверка реестра через API сессии').toBe(200)
  expect(
    list.body.totalElements,
    'Повтор с тем же ключом после потери ответа не создал дубль',
  ).toBe(1)
  expect(list.body.content[0].businessTaskId).toBe(businessTaskId)

  await tracked.page.getByRole('link', { name: 'Перейти к заданию' }).click()
  await expectCardWithoutFakeSuccess(tracked, T1)
  tracked.assertClean('потеря подтверждения')
  await tracked.page.close()
})

test('4. Два независимых черновика с одинаковыми полями дают разные ключи и два задания', async ({
  browser,
}) => {
  const tracked = await newTrackedPage(browser, {
    ignoreConsoleError: isConsoleHttpStatus(401),
  })
  await loginInternal(tracked, INTERNAL_USERS.initiator)

  const draftA = await openNewDraft(tracked)
  await fillDraft(tracked, T2, `${T2} описание`)
  const login = INTERNAL_USERS.initiator.login
  const storedA = await readLocalStorageJson(tracked.page, draftStorageKey(login, draftA))
  const keyA = storedA?.idempotencyKey

  const secondPage = await tracked.page.context().newPage()
  await secondPage.goto(new URL('/tasks/new', MAIN_UI_URL).toString())
  await expect(secondPage).toHaveURL(/\/tasks\/new\?draftId=[0-9a-f-]{36}$/)
  const draftB = new URL(secondPage.url()).searchParams.get('draftId') as string
  await secondPage.getByLabel('Название').fill(T2)
  await secondPage.getByLabel('Описание').fill(`${T2} описание`)
  const storedB = await readLocalStorageJson(secondPage, draftStorageKey(login, draftB))
  const keyB = storedB?.idempotencyKey

  expect(draftA, 'Разные черновики имеют разные draftId').not.toBe(draftB)
  expect(keyA, 'Разные черновики имеют разные ключи идемпотентности').not.toBe(keyB)

  await tracked.page.getByRole('button', { name: 'Создать задание' }).click()
  const taskA = await waitCreatedTaskId(tracked.page)
  await secondPage.getByRole('button', { name: 'Создать задание' }).click()
  const taskB = await waitCreatedTaskId(secondPage)
  expect(taskA, 'Одинаковые поля в разных черновиках — два самостоятельных задания').not.toBe(
    taskB,
  )

  const list = await apiFromPage(
    tracked.page,
    `/api/tasks?scope=mine&query=${encodeURIComponent(T2)}`,
  )
  const ids = list.body.content.map((item) => item.businessTaskId).sort()
  expect(list.body.totalElements, 'Намеренно создано ровно два задания').toBe(2)
  expect(ids).toEqual([taskA, taskB].sort())

  await secondPage.close()
  tracked.assertClean('два независимых черновика')
  await tracked.page.close()
})

test('5. Собственное задание через UI-поиск: карточка, история, без чужих данных', async ({
  browser,
}) => {
  const tracked = await newTrackedPage(browser, {
    ignoreConsoleError: isConsoleHttpStatus(401, 404),
  })
  await loginInternal(tracked, INTERNAL_USERS.initiator)

  const draftId = await openNewDraft(tracked)
  await fillDraft(tracked, T5, `${T5} описание`)
  await tracked.page.getByRole('button', { name: 'Создать задание' }).click()
  await waitCreatedTaskId(tracked.page)

  await tracked.page.goto(new URL('/tasks', MAIN_UI_URL).toString())
  await expect(
    tracked.page.getByRole('heading', { level: 1, name: 'Реестр заданий' }),
  ).toBeVisible()
  await tracked.page.getByLabel('Поиск по названию и описанию').fill(T5)
  await tracked.page.getByRole('button', { name: 'Найти', exact: true }).click()
  await expect(tracked.page.getByText(`Показано 1 из 1`)).toBeVisible()
  await expect(tracked.page.getByRole('list', { name: 'Задания инициатора' }).locator('li')).toHaveCount(1)

  await tracked.page.getByRole('link', { name: T5 }).click()
  await expectCardWithoutFakeSuccess(tracked, T5)
  await expect(tracked.page.getByText(T2, { exact: false })).toHaveCount(0)

  const foreign = await apiFromPage(tracked.page, `/api/tasks/${randomUUID()}`)
  expect(foreign.status, 'Чужой/неизвестный идентификатор не раскрывается (404)').toBe(404)

  await tracked.page.goto(new URL('/tasks', MAIN_UI_URL).toString())
  await tracked.page.getByLabel('Поиск по названию и описанию').fill(`no-such-${RUN}`)
  await tracked.page.getByRole('button', { name: 'Найти', exact: true }).click()
  await expect(tracked.page.getByText('Заданий не найдено')).toBeVisible()

  tracked.assertClean('собственный реестр и карточка')
  await tracked.page.close()
})

test('6. Внешние доставки и консоль владельца: операции, ровно одно исполнение, без edit controls', async ({
  browser,
}) => {
  const operationIds = [randomUUID(), randomUUID(), randomUUID()]
  for (const operationId of operationIds) {
    const receipt = await submitExternalTask(EXTERNAL_B6, operationId, EXTERNAL_TITLE)
    expect(receipt.status, 'Синхронное подтверждение приёма операции').toBe(202)
    expect(receipt.body).toMatchObject({
      businessTaskId: EXTERNAL_B6,
      operationId,
      status: 'ACCEPTED',
    })
  }

  // Независимая серверная проверка счётчиков и журналов эмулятора.
  const ownerCookie = await ownerSessionCookie()
  const state = await managementApiGet(ownerCookie, '/management/api/state')
  expect(state.status).toBe(200)
  expect(state.body.activeScenario, 'Активный пресет по контракту NORMAL').toBe('NORMAL')
  const operationsApi = await managementApiGet(
    ownerCookie,
    `/management/api/operations?businessTaskId=${EXTERNAL_B6}&size=50`,
  )
  expect(operationsApi.status).toBe(200)
  expect(operationsApi.body.totalElements, 'Три доставки — три записи операций').toBe(3)
  expect(operationsApi.body.content?.map((item) => item.operationId).sort()).toEqual(
    [...operationIds].sort(),
  )
  const executionsApi = await managementApiGet(
    ownerCookie,
    `/management/api/executions?businessTaskId=${EXTERNAL_B6}&size=50`,
  )
  expect(executionsApi.status).toBe(200)
  expect(executionsApi.body.totalElements, 'Бизнес-исполнение ровно одно').toBe(1)

  const tracked = await newTrackedPage(browser, {
    ignoreConsoleError: isConsoleHttpStatus(401),
  })
  await loginOwner(tracked)
  await expect(tracked.page.getByText('Принято заданий (уникальных businessTaskId)')).toBeVisible()
  await expect(tracked.page.getByText('Получено входящих операций (включая повторы)')).toBeVisible()
  await expect(tracked.page.getByText('Фактически исполнено бизнес-заданий')).toBeVisible()
  await expect(tracked.page.getByText('Результатов ожидает доставки')).toBeVisible()
  await expect(tracked.page.locator('.stat-card__value--preset')).toHaveText('NORMAL')

  await tracked.page.getByRole('link', { name: 'Операции', exact: true }).click()
  await expect(
    tracked.page.getByRole('heading', { level: 1, name: 'Журнал входящих операций' }),
  ).toBeVisible()
  await tracked.page.getByLabel('Фильтр по businessTaskId').fill(EXTERNAL_B6)
  await tracked.page.getByRole('button', { name: 'Применить', exact: true }).click()
  await expect(tracked.page.locator('tbody tr'), 'Три строки операций одного задания').toHaveCount(3)
  for (const operationId of operationIds) {
    await expect(tracked.page.locator('tbody')).toContainText(operationId)
  }
  await expect(tracked.page.locator('tbody')).toContainText(EXTERNAL_B6)
  await expect(tracked.page.locator('tbody').getByText('Принята', { exact: true })).toHaveCount(3)

  await tracked.page.getByRole('link', { name: 'Исполнения', exact: true }).click()
  await expect(
    tracked.page.getByRole('heading', { level: 1, name: 'Журнал бизнес-исполнений' }),
  ).toBeVisible()
  await tracked.page.getByLabel('Фильтр по businessTaskId').fill(EXTERNAL_B6)
  await tracked.page.getByRole('button', { name: 'Применить', exact: true }).click()
  await expect(tracked.page.locator('tbody tr'), 'Ровно одна запись исполнения').toHaveCount(1)
  await expect(tracked.page.locator('tbody').getByText('Успешное исполнение')).toBeVisible()

  for (const journal of ['Журнал входящих операций', 'Журнал бизнес-исполнений']) {
    await tracked.page.getByRole('link', { name: journal === 'Журнал входящих операций' ? 'Операции' : 'Исполнения', exact: true }).click()
    await expect(
      tracked.page.locator('.data-table tbody').getByRole('button'),
      `Журнал «${journal}» не имеет редактирующих элементов в записях`,
    ).toHaveCount(0)
  }

  await tracked.page.getByRole('link', { name: 'Внешние задания', exact: true }).click()
  await expect(
    tracked.page.getByRole('heading', { level: 1, name: 'Внешние задания' }),
  ).toBeVisible()
  await tracked.page.getByLabel('Поиск по businessTaskId').fill(EXTERNAL_B6)
  await tracked.page.getByRole('button', { name: 'Найти', exact: true }).click()
  await expect(tracked.page.locator('tbody tr')).toHaveCount(1)
  await expect(tracked.page.locator('tbody tr')).toContainText(EXTERNAL_TITLE)
  await expect(tracked.page.locator('tbody tr')).toContainText('Исполнено успешно')

  await tracked.page.goto(new URL(`/tasks/${EXTERNAL_B6}`, CONSOLE_URL).toString())
  await expect(
    tracked.page.getByRole('heading', { level: 1, name: 'Карточка внешнего задания' }),
  ).toBeVisible()
  await expect(tracked.page.getByText('Исполнено успешно')).toBeVisible()
  await expect(
    tracked.page.getByText('Входящих операций', { exact: true }).locator('+ dd'),
  ).toHaveText('3')
  await expect(
    tracked.page.getByText('Фактических исполнений', { exact: true }).locator('+ dd'),
  ).toHaveText('1')
  await expect(
    tracked.page.locator('.app-main').getByRole('button', { name: /Создать|Редактировать|Удалить|Повторить/ }),
    'Карточка внешнего задания доступна только для чтения',
  ).toHaveCount(0)

  await logoutOwner(tracked)
  tracked.assertClean('консоль владельца')
  await tracked.page.close()
})

test('7. Консоль владельца работает при остановленных основных сервисах и БД', async ({
  browser,
}) => {
  const businessTaskId = randomUUID()
  const operations = [randomUUID(), randomUUID()]

  await compose(['stop', 'backend', 'frontend', 'main-db'])
  try {
    await waitHttpGone(`${BACKEND_URL}/actuator/health`)
    await waitHttpGone(MAIN_UI_URL)
    await expect(fetch(MAIN_UI_URL)).rejects.toThrow()

    // Внешний контур живёт своей БД: доставки принимаются при остановленных основных сервисах.
    for (const operationId of operations) {
      const receipt = await submitExternalTask(businessTaskId, operationId, EXTERNAL_TITLE)
      expect(receipt.status, 'Приём внешней операции без основных сервисов').toBe(202)
    }

    const meCookie = await ownerSessionCookie()
    const me = await managementApiGet(meCookie, '/management/api/me')
    expect(me.status, 'GET /management/api/me без основного приложения').toBe(200)
    expect(me.body).toMatchObject({ login: 'owner' })

    const tracked = await newTrackedPage(browser, {
      ignoreConsoleError: isConsoleHttpStatus(401),
    })
    await loginOwner(tracked)
    await tracked.page.getByRole('link', { name: 'Операции', exact: true }).click()
    await tracked.page.getByLabel('Фильтр по businessTaskId').fill(businessTaskId)
    await tracked.page.getByRole('button', { name: 'Применить', exact: true }).click()
    await expect(tracked.page.locator('tbody tr')).toHaveCount(2)
    await tracked.page.getByRole('link', { name: 'Исполнения', exact: true }).click()
    await expect(
      tracked.page.getByRole('heading', { level: 1, name: 'Журнал бизнес-исполнений' }),
    ).toBeVisible()
    await tracked.page.getByLabel('Фильтр по businessTaskId').fill(businessTaskId)
    await tracked.page.getByRole('button', { name: 'Применить', exact: true }).click()
    await expect(tracked.page.locator('tbody tr'), 'Одно исполнение при двух операциях').toHaveCount(1)
    tracked.assertClean('консоль владельца без основных сервисов')
    await tracked.page.close()
  } finally {
    // Восстановление в порядке зависимостей: БД → backend → frontend (up -d не пересоздаёт соседей).
    await ensureServicesUp(['main-db', 'backend', 'frontend'])
  }

  const health = await fetch(`${BACKEND_URL}/actuator/health`)
  expect(health.status, 'Backend восстановлен').toBe(200)
  const spa = await fetch(new URL('/login', MAIN_UI_URL).toString())
  expect(spa.status, 'Основной SPA восстановлен').toBe(200)
})
