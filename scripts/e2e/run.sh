#!/usr/bin/env bash
# Playwright E2E Secreate (WP-01-11 + WP-02-13 + WP-03-14/15 + WP-04-15…17 + WP-05-01…09):
# реальный docker compose
# -p secreate и последовательный прогон в Chromium: инфраструктурный smoke
# (health, deep-link, restart, независимость консоли) и пользовательские сценарии
# внутренних ролей, восстанавливаемого черновика, идемпотентного повтора и
# независимой консоли владельца, а также сбои доставки, перезапуски сервисов и
# восстановление результатов сверкой и сквозные UI-действия инициатора, оператора
# и владельца. Результаты (JUnit/JSON/HTML, trace/screenshot)
# сохраняются в e2e/test-results/. При выходе удаляются только контейнеры/сеть
# проекта; тома БД сохраняются, повторный запуск не требует ручной очистки.
#
# Запуск из корня репозитория:
#   bash scripts/e2e/run.sh
# Если группа docker в текущей shell-сессии устарела:
#   sg docker -c 'bash scripts/e2e/run.sh'
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd -P)"
cd "$ROOT"

COMPOSE_PROJECT="${COMPOSE_PROJECT:-secreate}"
E2E_DIR="$ROOT/e2e"
RESULTS_DIR="${E2E_RESULTS_DIR:-$E2E_DIR/test-results}"

log() { printf '[e2e] %s\n' "$*"; }
fail() { printf '[e2e] ОШИБКА: %s\n' "$*" >&2; exit 1; }

# --- 1. Проверка окружения ---------------------------------------------------
command -v node >/dev/null 2>&1 || fail "не найден node (нужен Node.js 22)"
command -v npm >/dev/null 2>&1 || fail "не найден npm"
command -v docker >/dev/null 2>&1 || fail "не найден docker"

NODE_MAJOR="$(node -e 'process.stdout.write(String(process.versions.node.split(".")[0]))')"
[[ "$NODE_MAJOR" == "22" ]] || fail "нужен Node.js 22, найден $(node --version)"

docker compose version >/dev/null 2>&1 || fail "не найден плагин 'docker compose'"
docker info >/dev/null 2>&1 || fail "docker daemon недоступен; попробуйте: sg docker -c 'bash scripts/e2e/run.sh'"

log "окружение: $(node --version), npm $(npm --version), $(docker compose version | head -n1)"

# --- 2. Точные npm-зависимости и Chromium ------------------------------------
[[ -f "$E2E_DIR/package-lock.json" ]] || fail "нет e2e/package-lock.json — запуск невоспроизводим"
if [[ "${E2E_SKIP_NPM_SETUP:-0}" != '1' ]]; then
  log "установка зависимостей (npm ci)"
  npm --prefix "$E2E_DIR" ci --no-audit --no-fund
  log "установка Chromium (воспроизводимая версия из @playwright/test)"
  "$E2E_DIR/node_modules/.bin/playwright" install chromium
fi

# --- 3. Подъём проектного окружения ------------------------------------------
COMPOSE=(docker compose -p "$COMPOSE_PROJECT")
SERVICES=(main-db emulator-db backend emulator frontend)

wait_healthy() {
  local service id status
  for service in "$@"; do
    id="$("${COMPOSE[@]}" ps -q "$service" | head -n1)"
    [[ -n "$id" ]] || fail "контейнер сервиса не найден: $service"
    status=''
    for _ in $(seq 1 210); do
      status="$(docker inspect -f '{{if .State.Health}}{{.State.Health.Status}}{{else}}{{.State.Status}}{{end}}' "$id" 2>/dev/null || echo missing)"
      [[ "$status" == 'healthy' ]] && break
      [[ "$status" == 'exited' || "$status" == 'dead' || "$status" == 'unhealthy' ]] && break
      sleep 2
    done
    if [[ "$status" != 'healthy' ]]; then
      "${COMPOSE[@]}" logs --no-color --tail 120 "$service" >&2 || true
      fail "сервис $service не стал healthy (последний статус: $status)"
    fi
  done
}

save_diagnostics() {
  mkdir -p "$RESULTS_DIR"
  {
    echo '=== docker compose ps ==='
    "${COMPOSE[@]}" ps || true
    echo
    echo '=== docker compose logs (tail 200) ==='
    "${COMPOSE[@]}" logs --no-color --tail 200 || true
  } >"$RESULTS_DIR/compose-diagnostics.log" 2>&1 || true
}

FINAL_RC=0

# --- 4. Подъём, тесты, гарантированная очистка контейнеров/сети --------------
cleanup() {
  local rc=$?
  trap - EXIT
  log "очистка: удаление контейнеров/сети проекта $COMPOSE_PROJECT (тома сохраняются)"
  "${COMPOSE[@]}" down --remove-orphans || true
  exit "$rc"
}
trap cleanup EXIT

log "сброс контейнеров проекта (down) и запуск"
"${COMPOSE[@]}" down --remove-orphans
"${COMPOSE[@]}" config --quiet
UP_ARGS=(-d)
if [[ "${E2E_SKIP_BUILD:-0}" != '1' ]]; then
  UP_ARGS+=(--build)
fi
"${COMPOSE[@]}" up "${UP_ARGS[@]}"

log "ожидание миграций и готовности сервисов"
wait_healthy "${SERVICES[@]}"

log "запуск Playwright-сценариев (Chromium, реальный Compose)"
set +e
(cd "$E2E_DIR" && ./node_modules/.bin/playwright test "$@")
FINAL_RC=$?
set -e

if [[ "$FINAL_RC" -ne 0 || "${E2E_SAVE_DIAGNOSTICS:-0}" == 'always' ]]; then
  save_diagnostics
fi

if [[ "$FINAL_RC" -ne 0 ]]; then
  log "сценарии упали (rc=$FINAL_RC); диагностика сохранена в e2e/test-results/compose-diagnostics.log"
fi

exit "$FINAL_RC"
