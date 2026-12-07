// Проверяет, что версионируемый src/api/schema.d.ts синхронизирован с контрактом
// docs/contracts/emulator-api.openapi.yaml: повторяет генерацию (types:generate)
// во временный файл и сравнивает результат побайтово. Любое расхождение — ошибка.
// process.exit() не используется: finally должен успеть удалить временный файл.
import { spawnSync } from 'node:child_process'
import { readFileSync, rmSync, existsSync } from 'node:fs'
import { createRequire } from 'node:module'
import { dirname, join } from 'node:path'
import { fileURLToPath } from 'node:url'

const require = createRequire(import.meta.url)
const contractPath = fileURLToPath(new URL('../../../docs/contracts/emulator-api.openapi.yaml', import.meta.url))
const schemaPath = fileURLToPath(new URL('../src/api/schema.d.ts', import.meta.url))
const tmpPath = join(dirname(schemaPath), '.schema.d.ts.check')

const pkgJsonPath = require.resolve('openapi-typescript/package.json')
const pkg = JSON.parse(readFileSync(pkgJsonPath, 'utf8'))
const binField = typeof pkg.bin === 'string' ? pkg.bin : pkg.bin['openapi-typescript']
const cliPath = join(dirname(pkgJsonPath), binField)

let exitCode = 0
try {
  const run = spawnSync(process.execPath, [cliPath, contractPath, '-o', tmpPath], {
    stdio: 'inherit',
  })
  if (run.error) throw run.error
  if (run.status !== 0) {
    console.error('types:check: openapi-typescript завершился с ошибкой')
    exitCode = run.status ?? 1
  } else if (!existsSync(schemaPath)) {
    console.error(`types:check: отсутствует версионируемый ${schemaPath} — выполните npm run types:generate`)
    exitCode = 1
  } else {
    const generated = readFileSync(tmpPath, 'utf8')
    const committed = readFileSync(schemaPath, 'utf8')

    if (generated === committed) {
      console.log('types:check: src/api/schema.d.ts синхронизирован с контрактом эмулятора')
    } else {
      const generatedLines = generated.split('\n')
      const committedLines = committed.split('\n')
      let firstDiffLine = 0
      const maxLines = Math.max(generatedLines.length, committedLines.length)
      while (
        firstDiffLine < maxLines &&
        generatedLines[firstDiffLine] === committedLines[firstDiffLine]
      ) {
        firstDiffLine += 1
      }
      console.error(
        `types:check: src/api/schema.d.ts НЕ синхронизирован с ${contractPath} ` +
          `(первое расхождение на строке ${firstDiffLine + 1}). Выполните npm run types:generate.`,
      )
      exitCode = 1
    }
  }
} catch (error) {
  console.error('types:check: не удалось выполнить проверку:', error)
  exitCode = 1
} finally {
  rmSync(tmpPath, { force: true })
}

process.exitCode = exitCode
