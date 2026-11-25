#!/usr/bin/env python3
"""Reproduction check: compare two derived summary.json files of the same manifest against the
tolerances in the manifest's "reproduction.tolerances". Owner: experiment-engineer.

Usage:
  python3 -I experiments/analysis/compare_runs.py --manifest experiments/manifests/<id>.json \
      --a experiments/results/derived/<id>/<run1>/summary.json \
      --b experiments/results/derived/<id>/<run2>/summary.json [--out FILE]
  python3 -I experiments/analysis/compare_runs.py --self-test

A tolerance is {"path": "levels.*.latency_from_admit_ms.p50", "relative": 0.3} or
{"path": ..., "absolute": 0.1}; "*" matches every key present in both summaries. A value missing
or null in either run is reported as NOT COMPARABLE (it never counts as a pass). The verdict is
REPRODUCIBLE only when every compared value is within tolerance and nothing was not comparable.
Writes the verdict JSON to --out (create-only) or stdout. Exit 0 reproducible, 1 otherwise.
"""

from __future__ import annotations

import argparse
import json
import sys
from pathlib import Path
from typing import Any, Dict, List, Tuple

sys.path.insert(0, str(Path(__file__).resolve().parent))
import stats_common as S  # noqa: E402


def expand(a: Any, b: Any, parts: List[str], prefix: str = "") -> List[Tuple[str, Any, Any]]:
    if not parts:
        return [(prefix.rstrip("."), a, b)]
    head, rest = parts[0], parts[1:]
    if head == "*":
        keys = sorted(set((a or {}).keys()) | set((b or {}).keys())) if isinstance(a, dict) or isinstance(b, dict) else []
        out = []
        for k in keys:
            out += expand((a or {}).get(k), (b or {}).get(k), rest, prefix + k + ".")
        return out
    return expand(a.get(head) if isinstance(a, dict) else None, b.get(head) if isinstance(b, dict) else None, rest, prefix + head + ".")


def compare(tols: List[Dict[str, Any]], A: Dict[str, Any], B: Dict[str, Any]) -> Dict[str, Any]:
    results = []
    for t in tols:
        for path, x, y in expand(A, B, t["path"].split(".")):
            r: Dict[str, Any] = {"path": path, "a": x, "b": y}
            if not isinstance(x, (int, float)) or not isinstance(y, (int, float)) or isinstance(x, bool) or isinstance(y, bool):
                r["verdict"] = "NOT COMPARABLE"
            elif "relative" in t:
                base = abs(x) if x != 0 else 1e-9
                r["relative_diff"] = round(abs(y - x) / base, 4)
                r["tolerance"] = {"relative": t["relative"]}
                r["verdict"] = "WITHIN" if r["relative_diff"] <= t["relative"] else "OUTSIDE"
            else:
                r["absolute_diff"] = round(abs(y - x), 6)
                r["tolerance"] = {"absolute": t["absolute"]}
                r["verdict"] = "WITHIN" if r["absolute_diff"] <= t["absolute"] else "OUTSIDE"
            results.append(r)
    ok = bool(results) and all(r["verdict"] == "WITHIN" for r in results)
    return {"verdict": "REPRODUCIBLE" if ok else "NOT REPRODUCIBLE", "comparisons": results}


def self_test() -> int:
    A = {"levels": {"1": {"p": 100.0, "f": 0.1}, "4": {"p": 200.0, "f": None}}}
    B = {"levels": {"1": {"p": 120.0, "f": 0.15}, "4": {"p": 300.0, "f": 0.2}}}
    v = compare([{"path": "levels.*.p", "relative": 0.25}, {"path": "levels.*.f", "absolute": 0.1}], A, B)
    got = {r["path"]: r["verdict"] for r in v["comparisons"]}
    checks = [
        (got["levels.1.p"] == "WITHIN", "20% within 25%"),
        (got["levels.4.p"] == "OUTSIDE", "50% outside 25%"),
        (got["levels.1.f"] == "WITHIN", "0.05 within 0.1"),
        (got["levels.4.f"] == "NOT COMPARABLE", "null is not comparable"),
        (v["verdict"] == "NOT REPRODUCIBLE", "overall verdict"),
    ]
    for ok, m in checks:
        print(("PASS " if ok else "FAIL ") + m)
    return 0 if all(ok for ok, _ in checks) else 1


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--manifest")
    ap.add_argument("--a")
    ap.add_argument("--b")
    ap.add_argument("--out")
    ap.add_argument("--self-test", action="store_true")
    x = ap.parse_args()
    if x.self_test:
        return self_test()
    m = json.loads((S.REPO / x.manifest).read_text(encoding="utf-8"))
    tols = (m.get("reproduction") or {}).get("tolerances") or []
    if not tols:
        raise SystemExit("the manifest has no reproduction.tolerances")
    A, B = S.read_json(Path(x.a)), S.read_json(Path(x.b))
    v = compare(tols, A, B)
    v.update(manifest=x.manifest, a={"path": Path(x.a).parent.name + "/" + Path(x.a).name, "sha256": S.sha256_file(Path(x.a))},
             b={"path": Path(x.b).parent.name + "/" + Path(x.b).name, "sha256": S.sha256_file(Path(x.b))},
             analysis_code=S.analysis_provenance())
    if x.out:
        out_p = Path(x.out).resolve()
        if S.REPO.resolve() in out_p.parents and S.REPO.resolve() not in Path(x.a).resolve().parents:
            raise SystemExit("--out is inside the repository while the inputs are in the data root: during the window write it to the data root")
    if x.out:
        S.write_json(Path(x.out), v)
    else:
        print(json.dumps(v, indent=2, sort_keys=True))
    return 0 if v["verdict"] == "REPRODUCIBLE" else 1


if __name__ == "__main__":
    sys.exit(main())
