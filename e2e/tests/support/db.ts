import { compose } from './compose'

/**
 * Доступ к PostgreSQL проектного Compose-окружения для регрессионного набора
 * WP-02-12. Выполняется только `docker compose -p secreate exec -T <db> psql`
 * через общий compose-helper: никакого доступа к секретам хоста и портам БД
 * напрямую. Все данные в запросах — литералы, собранные вызывающим кодом из
 * уникальных UUID прогона; подстановки значений извне не выполняются.
 */

export type DbService = 'main-db' | 'emulator-db'

const DB_NAME: Record<DbService, string> = {
  'main-db': process.env.MAIN_DB_NAME ?? 'secreate_main',
  'emulator-db': process.env.EMULATOR_DB_NAME ?? 'secreate_emulator',
}

const DB_USER: Record<DbService, string> = {
  'main-db': process.env.MAIN_DB_USER ?? 'secreate',
  'emulator-db': process.env.EMULATOR_DB_USER ?? 'secreate',
}

/** Выполняет SQL и возвращает stdout psql; ON_ERROR_STOP превращает SQL-ошибку в исключение. */
export async function psql(service: DbService, sql: string): Promise<string> {
  return compose([
    'exec',
    '-T',
    service,
    'psql',
    '-U',
    DB_USER[service],
    '-d',
    DB_NAME[service],
    '-v',
    'ON_ERROR_STOP=1',
    '-At',
    '-c',
    sql,
  ])
}

/** Первое поле первой строки; пустой результат — null. */
export async function queryScalar(service: DbService, sql: string): Promise<string | null> {
  const stdout = await psql(service, sql)
  const line = stdout.split('\n').find((row) => row.length > 0)
  return line === undefined ? null : line
}

/** Число строк по произвольному FROM…WHERE (вызывающий код передаёт только литералы). */
export async function queryCount(service: DbService, fromWhere: string): Promise<number> {
  const scalar = await queryScalar(service, `SELECT count(*) FROM ${fromWhere}`)
  if (scalar === null) throw new Error(`count(*) вернул пустой результат для: ${fromWhere}`)
  const count = Number(scalar)
  if (!Number.isInteger(count) || count < 0) {
    throw new Error(`count(*) не является числом: "${scalar}" для: ${fromWhere}`)
  }
  return count
}

// ---------------------------------------------------------------------------
// Временный триггер блокировки истории — атомарность создания задания
// ---------------------------------------------------------------------------

const HISTORY_BLOCK_FUNCTION = 'e2e_api_regression_block_history'
const HISTORY_BLOCK_TRIGGER = 'e2e_api_regression_block_history'

/**
 * Устанавливает BEFORE INSERT триггер на task_history основной БД, который
 * всегда бросает исключение: создание задания не сможет зафиксировать историю
 * и обязано откатить всю транзакцию (задание, очередь, ключ). Идемпотентна:
 * подменяет остатки прерванного прогона.
 */
export async function installHistoryInsertBlockTrigger(): Promise<void> {
  await psql(
    'main-db',
    `CREATE OR REPLACE FUNCTION ${HISTORY_BLOCK_FUNCTION}() RETURNS trigger AS $$
BEGIN
  RAISE EXCEPTION 'E2E WP-02-12: намеренная блокировка вставки task_history';
END;
$$ LANGUAGE plpgsql`,
  )
  await psql('main-db', `DROP TRIGGER IF EXISTS ${HISTORY_BLOCK_TRIGGER} ON task_history`)
  await psql(
    'main-db',
    `CREATE TRIGGER ${HISTORY_BLOCK_TRIGGER} BEFORE INSERT ON task_history
     FOR EACH ROW EXECUTE FUNCTION ${HISTORY_BLOCK_FUNCTION}()`,
  )
}

/**
 * Гарантированно снимает триггер и функцию блокировки. Безопасна при
 * частичной установке и при отсутствии объектов.
 */
export async function removeHistoryInsertBlockTrigger(): Promise<void> {
  await psql('main-db', `DROP TRIGGER IF EXISTS ${HISTORY_BLOCK_TRIGGER} ON task_history`)
  await psql('main-db', `DROP FUNCTION IF EXISTS ${HISTORY_BLOCK_FUNCTION}()`)
}
