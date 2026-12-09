import { expect } from '@playwright/test'
import { httpGet } from '../../../support/browser'
import { psql } from '../../../support/db'

/**
 * Package-helpers набора WP-05-05 (перезапуски, временные сбои и восстановление):
 * независимая проверка применённых миграций Flyway обеих PostgreSQL выделенного
 * Compose-проекта и HTTP health-проверки сервисов. SQL используется только для
 * верификации (SELECT): бизнес-состояние изменяется исключительно через реальные
 * API. Литеральные значения в запросы не подставляются.
 */

/** Интегрированная цепочка миграций основной БД (docs/plan/STATUS.md: V1–V6). */
export const MAIN_DB_MIGRATIONS = ['1', '2', '3', '4', '5', '6'] as const

/** Интегрированная цепочка миграций БД эмулятора (docs/plan/STATUS.md: V1–V4). */
export const EMULATOR_DB_MIGRATIONS = ['1', '2', '3', '4'] as const

export interface AppliedMigration {
  version: string
  success: boolean
  rawSuccess: string
}

/** Применённые миграции Flyway в порядке installed_rank (версия и признак успеха). */
export async function listAppliedMigrations(
  service: 'main-db' | 'emulator-db',
): Promise<AppliedMigration[]> {
  const stdout = await psql(
    service,
    `SELECT version || '|' || success FROM flyway_schema_history
     WHERE version IS NOT NULL ORDER BY installed_rank`,
  )
  return stdout
    .split('\n')
    .filter((line) => line.length > 0)
    .map((line) => {
      const [version, success] = line.split('|')
      return { version, success: success === 't' || success === 'true', rawSuccess: success }
    })
}

/** Каждая ожидаемая версия применена успешно; неуспешных миграций нет. */
export function expectMigrationsApplied(
  migrations: AppliedMigration[],
  expectedVersions: readonly string[],
): void {
  const byVersion = new Map(migrations.map((migration) => [migration.version, migration.success]))
  for (const version of expectedVersions) {
    expect(
      byVersion.get(version),
      `миграция V${version} применена успешно; фактические записи: ${JSON.stringify(migrations)}`,
    ).toBe(true)
  }
  expect(
    migrations.filter((migration) => !migration.success),
    'неуспешных миграций нет',
  ).toEqual([])
}

/** HTTP health сервиса: статус 200 и тело {"status":"UP"}. */
export async function expectHealthUp(url: string): Promise<void> {
  const { status, body } = await httpGet(`${url}/actuator/health`)
  expect(status, `HTTP health ${url}`).toBe(200)
  expect(JSON.parse(body).status, `Тело health ${url}`).toBe('UP')
}
