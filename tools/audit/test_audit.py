#!/usr/bin/env python3
"""Local unit tests for the audit tooling. No network, no real credentials:
every fixture value is a fake placeholder. Run: python3 tools/audit/test_audit.py
"""

from __future__ import annotations

import json
import os
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

TOOLS = Path(__file__).resolve().parent
HOOK = TOOLS / "audit_hook.py"
sys.path.insert(0, str(TOOLS))

import audit_hook  # noqa: E402
import audit_run  # noqa: E402

FAKE_SESSION = "session_00000000-0000-4000-8000-000000000000"
FAKE_RUN = "00000000-0000-4000-8000-000000000000"


def make_env(home: Path, project: Path, run_id: str | None = FAKE_RUN) -> dict:
    (home / "audit-projects.json").write_text(json.dumps({
        "schema_version": 1,
        "projects": [str(project)],
    }))
    env = os.environ.copy()
    env["KIMI_CODE_HOME"] = str(home)
    env.pop("KIMI_AUDIT_SYNTHETIC", None)
    if run_id is None:
        env.pop("KIMI_RUN_ID", None)
    else:
        env["KIMI_RUN_ID"] = run_id
    return env


def base_payload(cwd: Path, **extra) -> dict:
    payload = {
        "hook_event_name": "PreToolUse",
        "session_id": FAKE_SESSION,
        "session_title": "fixture",
        "client_type": "kimi_code_cli",
        "cwd": str(cwd),
        "tool_name": "Bash",
        "tool_input": {"command": "echo fake-fixture"},
    }
    payload.update(extra)
    return payload


def run_hook(env: dict, payload: dict) -> subprocess.CompletedProcess:
    return subprocess.run(
        [sys.executable, str(HOOK)],
        input=json.dumps(payload), capture_output=True, text=True, env=env,
    )


class HookFilterTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        root = Path(self.tmp.name)
        self.home = root / "home"
        self.project = root / "project"
        self.other = root / "other"
        self.nested = self.project / "src" / "deep"
        for p in (self.home, self.project, self.other, self.nested):
            p.mkdir(parents=True)
        self.env = make_env(self.home, self.project)

    def tearDown(self):
        self.tmp.cleanup()

    def raw_events(self) -> list[Path]:
        raw = self.project / "ai-audit" / "events" / "raw"
        return sorted(raw.glob("*.json")) if raw.is_dir() else []

    def test_allowed_project_cwd_records_event(self):
        proc = run_hook(self.env, base_payload(self.project, synthetic=True))
        self.assertEqual(proc.returncode, 0, proc.stderr)
        self.assertEqual(proc.stdout, "")
        files = self.raw_events()
        self.assertEqual(len(files), 1)
        event = json.loads(files[0].read_text())
        self.assertEqual(event["schema_version"], 1)
        self.assertTrue(event["synthetic"])
        self.assertEqual(event["source"], "kimi_code_hook")
        self.assertEqual(event["run_id"], FAKE_RUN)
        self.assertEqual(event["session_id"], FAKE_SESSION)
        self.assertEqual(event["event"], "PreToolUse")
        self.assertEqual(event["payload"]["tool_input"]["command"],
                         "echo fake-fixture")
        self.assertIn(event["event_id"], files[0].name)
        self.assertIn("+00:00", event["observed_at"])

    def test_foreign_cwd_not_recorded(self):
        proc = run_hook(self.env, base_payload(self.other, synthetic=True))
        self.assertEqual(proc.returncode, 0, proc.stderr)
        self.assertEqual(proc.stdout, "")
        self.assertEqual(self.raw_events(), [])

    def test_nested_project_cwd_recorded(self):
        proc = run_hook(self.env, base_payload(self.nested, synthetic=True))
        self.assertEqual(proc.returncode, 0, proc.stderr)
        self.assertEqual(len(self.raw_events()), 1)

    def test_renamed_project_records_only_new_root(self):
        previous = self.project
        renamed = previous.with_name("renamed-project")
        previous.rename(renamed)
        config_path = self.home / "audit-projects.json"
        config = json.loads(config_path.read_text())
        config["projects"] = [str(renamed)]
        config["previous_projects"] = [str(previous)]
        config_path.write_text(json.dumps(config))

        old_proc = run_hook(self.env, base_payload(previous, synthetic=True))
        new_proc = run_hook(self.env, base_payload(renamed, synthetic=True))

        self.assertEqual(old_proc.returncode, 0, old_proc.stderr)
        self.assertEqual(new_proc.returncode, 0, new_proc.stderr)
        raw = renamed / "ai-audit" / "events" / "raw"
        events = list(raw.glob("*.json"))
        self.assertEqual(len(events), 1)
        event = json.loads(events[0].read_text())
        self.assertEqual(event["payload"]["cwd"], str(renamed))
        self.assertEqual(audit_hook.load_projects(self.home), [renamed.resolve()])
        self.assertEqual(
            set(audit_hook.load_projects(self.home, include_previous=True)),
            {previous.resolve(), renamed.resolve()},
        )

    def test_missing_cwd_fails_visibly(self):
        payload = base_payload(self.project)
        del payload["cwd"]
        proc = run_hook(self.env, payload)
        self.assertEqual(proc.returncode, 1)
        self.assertEqual(proc.stdout, "")
        self.assertIn("cwd", proc.stderr)
        self.assertEqual(self.raw_events(), [])

    def test_invalid_json_fails_visibly(self):
        proc = subprocess.run(
            [sys.executable, str(HOOK)],
            input="not json {", capture_output=True, text=True, env=self.env,
        )
        self.assertEqual(proc.returncode, 1)
        self.assertEqual(proc.stdout, "")

    def test_run_id_null_without_env(self):
        env = make_env(self.home, self.project, run_id=None)
        proc = run_hook(env, base_payload(self.project, synthetic=True))
        self.assertEqual(proc.returncode, 0, proc.stderr)
        event = json.loads(self.raw_events()[0].read_text())
        self.assertIsNone(event["run_id"])

    def test_real_event_not_marked_synthetic(self):
        proc = run_hook(self.env, base_payload(self.project))
        self.assertEqual(proc.returncode, 0, proc.stderr)
        event = json.loads(self.raw_events()[0].read_text())
        self.assertFalse(event["synthetic"])

    def test_fixtures_contain_no_secret_patterns(self):
        for path in self.raw_events() or [None]:
            if path is None:
                self.skipTest("no events recorded")
            text = path.read_text()
            self.assertNotIn("sk-", text)
            self.assertNotIn("Bearer eyJ", text)


class WrapperHomeTest(unittest.TestCase):
    def test_home_is_project_local(self):
        root = Path(self._testMethodName and audit_run.PROJECT_ROOT)
        home = audit_run.resolve_kimi_home(root)
        self.assertEqual(home, (root / ".kimi-code-home").resolve())
        self.assertEqual(home.parent, root.resolve())

    def test_external_env_home_is_not_consulted(self):
        saved = os.environ.get("KIMI_CODE_HOME")
        os.environ["KIMI_CODE_HOME"] = str(Path.home() / ".kimi-code")
        try:
            home = audit_run.resolve_kimi_home(audit_run.PROJECT_ROOT)
        finally:
            if saved is None:
                del os.environ["KIMI_CODE_HOME"]
            else:
                os.environ["KIMI_CODE_HOME"] = saved
        self.assertNotEqual(home, (Path.home() / ".kimi-code").resolve())
        self.assertEqual(home.name, ".kimi-code-home")

    def test_session_id_from_stream(self):
        with tempfile.TemporaryDirectory() as tmp:
            stream = Path(tmp) / "stream.jsonl"
            stream.write_text(
                '{"type":"assistant","content":"hi"}\n'
                '{"type":"session.resume_hint","session_id":"session_fake_1"}\n'
            )
            self.assertEqual(audit_run.session_id_from_stream(stream),
                             "session_fake_1")
            self.assertIsNone(audit_run.session_id_from_stream(
                Path(tmp) / "absent.jsonl"))


class ParseArgvTest(unittest.TestCase):
    def test_separator_splits_wrapper_and_kimi_args(self):
        ns, kimi = audit_run.parse_argv(
            ["--task", "t", "--stage", "s", "--", "-p", "hi"])
        self.assertEqual((ns.task, ns.stage), ("t", "s"))
        self.assertEqual(kimi, ["-p", "hi"])

    def test_wrapper_options_without_separator(self):
        ns, kimi = audit_run.parse_argv(["--task", "t", "--stage", "s"])
        self.assertEqual((ns.task, ns.stage), ("t", "s"))
        self.assertEqual(kimi, [])

    def test_kimi_args_pass_through_without_separator(self):
        ns, kimi = audit_run.parse_argv(
            ["-p", "hi", "--output-format", "stream-json"])
        self.assertIsNone(ns.task)
        self.assertEqual(kimi, ["-p", "hi", "--output-format", "stream-json"])

    def test_mixed_without_separator(self):
        ns, kimi = audit_run.parse_argv(
            ["--stage", "s", "-S", "session_x", "-p", "hi"])
        self.assertEqual(ns.stage, "s")
        self.assertEqual(kimi, ["-S", "session_x", "-p", "hi"])


if __name__ == "__main__":
    unittest.main(verbosity=2)
