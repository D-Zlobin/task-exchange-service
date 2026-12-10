#!/usr/bin/env bash
# Полный П01 на одном выделенном чистом Compose-окружении.
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../../.." && pwd -P)"
RUN_ID="${P01_RUN_ID:-$(date -u +%Y%m%dT%H%M%SZ)-$$}"
PROJECT="${P01_PROJECT:-secreate-s7-p01-${RUN_ID,,}}"
RESULTS_ROOT="$ROOT/e2e/test-results/step7/p01"
RUN_DIR="$RESULTS_ROOT/$RUN_ID"
BACKEND_PORT="${BACKEND_PORT:?Задайте свободный BACKEND_PORT}"
EMULATOR_PORT="${EMULATOR_PORT:?Задайте свободный EMULATOR_PORT}"
FRONTEND_PORT="${FRONTEND_PORT:?Задайте свободный FRONTEND_PORT}"
MAIN_DB_PORT="${MAIN_DB_PORT:?Задайте свободный MAIN_DB_PORT}"
EMULATOR_DB_PORT="${EMULATOR_DB_PORT:?Задайте свободный EMULATOR_DB_PORT}"

[[ "$RUN_ID" =~ ^[A-Za-z0-9._-]+$ ]] || { echo 'Некорректный P01_RUN_ID' >&2; exit 2; }
[[ "$PROJECT" =~ ^(secreate-s7|secreate-s8)[a-z0-9_-]*$ ]] || { echo 'P01_PROJECT должен начинаться с secreate-s7 или secreate-s8' >&2; exit 2; }
[[ ! -e "$RUN_DIR" ]] || { echo "Результаты уже существуют: $RUN_DIR" >&2; exit 2; }
mkdir -p "$RUN_DIR"
export BACKEND_PORT EMULATOR_PORT FRONTEND_PORT MAIN_DB_PORT EMULATOR_DB_PORT
COMPOSE=(docker compose -p "$PROJECT" -f "$ROOT/docker-compose.yml")
CURRENT_STEP=prerequisites

finish() {
  local original_rc=$?
  trap - EXIT
  set +e
  "${COMPOSE[@]}" ps >"$RUN_DIR/compose-ps-final.txt" 2>&1
  "${COMPOSE[@]}" logs --no-color >"$RUN_DIR/compose-diagnostics.log" 2>&1
  "${COMPOSE[@]}" down --volumes --remove-orphans >"$RUN_DIR/cleanup.log" 2>&1
  local cleanup_rc=$?
  RUN_DIR="$RUN_DIR" RUN_ID="$RUN_ID" PROJECT="$PROJECT" ORIGINAL_RC="$original_rc" \
    CLEANUP_RC="$cleanup_rc" CURRENT_STEP="$CURRENT_STEP" GIT_HEAD="$(git -C "$ROOT" rev-parse HEAD)" \
    node -e '
      const fs = require("fs");
      const dir = process.env.RUN_DIR;
      const read = (name) => { try { return JSON.parse(fs.readFileSync(`${dir}/${name}`, "utf8")); } catch { return null; } };
      const initial = read("http-initial.json");
      const seeded = read("http-seeded.json");
      const repeated = read("http-repeated.json");
      let reseedGuard = null;
      try {
        const text = fs.readFileSync(`${dir}/reseed-guard.log`, "utf8");
        reseedGuard = JSON.parse(text.slice(0, text.lastIndexOf("\nOK:")));
      } catch {}
      const manifest = read("initial-seed/dataset-manifest.json");
      const repeatManifest = read("repeat-seed/dataset-manifest.json");
      const originalRc = Number(process.env.ORIGINAL_RC);
      const cleanupRc = Number(process.env.CLEANUP_RC);
      const result = {
        testId: "S07-WP07-05-P01",
        acceptance: "П01",
        runId: process.env.RUN_ID,
        composeProject: process.env.PROJECT,
        gitHead: process.env.GIT_HEAD,
        currentStep: process.env.CURRENT_STEP,
        runnerExitCode: originalRc,
        cleanupExitCode: cleanupRc,
        checks: {
          initialHttp: initial ? { failed: initial.failed, passed: initial.passed, total: initial.total } : null,
          seededHttp: seeded ? { failed: seeded.failed, passed: seeded.passed, total: seeded.total } : null,
          repeatedHttp: repeated ? { failed: repeated.failed, passed: repeated.passed, total: repeated.total } : null,
          reseedGuard: reseedGuard ? { failed: reseedGuard.failed, passed: reseedGuard.passed, total: reseedGuard.total } : null,
          initialDataset: manifest ? { sourceTaskCount: manifest.sourceTaskCount, contentHash: manifest.canonical.contentHash, failed: manifest.verification.failed } : null,
          repeatedDataset: repeatManifest ? { sourceTaskCount: repeatManifest.sourceTaskCount, contentHash: repeatManifest.canonical.contentHash, failed: repeatManifest.verification.failed } : null
        },
        status: originalRc === 0 && cleanupRc === 0 ? "passed" : "failed"
      };
      fs.writeFileSync(`${dir}/manifest.json`, JSON.stringify(result, null, 2) + "\n");
    ' >"$RUN_DIR/finalize.log" 2>&1
  local finalize_rc=$?
  if [[ "$original_rc" -eq 0 && ( "$cleanup_rc" -ne 0 || "$finalize_rc" -ne 0 ) ]]; then
    original_rc=1
  fi
  echo "П01: rc=$original_rc, cleanup=$cleanup_rc, результаты=$RUN_DIR"
  exit "$original_rc"
}
trap finish EXIT

command -v docker >/dev/null 2>&1
command -v python3 >/dev/null 2>&1
command -v node >/dev/null 2>&1
docker info >/dev/null
for port in "$BACKEND_PORT" "$EMULATOR_PORT" "$FRONTEND_PORT" "$MAIN_DB_PORT" "$EMULATOR_DB_PORT"; do
  [[ "$port" =~ ^[0-9]+$ ]] || { echo "Некорректный порт: $port" >&2; exit 2; }
done

{
  echo "runId=$RUN_ID"
  echo "composeProject=$PROJECT"
  echo "gitHead=$(git -C "$ROOT" rev-parse HEAD)"
  echo "startedAt=$(date -u +%Y-%m-%dT%H:%M:%SZ)"
  echo "ports=$BACKEND_PORT,$EMULATOR_PORT,$FRONTEND_PORT,$MAIN_DB_PORT,$EMULATOR_DB_PORT"
  docker --version
  docker compose version
} >"$RUN_DIR/environment.txt"
git -C "$ROOT" status --porcelain >"$RUN_DIR/source-status.txt"

CURRENT_STEP=clean-start
"${COMPOSE[@]}" down --volumes --remove-orphans >"$RUN_DIR/clean-start.log" 2>&1
"${COMPOSE[@]}" config -q
"${COMPOSE[@]}" up -d --build >"$RUN_DIR/compose-up.log" 2>&1

CURRENT_STEP=health
for attempt in $(seq 1 90); do
  healthy=0
  for service in main-db emulator-db backend emulator frontend; do
    status="$(docker inspect --format '{{if .State.Health}}{{.State.Health.Status}}{{else}}{{.State.Status}}{{end}}' "$PROJECT-$service-1" 2>/dev/null || true)"
    [[ "$status" == healthy ]] && healthy=$((healthy + 1))
  done
  [[ "$healthy" -eq 5 ]] && break
  sleep 2
done
[[ "$healthy" -eq 5 ]] || { echo 'Не все пять сервисов healthy' >&2; exit 1; }
"${COMPOSE[@]}" ps --format json >"$RUN_DIR/compose-ps.json"

CURRENT_STEP=initial-http
python3 "$ROOT/scripts/e2e/step7/p01_check.py" \
  --backend-url "http://127.0.0.1:$BACKEND_PORT" \
  --emulator-url "http://127.0.0.1:$EMULATOR_PORT" \
  --frontend-url "http://127.0.0.1:$FRONTEND_PORT" \
  --expected-tasks 0 --output "$RUN_DIR/http-initial.json"

CURRENT_STEP=initial-seed
python3 "$ROOT/scripts/demo/seed_demo_dataset.py" --compose-project "$PROJECT" \
  --results-dir "$RUN_DIR/initial-seed" >"$RUN_DIR/initial-seed.log" 2>&1
python3 "$ROOT/scripts/e2e/step7/p01_check.py" \
  --backend-url "http://127.0.0.1:$BACKEND_PORT" \
  --emulator-url "http://127.0.0.1:$EMULATOR_PORT" \
  --frontend-url "http://127.0.0.1:$FRONTEND_PORT" \
  --expected-tasks 5000 --output "$RUN_DIR/http-seeded.json"

CURRENT_STEP=repeat-seed
python3 "$ROOT/scripts/demo/seed_demo_dataset.py" --compose-project "$PROJECT" \
  --results-dir "$RUN_DIR/repeat-seed" >"$RUN_DIR/repeat-seed.log" 2>&1
node - "$RUN_DIR" <<'NODE'
const fs = require('fs');
const dir = process.argv[2];
const first = JSON.parse(fs.readFileSync(`${dir}/initial-seed/dataset-manifest.json`, 'utf8'));
const second = JSON.parse(fs.readFileSync(`${dir}/repeat-seed/dataset-manifest.json`, 'utf8'));
const stable = (value) => JSON.stringify({ canonical: value.canonical, actualCounts: value.actualCounts });
if (stable(first) !== stable(second)) throw new Error('Повторный seed изменил canonical/counts');
if (first.sourceTaskCount !== 5000 || second.sourceTaskCount !== 5000) throw new Error('sourceTaskCount != 5000');
fs.writeFileSync(`${dir}/repeatability.json`, JSON.stringify({ status: 'passed', contentHash: first.canonical.contentHash, actualCountsEqual: true }, null, 2) + '\n');
NODE
python3 "$ROOT/scripts/e2e/step7/p01_check.py" \
  --backend-url "http://127.0.0.1:$BACKEND_PORT" \
  --emulator-url "http://127.0.0.1:$EMULATOR_PORT" \
  --frontend-url "http://127.0.0.1:$FRONTEND_PORT" \
  --expected-tasks 5000 --output "$RUN_DIR/http-repeated.json"

CURRENT_STEP=reseed-guard
python3 "$ROOT/scripts/demo/verify_demo_dataset.py" --compose-project "$PROJECT" \
  --check-reseed-guard >"$RUN_DIR/reseed-guard.log" 2>&1

CURRENT_STEP=complete
echo "П01 пройден: $RUN_DIR"
