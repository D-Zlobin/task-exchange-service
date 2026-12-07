// Проверяет, что версионируемые типы src/api/schema.d.ts синхронизированы
// с контрактом docs/contracts/main-api.openapi.yaml: повторно генерирует типы
// во временный файл и сверяет байт-в-байт с закоммиченным. При расхождении
// завершается кодом 1 с подсказкой обновить типы через `npm run types:generate`.
import { execFileSync } from 'node:child_process'
import { createRequire } from 'node:module'
import { dirname, resolve } from 'node:path'
import { fileURLToPath } from 'node:url'
import { readFileSync, rmSync } from 'node:fs'

const root = resolve(dirname(fileURLToPath(import.meta.url)), '..')
const contract = resolve(root, '../docs/contracts/main-api.openapi.yaml')
const committed = resolve(root, 'src/api/schema.d.ts')
const generated = resolve(root, 'src/api/schema.d.ts.check')

const require = createRequire(import.meta.url)
const cli = resolve(dirname(require.resolve('openapi-typescript/package.json')), 'bin/cli.js')

try {
  execFileSync(process.execPath, [cli, contract, '-o', generated], { stdio: 'inherit' })
  const expected = readFileSync(committed, 'utf8')
  const actual = readFileSync(generated, 'utf8')
  if (actual !== expected) {
    console.error(
      '\n[types:check] Типы в src/api/schema.d.ts расходятся с docs/contracts/main-api.openapi.yaml.\n' +
        '[types:check] Выполните `npm run types:generate` и закоммитьте обновлённый файл.\n',
    )
    process.exitCode = 1
  } else {
    console.log('[types:check] Типы синхронизированы с контрактом.')
  }
} finally {
  rmSync(generated, { force: true })
}
