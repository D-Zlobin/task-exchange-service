#!/usr/bin/env python3
"""Сводный manifest полного П01–П19 из неизменённых результатов подэтапов."""

from __future__ import annotations

import json
import os
import sys
from datetime import datetime, timezone
from pathlib import Path

ROOT = Path(__file__).resolve().parents[3]


def read(path: Path):
    if not path.exists():
        return None
    return json.loads(path.read_text(encoding="utf-8"))


def main() -> None:
    run_dir = Path(sys.argv[1]).resolve()
    run_id = sys.argv[2]
    original_rc = int(os.environ["ORIGINAL_RC"])
    ids = {
        "p01Initial": f"{run_id}-p01-initial",
        "available": f"{run_id}-available",
        "p18": f"{run_id}-p18",
        "p01Repeat": f"{run_id}-p01-repeat",
    }
    codes = {name.lower(): int(os.environ[f"RC_{name.upper()}"]) for name in ids}
    p01_initial = read(ROOT / f"e2e/test-results/step7/p01/{ids['p01Initial']}/manifest.json")
    available = read(ROOT / f"e2e/test-results/step6/regression/{ids['available']}/manifest.json")
    p18_stack = read(ROOT / f"e2e/test-results/step7/p18-stack/{ids['p18']}/manifest.json")
    p18_verdict = read(ROOT / f"e2e/test-results/step7/p18/{ids['p18']}/verdict.json")
    p18_drain = read(ROOT / f"e2e/test-results/step7/p18/{ids['p18']}/drain-report.json")
    p01_repeat = read(ROOT / f"e2e/test-results/step7/p01/{ids['p01Repeat']}/manifest.json")

    categories = []
    p01_initial_ok = bool(
        p01_initial and p01_initial["status"] == "passed" and codes["p01initial"] == 0
        and p01_initial["cleanupExitCode"] == 0
    )
    categories.append({
        "id": "p01-initial", "status": "passed" if p01_initial_ok else ("failed" if p01_initial else "missing"),
        "runId": ids["p01Initial"], "manifest": f"e2e/test-results/step7/p01/{ids['p01Initial']}/manifest.json",
    })
    if available:
        for category in available["categories"]:
            categories.append({**category, "sourceRunId": ids["available"]})
    else:
        for category_id in ["unit", "api-concurrency", "emulator-db", "frontend", "e2e"]:
            categories.append({"id": category_id, "status": "missing", "total": 0, "passed": 0, "skipped": 0})
    p18_ok = bool(
        p18_stack and p18_stack["status"] == "passed" and codes["p18"] == 0
        and p18_verdict and p18_verdict["passed"] and p18_drain and p18_drain["status"] == "passed"
    )
    categories.append({
        "id": "p18-load-drain", "status": "passed" if p18_ok else ("failed" if p18_stack else "missing"),
        "runId": ids["p18"], "manifest": f"e2e/test-results/step7/p18-stack/{ids['p18']}/manifest.json",
        "loadExitCode": p18_stack.get("loadExitCode") if p18_stack else None,
        "drainExitCode": p18_stack.get("drainExitCode") if p18_stack else None,
    })
    p01_repeat_ok = bool(
        p01_repeat and p01_repeat["status"] == "passed" and codes["p01repeat"] == 0
        and p01_repeat["cleanupExitCode"] == 0
    )
    categories.append({
        "id": "p01-independent-repeat", "status": "passed" if p01_repeat_ok else ("failed" if p01_repeat else "missing"),
        "runId": ids["p01Repeat"], "manifest": f"e2e/test-results/step7/p01/{ids['p01Repeat']}/manifest.json",
    })

    required_ids = {"p01-initial", "unit", "api-concurrency", "emulator-db", "frontend", "e2e", "p18-load-drain", "p01-independent-repeat"}
    present = {category["id"] for category in categories}
    missing = sorted((required_ids - present) | {
        category["id"] for category in categories
        if category["id"] in required_ids and category["status"] == "missing"
    })
    all_green = not missing and all(category["status"] == "passed" and category.get("skipped", 0) == 0 for category in categories)
    all_green = all_green and original_rc == 0 and codes["available"] == 0
    cleanup_codes = [row["cleanupExitCode"] for row in [p01_initial, p18_stack, p01_repeat] if row]
    cleanup_rc = 0 if len(cleanup_codes) == 3 and all(code == 0 for code in cleanup_codes) else 1
    acceptance = {"П01": "passed" if p01_initial_ok and p01_repeat_ok else "failed"}
    if available:
        acceptance.update({key: value for key, value in available.get("acceptance", {}).items() if key != "П01"})
    else:
        acceptance.update({f"П{i:02d}": "missing" for i in range(2, 18)})
    acceptance["П18"] = "passed" if p18_ok else ("failed" if p18_stack else "missing")
    acceptance["П19"] = "passed" if all_green else "failed"

    result = {
        "schemaVersion": 1,
        "profile": "full-p01-p19",
        "testId": "S07-WP07-09-P19-FULL",
        "runId": run_id,
        "generatedAt": datetime.now(timezone.utc).isoformat(),
        "gitHead": os.environ.get("GIT_HEAD"),
        "runnerExitCode": original_rc,
        "stoppedAtCategory": os.environ.get("CURRENT_STAGE"),
        "cleanupExitCode": cleanup_rc,
        "status": "passed" if all_green and cleanup_rc == 0 else "failed",
        "runExitCodes": codes,
        "categories": categories,
        "requiredCategoriesMissing": missing,
        "acceptance": acceptance,
        "references": {
            "p01Initial": f"e2e/test-results/step7/p01/{ids['p01Initial']}/manifest.json",
            "availableP19": f"e2e/test-results/step6/regression/{ids['available']}/manifest.json",
            "p18": f"e2e/test-results/step7/p18/{ids['p18']}/verdict.json",
            "p18Drain": f"e2e/test-results/step7/p18/{ids['p18']}/drain-report.json",
            "p01Repeat": f"e2e/test-results/step7/p01/{ids['p01Repeat']}/manifest.json",
        },
        "retry": 0,
    }
    run_dir.mkdir(parents=True, exist_ok=True)
    (run_dir / "manifest.json").write_text(json.dumps(result, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    print(json.dumps({"status": result["status"], "acceptance": acceptance, "categories": categories}, ensure_ascii=False))
    if result["status"] != "passed":
        raise SystemExit(1)


if __name__ == "__main__":
    main()
