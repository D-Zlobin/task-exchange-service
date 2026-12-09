#!/usr/bin/env bash
# Запуск выбранных Playwright-сценариев в точно назначенном изолированном Compose.
set -euo pipefail

if [[ "$#" -lt 7 ]]; then
  echo 'Использование: run-isolated.sh <project> <backend-port> <emulator-port> <frontend-port> <main-db-port> <emulator-db-port> <results-dir> [playwright args]' >&2
  exit 2
fi

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd -P)"
PROJECT=$1
BACKEND_PORT=$2
EMULATOR_PORT=$3
FRONTEND_PORT=$4
MAIN_DB_PORT=$5
EMULATOR_DB_PORT=$6
RESULTS_DIR=$7
shift 7

if [[ "$RESULTS_DIR" != /* ]]; then
  RESULTS_DIR="$ROOT/$RESULTS_DIR"
fi
mkdir -p "$RESULTS_DIR"

export COMPOSE_PROJECT="$PROJECT"
export BACKEND_PORT EMULATOR_PORT FRONTEND_PORT MAIN_DB_PORT EMULATOR_DB_PORT
export E2E_BACKEND_URL="http://127.0.0.1:$BACKEND_PORT"
export E2E_EMULATOR_URL="http://127.0.0.1:$EMULATOR_PORT"
export E2E_MAIN_UI_URL="http://127.0.0.1:$FRONTEND_PORT"
export E2E_CONSOLE_URL="http://127.0.0.1:$EMULATOR_PORT"
export E2E_RESULTS_DIR="$RESULTS_DIR"
export E2E_PLAYWRIGHT_REPORT_DIR="$RESULTS_DIR/html-report"

exec bash "$ROOT/scripts/e2e/run.sh" "$@"
