#!/usr/bin/env node
import { mkdirSync, readFileSync, writeFileSync } from 'node:fs'
import path from 'node:path'
import { fileURLToPath } from 'node:url'

const ROOT = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '../../..')
const [firstPath, secondPath, negativePath, outputDir] = process.argv.slice(2)
if (!outputDir) {
  throw new Error('Использование: regression-readiness.mjs <run-1-manifest> <run-2-manifest> <negative-manifest> <output-dir>')
}

function readJson(file) {
  return JSON.parse(readFileSync(file, 'utf8'))
}

function relative(file) {
  return path.relative(ROOT, path.resolve(file)).split(path.sep).join('/')
}

function linkFromOutput(file) {
  return path.relative(outputDir, path.resolve(file)).split(path.sep).join('/')
}

const first = readJson(firstPath)
const second = readJson(secondPath)
const negative = readJson(negativePath)
const errors = []

if (first.ok !== true || second.ok !== true) errors.push('Оба основных запуска должны иметь ok=true')
if (first.runnerExitCode !== 0 || second.runnerExitCode !== 0) errors.push('Основной runner должен завершиться с rc=0')
if (first.cleanupExitCode !== 0 || second.cleanupExitCode !== 0) errors.push('Очистка основных запусков должна быть зелёной')
if (first.runId === second.runId) errors.push('Run ID основных запусков совпадает')
if (first.composeProject === second.composeProject) errors.push('Compose project основных запусков совпадает')
if (JSON.stringify(first.ports) === JSON.stringify(second.ports)) errors.push('Порты основных запусков совпадают')
if (first.gitHead !== second.gitHead || first.gitHead !== negative.gitHead) errors.push('Git HEAD запусков различается')

const firstCategories = new Map(first.categories.map((category) => [category.id, category]))
const secondCategories = new Map(second.categories.map((category) => [category.id, category]))
const requiredCategories = ['unit', 'api-concurrency', 'emulator-db', 'frontend', 'e2e']
for (const id of requiredCategories) {
  const a = firstCategories.get(id)
  const b = secondCategories.get(id)
  if (!a || !b) {
    errors.push(`Категория ${id} отсутствует в одном из manifest`)
    continue
  }
  if (a.status !== 'passed' || b.status !== 'passed') errors.push(`Категория ${id} не зелёная`)
  if (a.total <= 0 || a.total !== b.total || a.passed !== b.passed) {
    errors.push(`Counts категории ${id} различаются: ${a.passed}/${a.total} и ${b.passed}/${b.total}`)
  }
  if (a.skipped !== 0 || b.skipped !== 0) errors.push(`Категория ${id} содержит skip`)
}
if (firstCategories.size !== requiredCategories.length || secondCategories.size !== requiredCategories.length) {
  errors.push('Неожиданный набор категорий')
}

const acceptanceIds = ['П01', ...Array.from({ length: 16 }, (_, index) => `П${String(index + 2).padStart(2, '0')}`)]
for (const id of acceptanceIds) {
  if (first.acceptance[id] !== 'passed' || second.acceptance[id] !== 'passed') {
    errors.push(`${id} не подтверждён в обоих запусках`)
  }
}
const expectedPending = ['П01-full', 'П18', 'П19-full']
for (const [label, manifest] of [['run-1', first], ['run-2', second]]) {
  const pending = manifest.pending.map((item) => item.id).sort()
  if (JSON.stringify(pending) !== JSON.stringify([...expectedPending].sort())) {
    errors.push(`${label}: неожиданный pending-список ${pending.join(', ')}`)
  }
}
if (negative.ok !== false || negative.runnerExitCode === 0) {
  errors.push('Контрольный красный запуск должен иметь ok=false и ненулевой rc')
}
if (negative.cleanupExitCode !== 0) errors.push('Очистка контрольного красного запуска не прошла')
if (!negative.categories.some((category) => category.status === 'failed')) {
  errors.push('В контрольном красном запуске нет failed-категории')
}
if (!negative.categories.some((category) => category.status === 'missing')) {
  errors.push('Контрольный частичный запуск не содержит missing-категорий')
}

const runs = [
  { label: 'run-1', manifest: first, path: firstPath },
  { label: 'run-2', manifest: second, path: secondPath },
]
const summary = {
  schemaVersion: 1,
  generatedAt: new Date().toISOString(),
  profile: 'available-p19',
  ok: errors.length === 0,
  errors,
  runs: runs.map((run) => ({
    label: run.label,
    runId: run.manifest.runId,
    composeProject: run.manifest.composeProject,
    gitHead: run.manifest.gitHead,
    manifest: relative(run.path),
    categories: run.manifest.categories,
    acceptance: run.manifest.acceptance,
  })),
  negativeControl: {
    runId: negative.runId,
    manifest: relative(negativePath),
    runnerExitCode: negative.runnerExitCode,
    ok: negative.ok,
    categories: negative.categories,
  },
  repeatability: {
    status: errors.length === 0 ? 'passed' : 'failed',
    retries: 0,
    requirement: 'Одинаковые обязательные counts, skipped=0, разные чистые окружения и сохранённые исходные результаты.',
  },
  readiness: {
    availableP19: errors.length === 0 ? 'passed' : 'failed',
    'П01-full': 'pending-step-7',
    'П18': 'pending-step-7',
    'П19-full': 'pending-step-8',
  },
}
mkdirSync(outputDir, { recursive: true })
writeFileSync(path.join(outputDir, 'manifest.json'), `${JSON.stringify(summary, null, 2)}\n`)
const categoryRows = requiredCategories.map((id) => {
  const a = firstCategories.get(id)
  const b = secondCategories.get(id)
  return `| ${id} | ${a?.passed ?? 0}/${a?.total ?? 0} | ${b?.passed ?? 0}/${b?.total ?? 0} | ${a?.skipped ?? '—'} / ${b?.skipped ?? '—'} |`
}).join('\n')
writeFileSync(
  path.join(outputDir, 'SUMMARY.md'),
  `# Манифест готовности доступного П19\n\n` +
    `Итог: **${summary.ok ? 'passed' : 'failed'}**.\n\n` +
    `| Категория | run-1 | run-2 | skipped 1/2 |\n| --- | ---: | ---: | ---: |\n${categoryRows}\n\n` +
    `Основные manifest: [run-1](${linkFromOutput(firstPath)}), [run-2](${linkFromOutput(secondPath)}). ` +
    `Контрольный красный: [${negative.runId}](${linkFromOutput(negativePath)}), rc=${negative.runnerExitCode}.\n\n` +
    `Доступная часть П19: ${summary.readiness.availableP19}. Полный П01 и П18 — шаг 7; полный П19 — шаг 8.\n`,
)
console.log(`readiness: ok=${summary.ok}, manifest=${path.join(outputDir, 'manifest.json')}`)
for (const error of errors) console.error(error)
if (!summary.ok) process.exitCode = 1
