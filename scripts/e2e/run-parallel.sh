#!/usr/bin/env bash
# Четыре независимых Compose-контура для 70 E2E-тестов. Внутри каждого контура
# сценарии последовательны: они управляют своими сервисами, пресетом и томами.
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd -P)"
E2E_DIR="$ROOT/e2e"
RESULTS_ROOT="$E2E_DIR/test-results/parallel"
PROJECTS=(secreate-a secreate-b secreate-c secreate-d)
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

log "запуск secreate-c: входящие ошибки и матрица ролей (17 тестов)"
run_group secreate-c 38080 38081 38000 35432 35433 \
  tests/security &
PIDS+=("$!")

log "запуск secreate-d: исправленные результаты и полный путь ролей (13 тестов)"
run_group secreate-d 48080 48081 48000 45432 45433 \
  tests/integration tests/full-journey &
PIDS+=("$!")

RCS=(0 0 0 0)
set +e
for index in "${!PIDS[@]}"; do
  wait "${PIDS[$index]}" || RCS[$index]=$?
done
set -e

for project in "${PROJECTS[@]}"; do
  log "результаты $project: $RESULTS_ROOT/$project"
done

for index in "${!PROJECTS[@]}"; do
  if [[ "${RCS[$index]}" -ne 0 ]]; then
    project="${PROJECTS[$index]}"
    log "последние строки $project/run.log"
    tail -n 80 "$RESULTS_ROOT/$project/run.log" >&2 || true
  fi
done

for rc in "${RCS[@]}"; do
  [[ "$rc" -eq 0 ]] || exit 1
done

log "все группы завершены успешно: 70/70 тестов"
