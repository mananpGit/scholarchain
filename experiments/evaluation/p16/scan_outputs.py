#!/usr/bin/env python3
"""Redaction and account-ID scan for p16 outputs. Owner: experiment-engineer. Offline, stdlib only.

Run on every output file BEFORE it is frozen into experiments/results/raw/ (the driver stages
outputs in a scratch directory, scans, and copies only a clean stage). Prints file, line and rule
for each finding, never the matched text. Exit 0 clean, 1 findings, 2 usage or read error.

Rules
  aws-account-id   a standalone 12-digit number (not inside a longer alphanumeric or dotted token)
  account-in-name  experiments/collectors/redact.py ACCOUNT_IN_NAME (12 digits as a name segment)
  s3-uri           s3://, s3a://, s3n://, s3vectors:// URIs
  arn              arn:aws...
  bucket-like      a lower-case name with a digit run that ends in a bucket-ish suffix
                   (-phaseN, -emr, -data, -logs, -raw, -artifacts, -vectors, -export, -bucket)
  aws-host / private-host / ipv4 / repo-path / home-path / user-literal
                   the generic rules of experiments/collectors/redact.py build_rules
  extra-literal    each literal in $SCHOLARCHAIN_REDACT_LITERALS or --literal (bucket names known to
                   the human); never stored in a file and never printed

  python3 -I experiments/evaluation/p16/scan_outputs.py [--literal X ...] [--json OUT] PATH [PATH ...]
"""

from __future__ import annotations

import argparse
import getpass
import json
import re
import sys
from pathlib import Path
from typing import Any, Dict, List, Optional, Tuple

HERE = Path(__file__).resolve().parent
REPO = HERE.parents[2]
sys.path.insert(0, str(REPO / "experiments" / "collectors"))
import redact as R  # noqa: E402

HASH_KINDS = {"original-hash-ref", "run-id-ref", "decision-id-ref", "chain-report", "config-hash", "checksum-listing", "answer-hash"}
EXTRA_RULES = [
    ("aws-account-id", re.compile(r"(?<![0-9A-Za-z.])\d{12}(?![0-9A-Za-z])")),
    ("s3-uri", re.compile(r"\bs3(?:a|n|vectors)?://", re.I)),
    ("arn", re.compile(r"\barn:aws[a-zA-Z-]*:")),
    ("bucket-like", re.compile(r"\b[a-z0-9][a-z0-9-]*[a-z][a-z0-9-]*\d{3,}[a-z0-9-]*-(?:phase\d+|emr|data|logs|raw|artifacts|vectors|export|bucket)\b")),
]


def build(literals: List[str]) -> List[Tuple[str, "re.Pattern[str]"]]:
    try:
        user = getpass.getuser()
    except Exception:
        user = None
    rules = R.build_rules(account_ids=(), repo=REPO, user=user, literals=R.check_literals(literals), key=None, public_hex=())
    out = [(R.kind(n), p) for n, p, _ in rules if R.kind(n) not in HASH_KINDS]
    return EXTRA_RULES + out


def scan_text(text: str, rules: List[Tuple[str, "re.Pattern[str]"]]) -> List[Tuple[int, str]]:
    found = []
    for i, line in enumerate(text.splitlines(), 1):
        for name, rx in rules:
            if rx.search(line):
                found.append((i, name))
    return found


def scan_paths(paths: List[Path], literals: List[str]) -> Dict[str, Any]:
    rules = build(literals)
    files: List[Tuple[str, Path]] = []
    for p in paths:
        p = Path(p)
        if p.is_dir():
            files += [(x.relative_to(p).as_posix(), x) for x in sorted(p.rglob("*")) if x.is_file()]
        elif p.is_file():
            files.append((p.name, p))
    findings = []
    for label, f in files:
        text = f.read_bytes().decode("utf-8", "replace")
        for line, rule in scan_text(text, rules):
            findings.append({"file": label, "line": line, "rule": rule})
    return {"schema": "scholarchain-p16-scan.v1", "files_scanned": len(files), "rules": sorted({n for n, _ in rules}),
            "extra_literals_supplied": len(literals), "findings": findings, "clean": not findings}


def main(argv: Optional[List[str]] = None) -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("paths", nargs="+")
    ap.add_argument("--literal", action="append", default=[])
    ap.add_argument("--json")
    a = ap.parse_args(argv)
    try:
        lits = R.check_literals(list(a.literal) + R.env_literals())
    except R.LiteralError as e:
        print(f"scan: REFUSED: {e}", file=sys.stderr)
        return 2
    res = scan_paths([Path(p) for p in a.paths], lits)
    for f in res["findings"]:
        print(f"scan: FINDING {f['file']}:{f['line']}: {f['rule']} (value not shown)")
    print(f"scan: {res['files_scanned']} file(s), {len(res['findings'])} finding(s), {res['extra_literals_supplied']} extra literal(s)")
    if a.json:
        with open(a.json, "x", encoding="utf-8") as fh:
            json.dump(res, fh, indent=2, sort_keys=True)
            fh.write("\n")
    return 0 if res["clean"] else 1


if __name__ == "__main__":
    sys.exit(main())
