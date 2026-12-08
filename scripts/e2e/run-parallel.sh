#!/usr/bin/env bash
# Два независимых Compose-контура по 20 E2E-тестов. Внутри каждого контура
# сценарии последовательны: они управляют своими сервисами, пресетом и томами.
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd -P)"
E2E_DIR="$ROOT/e2e"
RESULTS_ROOT="$E2E_DIR/test-results/parallel"
PROJECTS=(secreate-a secreate-b)
PIDS=()

log() { printf '[e2e-parallel] %s\n' "$*"; }

cleanup() {
  local rc=$?
  trap - EXIT
  for project in "${PROJECTS[@]}"; do
    docker compose -p "$project" down --remove-orphans >/dev/null 2>&1 || true
  done
  exit "$rc"
}
trap cleanup EXIT

log "однократная установка npm-зависимостей и Chromium"
npm --prefix "$E2E_DIR" ci --no-audit --no-fund
"$E2E_DIR/node_modules/.bin/playwright" install chromium
mkdir -p "$RESULTS_ROOT"

run_group() {
  local project=$1
  local backend_port=$2
  local emulator_port=$3
  local frontend_port=$4
  local main_db_port=$5
  local emulator_db_port=$6
  shift 6
  local results="$RESULTS_ROOT/$project"
  mkdir -p "$results"
  (
    export COMPOSE_PROJECT="$project"
    export BACKEND_PORT="$backend_port"
    export EMULATOR_PORT="$emulator_port"
    export FRONTEND_PORT="$frontend_port"
    export MAIN_DB_PORT="$main_db_port"
    export EMULATOR_DB_PORT="$emulator_db_port"
    export E2E_BACKEND_URL="http://127.0.0.1:$backend_port"
    export E2E_EMULATOR_URL="http://127.0.0.1:$emulator_port"
    export E2E_MAIN_UI_URL="http://127.0.0.1:$frontend_port"
    export E2E_CONSOLE_URL="http://127.0.0.1:$emulator_port"
    export E2E_RESULTS_DIR="$results"
    export E2E_PLAYWRIGHT_REPORT_DIR="$results/html-report"
    export E2E_SKIP_NPM_SETUP=1
    bash "$ROOT/scripts/e2e/run.sh" "$@"
  ) >"$results/run.log" 2>&1
}

log "запуск secreate-a: API regression + user journey (20 тестов)"
run_group secreate-a 18080 18081 18000 15432 15433 \
  tests/api-regression.spec.ts tests/user-journey.spec.ts &
PIDS+=("$!")

log "запуск secreate-b: infrastructure + delivery resilience/UI (20 тестов)"
run_group secreate-b 28080 28081 28000 25432 25433 \
  tests/infrastructure.spec.ts tests/delivery-resilience.spec.ts tests/delivery-ui.spec.ts &
PIDS+=("$!")

RC_A=0
RC_B=0
set +e
wait "${PIDS[0]}" || RC_A=$?
wait "${PIDS[1]}" || RC_B=$?
set -e

for project in "${PROJECTS[@]}"; do
  log "результаты $project: $RESULTS_ROOT/$project"
done

if [[ "$RC_A" -ne 0 || "$RC_B" -ne 0 ]]; then
  for project in "${PROJECTS[@]}"; do
    log "последние строки $project/run.log"
    tail -n 80 "$RESULTS_ROOT/$project/run.log" >&2 || true
  done
  exit 1
fi

log "обе группы завершены успешно: 40/40 тестов"
