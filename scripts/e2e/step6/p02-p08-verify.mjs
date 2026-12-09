// WP-06-06: верификация консолидированной группы П02–П08 против manifest и
// исходных Playwright JSON-отчётов. Проверяет:
//   1. стабильность test IDs: каждый entry manifest указывает на строку spec-файла
//      с `test('<title>'`;
//   2. предварительный `playwright test --list --reporter=json` выбрал ровно
//      тесты manifest (все и только они);
//   3. каждый прогон: exit code 0, набор результатов совпал с manifest,
//      каждый тест passed, skipped=0, unexpected=0.
// Использование: p02-p08-verify.mjs <manifest.json> <expected-tests.json> <run-dir> [run-dir...]
import { existsSync, readFileSync, writeFileSync } from 'node:fs'
import path from 'node:path'
import { fileURLToPath } from 'node:url'

const ROOT = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '../../..')

const [manifestPath, expectedPath, ...runDirs] = process.argv.slice(2)
if (!manifestPath || !expectedPath || runDirs.length === 0) {
  throw new Error(
    'Использование: p02-p08-verify.mjs <manifest.json> <expected-tests.json> <run-dir> [run-dir...]',
  )
}

function readJson(file) {
  return JSON.parse(readFileSync(file, 'utf8'))
}

function flattenSuites(suites = []) {
  return suites.flatMap((suite) => [...(suite.specs ?? []), ...flattenSuites(suite.suites)])
}

function specKey(spec) {
  return `${spec.file} › ${spec.title}`
}

function specPassed(spec) {
  return (
    spec.ok === true &&
    spec.tests.length > 0 &&
    spec.tests.every(
      (test) =>
        test.expectedStatus === 'passed' &&
        test.status === 'expected' &&
        test.results.length > 0 &&
        test.results.at(-1).status === 'passed',
    )
  )
}

function specSkipped(spec) {
  return spec.tests.some(
    (test) =>
      test.status === 'skipped' ||
      test.expectedStatus === 'skipped' ||
      test.results.some((result) => result.status === 'skipped'),
  )
}

const manifest = readJson(manifestPath)
const errors = []

// --- 1. Стабильность test IDs в исходных spec-файлах --------------------------
const manifestKeys = new Set()
for (const entry of manifest.tests) {
  const key = `${entry.file} › ${entry.title}`
  if (manifestKeys.has(key)) errors.push(`дубль в manifest: ${key}`)
  manifestKeys.add(key)
  const source = path.join(ROOT, 'e2e', 'tests', entry.file)
  if (!existsSync(source)) {
    errors.push(`spec-файл не найден: ${entry.file}`)
    continue
  }
  const line = readFileSync(source, 'utf8').split('\n')[entry.line - 1] ?? ''
  if (!line.includes(`test('${entry.title}'`) && !line.includes(`test(\`${entry.title}\``)) {
    errors.push(`несовпадение test ID: ${entry.id} ожидал test('${entry.title}'`)
  }
}
if (manifestKeys.size !== manifest.expectedTotal) {
  errors.push(
    `в manifest ${manifestKeys.size} тестов, ожидалось expectedTotal=${manifest.expectedTotal}`,
  )
}
const scenarioCount = manifest.tests.filter((t) => t.kind === 'scenario').length
const infraCount = manifest.tests.filter((t) => t.kind === 'infra-prereq').length
if (scenarioCount !== manifest.expectedScenarios || infraCount !== manifest.expectedInfraPrereqs) {
  errors.push(
    `состав manifest: scenarios=${scenarioCount} (ожидалось ${manifest.expectedScenarios}), ` +
      `infra-prereqs=${infraCount} (ожидалось ${manifest.expectedInfraPrereqs})`,
  )
}

// --- 2. Предварительный список --list ------------------------------------------
const expectedSpecs = flattenSuites(readJson(expectedPath).suites)
const expectedKeys = new Set(expectedSpecs.map(specKey))
if (expectedSpecs.length !== manifestKeys.size) {
  errors.push(
    `--list обнаружил ${expectedSpecs.length} тестов, в manifest ${manifestKeys.size}`,
  )
}
for (const key of manifestKeys) {
  if (!expectedKeys.has(key)) errors.push(`--list не выбрал тест manifest: ${key}`)
}
for (const key of expectedKeys) {
  if (!manifestKeys.has(key)) errors.push(`--list выбрал внесписковый тест: ${key}`)
}

// --- 3. Прогоны -----------------------------------------------------------------
const runs = runDirs.map((runDir) => {
  const runErrors = []
  const exitCodePath = path.join(runDir, 'exit-code.txt')
  let exitCode = null
  if (existsSync(exitCodePath)) {
    exitCode = Number(readFileSync(exitCodePath, 'utf8').trim())
  } else {
    runErrors.push(`нет файла exit-code.txt в ${runDir}`)
  }

  let specs = []
  let stats = null
  try {
    const report = readJson(path.join(runDir, 'results.json'))
    specs = flattenSuites(report.suites)
    stats = report.stats
  } catch (error) {
    runErrors.push(`JSON-отчёт недоступен: ${error.message}`)
  }

  const actualKeys = new Set(specs.map(specKey))
  const missing = [...manifestKeys].filter((key) => !actualKeys.has(key))
  const extra = [...actualKeys].filter((key) => !manifestKeys.has(key))
  const failed = specs.filter((spec) => !specPassed(spec))
  const skipped = specs.filter(specSkipped)

  if (exitCode !== 0) runErrors.push(`runner завершился с rc=${exitCode}`)
  if (missing.length > 0) runErrors.push(`отсутствуют результаты ${missing.length} тестов`)
  if (extra.length > 0) runErrors.push(`обнаружены ${extra.length} внесписковых тестов`)
  if (failed.length > 0) {
    runErrors.push(`не прошли ${failed.length} тестов: ${failed.map(specKey).join('; ')}`)
  }
  if (skipped.length > 0) {
    runErrors.push(`пропущены ${skipped.length} тестов: ${skipped.map(specKey).join('; ')}`)
  }
  if (stats) {
    if (stats.expected !== manifest.expectedTotal) {
      runErrors.push(`stats.expected=${stats.expected}, ожидалось ${manifest.expectedTotal}`)
    }
    if (stats.skipped !== 0) runErrors.push(`stats.skipped=${stats.skipped}`)
    if (stats.unexpected !== 0) runErrors.push(`stats.unexpected=${stats.unexpected}`)
  }

  return {
    runDir,
    exitCode,
    total: specs.length,
    passed: specs.filter(specPassed).length,
    skipped: skipped.length,
    missing,
    extra,
    failed: failed.map(specKey),
    stats,
    errors: runErrors,
    ok: runErrors.length === 0,
  }
})

for (const run of runs) {
  console.log(
    `${path.basename(run.runDir)}: ${run.ok ? 'passed' : 'failed'}, ` +
      `${run.passed}/${manifest.expectedTotal}, skipped=${run.skipped}, rc=${run.exitCode}`,
  )
  for (const error of run.errors) console.error(`${path.basename(run.runDir)}: ${error}`)
}
for (const error of errors) console.error(`verify: ${error}`)

const summary = {
  generatedAt: new Date().toISOString(),
  manifest: path.relative(ROOT, path.resolve(manifestPath)),
  expectedTotal: manifest.expectedTotal,
  scenarios: scenarioCount,
  infraPrereqs: infraCount,
  staticErrors: errors,
  runs: runs.map((run) => ({
    runDir: path.relative(ROOT, path.resolve(run.runDir)),
    ok: run.ok,
    exitCode: run.exitCode,
    total: run.total,
    passed: run.passed,
    skipped: run.skipped,
    stats: run.stats
      ? {
          expected: run.stats.expected,
          skipped: run.stats.skipped,
          unexpected: run.stats.unexpected,
          flaky: run.stats.flaky,
          duration: run.stats.duration,
        }
      : null,
    missing: run.missing,
    extra: run.extra,
    failed: run.failed,
    errors: run.errors,
  })),
  ok: errors.length === 0 && runs.every((run) => run.ok),
}
const summaryPath = path.join(path.dirname(path.resolve(runDirs[0])), 'verify-summary.json')
writeFileSync(summaryPath, `${JSON.stringify(summary, null, 2)}\n`)
console.log(`Сводка: ${summaryPath}`)
if (!summary.ok) process.exitCode = 1
