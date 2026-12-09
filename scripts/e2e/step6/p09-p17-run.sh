#!/usr/bin/env bash
# WP-06-07 (runner v1, 2026-12-09): консолидированная Playwright/API-группа
# приёмочных проверок П09–П17 (32 существующих сценария шага 5) против
# выделенного Compose project secreate-s6-b. Два чистых последовательных
# прогона (run-1, run-2) без ручной очистки: перед каждым прогоном удаляются
# только контейнеры, сеть и тома secreate-s6-b, обе PostgreSQL стартуют с
# чистых томов. Общий стек WP-06-06 (secreate-s6-a) не используется и не
# изменяется. П15 (остановка основного приложения) и П14 (гонки) идут в
# собственном последовательном окружении группы (workers=1, retries=0).
# Весь сервисный запуск сериализуется общей блокировкой
# /tmp/secreate-step6-service-tests.lock (удерживается от подъёма Compose до
# финальной очистки). П18 и полный П19 этим запуском не заявляются.
#
# Запуск из корня репозитория:
#   bash scripts/e2e/step6/p09-p17-run.sh
# Если группа docker в текущей shell-сессии устарела:
#   sg docker -c 'bash scripts/e2e/step6/p09-p17-run.sh'
set -euo pipefail

RUNNER_VERSION="1.0.0"
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../../.." && pwd -P)"
E2E_DIR="$ROOT/e2e"
RESULTS_ROOT="${E2E_STEP6_P09_P17_RESULTS_DIR:-$E2E_DIR/test-results/step6/wp06-07}"
PROJECT="${E2E_STEP6_P09_P17_PROJECT:-secreate-s6-b}"
LOCK="${SECREATE_STEP6_SERVICE_LOCK:-/tmp/secreate-step6-service-tests.lock}"
CONFIG_NAME="step6-p09-p17.config.ts"
MANIFEST="$E2E_DIR/tests/step6/p09-p17/manifest.json"

BACKEND_PORT="${E2E_STEP6_P09_P17_BACKEND_PORT:-58380}"
EMULATOR_PORT="${E2E_STEP6_P09_P17_EMULATOR_PORT:-58381}"
FRONTEND_PORT="${E2E_STEP6_P09_P17_FRONTEND_PORT:-58300}"
MAIN_DB_PORT="${E2E_STEP6_P09_P17_MAIN_DB_PORT:-55732}"
EMULATOR_DB_PORT="${E2E_STEP6_P09_P17_EMULATOR_DB_PORT:-55733}"

log() { printf '[e2e-step6-p09-p17] %s\n' "$*"; }
fail() { printf '[e2e-step6-p09-p17] ОШИБКА: %s\n' "$*" >&2; exit 1; }

case "$RESULTS_ROOT" in
  "$E2E_DIR/test-results/"*) ;;
  *) fail "результаты разрешены только внутри $E2E_DIR/test-results/" ;;
esac

# --- Общая блокировка сервисных проверок шага 6 (держится до конца скрипта) --
exec 9>"$LOCK"
log "ожидание общей блокировки $LOCK"
flock 9
log "блокировка получена; runner v$RUNNER_VERSION, project=$PROJECT"

cleanup() {
  local rc=$?
  trap - EXIT
  log "очистка: удаление контейнеров/сети проекта $PROJECT (тома сохраняются)"
  docker compose -p "$PROJECT" down --remove-orphans >/dev/null 2>&1 || true
  exit "$rc"
}
trap cleanup EXIT

# --- Проверка окружения ------------------------------------------------------
command -v node >/dev/null 2>&1 || fail "не найден node (нужен Node.js 22)"
command -v npm >/dev/null 2>&1 || fail "не найден npm"
command -v docker >/dev/null 2>&1 || fail "не найден docker"
NODE_MAJOR="$(node -e 'process.stdout.write(String(process.versions.node.split(".")[0]))')"
[[ "$NODE_MAJOR" == "22" ]] || fail "нужен Node.js 22, найден $(node --version)"
docker compose version >/dev/null 2>&1 || fail "не найден плагин 'docker compose'"
docker info >/dev/null 2>&1 || fail "docker daemon недоступен; попробуйте: sg docker -c 'bash scripts/e2e/step6/p09-p17-run.sh'"

# --- Архивация прежних результатов -------------------------------------------
if [[ -e "$RESULTS_ROOT" ]]; then
  ARCHIVE_DIR="$E2E_DIR/test-results/step6/wp06-07-attempts/$(date -u +%Y%m%dT%H%M%SZ)-$$"
  mkdir -p "$(dirname "$ARCHIVE_DIR")"
  mv "$RESULTS_ROOT" "$ARCHIVE_DIR"
  log "прежние результаты сохранены в $ARCHIVE_DIR"
fi
mkdir -p "$RESULTS_ROOT"

# --- Зависимости и фиксация списка тестов ------------------------------------
log "установка зафиксированных зависимостей и Chromium"
npm --prefix "$E2E_DIR" ci --no-audit --no-fund
"$E2E_DIR/node_modules/.bin/playwright" install chromium

log "фиксация списка группы П09–П17 (--list, конфиг $CONFIG_NAME)"
(
  cd "$E2E_DIR"
  ./node_modules/.bin/playwright test --list --reporter=json --config "$CONFIG_NAME"
) >"$RESULTS_ROOT/expected-tests.json"

log "сверка manifest с фактическим списком тестов"
node "$ROOT/scripts/e2e/step6/p09-p17-manifest.mjs" --check \
  "$RESULTS_ROOT/expected-tests.json" "$MANIFEST"

# --- Один чистый прогон ------------------------------------------------------
run_one() {
  local label=$1
  local results="$RESULTS_ROOT/$label"
  local rc=0

  rm -rf -- "$results"
  mkdir -p "$results"
  log "$label: удаление только контейнеров, сети и томов проекта $PROJECT"
  docker compose -p "$PROJECT" down --volumes --remove-orphans >"$results/run.log" 2>&1

  log "$label: запуск группы П09–П17 в чистом проекте $PROJECT; результаты: $results"
  E2E_SKIP_NPM_SETUP=1 \
  E2E_SAVE_DIAGNOSTICS=always \
    bash "$ROOT/scripts/e2e/run-isolated.sh" \
      "$PROJECT" "$BACKEND_PORT" "$EMULATOR_PORT" "$FRONTEND_PORT" \
      "$MAIN_DB_PORT" "$EMULATOR_DB_PORT" "$results" \
      --config "$CONFIG_NAME" >>"$results/run.log" 2>&1 || rc=$?
  printf '%s\n' "$rc" >"$results/exit-code.txt"
  log "$label: завершён с rc=$rc"
  return "$rc"
}

RUN1_RC=0
run_one run-1 || RUN1_RC=$?
RUN2_RC=0
run_one run-2 || RUN2_RC=$?

# --- Проверка полноты, отсутствия пропусков и сводка -------------------------
VERIFY_RC=0
node "$ROOT/scripts/e2e/step6/p09-p17-verify.mjs" \
  "$RESULTS_ROOT/expected-tests.json" \
  "$RESULTS_ROOT" \
  "$MANIFEST" || VERIFY_RC=$?

if [[ "$RUN1_RC" -ne 0 || "$RUN2_RC" -ne 0 || "$VERIFY_RC" -ne 0 ]]; then
  for label in run-1 run-2; do
    if [[ -f "$RESULTS_ROOT/$label/run.log" ]]; then
      log "$label: последние строки журнала"
      tail -n 60 "$RESULTS_ROOT/$label/run.log" >&2 || true
    fi
  done
  fail "двойной прогон П09–П17 не прошёл (run-1=$RUN1_RC, run-2=$RUN2_RC, verify=$VERIFY_RC)"
fi

log "оба чистых прогона П09–П17 зелёные; сводка: $RESULTS_ROOT/summary.json"
