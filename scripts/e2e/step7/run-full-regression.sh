#!/usr/bin/env bash
# Один полный профиль П01–П19 с сохранением независимых исходных результатов.
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../../.." && pwd -P)"
cd "$ROOT"
RUN_ID="${E2E_STEP7_RUN_ID:?Задайте уникальный E2E_STEP7_RUN_ID}"
[[ "$RUN_ID" =~ ^[A-Za-z0-9._-]+$ ]] || { echo 'Некорректный run ID' >&2; exit 2; }
RUN_DIR="$ROOT/e2e/test-results/step7/full-regression/$RUN_ID"
[[ ! -e "$RUN_DIR" ]] || { echo "Результаты уже существуют: $RUN_DIR" >&2; exit 2; }
mkdir -p "$RUN_DIR"
RC_P01INITIAL=1
RC_AVAILABLE=1
RC_P18=1
RC_P01REPEAT=1
CURRENT_STAGE=prerequisites
GIT_HEAD="$(git rev-parse HEAD)"

finish() {
  local original_rc=$?
  trap - EXIT
  set +e
  ORIGINAL_RC="$original_rc" RC_P01INITIAL="$RC_P01INITIAL" RC_AVAILABLE="$RC_AVAILABLE" \
    RC_P18="$RC_P18" RC_P01REPEAT="$RC_P01REPEAT" GIT_HEAD="$GIT_HEAD" CURRENT_STAGE="$CURRENT_STAGE" \
    python3 scripts/e2e/step7/full_regression_report.py "$RUN_DIR" "$RUN_ID" \
    >"$RUN_DIR/finalize.log" 2>&1
  local report_rc=$?
  cat "$RUN_DIR/finalize.log"
  if [[ "$original_rc" -eq 0 && "$report_rc" -ne 0 ]]; then original_rc=1; fi
  echo "Полный П01–П19: rc=$original_rc, manifest=$RUN_DIR/manifest.json"
  exit "$original_rc"
}
trap finish EXIT

command -v docker >/dev/null 2>&1
command -v python3 >/dev/null 2>&1
command -v node >/dev/null 2>&1
docker info >/dev/null
export JAVA_HOME="${JAVA_HOME:-/usr/lib/jvm/java-21-openjdk-amd64}"
[[ -x "$JAVA_HOME/bin/java" ]] || { echo 'Java 21 не найдена' >&2; exit 2; }

allocate_ports() {
  local prefix=$1
  read -r BACKEND_PORT EMULATOR_PORT FRONTEND_PORT MAIN_DB_PORT EMULATOR_DB_PORT < <(node scripts/e2e/step6/regression-report.mjs ports)
  export BACKEND_PORT EMULATOR_PORT FRONTEND_PORT MAIN_DB_PORT EMULATOR_DB_PORT
  printf '%s\n' "$BACKEND_PORT $EMULATOR_PORT $FRONTEND_PORT $MAIN_DB_PORT $EMULATOR_DB_PORT" >"$RUN_DIR/$prefix-ports.txt"
}

run_stage() {
  local variable=$1
  local log_name=$2
  shift 2
  set +e
  "$@" >"$RUN_DIR/$log_name.log" 2>&1
  local rc=$?
  set -e
  printf -v "$variable" '%s' "$rc"
  if [[ "$rc" -ne 0 ]]; then
    tail -n 60 "$RUN_DIR/$log_name.log" >&2 || true
    exit "$rc"
  fi
}

CURRENT_STAGE=p01-initial
allocate_ports p01-initial
run_stage RC_P01INITIAL p01-initial env \
  P01_RUN_ID="$RUN_ID-p01-initial" P01_PROJECT="secreate-s7-${RUN_ID,,}-p01i" \
  BACKEND_PORT="$BACKEND_PORT" EMULATOR_PORT="$EMULATOR_PORT" FRONTEND_PORT="$FRONTEND_PORT" \
  MAIN_DB_PORT="$MAIN_DB_PORT" EMULATOR_DB_PORT="$EMULATOR_DB_PORT" \
  bash scripts/e2e/step7/run-p01.sh

CURRENT_STAGE=available-p19
run_stage RC_AVAILABLE available-p19 env JAVA_HOME="$JAVA_HOME" \
  E2E_STEP6_RUN_ID="$RUN_ID-available" bash scripts/e2e/step6/run-regression.sh

CURRENT_STAGE=p18-load-drain
allocate_ports p18
run_stage RC_P18 p18 env \
  P18_RUN_ID="$RUN_ID-p18" P18_PROJECT="secreate-s7-${RUN_ID,,}-p18" \
  BACKEND_PORT="$BACKEND_PORT" EMULATOR_PORT="$EMULATOR_PORT" FRONTEND_PORT="$FRONTEND_PORT" \
  MAIN_DB_PORT="$MAIN_DB_PORT" EMULATOR_DB_PORT="$EMULATOR_DB_PORT" \
  bash load/run-p18-isolated.sh

CURRENT_STAGE=p01-independent-repeat
allocate_ports p01-repeat
run_stage RC_P01REPEAT p01-repeat env \
  P01_RUN_ID="$RUN_ID-p01-repeat" P01_PROJECT="secreate-s7-${RUN_ID,,}-p01r" \
  BACKEND_PORT="$BACKEND_PORT" EMULATOR_PORT="$EMULATOR_PORT" FRONTEND_PORT="$FRONTEND_PORT" \
  MAIN_DB_PORT="$MAIN_DB_PORT" EMULATOR_DB_PORT="$EMULATOR_DB_PORT" \
  bash scripts/e2e/step7/run-p01.sh

CURRENT_STAGE=complete
