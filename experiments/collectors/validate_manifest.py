#!/usr/bin/env python3
"""Offline check of experiment manifests against the field rules of scripts/run-experiment.sh
(schema, id, hypothesis, stopping_rule, seed, metrics, metric_locations, environment, region,
max_wall_seconds, 40-hex commit, dataset_manifest_version equal to datasets/dataset-manifest.yaml,
command[0] under experiments/ or load-tests/, executable, no ".."). Owner: experiment-engineer.

It does NOT check git state (ancestor, clean tree, committed files) or approval; the runner does.
No network.

  python3 -I experiments/collectors/validate_manifest.py experiments/manifests/<id>.json [...]
"""

from __future__ import annotations

import json
import os
import re
import sys
from pathlib import Path

REPO = Path(__file__).resolve().parents[2]


def dataset_version() -> str:
    for line in (REPO / "datasets" / "dataset-manifest.yaml").read_text(encoding="utf-8").splitlines():
        m = re.match(r'^manifest_version: *"?([^"]*)"? *$', line)
        if m:
            return m.group(1)
    return ""


PLACEHOLDER = re.compile(r"<[A-Z][A-Z0-9_]*>")


def placeholders(v) -> list:
    if isinstance(v, str):
        return PLACEHOLDER.findall(v)
    if isinstance(v, dict):
        return [x for k in v for x in placeholders(v[k])]
    if isinstance(v, list):
        return [x for e in v for x in placeholders(e)]
    return []


def check(rel: str) -> list:
    errs = []
    text = (REPO / rel).read_text(encoding="utf-8")
    try:
        m = json.loads(text)  # one JSON value only: trailing data raises "Extra data"
    except json.JSONDecodeError as e:
        return [f"not exactly one JSON value ({e.msg})"]
    if not isinstance(m, dict):
        return ["the JSON value is not an object"]
    if m.get("schema") != "scholarchain-experiment-manifest.v1":
        errs.append("schema")
    if not re.fullmatch(r"[a-z0-9][a-z0-9-]{2,63}", m.get("id", "")):
        errs.append("id")
    if Path(rel).stem != m.get("id"):
        errs.append("file name must be <id>.json")
    for k in ("hypothesis", "stopping_rule"):
        if not m.get(k):
            errs.append(k)
    if not isinstance(m.get("seed"), (int, float)) or isinstance(m.get("seed"), bool):
        errs.append("seed")
    for k in ("metrics", "metric_locations"):
        if not (isinstance(m.get(k), list) and m[k]):
            errs.append(k)
    if m.get("environment") not in ("local", "cloud"):
        errs.append("environment")
    if m.get("environment") == "cloud" and not m.get("region"):
        errs.append("region")
    mw = (m.get("resource_limits") or {}).get("max_wall_seconds")
    if not (isinstance(mw, int) and 1 <= mw <= 86400):
        errs.append("resource_limits.max_wall_seconds")
    if not re.fullmatch(r"[0-9a-f]{40}", m.get("git_commit_under_test", "")):
        errs.append("git_commit_under_test")
    if m.get("dataset_manifest_version") != dataset_version():
        errs.append("dataset_manifest_version != datasets/dataset-manifest.yaml manifest_version")
    cmd = m.get("command")
    if not (isinstance(cmd, list) and cmd and all(isinstance(c, str) for c in cmd)):
        errs.append("command")
    else:
        c0 = cmd[0]
        if ".." in c0 or not (c0.startswith("experiments/") or c0.startswith("load-tests/")) or not re.fullmatch(r"[A-Za-z0-9._/-]+", c0):
            errs.append("command[0] path")
        elif not os.access(REPO / c0, os.X_OK):
            errs.append("command[0] not executable")
        if "--manifest" in cmd and cmd[cmd.index("--manifest") + 1] != rel:
            errs.append("command --manifest does not name this manifest")
    ap = m.get("approval") or {}
    if ap.get("approved") is not False:
        errs.append("approval.approved must be false until the human approves")
    return errs


def main() -> int:
    rc = 0
    for rel in sys.argv[1:]:
        e = check(rel)
        print(f"{'OK  ' if not e else 'FAIL'} {rel}" + ("" if not e else ": " + ", ".join(e)))
        rc |= 1 if e else 0
        if not e:
            ph = sorted(set(placeholders(json.loads((REPO / rel).read_text(encoding="utf-8")).get("parameters"))))
            if ph:
                print(f"     PLACEHOLDERS in parameters (resolve before the content commit): {', '.join(ph)}")
    return rc


if __name__ == "__main__":
    sys.exit(main())
