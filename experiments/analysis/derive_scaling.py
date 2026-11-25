#!/usr/bin/env python3
"""Derive the D2 scaling timeline from one raw run. Owner: experiment-engineer.

Usage:
  python3 -I experiments/analysis/derive_scaling.py --raw experiments/results/raw/<id>/<run> [--out DIR]
  python3 -I experiments/analysis/derive_scaling.py --self-test

Definitions (all times UTC; resolution = ecs_poll_seconds for task counts, 60 s for CPU):
  t_cross              start of the first 1-minute ECS CPUUtilization Average datapoint at or above
                       the CPU target after load start (the datapoint covers [t, t+60 s))
  t_desired_2          first ECS poll with desiredCount >= 2
  t_running_2          first ECS poll with runningCount >= 2
  scale_out_decision_s t_desired_2 - t_cross
  scale_out_delay_s    t_running_2 - t_cross      (target crossed -> new task running)
  t_cpu_below          start of the first CPU datapoint below the target after load end
  t_desired_1          first poll after t_desired_2 with desiredCount == 1
  t_running_1          first poll after t_desired_1 with runningCount == 1
  scale_in_after_load_s     t_desired_1 - load end      (and t_running_1 - load end)
A missing event (no crossing, no scale-out) is reported as null with the reason, never dropped.
Writes (create-only) timeline.csv, routes.csv, summary.json, tables.md, timeline.png (or .skipped).
"""

from __future__ import annotations

import argparse
import json
import sys
import tempfile
from pathlib import Path
from typing import Any, Dict, List, Optional

sys.path.insert(0, str(Path(__file__).resolve().parent))
import stats_common as S  # noqa: E402


def _s(a, b) -> Optional[float]:
    return round((b - a).total_seconds(), 1) if a and b else None


def derive(raw: Path, out: Path) -> Dict[str, Any]:
    meta = S.read_json(raw / "run-meta.json") or {}
    outcome = S.read_json(raw / "outcome.json") or {}
    phases = S.read_json(raw / "phases.json") or {}
    ecs = S.read_jsonl(raw / "ecs.jsonl")
    reqs = S.read_jsonl(raw / "requests.jsonl")
    cw = S.read_json(raw / "cloudwatch.json")
    acts = S.read_json(raw / "scaling-activities.json") or {}
    target = phases.get("cpu_target_percent")
    if target is None:
        target = ((meta.get("parameters") or {}).get("expect_autoscaling") or {}).get("cpu_target_percent")
    load_start = S.parse_ts((phases.get("load") or {}).get("start_utc"))
    load_end = S.parse_ts((phases.get("load") or {}).get("end_utc"))
    base_start = S.parse_ts((phases.get("baseline") or {}).get("start_utc"))

    timeline = [
        {"t_utc": e.get("t_utc"), "desired": e.get("desired"), "running": e.get("running"), "pending": e.get("pending"), "error": e.get("error")}
        for e in ecs
    ]
    cpu = [(S.parse_ts(p["Timestamp"]), p.get("Average"), p.get("Maximum")) for p in S.cw_points(cw, "ecs.CPUUtilization")]
    cpu = sorted([c for c in cpu if c[0] is not None], key=lambda c: c[0])
    notes: List[str] = []

    t_cross = next((t for t, avg, _ in cpu if load_start and t >= load_start.replace(second=0, microsecond=0) and avg is not None and target is not None and avg >= target), None)
    if t_cross is None:
        notes.append("CPU Average never reached the target during or after load")
    polls = [(S.parse_ts(e.get("t_utc")), e) for e in ecs]
    polls = [(t, e) for t, e in polls if t is not None]
    t_desired_2 = next((t for t, e in polls if (e.get("desired") or 0) >= 2), None)
    t_running_2 = next((t for t, e in polls if (e.get("running") or 0) >= 2), None)
    if t_desired_2 is None:
        notes.append("no scale-out observed (desiredCount never reached 2)")
    scaled_in_baseline = bool(t_desired_2 and load_start and t_desired_2 < load_start)
    if scaled_in_baseline:
        notes.append("scale-out happened during the no-load baseline: idle CPU was at or above the target")
    t_desired_1 = next((t for t, e in polls if t_desired_2 and t > t_desired_2 and e.get("desired") == 1), None)
    t_running_1 = next((t for t, e in polls if t_desired_1 and t >= t_desired_1 and e.get("running") == 1), None)
    t_cpu_below = next((t for t, avg, _ in cpu if load_end and t >= load_end.replace(second=0, microsecond=0) and avg is not None and target is not None and avg < target), None)

    base_cpu = [avg for t, avg, _ in cpu if base_start and load_start and base_start <= t < load_start and avg is not None]
    load_cpu = [avg for t, avg, _ in cpu if load_start and load_end and load_start.replace(second=0, microsecond=0) <= t <= load_end and avg is not None]
    events = {
        "cpu_target_percent": target,
        "load_start_utc": (phases.get("load") or {}).get("start_utc"),
        "load_end_utc": (phases.get("load") or {}).get("end_utc"),
        "t_cross": t_cross.isoformat() if t_cross else None,
        "t_desired_2": t_desired_2.isoformat() if t_desired_2 else None,
        "t_running_2": t_running_2.isoformat() if t_running_2 else None,
        "t_cpu_below": t_cpu_below.isoformat() if t_cpu_below else None,
        "t_desired_1": t_desired_1.isoformat() if t_desired_1 else None,
        "t_running_1": t_running_1.isoformat() if t_running_1 else None,
        "scale_out_decision_s": _s(t_cross, t_desired_2),
        "scale_out_delay_s": _s(t_cross, t_running_2),
        "scale_in_desired_after_load_s": _s(load_end, t_desired_1),
        "scale_in_running_after_load_s": _s(load_end, t_running_1),
        "scale_in_after_cpu_below_s": _s(t_cpu_below, t_desired_1),
        "scaled_out_during_baseline": scaled_in_baseline,
        "max_desired": max((e.get("desired") or 0 for e in ecs), default=None),
        "max_running": max((e.get("running") or 0 for e in ecs), default=None),
        "baseline_cpu_avg": S.describe(base_cpu, 1, boot=0) if base_cpu else {"n": 0},
        "load_cpu_avg": S.describe(load_cpu, 2, boot=0) if load_cpu else {"n": 0},
        "notes": notes,
    }
    routes: List[Dict[str, Any]] = []
    for rname in sorted({r.get("route") for r in reqs}):
        rr = [r for r in reqs if r.get("route") == rname]
        ok = [r["ms"] for r in rr if r.get("status") == 200]
        d = S.describe(ok, 3, boot=0)
        hist: Dict[str, int] = {}
        for r in rr:
            k = str(r.get("status")) if r.get("status") is not None else "transport"
            hist[k] = hist.get(k, 0) + 1
        span = (max(r["t_send_rel_s"] for r in rr) - min(r["t_send_rel_s"] for r in rr)) if len(rr) > 1 else None
        routes.append({
            "route": rname, "sent": len(rr), "ok_200": len(ok), "throttled_429": hist.get("429", 0),
            "ok_rps": round(len(ok) / span, 3) if span else None, "p50_ms": d.get("p50"), "p95_ms": d.get("p95"),
            "p99_ms": d.get("p99"), "statuses": json.dumps(hist, sort_keys=True),
        })
    S.make_out_dir(out)
    S.write_csv(out / "timeline.csv", timeline, ["t_utc", "desired", "running", "pending", "error"])
    S.write_csv(out / "routes.csv", routes, ["route", "sent", "ok_200", "throttled_429", "ok_rps", "p50_ms", "p95_ms", "p99_ms", "statuses"])
    summary = {
        "schema": "scholarchain-derived-scaling.v1",
        "experiment_id": meta.get("experiment_id"),
        "git_commit_under_test": meta.get("git_commit_under_test"),
        "raw_dir": S.raw_label(raw),
        "analysis_code": S.analysis_provenance(),
        "inputs": S.inputs_manifest(raw),
        "run_outcome": outcome,
        "events": events,
        "routes": routes,
        "scaling_activities": acts.get("activities"),
    }
    S.write_json(out / "summary.json", summary)
    ev_rows = [{"event": k, "value": v} for k, v in events.items() if not isinstance(v, (dict, list))]
    S.write_text(out / "tables.md", "Derived from " + S.raw_label(raw) + " by experiments/analysis/derive_scaling.py; " + S.prov_line() + "\n\n" + S.md_table(ev_rows, ["event", "value"]) + "\n" + S.md_table(routes, ["route", "sent", "ok_200", "throttled_429", "ok_rps", "p50_ms", "p95_ms", "statuses"]))
    try:
        import matplotlib  # type: ignore

        matplotlib.use("Agg")
        import matplotlib.pyplot as plt  # type: ignore

        fig, ax1 = plt.subplots(figsize=(8, 4))
        ax1.step([t for t, _ in polls], [e.get("desired") for _, e in polls], where="post", label="desired")
        ax1.step([t for t, _ in polls], [e.get("running") for _, e in polls], where="post", label="running")
        ax1.set_ylabel("tasks")
        ax2 = ax1.twinx()
        ax2.plot([t for t, _, _ in cpu], [a for _, a, _ in cpu], color="grey", label="CPU avg %")
        if target is not None:
            ax2.axhline(target, linestyle="--", color="red")
        ax2.set_ylabel("CPU %")
        ax1.legend(loc="upper left")
        fig.tight_layout()
        fig.savefig(out / "timeline.png")
    except ImportError:
        S.write_text(out / "timeline.png.skipped", "matplotlib is not installed; no plot was drawn.\n")
    S.finalize_derived(out, "experiments/analysis/derive_scaling.py", raw)
    return summary


def self_test() -> int:
    """Arithmetic check on a SYNTHETIC fixture in a temporary directory (deleted afterwards)."""
    with tempfile.TemporaryDirectory() as td:
        raw = Path(td) / "raw"
        raw.mkdir()
        (raw / "run-meta.json").write_text(json.dumps({"experiment_id": "synthetic"}))
        (raw / "outcome.json").write_text(json.dumps({"outcome": "completed"}))
        (raw / "phases.json").write_text(json.dumps({"cpu_target_percent": 20,
            "baseline": {"start_utc": "2000-01-01T00:00:00Z"},
            "load": {"start_utc": "2000-01-01T00:10:00Z", "end_utc": "2000-01-01T00:30:00Z"}}))
        ecs = []
        for i in range(0, 60 * 60, 30):  # one poll every 30 s for an hour
            t = 0 + i
            desired = 2 if 15 * 60 <= t < 50 * 60 else 1
            running = 2 if 16 * 60 <= t < 51 * 60 else 1
            ecs.append({"t_utc": "2000-01-01T%02d:%02d:%02dZ" % (t // 3600, (t // 60) % 60, t % 60), "desired": desired, "running": running})
        (raw / "ecs.jsonl").write_text("".join(json.dumps(e) + "\n" for e in ecs))
        cpu = [{"Timestamp": "2000-01-01T00:%02d:00+00:00" % mnt, "Average": (25.0 if 12 <= mnt < 31 else 5.0), "Maximum": 30.0} for mnt in range(0, 60)]
        (raw / "cloudwatch.json").write_text(json.dumps({"metrics": [{"label": "ecs.CPUUtilization", "datapoints": cpu}]}))
        (raw / "requests.jsonl").write_text("".join(json.dumps({"route": "healthz", "t_send_rel_s": float(i), "ms": 10.0 + i % 3, "status": 200 if i % 5 else 429}) + "\n" for i in range(100)))
        s = derive(raw, Path(td) / "derived")
        e = s["events"]
        checks = [
            (e["scale_out_decision_s"] == 180.0, "decision: CPU crossed 00:12, desired 2 at 00:15 -> 180 s"),
            (e["scale_out_delay_s"] == 240.0, "running 2 at 00:16 -> 240 s"),
            (e["scale_in_desired_after_load_s"] == 1200.0, "load end 00:30, desired 1 at 00:50 -> 1200 s"),
            (e["scale_in_running_after_load_s"] == 1260.0, "running 1 at 00:51 -> 1260 s"),
            (e["scale_in_after_cpu_below_s"] == 1140.0, "CPU below target 00:31 -> desired 1 at 00:50 = 1140 s"),
            (e["scaled_out_during_baseline"] is False, "no baseline scale-out"),
            (s["routes"][0]["throttled_429"] == 20, "429 count per route"),
        ]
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
