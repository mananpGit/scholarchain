#!/usr/bin/env python3
"""Derive tables for experiment F (API task loss and recovery) from one raw run.
Owner: experiment-engineer.

Usage:
  python3 -I experiments/analysis/derive_task_recovery.py --raw experiments/results/raw/<id>/<run> [--out DIR]
  python3 -I experiments/analysis/derive_task_recovery.py --self-test

Per repetition:
  outage_by_probes_s   first non-200 /healthz probe after READY FOR INJECTION -> first 200 after it
                       (resolution: the probe interval plus one request time)
  stop_to_healthy_s    the victim task's ECS stoppedAt -> first 200 /healthz probe after it
  stop_to_replacement_started_s  victim stoppedAt -> the replacement task's ECS startedAt
  probe_statuses       histogram of probe results during the outage ("transport" = no response)
  idempotency_before / idempotency_after   was the replayed key recognised (same jobId)?
  job_lookup_after / explain_after         HTTP status of the pre-failure job and query
Writes (create-only) reps.csv, summary.json, tables.md. Failed repetitions are reported.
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


def _secs(a, b) -> Optional[float]:
    return round((b - a).total_seconds(), 3) if a and b else None


def derive(raw: Path, out: Path) -> Dict[str, Any]:
    meta = S.read_json(raw / "run-meta.json") or {}
    outcome = S.read_json(raw / "outcome.json") or {}
    probes = S.read_jsonl(raw / "probes.jsonl")
    steps = S.read_jsonl(raw / "steps.jsonl")
    ecs = S.read_jsonl(raw / "ecs.jsonl")
    rows: List[Dict[str, Any]] = []
    for rr in outcome.get("repetitions", []):
        rep = rr["rep"]
        st = [s for s in steps if s.get("rep") == rep]
        sd = {s["step"]: s for s in st}
        row: Dict[str, Any] = {"rep": rep, "result": rr.get("result")}
        victim = (sd.get("precondition") or {}).get("victim_task")
        ready_t = (sd.get("ready_for_injection") or {}).get("t_rel_s")
        hp = sorted([p for p in probes if p.get("rep") == rep and p.get("path") == "/healthz"], key=lambda p: p["t_send_rel_s"])
        after = [p for p in hp if ready_t is not None and p["t_send_rel_s"] >= ready_t]
        first_bad = next((p for p in after if p.get("status") != 200), None)
        first_good = next((p for p in after if first_bad and p["t_send_rel_s"] > first_bad["t_send_rel_s"] and p.get("status") == 200), None)
        if first_bad and first_good:
            row["outage_by_probes_s"] = round(first_good["t_send_rel_s"] - first_bad["t_send_rel_s"], 3)
        hist: Dict[str, int] = {}
        if first_bad:
            end_t = first_good["t_send_rel_s"] if first_good else float("inf")
            for p in after:
                if first_bad["t_send_rel_s"] <= p["t_send_rel_s"] < end_t:
                    k = str(p.get("status")) if p.get("status") is not None else "transport"
                    hist[k] = hist.get(k, 0) + 1
        row["probe_statuses"] = json.dumps(hist, sort_keys=True)
        # ECS timestamps for the victim and its replacement, from the observer.
        stopped_at = None
        repl_started = None
        repl_task = None
        for e in ecs:
            for t in e.get("tasks") or []:
                if t.get("task") == victim and t.get("stoppedAt"):
                    stopped_at = S.parse_ts(t["stoppedAt"])
        rec = sd.get("recovered") or {}
        new = rec.get("new_tasks") or []
        if new:
            repl_task = new[0]
            for e in ecs:
                for t in e.get("tasks") or []:
                    if t.get("task") == repl_task and t.get("startedAt"):
                        repl_started = S.parse_ts(t["startedAt"])
        if stopped_at:
            fg = next((p for p in after if p.get("status") == 200 and (S.parse_ts(p["t_send_utc"]) or stopped_at) > stopped_at), None)
            row["stop_to_healthy_s"] = _secs(stopped_at, S.parse_ts(fg["t_send_utc"])) if fg else None
        row["stop_to_replacement_started_s"] = _secs(stopped_at, repl_started)
        row["replacement_task_seen"] = bool(repl_task)
        row["idempotency_before"] = (sd.get("idempotency_before") or {}).get("recognised")
        row["idempotency_after"] = (sd.get("idempotency_after") or {}).get("recognised")
        row["job_lookup_after"] = (sd.get("job_lookup_after_recovery") or {}).get("status")
        row["explain_after"] = (sd.get("explain_after_recovery") or {}).get("status")
        rows.append(row)

    def agg(key: str) -> Dict[str, Any]:
        return S.describe([r.get(key) for r in rows if r.get(key) is not None], 7, boot=1000)

    S.make_out_dir(out)
    cols = ["rep", "result", "outage_by_probes_s", "stop_to_healthy_s", "stop_to_replacement_started_s", "replacement_task_seen",
            "probe_statuses", "idempotency_before", "idempotency_after", "job_lookup_after", "explain_after"]
    S.write_csv(out / "reps.csv", rows, cols)
    summary = {
        "schema": "scholarchain-derived-task-recovery.v1",
        "experiment_id": meta.get("experiment_id"),
        "git_commit_under_test": meta.get("git_commit_under_test"),
        "raw_dir": S.raw_label(raw),
        "analysis_code": S.analysis_provenance(),
        "inputs": S.inputs_manifest(raw),
        "run_outcome": {k: outcome.get(k) for k in ("outcome", "reason", "paid_upper_bound", "repetitions_not_run")},
        "repetitions": rows,
        "aggregate": {k: agg(k) for k in ("outage_by_probes_s", "stop_to_healthy_s", "stop_to_replacement_started_s")},
    }
    S.write_json(out / "summary.json", summary)
    S.write_text(out / "tables.md", "Derived from " + S.raw_label(raw) + " by experiments/analysis/derive_task_recovery.py; " + S.prov_line() + "\n\n" + S.md_table(rows, cols))
    S.finalize_derived(out, "experiments/analysis/derive_task_recovery.py", raw)
    return summary


def self_test() -> int:
    """Arithmetic check on a SYNTHETIC fixture in a temporary directory (deleted afterwards)."""
    with tempfile.TemporaryDirectory() as td:
        raw = Path(td) / "raw"
        raw.mkdir()
        (raw / "run-meta.json").write_text(json.dumps({"experiment_id": "synthetic"}))
        (raw / "outcome.json").write_text(json.dumps({"outcome": "completed", "repetitions": [{"rep": 1, "result": "recovered"}]}))
        steps = [
            {"rep": 1, "step": "precondition", "victim_task": "old"},
            {"rep": 1, "step": "ready_for_injection", "t_rel_s": 10.0},
            {"rep": 1, "step": "idempotency_before", "recognised": True},
            {"rep": 1, "step": "recovered", "new_tasks": ["new"]},
            {"rep": 1, "step": "idempotency_after", "recognised": False},
            {"rep": 1, "step": "job_lookup_after_recovery", "status": 404},
        ]
        probes = []
        for i in range(0, 30):
            t = 10.0 + i
            status = 200 if (i < 5 or i >= 25) else (503 if i % 2 else None)
            probes.append({"rep": 1, "path": "/healthz", "t_send_rel_s": t, "t_send_utc": "2000-01-01T00:00:%02d.000Z" % int(t), "status": status})
        ecs = [{"tasks": [{"task": "old", "stoppedAt": "2000-01-01T00:00:16.000000+00:00"}, {"task": "new", "startedAt": "2000-01-01T00:00:30.000000+00:00"}]}]
        (raw / "steps.jsonl").write_text("".join(json.dumps(s) + "\n" for s in steps))
        (raw / "probes.jsonl").write_text("".join(json.dumps(p) + "\n" for p in probes))
        (raw / "ecs.jsonl").write_text("".join(json.dumps(e) + "\n" for e in ecs))
        s = derive(raw, Path(td) / "derived")
        r = s["repetitions"][0]
        checks = [
            (r["outage_by_probes_s"] == 20.0, "outage 15 s -> 35 s by probes = 20 s"),
            (r["stop_to_healthy_s"] == 19.0, "stoppedAt 16 s -> first 200 at 35 s = 19 s"),
            (r["stop_to_replacement_started_s"] == 14.0, "stoppedAt 16 s -> startedAt 30 s = 14 s"),
            (json.loads(r["probe_statuses"]) == {"503": 10, "transport": 10}, "probe histogram"),
            (r["idempotency_before"] is True and r["idempotency_after"] is False, "idempotency flags"),
            (r["job_lookup_after"] == 404, "job lookup status"),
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
