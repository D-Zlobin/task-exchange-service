import { execFile } from 'node:child_process'
import { promisify } from 'node:util'
import * as path from 'node:path'

const execFileAsync = promisify(execFile)

export const COMPOSE_PROJECT = process.env.COMPOSE_PROJECT ?? 'secreate'
export const REPO_ROOT = path.resolve(__dirname, '..', '..', '..')

/** Все сервисы проектного Compose в порядке восстановления: сначала БД, затем приложения. */
export const ALL_SERVICES = ['main-db', 'emulator-db', 'backend', 'emulator', 'frontend'] as const

/**
 * Гарантированно поднимает перечисленные сервисы (`up -d` не пересоздаёт
 * работающие контейнеры и дожидается зависимостей) и дожидается их health.
 * Используется в beforeAll/finally, чтобы сценарий не зависел от того, какое
 * состояние оставил предыдущий спек или упавший тест.
 */
export async function ensureServicesUp(
  services: readonly string[] = ALL_SERVICES,
): Promise<void> {
  await compose(['up', '-d', ...services])
  await waitHealthy([...services])
}

export class ComposeError extends Error {}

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
