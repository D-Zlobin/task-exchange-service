#!/usr/bin/env bash
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd -P)"
cd "$ROOT"

COMPOSE=(docker compose -p secreate)
SERVICES=(main-db emulator-db backend emulator frontend)

require() {
  command -v "$1" >/dev/null 2>&1 || {
    printf 'Требуется команда: %s\n' "$1" >&2
    exit 1
  }
}

cleanup() {
  local rc=$?
  trap - EXIT
  "${COMPOSE[@]}" down --remove-orphans || true
  exit "$rc"
}
trap cleanup EXIT

wait_healthy() {
  local service id status
  for service in "$@"; do
    id=$("${COMPOSE[@]}" ps -q "$service")
    [[ -n "$id" ]] || {
      printf 'Контейнер сервиса не найден: %s\n' "$service" >&2
      return 1
    }
    status=''
    for _ in {1..90}; do
      status=$(docker inspect -f '{{if .State.Health}}{{.State.Health.Status}}{{else}}{{.State.Status}}{{end}}' "$id")
      [[ "$status" == 'healthy' ]] && break
      [[ "$status" == 'exited' || "$status" == 'dead' ]] && break
      sleep 2
    done
    [[ "$status" == 'healthy' ]] || {
      printf 'Сервис %s не стал healthy: %s\n' "$service" "$status" >&2
      "${COMPOSE[@]}" logs --no-color "$service" >&2 || true
      return 1
    }
  done
}

assert_http() {
  local url=$1 expected=$2 body
  body=$(curl --fail --silent --show-error --max-time 10 "$url")
  [[ "$body" == *"$expected"* ]] || {
    printf 'Ответ %s не содержит ожидаемое значение %s\n' "$url" "$expected" >&2
    return 1
  }
}

assert_placeholder() {
  local base=$1 title=$2 html asset
  html=$(curl --fail --silent --show-error --max-time 10 "$base/")
  [[ "$html" == *"$title"* ]] || {
    printf 'Страница %s не содержит title %s\n' "$base" "$title" >&2
    return 1
  }
  [[ "$html" =~ src=\"([^\"]+\.js)\" ]] || {
    printf 'На странице %s не найден JavaScript-бандл\n' "$base" >&2
    return 1
  }
  asset=${BASH_REMATCH[1]#./}
  [[ "$asset" == /* ]] || asset="/$asset"
  curl --fail --silent --show-error --max-time 10 "$base$asset" >/dev/null
}

check_http_and_pages() {
  assert_http http://127.0.0.1:8080/actuator/health '"status":"UP"'
  assert_http http://127.0.0.1:8081/actuator/health '"status":"UP"'
  assert_placeholder http://127.0.0.1 'Секрет — интерфейс в разработке'
  assert_placeholder http://127.0.0.1:8081 'Консоль владельца эмулятора'
  assert_placeholder http://127.0.0.1/some/route 'Секрет — интерфейс в разработке'
}

check_databases() {
  local main_id emulator_id main_volume emulator_volume main_db emulator_db
  main_id=$("${COMPOSE[@]}" ps -q main-db)
  emulator_id=$("${COMPOSE[@]}" ps -q emulator-db)
  [[ -n "$main_id" && -n "$emulator_id" && "$main_id" != "$emulator_id" ]]

  main_volume=$(docker inspect -f '{{range .Mounts}}{{if eq .Destination "/var/lib/postgresql/data"}}{{.Name}}{{end}}{{end}}' "$main_id")
  emulator_volume=$(docker inspect -f '{{range .Mounts}}{{if eq .Destination "/var/lib/postgresql/data"}}{{.Name}}{{end}}{{end}}' "$emulator_id")
  [[ "$main_volume" == 'secreate_main-db-data' ]]
  [[ "$emulator_volume" == 'secreate_emulator-db-data' ]]
  [[ "$main_volume" != "$emulator_volume" ]]

  main_db=$(docker exec "$main_id" psql -U "${MAIN_DB_USER:-secreate}" -d "${MAIN_DB_NAME:-secreate_main}" -tAc 'SELECT current_database()')
  emulator_db=$(docker exec "$emulator_id" psql -U "${EMULATOR_DB_USER:-secreate}" -d "${EMULATOR_DB_NAME:-secreate_emulator}" -tAc 'SELECT current_database()')
  [[ "$main_db" == "${MAIN_DB_NAME:-secreate_main}" ]]
  [[ "$emulator_db" == "${EMULATOR_DB_NAME:-secreate_emulator}" ]]
  [[ "$main_db" != "$emulator_db" ]]

  [[ $(docker exec "$main_id" psql -U "${MAIN_DB_USER:-secreate}" -d "$main_db" -tAc 'SHOW server_version') == 16.* ]]
  [[ $(docker exec "$emulator_id" psql -U "${EMULATOR_DB_USER:-secreate}" -d "$emulator_db" -tAc 'SHOW server_version') == 16.* ]]

  [[ $(docker exec "$main_id" psql -U "${MAIN_DB_USER:-secreate}" -d "$main_db" -tAc "SELECT string_agg(version, ',' ORDER BY installed_rank) FROM flyway_schema_history WHERE success") == '1,2,3,4,5,6,7' ]]
  [[ $(docker exec "$emulator_id" psql -U "${EMULATOR_DB_USER:-secreate}" -d "$emulator_db" -tAc "SELECT string_agg(version, ',' ORDER BY installed_rank) FROM flyway_schema_history WHERE success") == '1,2,3,4' ]]
  [[ $(docker exec "$main_id" psql -U "${MAIN_DB_USER:-secreate}" -d "$main_db" -tAc "SELECT count(*) FROM information_schema.tables WHERE table_schema = 'public' AND table_name IN ('users', 'tasks', 'delivery_queue', 'received_results', 'inbound_errors', 'task_history')") == 6 ]]
  [[ $(docker exec "$emulator_id" psql -U "${EMULATOR_DB_USER:-secreate}" -d "$emulator_db" -tAc "SELECT count(*) FROM information_schema.tables WHERE table_schema = 'public' AND table_name IN ('owner_account', 'external_task', 'incoming_operation', 'execution', 'result', 'delivery_command', 'delivery_attempt', 'scenario_state', 'idempotency_key', 'external_audit')") == 10 ]]
  [[ $(docker exec "$emulator_id" psql -U "${EMULATOR_DB_USER:-secreate}" -d "$emulator_db" -tAc "SELECT active_preset FROM scenario_state WHERE id = 1") == 'NORMAL' ]]
}

snapshot_started_at() {
  local ids
  ids=$("${COMPOSE[@]}" ps -q)
  docker inspect -f '{{.Name}} {{.State.StartedAt}}' $ids | sort
}

require docker
require curl
docker info >/dev/null

printf '%s\n' '1/7: чистый запуск проектного окружения'
"${COMPOSE[@]}" down --remove-orphans
"${COMPOSE[@]}" config --quiet
"${COMPOSE[@]}" up -d --build
wait_healthy "${SERVICES[@]}"
check_http_and_pages
check_databases

printf '%s\n' '2/7: консоль и эмулятор без основных backend, frontend и БД'
"${COMPOSE[@]}" stop backend frontend main-db
wait_healthy emulator emulator-db
assert_http http://127.0.0.1:8081/actuator/health '"status":"UP"'
assert_placeholder http://127.0.0.1:8081 'Консоль владельца эмулятора'
if curl --silent --max-time 2 http://127.0.0.1:8080/actuator/health >/dev/null; then
  printf '%s\n' 'Основной backend всё ещё доступен после stop' >&2
  exit 1
fi

printf '%s\n' '3/7: возврат основных сервисов'
"${COMPOSE[@]}" up -d
wait_healthy "${SERVICES[@]}"
check_http_and_pages

printf '%s\n' '4/7: повторный up без пересоздания контейнеров'
before=$(snapshot_started_at)
"${COMPOSE[@]}" up -d
after=$(snapshot_started_at)
[[ "$before" == "$after" ]] || {
  printf '%s\n' 'Повторный up пересоздал контейнеры' >&2
  exit 1
}

printf '%s\n' '5/7: перезапуск всего окружения'
"${COMPOSE[@]}" restart
wait_healthy "${SERVICES[@]}"
check_http_and_pages
check_databases

printf '%s\n' '6/7: повторная независимая проверка эмулятора'
"${COMPOSE[@]}" stop backend frontend main-db
wait_healthy emulator emulator-db
assert_http http://127.0.0.1:8081/actuator/health '"status":"UP"'
assert_placeholder http://127.0.0.1:8081 'Консоль владельца эмулятора'

printf '%s\n' '7/7: восстановление и финальная проверка'
"${COMPOSE[@]}" up -d
wait_healthy "${SERVICES[@]}"
check_http_and_pages
check_databases
"${COMPOSE[@]}" ps

printf '%s\n' 'Инфраструктурный smoke пройден; контейнеры и сеть будут удалены, тома сохранены.'
