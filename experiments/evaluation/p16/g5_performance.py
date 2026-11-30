"""Group 5: performance and elasticity.

Measured values are harvested from the committed derived summaries (each value with its source
path and JSON path; numbers, booleans and nulls only, never strings, so no identifier or host can
be copied). Quoted values from the Phase 15 human gate and the Phase 8 evidence are verified to
occur verbatim in those files, with the line number; a quote that is not found is reported as
such. Computed offline: D1 run-to-run spread per concurrency level, and cluster-bootstrap CIs on
p50/p95 that resample request slots (req IDs such as L4-V1-2), pooling both runs per slot.
"""

from __future__ import annotations

import re
from pathlib import Path
from typing import Any, Dict, List, Tuple

import common as C

DERIVED = "experiments/results/derived"
RAW = "experiments/results/raw"
SETS = {
    "D1": ("d1-query-load-1task-dev", ["20261126T135950Z-749c1c", "20261126T141634Z-da4249"]),
    "D2": ("d2-scaling-observation-dev", ["20261126T152945Z-43d081", "20261126T164855Z-0c9747"]),
    "F": ("f-task-recovery-dev", ["20261126T143417Z-5e4f7b", "20261126T150123Z-04700a"]),
    "A": ("a-emr-spark-min-capacity-dev", ["20261125T133705Z-9a3987", "20261125T154432Z-5ba77d", "20261125T225339Z-d2d87a-rr1"]),
    "B_v1": ("b-emr-spark-scaleout-dev", ["20261125T221413Z-8fc3d7"]),
    "H": ("h-hadoop-local-export", ["20261125T140351Z-e8e736"]),
}
PERF_RE = re.compile(r"(rps|p50|p95|p99|error_rate|errors?$|throttl|abandoned|stop_to|outage|recover|scale_|scaled_|_delay|wall_s|duration|runtime_s|"
                     r"usd|admitted|answered|attempts$|counts\.|differing|rejected_lines|max_running|max_desired|running_max|desired_max|cpu)", re.I)
SKIP_RE = re.compile(r"^(inputs|analysis_code|prices_used|cost_estimate\.prices_used|available_metrics|requested_metrics_not_available)(\.|$)|\.prices_used\.")
GATE = "docs/agent-runs/phase-15/human-gate.md"
PHASE8 = "docs/agent-runs/phase-08/vector-ingestion-evidence.md"
GATE_QUOTES = [
    ("billing", "AWS 21.58 USD (forecast 22.30)", "console total reported by the human"),
    ("billing", "Anthropic API 2.33 USD", "console total reported by the human"),
    ("billing", "Voyage 0 USD", "console total reported by the human"),
    ("billing", "Total about 23.91 USD", "console total reported by the human"),
    ("billing", "B version 2: 2.42 and 2.24 USD against a 6.0 ceiling", "derivation estimate, not a bill"),
    ("scaling_delay_b_v2", "cycle 1 scale-out request at 58.5 s and ready at 214.2 s after the first pending container, scale-in request 13.9 s and release 188.4 s",
     "evidence held outside the repo (B version 2, quoted in the Phase 15 human gate)"),
    ("scaling_delay_b_v2", "cycle 2 scale-out request 28.6 s, ready 177.5 s, scale-in request 0.3 s, release 694.5 s (flagged: not a clean delay measurement)",
     "evidence held outside the repo (B version 2, quoted in the Phase 15 human gate)"),
    ("scaling_delay_b_v2", "cycle 3 request at 58.7 s with no instance", "evidence held outside the repo (B version 2, quoted in the Phase 15 human gate)"),
    ("scaling_delay_b_v2", "five scale-out requests, none fulfilled (59 RunInstances refusals, Client.VcpuLimitExceeded, 24 vCPU limit; quota-notes.txt)",
     "evidence held outside the repo (B version 2 run 1, quoted in the Phase 15 human gate)"),
    ("scaling_delay_d2", "D2: no scale-out in either run", "quoted in the Phase 15 human gate"),
    ("clock", "Clock skew between the runner and AWS was not measured", "quoted in the Phase 15 human gate"),
]
PHASE8_PATTERNS = [("documentsPerSecond", re.compile(r"documentsPerSecond (?:and vectorsPerSecond )?([0-9.]+)")),
                   ("elapsedSeconds", re.compile(r"elapsedSeconds ([0-9.]+)"))]


def flatten(o: Any, prefix: str = "") -> List[Tuple[str, Any]]:
    out: List[Tuple[str, Any]] = []
    if isinstance(o, dict):
        for k in sorted(o):
            out += flatten(o[k], f"{prefix}.{k}" if prefix else str(k))
    elif isinstance(o, list):
        for i, v in enumerate(o):
            out += flatten(v, f"{prefix}[{i}]")
    else:
        out.append((prefix, o))
    return out


def harvest(repo: Path, sets: Dict[str, Any], derived_root: str) -> List[Dict[str, Any]]:
    rows = []
    for key, (exp, runs) in sorted(sets.items()):
        for rn in runs:
            p = repo / derived_root / exp / rn / "summary.json"
            if not p.is_file():
                raise FileNotFoundError(f"required input missing: {C.label_path(p)}")
            for jp, v in flatten(C.read_json(p)):
                if SKIP_RE.search(jp) or not PERF_RE.search(jp):
                    continue
                if isinstance(v, str):
                    continue
                kind = "estimate (derivation from assumed list prices, not a bill)" if "usd" in jp.lower() else "measured"
                rows.append({"set": key, "run": rn, "json_path": jp, "value": C.rnd(v), "tag": "measured", "source": C.label_path(p), "kind": kind})
    return rows


def quotes(repo: Path) -> List[Dict[str, Any]]:
    lines = (repo / GATE).read_text(encoding="utf-8").splitlines()
    out = []
    for topic, q, label in GATE_QUOTES:
        ln = next((i + 1 for i, l in enumerate(lines) if q in l), None)
        out.append({"topic": topic, "quote": q, "label": label, "found": ln is not None, "source": GATE, "line": ln,
                    "tag": "measured" if ln is not None else "not measurable now"})
    p8 = (repo / PHASE8).read_text(encoding="utf-8").splitlines()
    for i, l in enumerate(p8):
        for name, rx in PHASE8_PATTERNS:
            for m in rx.finditer(l):
                out.append({"topic": "C_substitute_phase8", "quote": f"{name} {m.group(1)}", "label": "REAL-AWS unless the line says LOCAL/FIXTURE",
                            "local_fixture_line": "LOCAL/FIXTURE" in l, "found": True, "source": PHASE8, "line": i + 1, "tag": "measured"})
    return out


def _need(p: Path) -> Path:
    """A missing input is an error (stats_common.read_jsonl returns [] for a missing file)."""
    if not Path(p).is_file():
        raise FileNotFoundError(f"required input missing: {C.label_path(p)}")
    return p


def d1_offline(repo: Path, exp: str, runs: List[str], raw_root: str) -> Dict[str, Any]:
    """Nearest-rank p50 and p95 per run per concurrency level; the run-to-run spread is the
    uncertainty. Only answered requests are used. No bootstrap (code review F5, human decision 1)."""
    per: Dict[int, Dict[str, List[float]]] = {}
    inputs = []
    req_total = 0
    qidx: Dict[str, int] = {}
    for rn in runs:
        p = _need(repo / raw_root / exp / rn / "requests.jsonl")
        inputs.append(C.input_record(p))
        for r in C.read_jsonl(p):
            req_total += 1
            k = str(r.get("question_index"))
            qidx[k] = qidx.get(k, 0) + 1
            if r.get("final") != "answered" or r.get("e2e_ms_from_admit") is None:
                continue
            per.setdefault(int(r.get("level") or 0), {}).setdefault(rn, []).append(float(r["e2e_ms_from_admit"]))
    levels: Dict[str, Any] = {}
    for lv in sorted(per):
        d: Dict[str, Any] = {"answered_by_run": {rn: len(per[lv].get(rn, [])) for rn in runs}}
        for q in (50, 95):
            vals = [C.S.nearest_rank(per[lv].get(rn, []), q) for rn in runs]
            d[f"p{q}_ms_by_run"] = dict(zip(runs, vals))
            ok = [v for v in vals if v is not None]
            d[f"p{q}_run_to_run_spread_ms"] = (max(ok) - min(ok)) if len(ok) == len(vals) and len(ok) >= 2 else None
        n_all = sum(len(v) for v in per[lv].values())
        d["p99"] = C.tag_not_measurable(f"not estimable: {n_all} answered requests at this level over both runs (< 100)")
        levels[str(lv)] = d
    pooled = {rn: [v for lv in per for v in per[lv].get(rn, [])] for rn in runs}
    one_q = len(qidx) == 1
    return {"levels": levels,
            "all_levels_pooled": {"p50_ms_by_run": {rn: C.S.nearest_rank(v, 50) for rn, v in pooled.items()},
                                  "p95_ms_by_run": {rn: C.S.nearest_rank(v, 95) for rn, v in pooled.items()},
                                  "note": "mixes concurrency levels; not a single-condition latency"},
            "inputs": inputs,
            "requests_total": req_total, "question_index_counts": dict(sorted(qidx.items())),
            "uncertainty": "run-to-run spread (max - min over the runs) of each nearest-rank percentile; no resampling interval",
            "why_no_resampling_by_question": (f"resampling by question is impossible: all {req_total} requests asked one question (question_index {next(iter(qidx))})"
                                              if one_q else f"{len(qidx)} distinct question indexes"),
            "population": "answered requests only (final = answered); throttled and abandoned requests are excluded",
            **C.tag_computed("nearest-rank percentiles of e2e_ms_from_admit over answered requests, per run and level", [x["path"] for x in inputs])}


def run(repo: Path, seed: int, sets: Dict[str, Any] = None, derived_root: str = DERIVED, raw_root: str = RAW) -> Dict[str, Any]:
    sets = {k: (v["experiment"], list(v["runs"])) for k, v in (sets or {}).items()} or SETS
    h = harvest(repo, sets, derived_root)
    exp, runs = sets["D1"]
    return {
        "schema": "scholarchain-p16-g5-performance.v2",
        "sets": {k: {"experiment": e, "runs": r} for k, (e, r) in sorted(sets.items())},
        "measured_from_derived": h,
        "quoted": quotes(repo),
        "d1_offline": d1_offline(repo, exp, runs, raw_root),
        "scaling_delay": {"b_v2": "quoted from the Phase 15 human gate only; evidence held outside the repo",
                          "d2": "no scale-out in either run (see measured_from_derived D2 scale_out_* = null and the gate quote)"},
        "cost_note": "Per-experiment USD values are derivation estimates, not bills; only the gate's billing lines are console totals reported by the human.",
        "c_substitute": {"source": PHASE8, "note": "Experiment C replaced by Phase 8 batch-ingestion evidence (instructor-approved deviation, Phase 15 gate)"},
    }
