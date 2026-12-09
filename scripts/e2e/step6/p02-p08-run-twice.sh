#!/usr/bin/env bash
# WP-06-06 (шаг 6, волна 6A): консолидированная Playwright-группа П02–П08 —
# два чистых последовательных прогона против выделенного Compose. Группа
# выбирается конфигурацией e2e/step6-p02-p08.config.ts по manifest
# (e2e/tests/step6/p02-p08/manifest.json) и использует только существующие
# сценарии с исходными test IDs (file+title); spec-реализации не дублируются.
# Включён один инфраструктурный prereq (recovery.spec.ts:118, доступная часть
# П01); полный П01 этим запуском не заявляется.
#
# Выделенное окружение: Compose project secreate-s6-a,
# порты backend/emulator/frontend/main-db/emulator-db 58280/58281/58200/55632/55633.
# Перед каждым прогоном удаляются только контейнеры, сеть и тома проекта
# secreate-s6-a, поэтому обе PostgreSQL начинают с чистых томов; повторный
# запуск runner не требует ручной очистки. Результаты (run.log, results.json,
# junit.xml, HTML, compose-diagnostics.log, trace/screenshot/video при дефекте)
# сохраняются в e2e/test-results/step6/wp06-06/{run-1,run-2}/.
#
# Запускать строго под общей блокировкой сервисных проверок шага 6:
#   sg docker -c "flock /tmp/secreate-step6-service-tests.lock -c 'bash scripts/e2e/step6/p02-p08-run-twice.sh'"
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../../.." && pwd -P)"
E2E_DIR="$ROOT/e2e"
RESULTS_ROOT="${E2E_STEP6_P02_P08_RESULTS_DIR:-$E2E_DIR/test-results/step6/wp06-06}"
PROJECT="${E2E_STEP6_P02_P08_PROJECT:-secreate-s6-a}"
MANIFEST="$ROOT/e2e/tests/step6/p02-p08/manifest.json"
CONFIG="step6-p02-p08.config.ts"

BACKEND_PORT=58280
EMULATOR_PORT=58281
FRONTEND_PORT=58200
MAIN_DB_PORT=55632
EMULATOR_DB_PORT=55633

log() { printf '[e2e-step6-p02-p08] %s\n' "$*"; }
fail() { printf '[e2e-step6-p02-p08] ОШИБКА: %s\n' "$*" >&2; exit 1; }

case "$RESULTS_ROOT" in
  "$E2E_DIR/test-results/"*) ;;
  *) fail "результаты разрешены только внутри $E2E_DIR/test-results/" ;;
esac

cleanup() {
  local rc=$?
  trap - EXIT
  log "очистка: удаление контейнеров/сети проекта $PROJECT (тома сохраняются)"
  docker compose -p "$PROJECT" down --remove-orphans >/dev/null 2>&1 || true
  exit "$rc"
}
trap cleanup EXIT

command -v node >/dev/null 2>&1 || fail "не найден node (нужен Node.js 22)"
command -v npm >/dev/null 2>&1 || fail "не найден npm"
command -v docker >/dev/null 2>&1 || fail "не найден docker"
NODE_MAJOR="$(node -e 'process.stdout.write(String(process.versions.node.split(".")[0]))')"
[[ "$NODE_MAJOR" == "22" ]] || fail "нужен Node.js 22, найден $(node --version)"
docker compose version >/dev/null 2>&1 || fail "не найден плагин 'docker compose'"
docker info >/dev/null 2>&1 || fail "docker daemon недоступен; запуск: sg docker -c \"flock /tmp/secreate-step6-service-tests.lock -c 'bash scripts/e2e/step6/p02-p08-run-twice.sh'\""

[[ -f "$MANIFEST" ]] || fail "нет manifest: $MANIFEST"
[[ -f "$E2E_DIR/$CONFIG" ]] || fail "нет конфигурации группы: $E2E_DIR/$CONFIG"

if [[ -e "$RESULTS_ROOT" ]]; then
  ARCHIVE_DIR="$E2E_DIR/test-results/step6/wp06-06-attempts/$(date -u +%Y%m%dT%H%M%SZ)-$$"
  mkdir -p "$(dirname "$ARCHIVE_DIR")"
  mv "$RESULTS_ROOT" "$ARCHIVE_DIR"
  log "предыдущие исходные результаты сохранены в $ARCHIVE_DIR"
fi
mkdir -p "$RESULTS_ROOT"

log "установка зафиксированных зависимостей и Chromium"
npm --prefix "$E2E_DIR" ci --no-audit --no-fund
"$E2E_DIR/node_modules/.bin/playwright" install chromium

log "фиксация списка группы П02–П08 (manifest → --list)"
(
  cd "$E2E_DIR"
  ./node_modules/.bin/playwright test --config "$CONFIG" --list --reporter=json
) >"$RESULTS_ROOT/expected-tests.json"

run_one() {
  local label=$1
  local results="$RESULTS_ROOT/$label"
  local rc=0

  rm -rf -- "$results"
  mkdir -p "$results"
  log "$label: удаление только контейнеров, сети и томов проекта $PROJECT"
  docker compose -p "$PROJECT" down --volumes --remove-orphans >"$results/run.log" 2>&1

  log "$label: запуск группы П02–П08 в чистом проекте $PROJECT; результаты: $results"
  E2E_SKIP_NPM_SETUP=1 \
  E2E_SAVE_DIAGNOSTICS=always \
    bash "$ROOT/scripts/e2e/run-isolated.sh" \
      "$PROJECT" "$BACKEND_PORT" "$EMULATOR_PORT" "$FRONTEND_PORT" \
      "$MAIN_DB_PORT" "$EMULATOR_DB_PORT" "$results" \
      --config "$CONFIG" >>"$results/run.log" 2>&1 || rc=$?
  printf '%s\n' "$rc" >"$results/exit-code.txt"
  log "$label: завершён с rc=$rc"
  return "$rc"
}

RUN1_RC=0
run_one run-1 || RUN1_RC=$?
RUN2_RC=0
run_one run-2 || RUN2_RC=$?

log "верификация состава, counts и отсутствия пропусков по обоим прогонам"
VERIFY_RC=0
node "$ROOT/scripts/e2e/step6/p02-p08-verify.mjs" \
  "$MANIFEST" \
  "$RESULTS_ROOT/expected-tests.json" \
  "$RESULTS_ROOT/run-1" \
  "$RESULTS_ROOT/run-2" || VERIFY_RC=$?

if [[ "$RUN1_RC" -ne 0 || "$RUN2_RC" -ne 0 || "$VERIFY_RC" -ne 0 ]]; then
  for label in run-1 run-2; do
    if [[ -f "$RESULTS_ROOT/$label/run.log" ]]; then
      log "$label: последние строки журнала"
      tail -n 60 "$RESULTS_ROOT/$label/run.log" >&2 || true
    fi
  done
  fail "двойной прогон группы П02–П08 не прошёл (run-1=$RUN1_RC, run-2=$RUN2_RC, verify=$VERIFY_RC); результаты: $RESULTS_ROOT"
fi

log "оба чистых прогона группы П02–П08 зелёные; результаты: $RESULTS_ROOT"
