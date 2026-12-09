#!/usr/bin/env bash
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../../.." && pwd -P)"
E2E_DIR="$ROOT/e2e"
REPORTER="$ROOT/scripts/e2e/step6/regression-report.mjs"
STARTED_AT="$(date -u +%Y-%m-%dT%H:%M:%SZ)"
RUN_ID="${E2E_STEP6_RUN_ID:-$(date -u +%Y%m%dT%H%M%SZ)-$$}"
[[ "$RUN_ID" =~ ^[A-Za-z0-9._-]+$ ]] || { echo 'E2E_STEP6_RUN_ID содержит недопустимые символы' >&2; exit 2; }
RESULTS_ROOT="${E2E_STEP6_RESULTS_ROOT:-$E2E_DIR/test-results/step6/regression}"
case "$RESULTS_ROOT" in
  "$E2E_DIR/test-results/step6/regression") ;;
  *) echo 'Результаты разрешены только в e2e/test-results/step6/regression/' >&2; exit 2 ;;
esac
RUN_DIR="$RESULTS_ROOT/$RUN_ID"
[[ ! -e "$RUN_DIR" ]] || { echo "Каталог запуска уже существует: $RUN_DIR" >&2; exit 2; }
PROJECT="secreate-s6-${RUN_ID,,}"
PROJECT="${PROJECT//[^a-z0-9_-]/}"
[[ "$PROJECT" =~ ^secreate-s6-[a-z0-9][a-z0-9_-]*$ ]] || { echo 'Некорректный Compose project' >&2; exit 2; }
mkdir -p "$RUN_DIR"
CURRENT_CATEGORY='prerequisites'
CLEANUP_CODE=0

log() { printf '[step6-regression] %s\n' "$*"; }
show_log() { if [[ -f "$1" ]]; then tail -n 40 "$1" >&2 || true; fi; }

cleanup_and_report() {
  local rc=$?
  trap - EXIT
  set +e
  if command -v docker >/dev/null 2>&1; then
    docker compose -p "$PROJECT" down --volumes --remove-orphans >"$RUN_DIR/cleanup.log" 2>&1
    CLEANUP_CODE=$?
  else
    CLEANUP_CODE=1
  fi
  node "$REPORTER" finalize "$RUN_DIR" "$rc" "$CURRENT_CATEGORY" "$CLEANUP_CODE"
  local report_rc=$?
  if [[ "$rc" -eq 0 && "$CLEANUP_CODE" -ne 0 ]]; then rc=1; fi
  if [[ "$rc" -eq 0 && "$report_rc" -ne 0 ]]; then rc=1; fi
  if [[ "$rc" -ne 0 ]]; then
    show_log "$RUN_DIR/$CURRENT_CATEGORY/command.log"
    show_log "$RUN_DIR/e2e/run.log"
    show_log "$RUN_DIR/cleanup.log"
  fi
  exit "$rc"
}
trap cleanup_and_report EXIT

command -v node >/dev/null 2>&1 || { echo 'Нужен Node.js 22' >&2; exit 2; }
command -v npm >/dev/null 2>&1 || { echo 'Не найден npm' >&2; exit 2; }
command -v docker >/dev/null 2>&1 || { echo 'Не найден docker' >&2; exit 2; }
command -v git >/dev/null 2>&1 || { echo 'Не найден git' >&2; exit 2; }
command -v flock >/dev/null 2>&1 || { echo 'Не найден flock' >&2; exit 2; }
[[ "$(node -e 'process.stdout.write(process.versions.node.split(".")[0])')" == '22' ]] || { echo 'Нужен Node.js 22' >&2; exit 2; }
docker compose version >/dev/null 2>&1 || { echo 'Не найден docker compose' >&2; exit 2; }
docker info >/dev/null 2>&1 || { echo 'Docker daemon недоступен; используйте sg docker' >&2; exit 2; }
export JAVA_HOME="${JAVA_HOME:-/usr/lib/jvm/java-21-openjdk-amd64}"
[[ -x "$JAVA_HOME/bin/java" ]] || { echo "Java 21 не найдена: $JAVA_HOME" >&2; exit 2; }
[[ "$("$JAVA_HOME/bin/java" -version 2>&1 | head -n1)" == *'21.'* ]] || { echo 'Нужна Java 21' >&2; exit 2; }

exec 9>/tmp/secreate-step6-service-tests.lock
log 'ожидание общей блокировки сервисных проверок'
flock 9

read -r BACKEND_PORT EMULATOR_PORT FRONTEND_PORT MAIN_DB_PORT EMULATOR_DB_PORT < <(node "$REPORTER" ports)
for port in "$BACKEND_PORT" "$EMULATOR_PORT" "$FRONTEND_PORT" "$MAIN_DB_PORT" "$EMULATOR_DB_PORT"; do
  [[ "$port" =~ ^[0-9]+$ ]] || { echo 'Не удалось выделить порты' >&2; exit 2; }
done
export BACKEND_PORT EMULATOR_PORT FRONTEND_PORT MAIN_DB_PORT EMULATOR_DB_PORT
export COMPOSE_PROJECT="$PROJECT"
GIT_HEAD="$(git -C "$ROOT" rev-parse HEAD)"
node "$REPORTER" metadata "$RUN_DIR" "$RUN_ID" "$PROJECT" \
  "$BACKEND_PORT" "$EMULATOR_PORT" "$FRONTEND_PORT" "$MAIN_DB_PORT" "$EMULATOR_DB_PORT" \
  "$GIT_HEAD" "$STARTED_AT"
{
  echo "startedAt=$STARTED_AT"
  echo "runId=$RUN_ID"
  echo "composeProject=$PROJECT"
  echo "gitHead=$GIT_HEAD"
  echo "node=$(node --version)"
  echo "npm=$(npm --version)"
  echo "java=$("$JAVA_HOME/bin/java" -version 2>&1 | head -n1)"
  echo "docker=$(docker --version)"
  echo "compose=$(docker compose version)"
  echo "ports=$BACKEND_PORT,$EMULATOR_PORT,$FRONTEND_PORT,$MAIN_DB_PORT,$EMULATOR_DB_PORT"
} >"$RUN_DIR/environment.txt"
git -C "$ROOT" status --porcelain >"$RUN_DIR/source-status.txt"
git -C "$ROOT" diff --check >"$RUN_DIR/git-diff-check.log"

mkdir -p "$RUN_DIR/prerequisites"
run_prerequisite() {
  local name=$1
  shift
  set +e
  "$@" >"$RUN_DIR/prerequisites/$name.log" 2>&1
  local rc=$?
  set -e
  if [[ "$rc" -ne 0 ]]; then
    show_log "$RUN_DIR/prerequisites/$name.log"
    return "$rc"
  fi
}

log 'установка точных npm-зависимостей и Chromium'
run_prerequisite frontend-npm-ci npm --prefix "$ROOT/frontend" ci --no-audit --no-fund
run_prerequisite console-npm-ci npm --prefix "$ROOT/emulator/management-ui" ci --no-audit --no-fund
run_prerequisite e2e-npm-ci npm --prefix "$E2E_DIR" ci --no-audit --no-fund
run_prerequisite chromium "$E2E_DIR/node_modules/.bin/playwright" install chromium
run_prerequisite e2e-typecheck npm --prefix "$E2E_DIR" run typecheck

run_maven_category() {
  local module=$1
  local destination=$2
  local category=$3
  local minimum=$4
  local required=$5
  shift 5
  mkdir -p "$RUN_DIR/$destination"
  CURRENT_CATEGORY="$destination"
  log "$destination: ./mvnw $*"
  set +e
  (cd "$ROOT/$module" && ./mvnw "$@") >"$RUN_DIR/$destination/command.log" 2>&1
  local command_rc=$?
  set -e
  if [[ -d "$ROOT/$module/target/surefire-reports" ]]; then
    cp -R "$ROOT/$module/target/surefire-reports" "$RUN_DIR/$destination/surefire-reports"
  fi
  local report_rc=0
  node "$REPORTER" surefire "$RUN_DIR/$destination/surefire-reports" \
    "$RUN_DIR/$destination/summary.json" "$category" "$minimum" "$required" || report_rc=$?
  if [[ "$command_rc" -ne 0 || "$report_rc" -ne 0 ]]; then
    show_log "$RUN_DIR/$destination/command.log"
    return 1
  fi
}

run_frontend_category() {
  local module=$1
  local destination=$2
  local category=$3
  local minimum=$4
  mkdir -p "$RUN_DIR/$destination"
  CURRENT_CATEGORY="$destination"
  log "$destination: Vitest, типы и production build"
  set +e
  (cd "$ROOT/$module" && npm test -- --run --reporter=default --reporter=json \
    "--outputFile.json=$RUN_DIR/$destination/results.json") >"$RUN_DIR/$destination/command.log" 2>&1
  local command_rc=$?
  set -e
  local report_rc=0
  node "$REPORTER" vitest "$RUN_DIR/$destination/results.json" \
    "$RUN_DIR/$destination/summary.json" "$category" "$minimum" || report_rc=$?
  if [[ "$command_rc" -ne 0 || "$report_rc" -ne 0 ]]; then
    show_log "$RUN_DIR/$destination/command.log"
    return 1
  fi
  set +e
  (cd "$ROOT/$module" && npm run types:check && npm run build) >"$RUN_DIR/$destination/build.log" 2>&1
  local build_rc=$?
  set -e
  if [[ "$build_rc" -ne 0 ]]; then
    show_log "$RUN_DIR/$destination/build.log"
    return "$build_rc"
  fi
}

run_maven_category backend backend-unit unit 26 com.secreate.backend.regression.unit. \
  clean test '-Dtest=com.secreate.backend.regression.unit.**'
run_maven_category backend backend-api api-concurrency 559 \
  com.secreate.backend.regression.api.,com.secreate.backend.regression.unit. clean verify
run_maven_category emulator emulator emulator-db 316 com.secreate.emulator.regression. clean verify
run_frontend_category frontend frontend-spa frontend-spa 390
run_frontend_category emulator/management-ui frontend-console frontend-console 211

CURRENT_CATEGORY='e2e'
mkdir -p "$RUN_DIR/e2e"
log 'фиксация обязательного набора Playwright'
(cd "$E2E_DIR" && ./node_modules/.bin/playwright test --list --reporter=json) \
  >"$RUN_DIR/e2e/expected-tests.json"
log "чистый Compose $PROJECT и полный E2E П01(infra)/П02–П17"
docker compose -p "$PROJECT" down --volumes --remove-orphans >"$RUN_DIR/e2e/clean-start.log" 2>&1
set +e
E2E_SKIP_NPM_SETUP=1 E2E_SAVE_DIAGNOSTICS=always \
  bash "$ROOT/scripts/e2e/run-isolated.sh" \
  "$PROJECT" "$BACKEND_PORT" "$EMULATOR_PORT" "$FRONTEND_PORT" \
  "$MAIN_DB_PORT" "$EMULATOR_DB_PORT" "$RUN_DIR/e2e" >"$RUN_DIR/e2e/run.log" 2>&1
E2E_RC=$?
set -e
printf '%s\n' "$E2E_RC" >"$RUN_DIR/e2e/exit-code.txt"
REPORT_RC=0
node "$REPORTER" e2e "$RUN_DIR/e2e/expected-tests.json" "$RUN_DIR/e2e" \
  "$RUN_DIR/e2e/summary.json" || REPORT_RC=$?
if [[ "$E2E_RC" -ne 0 || "$REPORT_RC" -ne 0 ]]; then
  show_log "$RUN_DIR/e2e/run.log"
  exit 1
fi
CURRENT_CATEGORY='complete'
log "доступный профиль пройден; результаты: $RUN_DIR"
