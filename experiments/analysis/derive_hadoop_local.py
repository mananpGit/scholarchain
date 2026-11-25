#!/usr/bin/env python3
"""Derive per-job record counts and counters from one raw run of experiments/hadoop-local/run.py.
Owner: experiment-engineer.

Usage:
  python3 -I experiments/analysis/derive_hadoop_local.py --raw experiments/results/raw/<id>/<run> [--out DIR]
  python3 -I experiments/analysis/derive_hadoop_local.py --self-test

Per job and dataset, for run1 and run2 (from the copied _provenance.json sidecars):
inputRecordCount, outputRecordCount, rejectedRecordCount, and whether run1 equals run2. From
counters-run1.tsv / counters-run2.tsv (job, dataset, group, name, value): the scholarchain group
(INPUT, ACCEPTED, REJECTED, ...) per job, the balance INPUT - (ACCEPTED + REJECTED) per job
(reported, not judged: README rules differ per job, e.g. J09 also subtracts DUPLICATE), and every
counter that differs between the runs. Rejected-file line counts come from rejected-lines.json.
Writes (create-only) jobs.csv, counters.csv, summary.json, tables.md.
"""

from __future__ import annotations

import argparse
import csv
import json
import sys
import tempfile
from pathlib import Path
from typing import Any, Dict, List, Optional, Tuple

sys.path.insert(0, str(Path(__file__).resolve().parent))
import stats_common as S  # noqa: E402


def read_counters(p: Path) -> Dict[Tuple[str, str, str, str], int]:
    out: Dict[Tuple[str, str, str, str], int] = {}
    if not p.exists():
        return out
    with open(p, encoding="utf-8") as f:
        for row in csv.reader(f, delimiter="\t"):
            if len(row) == 5:
                try:
                    out[(row[0], row[1], row[2], row[3])] = int(row[4])
                except ValueError:
                    continue
    return out


def read_checksums(p: Path) -> Optional[Dict[str, str]]:
    """<value>  <relative path> per line (LocalBoundedRun's listing; in a published copy the
    value is hmac-sha256:<hex>). None when the file is absent."""
    if not p.exists():
        return None
    out: Dict[str, str] = {}
    with open(p, encoding="utf-8") as f:
        for line in f:
            line = line.rstrip("\n")
            if "  " in line:
                v, rel = line.split("  ", 1)
                out[rel] = v
    return out


def derive(raw: Path, out: Path) -> Dict[str, Any]:
    meta = S.read_json(raw / "run-meta.json") or {}
    outcome = S.read_json(raw / "outcome.json") or {}
    jobs: Dict[Tuple[str, str], Dict[str, Any]] = {}
    for sc in sorted((raw / "sidecars").rglob("_provenance.json")) if (raw / "sidecars").exists() else []:
        rel = sc.parent.relative_to(raw / "sidecars")
        rn = rel.parts[0]
        j = json.loads(sc.read_text(encoding="utf-8"))
        key = (str(j.get("stage")), str(j.get("datasetId")))
        row = jobs.setdefault(key, {"stage": key[0], "dataset": key[1]})
        for f, short in (("inputRecordCount", "input"), ("outputRecordCount", "output"), ("rejectedRecordCount", "rejected")):
            row[f"{short}_{rn}"] = j.get(f)
        row[f"run_id_{rn}"] = j.get("runId")
    for row in jobs.values():
        row["equal_run1_run2"] = all(row.get(f"{k}_run1") == row.get(f"{k}_run2") for k in ("input", "output", "rejected"))
    c1, c2 = read_counters(raw / "counters-run1.tsv"), read_counters(raw / "counters-run2.tsv")
    crows: List[Dict[str, Any]] = []
    per_job: Dict[Tuple[str, str], Dict[str, int]] = {}
    for k in sorted(set(c1) | set(c2)):
        v1, v2 = c1.get(k), c2.get(k)
        crows.append({"job": k[0], "dataset": k[1], "group": k[2], "name": k[3], "run1": v1, "run2": v2, "equal": v1 == v2})
        if k[2] == "scholarchain" and v1 is not None:
            per_job.setdefault((k[0], k[1]), {})[k[3]] = v1
    for (job, ds), d in per_job.items():
        row = jobs.setdefault((job, ds), {"stage": job, "dataset": ds})
        for n in ("INPUT", "ACCEPTED", "REJECTED", "REJECTED_FIELD", "DUPLICATE", "CONFLICT"):
            row[f"counter_{n}"] = d.get(n)
        if d.get("INPUT") is not None and d.get("ACCEPTED") is not None and d.get("REJECTED") is not None:
            row["input_minus_accepted_rejected"] = d["INPUT"] - d["ACCEPTED"] - d["REJECTED"]
    rej = S.read_json(raw / "rejected-lines.json") or []
    # run1 versus run2 checksums. In the published raw run every value is a keyed form
    # (hmac-sha256:<hex>, G1 round 2) and run IDs in the paths are run=hmac-<hex>; the mapping is
    # deterministic, so equal files still compare equal.
    s1, s2 = read_checksums(raw / "checksums-run1.txt"), read_checksums(raw / "checksums-run2.txt")
    checksum_cmp = None if (s1 is None or s2 is None) else {
        "files_run1": len(s1), "files_run2": len(s2),
        "differing": sorted(k for k in set(s1) | set(s2) if s1.get(k) != s2.get(k))[:50],
        "differing_count": sum(1 for k in set(s1) | set(s2) if s1.get(k) != s2.get(k)),
        "value_form": "keyed (hmac-sha256)" if all(v.startswith("hmac-sha256:") for v in list(s1.values()) + list(s2.values())) else "plain or mixed",
    }
    jrows = sorted(jobs.values(), key=lambda r: (r["stage"], r["dataset"]))
    S.make_out_dir(out)
    cols = ["stage", "dataset", "input_run1", "output_run1", "rejected_run1", "input_run2", "output_run2", "rejected_run2", "equal_run1_run2",
            "counter_INPUT", "counter_ACCEPTED", "counter_REJECTED", "counter_REJECTED_FIELD", "counter_DUPLICATE", "counter_CONFLICT",
            "input_minus_accepted_rejected", "run_id_run1"]
    S.write_csv(out / "jobs.csv", jrows, cols)
    S.write_csv(out / "counters.csv", crows, ["job", "dataset", "group", "name", "run1", "run2", "equal"])
    summary = {
        "schema": "scholarchain-derived-hadoop-local.v1",
        "experiment_id": meta.get("experiment_id"),
        "git_head": meta.get("git_head"),
        "raw_dir": S.raw_label(raw),
        "analysis_code": S.analysis_provenance(),
        "inputs": S.inputs_manifest(raw),
        "run_outcome": outcome,
        "jobs": len(jrows),
        "jobs_differing_between_runs": [f"{r['stage']}/{r['dataset']}" for r in jrows if not r.get("equal_run1_run2")],
        "counters_differing_between_runs": [c for c in crows if not c["equal"]],
        "rejected_lines_total": sum(r.get("lines") or 0 for r in rej),
        "rejected_uris_not_found": [r for r in rej if not r.get("found")],
        "checksums_run1_vs_run2": checksum_cmp,
        "note": "Local LocalJobRunner run; no Hadoop job ran on EMR.",
    }
    S.write_json(out / "summary.json", summary)
    S.write_text(out / "tables.md", "Derived from " + S.raw_label(raw) + " by experiments/analysis/derive_hadoop_local.py; " + S.prov_line() + "\n\n" +
                 S.md_table(jrows, ["stage", "dataset", "input_run1", "output_run1", "rejected_run1", "equal_run1_run2", "input_minus_accepted_rejected"]))
    S.finalize_derived(out, "experiments/analysis/derive_hadoop_local.py", raw)
    return summary


def self_test() -> int:
    """Checks on a SYNTHETIC fixture (temporary directory, deleted)."""
    with tempfile.TemporaryDirectory() as td:
        raw = Path(td) / "raw"
        for rn, out_n in (("run1", 8), ("run2", 8)):
            d = raw / "sidecars" / rn / "J01-DblpExtract" / "x"
            d.mkdir(parents=True)
            (d / "_provenance.json").write_text(json.dumps({"stage": "J01-DblpExtract", "datasetId": "dblp", "inputRecordCount": 10, "outputRecordCount": out_n, "rejectedRecordCount": 2, "runId": "run:1"}))
            d2 = raw / "sidecars" / rn / "J09" / "y"
            d2.mkdir(parents=True)
            (d2 / "_provenance.json").write_text(json.dumps({"stage": "J09", "datasetId": "all", "inputRecordCount": 5, "outputRecordCount": 5 if rn == "run1" else 4, "rejectedRecordCount": 0}))
        (raw / "counters-run1.tsv").write_text("J01-DblpExtract\tdblp\tscholarchain\tINPUT\t10\nJ01-DblpExtract\tdblp\tscholarchain\tACCEPTED\t8\nJ01-DblpExtract\tdblp\tscholarchain\tREJECTED\t2\n")
        (raw / "counters-run2.tsv").write_text("J01-DblpExtract\tdblp\tscholarchain\tINPUT\t10\nJ01-DblpExtract\tdblp\tscholarchain\tACCEPTED\t8\nJ01-DblpExtract\tdblp\tscholarchain\tREJECTED\t3\n")
        (raw / "rejected-lines.json").write_text(json.dumps([{"lines": 2, "found": True}, {"lines": 0, "found": False}]))
        (raw / "outcome.json").write_text(json.dumps({"outcome": "passed"}))
        h = "hmac-sha256:" + "a" * 64
        (raw / "checksums-run1.txt").write_text(f"{h}  J01/run=hmac-{'1' * 32}/part-r-00000\n{h}  J09/x\n")
        (raw / "checksums-run2.txt").write_text(f"{h}  J01/run=hmac-{'1' * 32}/part-r-00000\nhmac-sha256:{'b' * 64}  J09/x\n")
        s = derive(raw, Path(td) / "derived")
        checks = [
            (s["jobs"] == 2, "two jobs"),
            (s["jobs_differing_between_runs"] == ["J09/all"], "J09 output differs between runs and is reported"),
            (len(s["counters_differing_between_runs"]) == 1, "one differing counter reported"),
            (s["rejected_lines_total"] == 2 and len(s["rejected_uris_not_found"]) == 1, "rejected lines and missing files"),
            (s["checksums_run1_vs_run2"]["differing"] == ["J09/x"] and s["checksums_run1_vs_run2"]["value_form"] == "keyed (hmac-sha256)",
             "run1 vs run2 checksums compared on keyed (rewritten) values: the equal file matches, the different one is reported"),
        ]
        rows = list(csv.DictReader(open(Path(td) / "derived" / "jobs.csv", encoding="utf-8")))
        j01 = next(r for r in rows if r["stage"] == "J01-DblpExtract")
        checks.append((j01["input_minus_accepted_rejected"] == "0", "INPUT - ACCEPTED - REJECTED balance for J01 run1"))
        for ok, m in checks:
            print(("PASS " if ok else "FAIL ") + m)
        return 0 if all(ok for ok, _ in checks) else 1


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--raw")
    ap.add_argument("--out")
    ap.add_argument("--self-test", action="store_true")
    a = ap.parse_args()
    if a.self_test:
        return self_test()
    if not a.raw:
        ap.error("--raw is required")
    raw = (S.REPO / a.raw) if not Path(a.raw).is_absolute() else Path(a.raw)
    out = Path(a.out) if a.out else S.default_out(raw)  # data root before publish, repository after
    derive(raw, out)
    print(f"derived: {out}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
