#!/usr/bin/env python3
"""Determinism comparator: two p16 run directories must be byte-identical, file by file, except
the excluded run-meta files (run timing). Owner: experiment-engineer. Offline, stdlib only.

  python3 -I experiments/evaluation/p16/compare_run_dirs.py DIR_A DIR_B [--exclude NAME ...] [--json OUT]

Exit 0 identical, 1 different (lists files only present on one side and files whose bytes differ,
with their sha256; never the content), 2 usage error.
"""

from __future__ import annotations

import argparse
import hashlib
import json
import sys
from pathlib import Path
from typing import Any, Dict, List, Optional

DEFAULT_EXCLUDE = ["run-meta.json"]


def _sha(p: Path) -> str:
    return hashlib.sha256(p.read_bytes()).hexdigest()


def compare(a: Path, b: Path, exclude: List[str]) -> Dict[str, Any]:
    def files(d: Path) -> Dict[str, Path]:
        return {p.relative_to(d).as_posix(): p for p in sorted(d.rglob("*")) if p.is_file() and p.name not in exclude}

    fa, fb = files(a), files(b)
    only_a = sorted(set(fa) - set(fb))
    only_b = sorted(set(fb) - set(fa))
    differ = []
    same = 0
    for rel in sorted(set(fa) & set(fb)):
        ha, hb = _sha(fa[rel]), _sha(fb[rel])
        if ha == hb:
            same += 1
        else:
            differ.append({"file": rel, "sha256_a": ha, "sha256_b": hb})
    return {"schema": "scholarchain-p16-determinism.v1", "excluded": sorted(exclude), "files_compared": len(set(fa) & set(fb)),
            "identical": same, "only_in_a": only_a, "only_in_b": only_b, "differ": differ,
            "verdict": "BYTE-IDENTICAL" if not (only_a or only_b or differ) else "DIFFERENT"}


def main(argv: Optional[List[str]] = None) -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("a")
    ap.add_argument("b")
    ap.add_argument("--exclude", action="append", default=[])
    ap.add_argument("--json")
    x = ap.parse_args(argv)
    a, b = Path(x.a), Path(x.b)
    if not (a.is_dir() and b.is_dir()):
        print("compare: both arguments must be directories", file=sys.stderr)
        return 2
    r = compare(a, b, DEFAULT_EXCLUDE + list(x.exclude))
    print(f"compare: {r['verdict']} ({r['identical']}/{r['files_compared']} identical, {len(r['only_in_a'])} only in A, {len(r['only_in_b'])} only in B)")
    for d in r["differ"]:
        print(f"compare: DIFFERS {d['file']}")
    if x.json:
        with open(x.json, "x", encoding="utf-8") as f:
            json.dump(r, f, indent=2, sort_keys=True)
            f.write("\n")
    return 0 if r["verdict"] == "BYTE-IDENTICAL" else 1


if __name__ == "__main__":
    sys.exit(main())
