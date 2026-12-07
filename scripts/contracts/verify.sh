#!/usr/bin/env bash
# WP-00-11: единая воспроизводимая проверка контрактов Secreate.
# Запуск из корня проекта: bash scripts/contracts/verify.sh
set -euo pipefail
cd "$(dirname "$0")"
if [ ! -d node_modules ]; then
  npm ci
fi
npm run verify
