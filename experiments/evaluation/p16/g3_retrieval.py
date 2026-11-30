"""Group 3: retrieval quality from the published E runs (graph_only, vector_only, fused_rrf).

Inputs (repository, read-only):
  experiments/results/derived/e-retrieval-modes-dev/<run>/per-question.csv and summary.json for the
  two headline runs; the reproduction file in the run-2 folder; experiments/retrieval-modes/
  benchmark-v1.json (version and sha256 recorded). The probe run is listed and excluded.

Per mode and per group: recall@10, precision@10 (labels_complete rows only), MRR, nDCG@10, each
as a mean over questions with a seeded bootstrap 95% CI resampling questions. Run-1 vs run-2:
difference of means and the number of questions whose per-question value is identical.
"""

from __future__ import annotations

from pathlib import Path
from typing import Any, Dict, List

import common as C

EXP = "e-retrieval-modes-dev"
MODES = ["graph_only", "vector_only", "fused_rrf"]
METRICS = ["recall_at_10", "precision_at_10", "mrr", "ndcg_at_10"]
E_LIMITS = [  # verbatim from docs/agent-runs/phase-15/human-gate.md, Open items 10
    "E limits: harness reciprocal-rank fusion, oracle graph seeds, circular collaborator labels, community index fell back to researcher-profile-v1.",
]
E_LIMITS_SOURCE = "docs/agent-runs/phase-15/human-gate.md (Open items, item 10)"


def _f(v: str) -> Any:
    if v in (None, ""):
        return None
    try:
        return float(v)
    except ValueError:
        return None


def _groups(rows: List[Dict[str, str]]) -> Dict[str, List[Dict[str, str]]]:
    g: Dict[str, List[Dict[str, str]]] = {"all": rows,
                                          "collaborator": [r for r in rows if r["type"] == "collaborator"],
                                          "non_collaborator": [r for r in rows if r["type"] != "collaborator"]}
    for t in sorted({r["type"] for r in rows}):
        if t != "collaborator":
            g["type:" + t] = [r for r in rows if r["type"] == t]
    return g


def _values(rows: List[Dict[str, str]], mode: str, m: str) -> List[float]:
    out = []
    for r in rows:
        if r["mode"] != mode:
            continue
        if m.startswith("precision") and str(r.get("labels_complete")) != "True":
            continue
        v = _f(r.get(m))
        if v is not None:
            out.append(v)
    return out


def run(derived_root: Path, benchmark: Path, seed: int, runs: List[str], excluded: List[str]) -> Dict[str, Any]:
    if len(runs) != 2:
        raise ValueError("g3 needs exactly two headline runs")
    RUNS = list(runs)
    REPRO = f"reproduction-{RUNS[0]}-{RUNS[1]}.json"
    root = Path(derived_root)
    inputs = [C.input_record(Path(benchmark))]
    per_run: Dict[str, Any] = {}
    rows_by_run: Dict[str, List[Dict[str, str]]] = {}
    xc = []
    for i, run_name in enumerate(RUNS):
        pq = root / run_name / "per-question.csv"
        sm = root / run_name / "summary.json"
        inputs += [C.input_record(pq), C.input_record(sm)]
        rows = C.read_csv(pq)
        rows_by_run[run_name] = rows
        summ = C.read_json(sm)
        agg: Dict[str, Any] = {}
        for g, grows in _groups(rows).items():
            agg[g] = {}
            for mode in MODES:
                agg[g][mode] = {}
                for m in METRICS:
                    vals = _values(grows, mode, m)
                    d = C.boot_mean_ci(vals, seed + 31 * i)
                    if m.startswith("precision"):
                        d["note"] = "labels_complete rows only"
                    if not vals:
                        d.update(C.tag_not_measurable("no question in this group and mode has a value (precision: no labels_complete row)"))
                    agg[g][mode][m] = d
        # cross-check the means against the committed derived summary
        for mode in MODES:
            for m in METRICS:
                theirs = (((summ.get("modes") or {}).get(mode) or {}).get(m) or {}).get("mean")
                mine = agg["all"][mode][m]["mean"]
                if theirs is None:
                    xc.append({"run": run_name, "path": f"modes.{mode}.{m}.mean", "recomputed": mine, "summary_json": None, "match": None,
                               "note": "absent from summary.json; not compared"})
                    continue
                ok = theirs is not None and mine is not None and abs(float(theirs) - float(mine)) <= 1e-6
                xc.append({"run": run_name, "path": f"modes.{mode}.{m}.mean", "recomputed": mine, "summary_json": theirs, "match": ok})
        per_run[run_name] = {"questions": len({r["question_id"] for r in rows}), "rows": len(rows), "by_group": agg,
                             "community_index": summ.get("community_index"), "outcome": summ.get("outcome"),
                             **C.tag_computed("mean over questions of the per-question metric; seeded bootstrap 95% CI resampling questions",
                                              [C.label_path(pq)])}

    a, b = RUNS
    deltas: Dict[str, Any] = {}
    for g in per_run[a]["by_group"]:
        deltas[g] = {}
        for mode in MODES:
            deltas[g][mode] = {}
            for m in METRICS:
                ma = per_run[a]["by_group"][g][mode][m]["mean"]
                mb = (per_run[b]["by_group"].get(g) or {}).get(mode, {}).get(m, {}).get("mean")
                deltas[g][mode][m] = {"run1": ma, "run2": mb, "run2_minus_run1": (mb - ma) if (ma is not None and mb is not None) else None}
    ident: Dict[str, Any] = {}
    ka = {(r["question_id"], r["mode"]): r for r in rows_by_run[a]}
    kb = {(r["question_id"], r["mode"]): r for r in rows_by_run[b]}
    for m in METRICS:
        common = sorted(set(ka) & set(kb))
        same = sum(1 for k in common if ka[k].get(m) == kb[k].get(m))
        ident[m] = {"question_mode_pairs": len(common), "identical": same}
    ident["only_in_run1"] = len(set(ka) - set(kb))
    ident["only_in_run2"] = len(set(kb) - set(ka))

    repro_p = root / b / REPRO
    inputs.append(C.input_record(repro_p))
    repro = C.read_json(repro_p) if repro_p.is_file() else {}
    bench = C.read_json(Path(benchmark))
    return {
        "schema": "scholarchain-p16-g3-retrieval.v1",
        "inputs": inputs,
        "benchmark": {"schema": bench.get("schema"), "version": bench.get("version"), "status": bench.get("status"),
                      **C.tag_measured(C.label_path(Path(benchmark)), "version, status")},
        "headline_runs": RUNS,
        "excluded_runs": [{"run": x, "why": "probe run; excluded from the headline by the manifest"} for x in excluded],
        "per_run": per_run,
        "run2_minus_run1": deltas,
        "per_question_identity": ident,
        "per_question_csv_byte_identical_across_runs": C.sha256_file(root / a / "per-question.csv") == C.sha256_file(root / b / "per-question.csv"),
        "per_question_note": "when the two per-question.csv files are byte-identical, every run-2 minus run-1 delta is 0 by construction; the summaries can still differ in latency and other fields",
        "cross_check_summary_json": {"checked": sum(1 for x in xc if x["match"] is not None), "not_compared": sum(1 for x in xc if x["match"] is None),
                                     "mismatches": [x for x in xc if x["match"] is False]},
        "reproduction_file": {"verdict": repro.get("verdict"), "comparisons": len(repro.get("comparisons") or []),
                              **C.tag_measured(C.label_path(repro_p), "verdict")},
        "opensearch": C.tag_not_measurable("OpenSearch is optional and was not deployed; no OpenSearch retrieval mode was run"),
        "limits": E_LIMITS,
        "limits_source": E_LIMITS_SOURCE,
        "limits_note": "graph_only on collaborator questions is a correctness check, not comparative evidence (labels are the graph's own neighbours).",
    }
