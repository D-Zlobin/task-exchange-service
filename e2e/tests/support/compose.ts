import { execFile } from 'node:child_process'
import { promisify } from 'node:util'
import * as path from 'node:path'

const execFileAsync = promisify(execFile)

export const COMPOSE_PROJECT = process.env.COMPOSE_PROJECT ?? 'secreate'
export const REPO_ROOT = path.resolve(__dirname, '..', '..', '..')

/** Все сервисы проектного Compose в порядке восстановления: сначала БД, затем приложения. */
export const ALL_SERVICES = ['main-db', 'emulator-db', 'backend', 'emulator', 'frontend'] as const

export class ComposeError extends Error {}

/**
 * URL основного SPA (nginx фронтенда). Продублирован здесь без импорта
 * browser.ts, чтобы compose-helper не зависел от @playwright/test.
 */
const MAIN_UI_URL = process.env.E2E_MAIN_UI_URL ?? 'http://127.0.0.1'

interface ProxyProbe {
  ok: boolean
  detail: string
}

/**
 * Сквозная проверка пути SPA → nginx → backend: анонимный /api/me обязан
 * вернуть 401 с JSON ErrorResponse именно backend. Контейнерные health-проверки
 * идут на опубликованные порты напрямую и не видят сломанный proxy (например,
 * устаревший IP upstream: frontend/nginx.conf обязан перерезолвить backend
 * через Docker resolver 127.0.0.11).
 */
async function probeProxyToBackend(): Promise<ProxyProbe> {
  try {
    const response = await fetch(`${MAIN_UI_URL}/api/me`, {
      headers: { Accept: 'application/json' },
      signal: AbortSignal.timeout(5_000),
    })
    const contentType = response.headers.get('content-type') ?? ''
    const body = await response.text().catch(() => '')
    if (response.status === 401 && contentType.includes('application/json')) {
      return { ok: true, detail: 'HTTP 401 application/json' }
    }
    const excerpt = body.length > 200 ? `${body.slice(0, 200)}…(${body.length} байт)` : body
    return {
      ok: false,
      detail: `HTTP ${response.status}, content-type "${contentType}", тело: ${excerpt}`,
    }
  } catch (error) {
    return {
      ok: false,
      detail: `сетевой сбой: ${error instanceof Error ? error.message : String(error)}`,
    }
  }
}

/**
 * Гарантированно поднимает перечисленные сервисы (`up -d` не пересоздаёт
 * работающие контейнеры и дожидается зависимостей) и дожидается их health.
 * Используется в beforeAll/finally, чтобы сценарий не зависел от того, какое
 * состояние оставил предыдущий спек или упавший тест.
 *
 * Когда поднимаются и backend, и frontend, дополнительно выполняется сквозная
 * проверка /api/ через nginx. Это детектор регрессии production-конфигурации
 * прокси (frontend/nginx.conf с resolver 127.0.0.11), а не механизм ремонта:
 * при несовпадении выбрасывается явная ошибка с диагностикой — автоматический
 * restart frontend маскировал бы дефект. Повторные попытки зонда покрывают
 * только короткую неготовность сразу после healthy.
 */
export async function ensureServicesUp(
  services: readonly string[] = ALL_SERVICES,
): Promise<void> {
  await compose(['up', '-d', ...services])
  await waitHealthy([...services])
  if (services.includes('backend') && services.includes('frontend')) {
    // Окно повторов заведомо длиннее valid=5s кэша resolver в nginx.conf:
    // сразу после смены IP backend закэшированный адрес может отвечать ещё
    // несколько секунд, и это штатное самовосстановление, а не регрессия.
    let probe = await probeProxyToBackend()
    for (let attempt = 0; !probe.ok && attempt < 6; attempt++) {
      await new Promise((resolve) => setTimeout(resolve, 1_000))
      probe = await probeProxyToBackend()
    }
    if (!probe.ok) {
      const logs = await composeQuiet(['logs', '--no-color', '--tail', '80', 'frontend'])
      throw new ComposeError(
        `Сквозная проверка /api/ через nginx не прошла: ${probe.detail}\n` +
          'Ожидался HTTP 401 с JSON ErrorResponse от backend (прокси frontend/nginx.conf).\n' +
          `Логи frontend:\n${logs}`,
      )
    }
  }
}

/** Выполняет `docker compose -p <project> ...` от корня репозитория. */
export async function compose(args: string[], maxBuffer = 32 * 1024 * 1024): Promise<string> {
  try {
    const { stdout } = await execFileAsync(
      'docker',
      ['compose', '-p', COMPOSE_PROJECT, ...args],
      { cwd: REPO_ROOT, maxBuffer },
    )
    return stdout
  } catch (error) {
    const err = error as Error & { stdout?: string; stderr?: string }
    throw new ComposeError(
      `docker compose ${args.join(' ')} завершился ошибкой: ${err.message}\n${err.stderr ?? ''}`,
    )
  }
}

export async function composeQuiet(args: string[]): Promise<string> {
  return compose(args).catch((error: ComposeError) => error.message)
}

async function containerId(service: string): Promise<string> {
  const id = (await compose(['ps', '-q', service])).trim()
  if (!id) throw new ComposeError(`Контейнер сервиса не найден: ${service}`)
  return id
}

async function healthStatus(service: string): Promise<string> {
  const id = await containerId(service)
  const { stdout } = await execFileAsync('docker', [
    'inspect', '-f',
    '{{if .State.Health}}{{.State.Health.Status}}{{else}}{{.State.Status}}{{end}}',
    id,
  ])
  return stdout.trim()
}

/** Ждёт healthy для каждого сервиса; при неудаче кидает ошибку с логами сервиса. */
export async function waitHealthy(services: string[], timeoutMs = 420_000): Promise<void> {
  const deadline = Date.now() + timeoutMs
  for (const service of services) {
    let status = ''
    while (Date.now() < deadline) {
      status = await healthStatus(service).catch(() => 'missing')
      if (status === 'healthy') break
      if (status === 'exited' || status === 'dead' || status === 'unhealthy') break
      await new Promise((resolve) => setTimeout(resolve, 2_000))
    }
    if (status !== 'healthy') {
      const logs = await composeQuiet(['logs', '--no-color', '--tail', '120', service])
      throw new ComposeError(`Сервис ${service} не стал healthy (последний статус: ${status})\n${logs}`)
    }
  }
}

/** Ждёт, пока URL перестанет отвечать (контейнер остановлен). */
export async function waitHttpGone(url: string, timeoutMs = 60_000): Promise<void> {
  const deadline = Date.now() + timeoutMs
  for (;;) {
    try {
      const response = await fetch(url, { signal: AbortSignal.timeout(3_000) })
      await response.arrayBuffer().catch(() => undefined)
      if (Date.now() > deadline) {
        throw new ComposeError(`URL всё ещё отвечает ${response.status}: ${url}`)
      }
    } catch (error) {
      if (error instanceof ComposeError) throw error
      return // сетевой сбой = сервис недоступен
    }
    await new Promise((resolve) => setTimeout(resolve, 1_000))
  }
}

/** Метка времени старта контейнера — граница логов для проверок после restart. */
export async function containerStartedAt(service: string): Promise<string> {
  const id = await containerId(service)
  const { stdout } = await execFileAsync('docker', ['inspect', '-f', '{{.State.StartedAt}}', id])
  return stdout.trim()
}

/** Логи контейнера, записанные не раньше метки времени (RFC 3339 из inspect). */
export async function logsSince(service: string, since: string): Promise<string> {
  const id = await containerId(service)
  // docker logs --since не принимает наносекунды из .State.StartedAt.
  const normalized = since.replace(/\.\d+Z$/, 'Z')
  const { stdout } = await execFileAsync('docker', ['logs', '--since', normalized, id], {
    maxBuffer: 32 * 1024 * 1024,
  })
  return stdout
}
