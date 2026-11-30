"""Group 1: entity resolution, rebuilt independently from the Phase 5 frozen review queue.

Inputs (repository, read-only; the defaults name docs/agent-runs/phase-05/phase-05-evidence/):
  review-queue-v1-labeled.tsv    human labels (same / different / unsure), split column
  review-queue-v1-decisions.tsv  the pipeline decision for each queue row (match_path, outcome)
  review-queue-v1-strata.tsv     stratum populations (carried, not used for weighting here)
  evaluation-report.json         the Phase 5 harness result: CROSS-CHECKED, never copied or reconciled
  run-report.json                decision counts by kind, path and outcome (coverage, unresolved rate)
  match-path-metrics.tsv         the same counts as a table (cross-checked against run-report.json)
  blocking-recall.tsv            silver blocking recall figures (quoted as measured)

Definitions (the Phase 5 harness definitions, re-implemented here, held-out split only):
  labelled    rows with label same or different (unsure rows excluded and counted)
  TP = same & ACCEPTED, FP = different & ACCEPTED, FN = same & not ACCEPTED
  precision = TP / (TP + FP); recall = TP / (all same); F1 = harmonic mean
  decided recall = TP / (same & (ACCEPTED or REJECTED)); coverage = (ACCEPTED + REJECTED) / labelled
  95% intervals: Wilson score for precision and recall.
"""

from __future__ import annotations

from pathlib import Path
from typing import Any, Dict, List

import common as C

OUTCOMES = ["ACCEPTED", "REJECTED", "UNRESOLVED", "CONFLICT"]
PATHS = ["exact-id", "deterministic-bibliographic", "probabilistic", "llm-adjudicated"]
KINDS = ["researcher-identity", "work"]
NO_CI_PATHS = {"exact-id", "deterministic-bibliographic"}
DEFAULT_DIR = "docs/agent-runs/phase-05/phase-05-evidence"
FILES = {
    "labeled": "review-queue-v1-labeled.tsv",
    "decisions": "review-queue-v1-decisions.tsv",
    "strata": "review-queue-v1-strata.tsv",
    "evaluation_report": "evaluation-report.json",
    "run_report": "run-report.json",
    "match_path_metrics": "match-path-metrics.tsv",
    "blocking_recall": "blocking-recall.tsv",
}
LIMITS = [
    "Single labeler: every label comes from one human reviewer; no inter-rater agreement is measurable.",
    "Identifier-shared labels: on the exact-id and deterministic-bibliographic paths the labeler saw the shared identifier, so labels and decisions are not independent; intervals on those paths are degenerate and are not quoted.",
    "Probabilistic path: small n (about 10 held-out labelled rows per kind); its intervals are wide.",
    "LLM-adjudicated path: the adjudicator was a fake deterministic client (llmModelVersion fake-deterministic-llm-v1, llmClientTrusted false); no real LLM adjudication was run (Phase 15 open item 5).",
    "Recall is over candidate pairs that blocking produced; pairs never produced by blocking are covered only by the silver blocking-recall figures.",
    "Unweighted (row) metrics only; the stratum-weighted figures in evaluation-report.json are not recomputed here.",
]


def confusion(rows: List[Dict[str, str]]) -> Dict[str, Dict[str, int]]:
    c = {lab: {o: 0 for o in OUTCOMES} for lab in ("same", "different")}
    for r in rows:
        if r["label"] in c and r["outcome"] in OUTCOMES:
            c[r["label"]][r["outcome"]] += 1
    return c


def scores(c: Dict[str, Dict[str, int]], ci: bool) -> Dict[str, Any]:
    tp = c["same"]["ACCEPTED"]
    fp = c["different"]["ACCEPTED"]
    same = sum(c["same"].values())
    fn = same - tp
    labelled = same + sum(c["different"].values())
    decided = sum(c[l]["ACCEPTED"] + c[l]["REJECTED"] for l in c)
    same_decided = c["same"]["ACCEPTED"] + c["same"]["REJECTED"]
    d = C.prf(tp, fp, fn)
    d.update(labelled=labelled, decided_recall=C.ratio(tp, same_decided), coverage=C.ratio(decided, labelled))
    if not ci:
        d["precision_wilson95"] = None
        d["recall_wilson95"] = None
        d["ci_note"] = "not quoted: identifier-shared labels make the interval degenerate on this path"
    return d


def run(evidence_dir: Path, seed: int) -> Dict[str, Any]:
    ev = Path(evidence_dir)
    paths = {k: ev / v for k, v in FILES.items()}
    inputs = [C.input_record(p) for p in paths.values()]
    labels = {r["row_id"]: r for r in C.read_tsv(paths["labeled"])}
    decisions = {r["row_id"]: r for r in C.read_tsv(paths["decisions"])}

    join = {"labeled_rows": len(labels), "decision_rows": len(decisions),
            "rows_only_in_labels": sorted(set(labels) - set(decisions)),
            "rows_only_in_decisions": sorted(set(decisions) - set(labels)),
            "record_id_mismatches": [], "kind_mismatches": []}
    rows = []
    for rid in sorted(set(labels) & set(decisions)):
        lab, dec = labels[rid], decisions[rid]
        if (lab.get("left_record_id"), lab.get("right_record_id")) != (dec.get("left_record_id"), dec.get("right_record_id")):
            join["record_id_mismatches"].append(rid)
        if lab.get("resolution_kind") != dec.get("resolution_kind"):
            join["kind_mismatches"].append(rid)
        rows.append({"row_id": rid, "split": lab.get("split"), "kind": dec.get("resolution_kind"), "stratum": dec.get("stratum"),
                     "match_path": dec.get("match_path"), "outcome": dec.get("outcome"), "label": (lab.get("label") or "").strip()})

    split_counts: Dict[str, Dict[str, int]] = {}
    for r in rows:
        split_counts.setdefault(r["split"], {}).setdefault(r["label"] or "<blank>", 0)
        split_counts[r["split"]][r["label"] or "<blank>"] += 1

    held = [r for r in rows if r["split"] == "held-out"]
    src = f"{C.label_path(paths['labeled'])} joined to {C.label_path(paths['decisions'])} on row_id"
    method = "independent join on row_id; held-out split only; calibration rows excluded; unsure rows excluded; Wilson 95%"
    tag = C.tag_computed(method, [C.label_path(paths["labeled"]), C.label_path(paths["decisions"])])
    results: Dict[str, Any] = {}
    for kind in KINDS:
        kr = [r for r in held if r["kind"] == kind]
        lab = [r for r in kr if r["label"] in ("same", "different")]
        conf = confusion(lab)
        k_out: Dict[str, Any] = {"held_out_rows": len(kr), "unsure_rows": sum(1 for r in kr if r["label"] == "unsure"),
                                 "labelled_rows": len(lab), "confusion": conf, "overall": scores(conf, ci=True), "by_match_path": {}}
        for mp in PATHS:
            pl = [r for r in lab if r["match_path"] == mp]
            pc = confusion(pl)
            s = scores(pc, ci=mp not in NO_CI_PATHS)
            s["confusion"] = pc
            if mp == "probabilistic":
                s["note"] = f"small n: {len(pl)} labelled held-out rows"
            if mp == "llm-adjudicated":
                s["note"] = "fake deterministic adjudicator; not a real LLM result"
            k_out["by_match_path"][mp] = s
        k_out.update(tag)
        results[kind] = k_out

    # Cross-check against evaluation-report.json (report mismatches; do not reconcile).
    rep = C.read_json(paths["evaluation_report"])
    xc: List[Dict[str, Any]] = []

    def cmp(where: str, mine: Any, theirs: Any) -> None:
        if isinstance(mine, float) or isinstance(theirs, float):
            same = (mine is not None and theirs is not None and abs(float(mine) - float(theirs)) <= 1e-9)
        else:
            same = mine == theirs
        xc.append({"where": where, "recomputed": mine, "evaluation_report": theirs, "match": bool(same)})

    hr = (rep or {}).get("heldOutResults") or {}
    for kind in KINDS:
        theirs = hr.get(kind) or {}
        mine = results[kind]
        tov = ((theirs.get("overall") or {}).get("unweighted")) or {}
        cmp(f"{kind}.overall.labelled", mine["labelled_rows"], tov.get("labelled"))
        cmp(f"{kind}.overall.confusion", mine["confusion"], tov.get("confusion"))
        for k_m, k_t in (("precision", "precision"), ("recall", "recall"), ("f1", "f1"), ("decided_recall", "decidedRecall"), ("coverage", "coverage")):
            cmp(f"{kind}.overall.{k_t}", mine["overall"][k_m], tov.get(k_t))
        for mp in PATHS:
            tp_ = (((theirs.get("byMatchPath") or {}).get(mp) or {}).get("unweighted")) or {}
            mm = mine["by_match_path"][mp]
            cmp(f"{kind}.{mp}.confusion", mm["confusion"], tp_.get("confusion"))
            for k_m, k_t in (("precision", "precision"), ("recall", "recall"), ("coverage", "coverage")):
                cmp(f"{kind}.{mp}.{k_t}", mm[k_m], tp_.get(k_t))
    cmp("splits.held-out", sum(1 for r in rows if r["split"] == "held-out"), ((rep or {}).get("splits") or {}).get("held-out"))
    cmp("splits.calibration", sum(1 for r in rows if r["split"] == "calibration"), ((rep or {}).get("splits") or {}).get("calibration"))

    # Coverage and unresolved rate from decision counts (whole run, not the queue).
    rr = C.read_json(paths["run_report"]) or {}
    counts = rr.get("decisionsByKindPathOutcome") or {}
    mpm = C.read_tsv(paths["match_path_metrics"])
    population: Dict[str, Any] = {}
    tot_all = unres_all = 0
    count_xc: List[Dict[str, Any]] = []
    for kind in KINDS:
        kd: Dict[str, Any] = {}
        ksum = {o: 0 for o in OUTCOMES}
        for mp in PATHS:
            c = (counts.get(kind) or {}).get(mp) or {}
            n = sum(int(c.get(o, 0)) for o in OUTCOMES)
            for o in OUTCOMES:
                ksum[o] += int(c.get(o, 0))
            kd[mp] = {"counts": {o: int(c.get(o, 0)) for o in OUTCOMES}, "total": n,
                      "coverage": C.ratio(int(c.get("ACCEPTED", 0)) + int(c.get("REJECTED", 0)), n),
                      "unresolved_rate": C.ratio(int(c.get("UNRESOLVED", 0)), n), "conflict_rate": C.ratio(int(c.get("CONFLICT", 0)), n)}
            row = next((m for m in mpm if m.get("resolution_kind") == kind and m.get("match_path") == mp), None)
            if row is not None:
                tsv = {o: int(row.get(o.lower(), 0)) for o in OUTCOMES}
                count_xc.append({"where": f"{kind}.{mp}", "match": tsv == kd[mp]["counts"]})
        n = sum(ksum.values())
        tot_all += n
        unres_all += ksum["UNRESOLVED"]
        kd["all_paths"] = {"counts": ksum, "total": n, "coverage": C.ratio(ksum["ACCEPTED"] + ksum["REJECTED"], n),
                           "unresolved_rate": C.ratio(ksum["UNRESOLVED"], n), "conflict_rate": C.ratio(ksum["CONFLICT"], n)}
        population[kind] = kd
    population["all_kinds_unresolved_rate"] = C.ratio(unres_all, tot_all)
    population["run_report_unresolvedRate"] = rr.get("unresolvedRate")
    population["unresolved_rate_matches_run_report"] = (rr.get("unresolvedRate") is not None and population["all_kinds_unresolved_rate"] is not None
                                                        and abs(population["all_kinds_unresolved_rate"] - float(rr["unresolvedRate"])) <= 1e-9)
    population["match_path_metrics_tsv_vs_run_report"] = count_xc
    population.update(C.tag_computed("coverage = (ACCEPTED + REJECTED) / total; unresolved rate = UNRESOLVED / total, from decision counts",
                                     [C.label_path(paths["run_report"]), C.label_path(paths["match_path_metrics"])]))

    blocking = [{"metric": r["metric"], "value": r["value"], **C.tag_measured(C.label_path(paths["blocking_recall"]), f"metric={r['metric']}")}
                for r in C.read_tsv(paths["blocking_recall"]) if r.get("metric") and r.get("value") not in (None, "")
                and not r["metric"].endswith(("definition", "caveat"))]

    per_row = [{k: r[k] for k in ("row_id", "split", "kind", "stratum", "match_path", "outcome", "label")} for r in rows]
    return {
        "schema": "scholarchain-p16-g1-entity-resolution.v1",
        "inputs": inputs,
        "join": join,
        "split_label_counts": split_counts,
        "held_out_results": results,
        "cross_check_evaluation_report": {"mismatches": [x for x in xc if not x["match"]], "checked": len(xc),
                                          "matched": sum(1 for x in xc if x["match"]),
                                          "policy": "mismatches are reported, not reconciled"},
        "population_decision_counts": population,
        "blocking_recall_quoted": blocking,
        "limits": LIMITS,
        "_per_row": per_row,
    }
