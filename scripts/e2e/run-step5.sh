#!/usr/bin/env bash
# WP-05-09: полный набор П02–П17 на двух независимых чистых Compose-окружениях.
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd -P)"
E2E_DIR="$ROOT/e2e"
RESULTS_ROOT="${E2E_STEP5_RESULTS_DIR:-$E2E_DIR/test-results/step5}"
RUN1_PROJECT="${E2E_STEP5_RUN1_PROJECT:-secreate-s5-r1}"
RUN2_PROJECT="${E2E_STEP5_RUN2_PROJECT:-secreate-s5-r2}"
REPORT_DOC="$ROOT/docs/plan/steps/05-acceptance-traceability.md"

log() { printf '[e2e-step5] %s\n' "$*"; }
fail() { printf '[e2e-step5] ОШИБКА: %s\n' "$*" >&2; exit 1; }

[[ "$RUN1_PROJECT" != "$RUN2_PROJECT" ]] || fail "Compose project обоих прогонов должен различаться"
case "$RESULTS_ROOT" in
  "$E2E_DIR/test-results/"*) ;;
  *) fail "результаты разрешены только внутри $E2E_DIR/test-results/" ;;
esac

cleanup() {
  local rc=$?
  trap - EXIT
  docker compose -p "$RUN1_PROJECT" down --remove-orphans >/dev/null 2>&1 || true
  docker compose -p "$RUN2_PROJECT" down --remove-orphans >/dev/null 2>&1 || true
  exit "$rc"
}
trap cleanup EXIT

command -v node >/dev/null 2>&1 || fail "не найден node (нужен Node.js 22)"
command -v npm >/dev/null 2>&1 || fail "не найден npm"
command -v docker >/dev/null 2>&1 || fail "не найден docker"
NODE_MAJOR="$(node -e 'process.stdout.write(String(process.versions.node.split(".")[0]))')"
[[ "$NODE_MAJOR" == "22" ]] || fail "нужен Node.js 22, найден $(node --version)"
docker compose version >/dev/null 2>&1 || fail "не найден плагин 'docker compose'"
docker info >/dev/null 2>&1 || fail "docker daemon недоступен; попробуйте: sg docker -c 'bash scripts/e2e/run-step5.sh'"

if [[ -e "$RESULTS_ROOT" ]]; then
  ARCHIVE_DIR="$E2E_DIR/test-results/step5-attempts/$(date -u +%Y%m%dT%H%M%SZ)-$$"
  mkdir -p "$(dirname "$ARCHIVE_DIR")"
  mv "$RESULTS_ROOT" "$ARCHIVE_DIR"
  log "предыдущие исходные результаты сохранены в $ARCHIVE_DIR"
fi
mkdir -p "$RESULTS_ROOT"
log "установка зафиксированных зависимостей и Chromium"
npm --prefix "$E2E_DIR" ci --no-audit --no-fund
"$E2E_DIR/node_modules/.bin/playwright" install chromium

log "фиксация полного списка автоматических тестов"
(
  cd "$E2E_DIR"
  ./node_modules/.bin/playwright test --list --reporter=json
) >"$RESULTS_ROOT/expected-tests.json"

run_one() {
  local label=$1
  local project=$2
  local backend_port=$3
  local emulator_port=$4
  local frontend_port=$5
  local main_db_port=$6
  local emulator_db_port=$7
  local results="$RESULTS_ROOT/$label"
  local rc=0

  rm -rf -- "$results"
  mkdir -p "$results"
  log "$label: удаление только контейнеров, сети и томов проекта $project"
  docker compose -p "$project" down --volumes --remove-orphans >"$results/run.log" 2>&1

  log "$label: запуск полного набора в чистом проекте $project; результаты: $results"
  E2E_SKIP_NPM_SETUP=1 \
  E2E_SAVE_DIAGNOSTICS=always \
    bash "$ROOT/scripts/e2e/run-isolated.sh" \
      "$project" "$backend_port" "$emulator_port" "$frontend_port" \
      "$main_db_port" "$emulator_db_port" "$results" >>"$results/run.log" 2>&1 || rc=$?
  printf '%s\n' "$rc" >"$results/exit-code.txt"
  log "$label: завершён с rc=$rc"
  return "$rc"
}

RUN1_RC=0
run_one run-1 "$RUN1_PROJECT" 58080 58081 58000 55432 55433 || RUN1_RC=$?
RUN2_RC=0
run_one run-2 "$RUN2_PROJECT" 58180 58181 58100 55532 55533 || RUN2_RC=$?

log "проверка полноты, отсутствия пропусков и формирование матрицы П01–П17"
REPORT_RC=0
node "$ROOT/scripts/e2e/step5-report.mjs" \
  "$RESULTS_ROOT/expected-tests.json" \
  "$RESULTS_ROOT/run-1/results.json" \
  "$RESULTS_ROOT/run-2/results.json" \
  "$RESULTS_ROOT" \
  "$REPORT_DOC" || REPORT_RC=$?

if [[ "$RUN1_RC" -ne 0 || "$RUN2_RC" -ne 0 || "$REPORT_RC" -ne 0 ]]; then
  for label in run-1 run-2; do
    if [[ -f "$RESULTS_ROOT/$label/run.log" ]]; then
      log "$label: последние строки журнала"
      tail -n 60 "$RESULTS_ROOT/$label/run.log" >&2 || true
    fi
  done
  fail "двойной прогон не прошёл (run-1=$RUN1_RC, run-2=$RUN2_RC, report=$REPORT_RC); матрица: $REPORT_DOC"
fi

log "оба независимых чистых прогона зелёные; матрица: $REPORT_DOC"
