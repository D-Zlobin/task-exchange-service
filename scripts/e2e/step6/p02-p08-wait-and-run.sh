#!/usr/bin/env bash
# WP-06-06 (шаг 6, волна 6A): ожидание стабилизации общего дерева backend и
# последующий двойной чистый прогон группы П02–П08.
#
# Волна 6A выполняется параллельно: соседние пакеты (WP-06-02…) могут временно
# оставлять backend/src/test/java/.../regression/ в состоянии, не проходящем
# test-compile, что ломает сборку backend-образа для E2E. Этот скрипт:
#   1. короткими заходами под общей блокировкой (без её удержания между
#      опросами) проверяет `mvnw -q -DskipTests test-compile` backend;
#   2. как только дерево зелёное, запускает полный двойной прогон группы
#      scripts/e2e/step6/p02-p08-run-twice.sh под той же блокировкой.
#
# Запуск из корня репозитория (обязателен sg docker для доступа к daemon):
#   sg docker -c 'bash scripts/e2e/step6/p02-p08-wait-and-run.sh'
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../../.." && pwd -P)"
LOCK=/tmp/secreate-step6-service-tests.lock
POLL_ATTEMPTS="${E2E_STEP6_P02_P08_POLL_ATTEMPTS:-20}"
POLL_SLEEP_SEC="${E2E_STEP6_P02_P08_POLL_SLEEP_SEC:-90}"
COMPILE_WAIT_SEC=120

log() { printf '[e2e-step6-p02-p08-wait] %s\n' "$*"; }

export JAVA_HOME=/usr/lib/jvm/java-21-openjdk-amd64

green=0
for attempt in $(seq 1 "$POLL_ATTEMPTS"); do
  if flock -w "$COMPILE_WAIT_SEC" "$LOCK" -c \
    'export JAVA_HOME=/usr/lib/jvm/java-21-openjdk-amd64; cd "$1/backend" && ./mvnw -q -DskipTests test-compile' _ "$ROOT" \
    >/dev/null 2>&1; then
    green=1
    log "backend test-compile зелёный (попытка $attempt); запуск двойного прогона группы"
    break
  fi
  log "backend test-compile ещё красный (попытка $attempt/$POLL_ATTEMPTS); пауза ${POLL_SLEEP_SEC}s"
  sleep "$POLL_SLEEP_SEC"
done

if [[ "$green" -ne 1 ]]; then
  log "дерево backend не стабилизировалось за отведённое время; двойной прогон не запускался"
  exit 3
fi

exec flock "$LOCK" -c "bash '$ROOT/scripts/e2e/step6/p02-p08-run-twice.sh'"
