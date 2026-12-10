#!/usr/bin/env python3
"""Запрос psql к PostgreSQL контейнерам Compose-проекта (или локального psql).

Единственная точка исполнения SQL для seed/verify: либо через
``docker compose -p <project> exec -T <service> psql`` (режим compose,
по умолчанию), либо через локальный бинарник psql с DSN (режим psql).
"""

from __future__ import annotations

import json
import shutil
import subprocess


class PsqlError(RuntimeError):
    pass


class DbTarget:
    """Параметры подключения к одной из двух БД."""

    def __init__(self, name: str, compose_service: str, database: str, user: str,
                 dsn: str | None = None):
        self.name = name                      # 'main' | 'emulator'
        self.compose_service = compose_service
        self.database = database
        self.user = user
        self.dsn = dsn                        # режим psql (без compose)

    def psql_cmd(self, compose_project: str | None) -> list[str]:
        if self.dsn:
            if not shutil.which("psql"):
                raise PsqlError("psql не найден в PATH (режим --psql-dsn)")
            return ["psql", self.dsn, "-v", "ON_ERROR_STOP=1", "-X", "-q", "-A", "-t"]
        if not compose_project:
            raise PsqlError("нужен --compose-project или DSN для БД " + self.name)
        return [
            "docker", "compose", "-p", compose_project,
            "exec", "-T", self.compose_service,
            "psql", "-U", self.user, "-d", self.database,
            "-v", "ON_ERROR_STOP=1", "-X", "-q", "-A", "-t",
        ]


def run_sql(target: DbTarget, compose_project: str | None, sql: str) -> None:
    """Выполнить SQL (без вывода результата); ошибка psql → PsqlError."""
    cmd = target.psql_cmd(compose_project)
    proc = subprocess.run(cmd, input=sql, capture_output=True, text=True, timeout=900)
    if proc.returncode != 0:
        raise PsqlError(f"psql ({target.name}) rc={proc.returncode}: {proc.stderr.strip()[:4000]}")


def query_json(target: DbTarget, compose_project: str | None, sql: str):
    """Выполнить SELECT и вернуть распарсенный единственный JSON-результат."""
    cmd = target.psql_cmd(compose_project) + ["-c", sql]
    proc = subprocess.run(cmd, capture_output=True, text=True, timeout=300)
    if proc.returncode != 0:
        raise PsqlError(f"psql ({target.name}) rc={proc.returncode}: {proc.stderr.strip()[:4000]}")
    stdout = proc.stdout.strip()
    if not stdout:
        return None
    return json.loads(stdout)
