#!/usr/bin/env python3
"""HTTP-проверки П01: реальные входы, реестры и независимый контур владельца."""

from __future__ import annotations

import argparse
import json
import sys
import urllib.error
import urllib.request
from http.cookiejar import CookieJar
from pathlib import Path

MAIN_USERS = [
    ("initiator", "initiator-password", "INITIATOR"),
    ("operator", "operator-password", "OPERATOR"),
    ("manager", "manager-password", "MANAGER"),
]
LOAD_USERS = [
    *[(f"load-initiator-{i:02d}", "load-initiator-password", "INITIATOR") for i in range(1, 15)],
    *[(f"load-operator-{i:02d}", "load-operator-password", "OPERATOR") for i in range(1, 5)],
    *[(f"load-manager-{i:02d}", "load-manager-password", "MANAGER") for i in range(1, 3)],
]


class Checks:
    def __init__(self) -> None:
        self.rows: list[dict] = []

    def run(self, name: str, action) -> None:
        try:
            detail = action()
            self.rows.append({"name": name, "status": "passed", "detail": detail})
        except Exception as exc:
            self.rows.append({"name": name, "status": "failed", "error": str(exc)[:1000]})

    @property
    def failed(self) -> int:
        return sum(row["status"] != "passed" for row in self.rows)


class Session:
    def __init__(self, base_url: str) -> None:
        self.base_url = base_url.rstrip("/")
        self.opener = urllib.request.build_opener(
            urllib.request.HTTPCookieProcessor(CookieJar())
        )

    def call(self, method: str, path: str, payload: dict | None = None) -> tuple[int, dict | str]:
        data = None if payload is None else json.dumps(payload).encode()
        request = urllib.request.Request(
            self.base_url + path,
            data=data,
            method=method,
            headers={"Accept": "application/json", "Content-Type": "application/json"},
        )
        try:
            with self.opener.open(request, timeout=15) as response:
                raw = response.read().decode()
                return response.status, json.loads(raw) if raw else {}
        except urllib.error.HTTPError as exc:
            raw = exc.read().decode(errors="replace")
            try:
                body: dict | str = json.loads(raw)
            except json.JSONDecodeError:
                body = raw[:300]
            return exc.code, body

    def require_json(self, method: str, path: str, payload: dict | None = None, status: int = 200) -> dict:
        actual, body = self.call(method, path, payload)
        if actual != status or not isinstance(body, dict):
            raise AssertionError(f"{method} {path}: HTTP {actual}, ожидался {status} и JSON object")
        return body


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--backend-url", required=True)
    parser.add_argument("--emulator-url", required=True)
    parser.add_argument("--frontend-url", required=True)
    parser.add_argument("--expected-tasks", type=int, required=True)
    parser.add_argument("--output", required=True)
    args = parser.parse_args()

    checks = Checks()
    manager: Session | None = None
    operator: Session | None = None

    for login, password, role in [*MAIN_USERS, *LOAD_USERS]:
        session = Session(args.backend_url)

        def login_and_read_me(session=session, login=login, password=password, role=role):
            session.require_json("POST", "/api/auth/login", {"login": login, "password": password})
            me = session.require_json("GET", "/api/me")
            if me.get("login") != login or me.get("role") != role:
                raise AssertionError(f"неожиданная сессия: login={me.get('login')}, role={me.get('role')}")
            return {"login": login, "role": role}

        checks.run(f"main login/me {login}", login_and_read_me)
        if login == "manager":
            manager = session
        if login == "operator":
            operator = session

    def main_registry_count() -> dict:
        if manager is None or operator is None:
            raise AssertionError("основные сессии manager/operator не созданы")
        manager_page = manager.require_json("GET", "/api/tasks?page=0&size=1")
        operator_page = operator.require_json("GET", "/api/operator/tasks?page=0&size=1")
        actual = [manager_page.get("totalElements"), operator_page.get("totalElements")]
        if actual != [args.expected_tasks, args.expected_tasks]:
            raise AssertionError(f"counts manager/operator={actual}, ожидалось {args.expected_tasks}")
        return {"manager": actual[0], "operator": actual[1]}

    checks.run(f"registry total={args.expected_tasks}", main_registry_count)

    owner = Session(args.emulator_url)

    def owner_login_and_state() -> dict:
        owner.require_json(
            "POST", "/management/api/auth/login", {"login": "owner", "password": "owner-password"}
        )
        me = owner.require_json("GET", "/management/api/me")
        if me.get("login") != "owner":
            raise AssertionError("независимая сессия владельца не подтверждена")
        state = owner.require_json("GET", "/management/api/state")
        if state.get("activeScenario") != "NORMAL":
            raise AssertionError(f"activeScenario={state.get('activeScenario')}, ожидался NORMAL")
        if args.expected_tasks and state.get("tasksReceived", 0) <= 0:
            raise AssertionError("эмулятор не содержит согласованных внешних заданий")
        return {"login": me.get("login"), "activeScenario": state.get("activeScenario"),
                "tasksReceived": state.get("tasksReceived")}

    checks.run("independent owner login/state NORMAL", owner_login_and_state)

    def frontend_available() -> str:
        with urllib.request.urlopen(args.frontend_url, timeout=15) as response:
            content_type = response.headers.get("Content-Type", "")
            body = response.read(4096).decode(errors="replace")
            if response.status != 200 or "html" not in content_type or "<div id=\"root\"" not in body:
                raise AssertionError("главная страница SPA не содержит HTML root")
            return "HTTP 200, HTML root"

    checks.run("main SPA available", frontend_available)

    report = {
        "testId": "S07-WP07-05-HTTP",
        "expectedTasks": args.expected_tasks,
        "total": len(checks.rows),
        "passed": len(checks.rows) - checks.failed,
        "failed": checks.failed,
        "checks": checks.rows,
    }
    output = Path(args.output)
    output.parent.mkdir(parents=True, exist_ok=True)
    output.write_text(json.dumps(report, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    print(json.dumps({key: value for key, value in report.items() if key != "checks"}, ensure_ascii=False))
    if checks.failed:
        for row in checks.rows:
            if row["status"] != "passed":
                print(f"FAIL {row['name']}: {row.get('error')}", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
