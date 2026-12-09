#!/usr/bin/env node
// WP-06-07: проверка двух чистых прогонов группы П09–П17.
// Сверяет результаты run-1/run-2 с предварительным списком тестов и manifest:
// rc=0, совпадение набора, все пройдены, skipped=0; пишет summary.json.
//
// Использование:
//   p09-p17-verify.mjs <expected-tests.json> <results-root> <manifest.json>
import { readFileSync, writeFileSync } from 'node:fs'
import path from 'node:path'

const [expectedPath, resultsRoot, manifestPath] = process.argv.slice(2)
if (!expectedPath || !resultsRoot || !manifestPath) {
  throw new Error('Использование: p09-p17-verify.mjs <expected-tests.json> <results-root> <manifest.json>')
}

function flattenSuites(suites = []) {
  return suites.flatMap((suite) => [...(suite.specs ?? []), ...flattenSuites(suite.suites)])
}
function readJson(file) {
  return JSON.parse(readFileSync(file, 'utf8'))
}
function indexSpecs(specs) {
  const indexed = new Map()
  for (const spec of specs) {
    if (indexed.has(spec.id)) throw new Error(`Повторный Playwright test id: ${spec.id}`)
    indexed.set(spec.id, spec)
  }
  return indexed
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
const expectedSpecs = flattenSuites(readJson(expectedPath).suites)
const expectedById = indexSpecs(expectedSpecs)
const expectedIds = new Set(expectedSpecs.map((spec) => spec.id))
const manifestIds = new Set(manifest.tests.map((entry) => entry.playwright.id))
const outsideManifest = expectedSpecs.filter((spec) => !manifestIds.has(spec.id))
if (outsideManifest.length > 0) {
  throw new Error(
    `Тесты вне manifest П09–П17:\n${outsideManifest
      .map((spec) => `- ${spec.file}:${spec.line} ${spec.title}`)
      .join('\n')}`,
  )
}
if (expectedSpecs.length !== manifest.expectedTestTotal) {
  throw new Error(
    `Ожидалось ${manifest.expectedTestTotal} тестов группы, обнаружено ${expectedSpecs.length}`,
  )
}

const runs = ['run-1', 'run-2'].map((label) => {
  const dir = path.join(resultsRoot, label)
  const exitCode = Number(readFileSync(path.join(dir, 'exit-code.txt'), 'utf8').trim())
  const errors = []
  let actualSpecs = []
  let actualById = new Map()
  try {
    actualSpecs = flattenSuites(readJson(path.join(dir, 'results.json')).suites)
    actualById = indexSpecs(actualSpecs)
  } catch (error) {
    errors.push(`JSON-отчёт недоступен: ${error.message}`)
  }
  const missing = expectedSpecs.filter((spec) => !actualById.has(spec.id))
  const extra = actualSpecs.filter((spec) => !expectedIds.has(spec.id))
  const failed = actualSpecs.filter((spec) => !specPassed(spec))
  const skipped = actualSpecs.filter(specSkipped)
  if (exitCode !== 0) errors.push(`runner завершился с rc=${exitCode}`)
  if (missing.length > 0) errors.push(`отсутствуют результаты ${missing.length} тестов`)
  if (extra.length > 0) errors.push(`обнаружены ${extra.length} внесписковых тестов`)
  if (failed.length > 0) errors.push(`не прошли ${failed.length} тестов`)
  if (skipped.length > 0) errors.push(`пропущены ${skipped.length} тестов`)
  return { label, dir, exitCode, actualById, errors, ok: errors.length === 0 }
})

const checks = {}
for (const entry of manifest.tests) {
  checks[entry.check] ??= {}
  for (const run of runs) {
    const actual = run.actualById.get(entry.playwright.id)
    checks[entry.check][run.label] =
      actual !== undefined && specPassed(actual) ? 'passed' : 'failed'
  }
}

const summary = {
  group: manifest.group,
  package: manifest.package,
  verifiedAt: new Date().toISOString(),
  expectedTestTotal: expectedSpecs.length,
  runs: runs.map((run) => ({
    label: run.label,
    ok: run.ok,
    exitCode: run.exitCode,
    total: run.actualById.size,
    passed: [...run.actualById.values()].filter(specPassed).length,
    skipped: [...run.actualById.values()].filter(specSkipped).length,
    errors: run.errors,
  })),
  checks: Object.fromEntries(
    Object.entries(checks).map(([check, byRun]) => [
      check,
      { 'run-1': byRun['run-1'], 'run-2': byRun['run-2'] },
    ]),
  ),
}
writeFileSync(path.join(resultsRoot, 'summary.json'), `${JSON.stringify(summary, null, 2)}\n`)

for (const run of runs) {
  const line = summary.runs.find((item) => item.label === run.label)
  console.log(
    `${run.label}: ${run.ok ? 'passed' : 'failed'}, ${line.passed}/${line.total}, ` +
      `skipped=${line.skipped}, rc=${run.exitCode}`,
  )
  for (const error of run.errors) console.error(`${run.label}: ${error}`)
}
if (runs.some((run) => !run.ok)) process.exitCode = 1
else console.log('Оба прогона зелёные: набор совпал, skipped=0, все проверки П09–П17 пройдены.')
