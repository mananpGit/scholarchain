#!/usr/bin/env python3
"""Derive tables for experiment D (query load) from one raw run. Owner: experiment-engineer.

Usage:
  python3 -I experiments/analysis/derive_query_load.py --raw experiments/results/raw/<id>/<run> \
      [--out experiments/results/derived/<id>/<run>] [--seed N]
  python3 -I experiments/analysis/derive_query_load.py --self-test

Reads only the raw files; writes (create-only) levels.csv, stages.csv, summary.json and
tables.md, plus latency.png when matplotlib is importable. Every input file is listed in
summary.json with its sha256. Failed, aborted and not-run levels are reported, never dropped.

Definitions (per concurrency level):
  attempts            POST /v1/query sends, including throttled ones
  throttled           attempts answered 429 by API Gateway (the service never returns 429)
  admitted            logical requests whose POST was not a 429 (paid upper bound)
  answered            admitted requests that ended in 200 with a result
  error_rate          (admitted - answered) / admitted
  latency_from_admit  admitted POST send -> final response (includes job queue wait and polls)
  latency_from_first  first POST send (before any 429 retry) -> final response
  queue_wait / run    job startedAt - createdAt / finishedAt - startedAt (service clock)
  admitted_rps        admitted / (last admitted send - level start)
"""

from __future__ import annotations

import argparse
import json
import sys
import tempfile
from pathlib import Path
from typing import Any, Dict, List

sys.path.insert(0, str(Path(__file__).resolve().parent))
import stats_common as S  # noqa: E402

STAGES = ["plan", "resolve", "retrieve", "bundle", "synthesize", "verify"]


def derive(raw: Path, out: Path, seed: int) -> Dict[str, Any]:
    meta = S.read_json(raw / "run-meta.json") or {}
    outcome = S.read_json(raw / "outcome.json") or {}
    pre = S.read_json(raw / "preflight.json") or {}
    reqs = S.read_jsonl(raw / "requests.jsonl")
    atts = S.read_jsonl(raw / "attempts.jsonl")
    ecs = S.read_jsonl(raw / "ecs.jsonl")
    cw = S.read_json(raw / "cloudwatch.json")
    if seed is None:
        seed = int(meta.get("seed", 0))

    levels_cfg = (meta.get("parameters") or {}).get("concurrency_levels") or []
    lv_out = {str(x["level"]): x for x in outcome.get("levels", [])}
    rows: List[Dict[str, Any]] = []
    stage_rows: List[Dict[str, Any]] = []
    summary_levels: Dict[str, Any] = {}
    for c in levels_cfg:
        key = str(c)
        info = lv_out.get(key)
        row: Dict[str, Any] = {"concurrency": c}
        if info is None:
            row["status"] = "not_run"
            rows.append(row)
            summary_levels[key] = {"status": "not_run"}
            continue
        row["status"] = "aborted" if info.get("aborted") else "ran"
        qa = [a for a in atts if a.get("level") == c and a.get("kind") == "query"]
        poll = [a for a in atts if a.get("level") == c and a.get("kind") != "query"]
        lr = [r for r in reqs if r.get("level") == c]
        adm = [r for r in lr if "t_admit_send_rel_s" in r]
        ans = [r for r in adm if r.get("final") == "answered"]
        aband = [r for r in lr if r.get("final") == "abandoned_throttled"]
        n429 = sum(1 for a in qa if a.get("status") == 429)
        start = float(info.get("start_rel_s", 0.0))
        last_admit = max((r["t_admit_send_rel_s"] for r in adm), default=None)
        last_final = max((r.get("t_final_rel_s", 0.0) for r in adm), default=None)
        errors: Dict[str, int] = {}
        for r in adm:
            if r.get("final") != "answered":
                k = f"{r.get('final_status')}:{r.get('final_code') or r.get('final')}"
                errors[k] = errors.get(k, 0) + 1
        lat_a = S.describe([r.get("e2e_ms_from_admit") for r in ans], seed)
        lat_f = S.describe([r.get("e2e_ms_from_first") for r in ans], seed + 1)
        srv = S.describe([r.get("server_latency_ms") for r in ans], seed + 2)
        qw, rt = [], []
        for r in ans:
            jt = r.get("job_times") or {}
            c0, s0, f0 = S.parse_ts(jt.get("createdAt")), S.parse_ts(jt.get("startedAt")), S.parse_ts(jt.get("finishedAt"))
            if c0 and s0:
                qw.append((s0 - c0).total_seconds() * 1000.0)
            if s0 and f0:
                rt.append((f0 - s0).total_seconds() * 1000.0)
        qwd, rtd = S.describe(qw, seed + 3), S.describe(rt, seed + 4)
        stage_vals: Dict[str, List[float]] = {}
        for r in ans:
            for st in r.get("stages") or []:
                stage_vals.setdefault(st.get("stage"), []).append(st.get("latencyMillis"))
        stage_summary = {}
        for i, st in enumerate(sorted(stage_vals, key=lambda s: (STAGES.index(s) if s in STAGES else 99, s))):
            d = S.describe(stage_vals[st], seed + 10 + i)
            stage_summary[st] = d
            stage_rows.append({"concurrency": c, "stage": st, "n": d.get("n"), "p50_ms": d.get("p50"), "p95_ms": d.get("p95"), "max_ms": d.get("max")})
        t0, t1 = S.parse_ts(info.get("start_utc")), S.parse_ts(info.get("end_utc"))
        ecs_in = [e for e in ecs if S.in_window(S.parse_ts(e.get("t_utc")), t0, t1)]

        def cw_max(label: str, stat: str) -> Any:
            vals = [p.get(stat) for p in S.cw_points(cw, label) if p.get(stat) is not None and S.in_window(S.parse_ts(p.get("Timestamp")), t0.replace(second=0, microsecond=0) if t0 else None, t1)]
            return max(vals) if vals else None

        def cw_sum(labels: List[str]) -> Any:
            tot, seen = 0.0, False
            for lb in labels:
                for p in S.cw_points(cw, lb):
                    if p.get("Sum") is not None and S.in_window(S.parse_ts(p.get("Timestamp")), t0.replace(second=0, microsecond=0) if t0 else None, t1):
                        tot += p["Sum"]
                        seen = True
            return tot if seen else None

        row.update(
            attempts=len(qa),
            throttled=n429,
            throttled_fraction=round(n429 / len(qa), 4) if qa else None,
            abandoned_throttled=len(aband),
            admitted=len(adm),
            answered=len(ans),
            error_rate=round((len(adm) - len(ans)) / len(adm), 4) if adm else None,
            abstained=sum(1 for r in ans if r.get("abstained")),
            admitted_rps=round(len(adm) / (last_admit - start), 4) if adm and last_admit and last_admit > start else None,
            answered_rps=round(len(ans) / (last_final - start), 4) if ans and last_final and last_final > start else None,
            p50_ms=lat_a.get("p50"),
            p95_ms=lat_a.get("p95"),
            p99_ms=lat_a.get("p99"),
            p99_estimable=lat_a.get("p99_estimable"),
            p50_from_first_ms=lat_f.get("p50"),
            p95_from_first_ms=lat_f.get("p95"),
            queue_wait_p50_ms=qwd.get("p50"),
            run_p50_ms=rtd.get("p50"),
            get_429=sum(1 for a in poll if a.get("status") == 429),
            ecs_desired_max=max((e.get("desired") or 0 for e in ecs_in), default=None),
            ecs_running_max=max((e.get("running") or 0 for e in ecs_in), default=None),
            ecs_cpu_max=cw_max("ecs.CPUUtilization", "Maximum"),
            ecs_mem_max=cw_max("ecs.MemoryUtilization", "Maximum"),
            dynamodb_throttle_events=cw_sum(list(S.cw_labels(cw, "dynamodb.", "ThrottleEvents"))),
            neptune_cpu_max=cw_max("neptune.CPUUtilization", "Maximum"),
            neptune_queue_max=cw_max("neptune.MainRequestQueuePendingRequests", "Maximum"),
            errors=json.dumps(errors, sort_keys=True),
        )
        rows.append(row)
        summary_levels[key] = {
            "status": row["status"],
            "aborted": info.get("aborted"),
            "counts": {k: row[k] for k in ("attempts", "throttled", "abandoned_throttled", "admitted", "answered", "abstained", "get_429")},
            "throttled_fraction": row["throttled_fraction"],
            "error_rate": row["error_rate"],
            "errors": errors,
            "admitted_rps": row["admitted_rps"],
            "answered_rps": row["answered_rps"],
            "latency_from_admit_ms": lat_a,
            "latency_from_first_ms": lat_f,
            "server_latency_ms": srv,
            "queue_wait_ms": qwd,
            "run_ms": rtd,
            "stages_ms": stage_summary,
            "ecs": {"desired_max": row["ecs_desired_max"], "running_max": row["ecs_running_max"], "cpu_max": row["ecs_cpu_max"], "mem_max": row["ecs_mem_max"]},
            "dynamodb_throttle_events": row["dynamodb_throttle_events"],
            "neptune": {"cpu_max": row["neptune_cpu_max"], "queue_max": row["neptune_queue_max"]},
            "paid_upper_bound": info.get("paid_upper_bound"),
        }

    cols = [
        "concurrency", "status", "attempts", "throttled", "throttled_fraction", "abandoned_throttled", "admitted", "answered",
        "error_rate", "abstained", "admitted_rps", "answered_rps", "p50_ms", "p95_ms", "p99_ms", "p99_estimable",
        "p50_from_first_ms", "p95_from_first_ms", "queue_wait_p50_ms", "run_p50_ms", "get_429", "ecs_desired_max",
        "ecs_running_max", "ecs_cpu_max", "ecs_mem_max", "dynamodb_throttle_events", "neptune_cpu_max", "neptune_queue_max", "errors",
    ]
    S.make_out_dir(out)
    S.write_csv(out / "levels.csv", rows, cols)
    S.write_csv(out / "stages.csv", stage_rows, ["concurrency", "stage", "n", "p50_ms", "p95_ms", "max_ms"])
    summary = {
        "schema": "scholarchain-derived-query-load.v1",
        "experiment_id": meta.get("experiment_id"),
        "git_commit_under_test": meta.get("git_commit_under_test"),
        "dataset_manifest_version": meta.get("dataset_manifest_version"),
        "raw_dir": S.raw_label(raw),
        "analysis_code": S.analysis_provenance(),
        "inputs": S.inputs_manifest(raw),
        "derivation": {"script": "experiments/analysis/derive_query_load.py", "bootstrap_seed": seed, "percentile": "nearest-rank"},
        "run_outcome": {k: outcome.get(k) for k in ("outcome", "reason", "paid_upper_bound", "levels_not_run")},
        "preflight_passed": pre.get("passed"),
        "ecs_autoscaling_deployed": (pre.get("context") or {}).get("ecs_autoscaling_deployed"),
        "levels": summary_levels,
    }
    S.write_json(out / "summary.json", summary)
    md = "Derived from " + S.raw_label(raw) + " by experiments/analysis/derive_query_load.py; " + S.prov_line() + "\n\n"
    md += S.md_table(rows, ["concurrency", "status", "attempts", "throttled_fraction", "admitted", "answered", "error_rate", "admitted_rps", "p50_ms", "p95_ms", "p99_ms", "p99_estimable", "ecs_running_max", "ecs_cpu_max", "dynamodb_throttle_events"])
    md += "\nPer-stage latency (answered requests)\n\n" + S.md_table(stage_rows, ["concurrency", "stage", "n", "p50_ms", "p95_ms", "max_ms"])
    S.write_text(out / "tables.md", md)
    try:
        import matplotlib  # type: ignore

        matplotlib.use("Agg")
        import matplotlib.pyplot as plt  # type: ignore

        ran = [r for r in rows if r.get("p50_ms") is not None]
        fig, ax = plt.subplots(figsize=(6, 4))
        ax.plot([r["concurrency"] for r in ran], [r["p50_ms"] for r in ran], marker="o", label="p50")
        ax.plot([r["concurrency"] for r in ran], [r["p95_ms"] for r in ran], marker="s", label="p95")
        ax.set_xscale("log", base=2)
        ax.set_xlabel("virtual users (closed loop)")
        ax.set_ylabel("latency from admission (ms)")
        ax.legend()
        fig.tight_layout()
        fig.savefig(out / "latency.png")
    except ImportError:
        S.write_text(out / "latency.png.skipped", "matplotlib is not installed; no plot was drawn.\n")
    S.finalize_derived(out, "experiments/analysis/derive_query_load.py", raw)
    return summary


def self_test() -> int:
    """Checks the arithmetic on a SYNTHETIC fixture built in a temporary directory. The fixture
    is test input only; it is not a result and is deleted afterwards."""
    with tempfile.TemporaryDirectory() as td:
        raw = Path(td) / "raw"
        raw.mkdir()
        (raw / "run-meta.json").write_text(json.dumps({"experiment_id": "synthetic", "seed": 1, "parameters": {"concurrency_levels": [1, 2, 4, 8]}}))
        (raw / "outcome.json").write_text(json.dumps({"outcome": "aborted", "levels": [
            {"level": 1, "start_rel_s": 0.0, "end_rel_s": 100.0, "start_utc": "2000-01-01T00:00:00.000Z", "end_utc": "2000-01-01T00:01:40.000Z", "paid_upper_bound": 10},
            {"level": 2, "start_rel_s": 200.0, "end_rel_s": 260.0, "start_utc": "2000-01-01T00:03:20.000Z", "end_utc": "2000-01-01T00:04:20.000Z", "paid_upper_bound": 5, "aborted": "synthetic abort"}],
            "levels_not_run": [4, 8]}))
        reqs, atts = [], []
        for i in range(10):
            reqs.append({"level": 1, "req": f"a{i}", "t_admit_send_rel_s": float(i * 10), "t_final_rel_s": float(i * 10 + 5), "final": "answered",
                         "e2e_ms_from_admit": 1000.0 * (i + 1), "e2e_ms_from_first": 1000.0 * (i + 1), "stages": [{"stage": "plan", "latencyMillis": 100 * (i + 1)}],
                         "job_times": {"createdAt": "2000-01-01T00:00:00.000Z", "startedAt": "2000-01-01T00:00:01.000Z", "finishedAt": "2000-01-01T00:00:03.000Z"}})
            atts.append({"level": 1, "kind": "query", "status": 202})
        for i in range(4):
            atts.append({"level": 1, "kind": "query", "status": 429})
        for i in range(5):
            reqs.append({"level": 2, "req": f"b{i}", "t_admit_send_rel_s": 201.0 + i, "t_final_rel_s": 210.0, "final": "error", "final_status": 503, "final_code": "JOB_QUEUE_FULL"})
            atts.append({"level": 2, "kind": "query", "status": 503})
        (raw / "requests.jsonl").write_text("".join(json.dumps(r) + "\n" for r in reqs))
        (raw / "attempts.jsonl").write_text("".join(json.dumps(a) + "\n" for a in atts))
        out = Path(td) / "derived"
        s = derive(raw, out, 1)
        l1, l2 = s["levels"]["1"], s["levels"]["2"]
        checks = [
            (l1["latency_from_admit_ms"]["p50"] == 5000.0, "p50 nearest rank of 1..10 s is 5 s"),
            (l1["latency_from_admit_ms"]["p95"] == 10000.0, "p95 nearest rank of 1..10 s is 10 s"),
            (l1["latency_from_admit_ms"]["p99_estimable"] is False, "p99 flagged not estimable for n=10"),
            (abs(l1["throttled_fraction"] - 4 / 14) < 1e-3, "429 fraction 4/14"),
            (l1["error_rate"] == 0.0, "no errors at level 1"),
            (l1["queue_wait_ms"]["p50"] == 1000.0, "queue wait 1 s"),
            (l1["admitted_rps"] == round(10 / 90.0, 4), "admitted rps = 10 / (90 - 0)"),
            (l2["error_rate"] == 1.0 and l2["status"] == "aborted", "level 2 aborted with all errors"),
            (s["levels"]["4"]["status"] == "not_run" and s["levels"]["8"]["status"] == "not_run", "not-run levels reported"),
            (l1["stages_ms"]["plan"]["p50"] == 500, "stage p50"),
        ]
        bad = [m for ok, m in checks if not ok]
        for ok, m in checks:
            print(("PASS " if ok else "FAIL ") + m)
        return 1 if bad else 0


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--raw")
    ap.add_argument("--out")
    ap.add_argument("--seed", type=int)
    ap.add_argument("--self-test", action="store_true")
    a = ap.parse_args()
    if a.self_test:
        return self_test()
    if not a.raw:
        ap.error("--raw is required")
    raw = (S.REPO / a.raw) if not Path(a.raw).is_absolute() else Path(a.raw)
    out = Path(a.out) if a.out else S.default_out(raw)  # data root before publish, repository after
    derive(raw, out, a.seed)
    print(f"derived: {out}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
