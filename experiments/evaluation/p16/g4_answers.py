"""Group 4: answer quality from the published D1 answers, checked against the load CSVs.

Inputs: experiments/results/raw/d1-query-load-1task-dev/<run>/results.jsonl and requests.jsonl
(repository), and <prep-dir>/nodes/*.csv, edges/authored.csv, edges/coauthored_with.csv (input held
outside the repo). Per run:
  claim support rate   VERIFIED / all claims; also withheld (DATASET_EXCERPT_UNVERIFIED) and
                       UNSUPPORTED / PARTIALLY_SUPPORTED / CONFLICTING rates
  abstentions          answers with status ABSTAINED, by abstention.reason
  identifier accuracy  every res:/work:/ven:/inst:/topic: ID cited by a claim (through its evidence
                       items: subjects, sourceRecordIds, facts.entityId) exists in the node CSVs
  coauthor-edge and supporting-publication validity
                       only where cited evidence names two researchers, or a researcher and a work;
                       the number of checkable cases is stated (0 is reported as 0, not as a rate)
  numerical accuracy   only where a number maps to a CSV field: metric facts and ranking values
                       against researcher.csv columns, when the evidence window equals the CSV
                       metrics window; the count of checkable numbers is stated
The rating sheet (emit_rating_sheet) samples 20 answers with the manifest seed; ratings blank.
"""

from __future__ import annotations

import random
import re
from pathlib import Path
from typing import Any, Dict, List, Optional, Tuple

import common as C

EXP = "d1-query-load-1task-dev"
ID_RE = re.compile(r"\b(?:res|work|ven|inst|topic):[0-9a-f]{32}\b")
STATUSES = ["VERIFIED", "PARTIALLY_SUPPORTED", "UNSUPPORTED", "CONFLICTING", "DATASET_EXCERPT_UNVERIFIED"]
# ranking metric name -> researcher.csv column
RANK_METRIC = {"distinct-coauthor-count": "distinctCoauthorCount:Long", "total-coauthor-occurrences": "totalCoauthorOccurrences:Long",
               "publication-count": "publicationCount:Long", "weighted-degree": "weightedDegree:Double", "coreness": "coreness:Int",
               "component-size": "componentSize:Long", "average-coauthors-per-paper": "averageCoauthorsPerPaper:Double",
               "maximum-coauthors-on-one-paper": "maximumCoauthorsOnOnePaper:Int"}
FACT_COLS = {"publicationCount": "publicationCount:Long", "distinctCoauthorCount": "distinctCoauthorCount:Long",
             "totalCoauthorOccurrences": "totalCoauthorOccurrences:Long", "averageCoauthorsPerPaper": "averageCoauthorsPerPaper:Double",
             "maximumCoauthorsOnOnePaper": "maximumCoauthorsOnOnePaper:Int", "maximumTeamWorkCount": "maximumTeamWorkCount:Long",
             "weightedDegree": "weightedDegree:Double", "componentId": "componentId:String", "componentSize": "componentSize:Long",
             "coreness": "coreness:Int", "communityId": "communityId:String"}
VALUE_RE = re.compile(r"value (-?[0-9]+(?:\.[0-9]+)?)\)")
NOT_MEASURABLE = {
    "contradiction_rate": "no contradiction labels or contradiction detector output exist for the D1 answers; the verifier's CONFLICTING count is reported but is not a contradiction rate against ground truth",
    "abstention_quality_vs_labels": "no labels say which D1 questions should have been abstained on (D1 repeats one question)",
    "graph_path_validity_on_E_benchmark": "no answer run was made over the E benchmark path questions; E measured retrieval only",
    "human_ratings": "the rating sheet is generated blank; no human has rated the answers yet",
}
LIVE_WINDOW = {
    "status": "not run: cost cap",
    "estimate": {"label": "estimate", "stack_time": "about 2-3 h of stack time", "aws_usd": "roughly 3-6 USD AWS",
                 "anthropic_usd": "under 1 USD Anthropic", "human_effort": "about 4-5 h human effort",
                 "basis": "scaled from Phase 15 billing (docs/agent-runs/phase-15/human-gate.md, Results 4)"},
}


def _num(s: Optional[str]) -> Optional[float]:
    if s in (None, ""):
        return None
    try:
        return float(s)
    except ValueError:
        return None


def load_graph(prep: Path) -> Dict[str, Any]:
    nodes: Dict[str, str] = {}
    researchers: Dict[str, Dict[str, str]] = {}
    for p in sorted((prep / "nodes").glob("*.csv")):
        for r in C.read_csv(p):
            nodes[r[":ID"]] = r.get(":LABEL") or ""
            if p.name == "researcher.csv":
                researchers[r[":ID"]] = r
    works_of: Dict[str, set] = {}
    for r in C.read_csv(prep / "edges" / "authored.csv"):
        works_of.setdefault(r[":START_ID"], set()).add(r[":END_ID"])
    co: set = set()
    for r in C.read_csv(prep / "edges" / "coauthored_with.csv"):
        co.add(tuple(sorted((r[":START_ID"], r[":END_ID"]))))
    return {"nodes": nodes, "researchers": researchers, "works_of": works_of, "coauthor_pairs": co}


def _ev_ids(ev: Dict[str, Any]) -> List[str]:
    ids = set()
    for x in (ev.get("subjects") or []) + (ev.get("sourceRecordIds") or []):
        if isinstance(x, str) and ID_RE.fullmatch(x):
            ids.add(x)
    ent = (ev.get("facts") or {}).get("entityId")
    if isinstance(ent, str) and ID_RE.fullmatch(ent):
        ids.add(ent)
    return sorted(ids)


def _answers(results_path: Path) -> List[Dict[str, Any]]:
    out = []
    if not Path(results_path).is_file():
        raise FileNotFoundError(f"required input missing: {C.label_path(results_path)}")
    for line in C.read_jsonl(results_path):
        res = ((line.get("body") or {}).get("result")) or {}
        out.append({"req": line.get("req"), "level": line.get("level"), "result": res})
    return sorted(out, key=lambda a: (a["level"] or 0, a["req"] or ""))


def analyse_run(run_dir: Path, g: Dict[str, Any]) -> Dict[str, Any]:
    answers = _answers(run_dir / "results.jsonl")
    if not (run_dir / "requests.jsonl").is_file():
        raise FileNotFoundError(f"required input missing: {C.label_path(run_dir / 'requests.jsonl')}")
    reqs = C.read_jsonl(run_dir / "requests.jsonl")
    per_answer: List[Dict[str, int]] = []
    claim_ids: set = set()
    status = {s: 0 for s in STATUSES}
    other_status = 0
    abst: Dict[str, int] = {}
    n_abst = 0
    ids_checked = ids_ok = 0
    missing_ids: List[str] = []
    pair_checks = pair_ok = 0
    pub_checks = pub_ok = 0
    num_checks = num_ok = 0
    num_fail: List[Dict[str, Any]] = []
    window_skipped = 0
    claims_total = 0
    for a in answers:
        res = a["result"]
        if res.get("status") == "ABSTAINED":
            n_abst += 1
            reason = ((res.get("abstention") or {}).get("reason")) or "<none>"
            abst[reason] = abst.get(reason, 0) + 1
        bundle = res.get("evidenceBundle") or {}
        evs = {e.get("evidenceId"): e for e in (bundle.get("deterministicEvidence") or []) + (bundle.get("semanticContext") or [])}
        cls_ = res.get("claims") or []
        per_answer.append({"claims": len(cls_), "verified": sum(1 for c in cls_ if c.get("verificationStatus") == "VERIFIED")})
        for cl in cls_:
            claims_total += 1
            if cl.get("claimId"):
                claim_ids.add(cl["claimId"])
            vs = cl.get("verificationStatus")
            if vs in status:
                status[vs] += 1
            else:
                other_status += 1
            cited = [evs[e] for e in (cl.get("evidenceIds") or []) if e in evs]
            ids = sorted({i for e in cited for i in _ev_ids(e)} | set(ID_RE.findall(cl.get("text") or "")))
            for i in ids:
                ids_checked += 1
                if i in g["nodes"]:
                    ids_ok += 1
                else:
                    missing_ids.append(i)
            res_ids = [i for i in ids if i.startswith("res:")]
            work_ids = [i for i in ids if i.startswith("work:")]
            if len(res_ids) >= 2:
                for x in range(len(res_ids)):
                    for y in range(x + 1, len(res_ids)):
                        pair_checks += 1
                        if tuple(sorted((res_ids[x], res_ids[y]))) in g["coauthor_pairs"]:
                            pair_ok += 1
            if res_ids and work_ids:
                for w in work_ids:
                    for r_ in res_ids:
                        pub_checks += 1
                        if w in g["works_of"].get(r_, set()):
                            pub_ok += 1
            # numerical accuracy: ranking value in the claim text, and the cited evidence facts
            for e in cited:
                subj = [s for s in (e.get("subjects") or []) if s.startswith("res:")]
                if len(subj) != 1 or subj[0] not in g["researchers"]:
                    continue
                row = g["researchers"][subj[0]]
                win = f"{row.get('metricsWindowStart:Int')}-{row.get('metricsWindowEnd:Int')}"
                if e.get("window") != win:
                    window_skipped += 1
                    continue
                facts = e.get("facts") or {}
                pairs: List[Tuple[str, Any, str]] = []
                if e.get("kind") == "ranking" and facts.get("metric") in RANK_METRIC:
                    pairs.append(("ranking.value", facts.get("value"), RANK_METRIC[facts["metric"]]))
                    m = VALUE_RE.search(cl.get("text") or "")
                    if m:
                        pairs.append(("claim_text.value", float(m.group(1)), RANK_METRIC[facts["metric"]]))
                if e.get("kind") == "metric":
                    for k, col in FACT_COLS.items():
                        if k in facts:
                            pairs.append(("metric." + k, facts[k], col))
                for what, val, col in pairs:
                    csv_v = row.get(col)
                    if col.endswith(":String"):
                        ok = (val == csv_v)
                    else:
                        cv, vv = _num(csv_v), _num(str(val)) if val is not None else None
                        ok = cv is not None and vv is not None and abs(cv - vv) <= max(1e-4, 1e-4 * abs(cv))
                    num_checks += 1
                    if ok:
                        num_ok += 1
                    elif len(num_fail) < 50:
                        num_fail.append({"req": a["req"], "subject": subj[0], "field": what, "csv_column": col})
    finals: Dict[str, int] = {}
    for r in reqs:
        finals[r.get("final") or "<none>"] = finals.get(r.get("final") or "<none>", 0) + 1
    questions = sorted({(a["result"].get("question") or "") for a in answers})
    return {
        "answers": len(answers), "requests": len(reqs), "request_final_states": dict(sorted(finals.items())),
        "distinct_questions": len(questions),
        "claims": claims_total,
        "claim_status_counts": status, "claim_status_other": other_status,
        "distinct_claim_ids": len(claim_ids),
        "claim_support_rate_pooled": C.ratio(status["VERIFIED"], claims_total),
        "answer_level_support": {
            "unit": "answer (cluster); no per-claim interval, because claims within one answer are not independent",
            "answers_with_claims": sum(1 for a in per_answer if a["claims"]),
            "answers_all_claims_verified": sum(1 for a in per_answer if a["claims"] and a["verified"] == a["claims"]),
            "answers_no_claim_verified": sum(1 for a in per_answer if a["claims"] and a["verified"] == 0),
            "mean_per_answer_support_rate": C.ratio(sum(a["verified"] / a["claims"] for a in per_answer if a["claims"]),
                                                    sum(1 for a in per_answer if a["claims"])),
        },
        "claim_withheld_rate": C.ratio(status["DATASET_EXCERPT_UNVERIFIED"], claims_total),
        "claim_unsupported_rate": C.ratio(status["UNSUPPORTED"], claims_total),
        "abstentions": n_abst, "abstentions_by_reason": dict(sorted(abst.items())),
        "identifier_accuracy": {"ids_checked": ids_checked, "ids_in_node_csvs": ids_ok, "rate": C.ratio(ids_ok, ids_checked),
                                "missing_ids": sorted(set(missing_ids))},
        "coauthor_edge_validity": {"checkable_pairs": pair_checks, "pairs_with_edge": pair_ok, "rate": C.ratio(pair_ok, pair_checks)},
        "supporting_publication_validity": {"checkable_researcher_work_pairs": pub_checks, "authored": pub_ok, "rate": C.ratio(pub_ok, pub_checks)},
        "numerical_accuracy": {"checkable_numbers": num_checks, "matching_csv": num_ok, "rate": C.ratio(num_ok, num_checks),
                               "evidence_skipped_window_differs": window_skipped, "first_mismatches": num_fail},
    }


def run(raw_root: Path, prep: Path, runs: List[str]) -> Dict[str, Any]:
    g = load_graph(Path(prep))
    inputs = []
    per_run = {}
    for rn in runs:
        d = Path(raw_root) / rn
        inputs += [C.input_record(d / "results.jsonl"), C.input_record(d / "requests.jsonl")]
        per_run[rn] = analyse_run(d, g)
        per_run[rn].update(C.tag_computed("claims and cited evidence parsed from results.jsonl; IDs and numbers checked against the load CSVs",
                                          [C.label_path(d / "results.jsonl"), C.PREP_LABEL + "/nodes/*.csv", C.PREP_LABEL + "/edges/*.csv"]))
    for p in sorted((Path(prep) / "nodes").glob("*.csv")) + [Path(prep) / "edges" / "authored.csv", Path(prep) / "edges" / "coauthored_with.csv"]:
        inputs.append(C.input_record(p, Path(prep), with_hash=False))
    return {
        "schema": "scholarchain-p16-g4-answers.v1",
        "inputs": inputs,
        "input_held": C.OUTSIDE_LABEL + " (the load CSVs)",
        "per_run": per_run,
        "not_measurable_now": {k: C.tag_not_measurable(v) for k, v in NOT_MEASURABLE.items()},
        "live_answer_window": LIVE_WINDOW,
        "limits": ["D1 asked one question repeatedly (the smoke-test default question); answer-quality rates describe that one question only.",
                   "The verifier statuses are the system's own; claim support rate measures agreement with its verifier, not with an independent judge.",
                   "The D1 runs queried the Neptune graph loaded from <prep-dir>; node properties there describe the full Phase 6 graph."],
    }


def emit_rating_sheet(raw_root: Path, runs: List[str], seed: int, n: int = 20) -> Tuple[List[Dict[str, Any]], List[str]]:
    pool = []
    for rn in runs:
        for a in _answers(Path(raw_root) / rn / "results.jsonl"):
            pool.append((rn, a))
    pool.sort(key=lambda x: (x[0], x[1]["level"] or 0, x[1]["req"] or ""))
    rng = random.Random(seed)
    pick = sorted(rng.sample(range(len(pool)), min(n, len(pool))))
    rows = []
    for k, i in enumerate(pick, 1):
        rn, a = pool[i]
        res = a["result"]
        claims = res.get("claims") or []
        bundle = res.get("evidenceBundle") or {}
        evs = {e.get("evidenceId"): e for e in (bundle.get("deterministicEvidence") or []) + (bundle.get("semanticContext") or [])}
        ents = sorted({x for c in claims for e in (c.get("evidenceIds") or []) if e in evs for x in _ev_ids(evs[e])})
        rows.append({
            "cited_entity_ids": "; ".join(ents),
            "item": f"R{k:02d}", "run": rn, "req": a["req"], "concurrency_level": a["level"],
            "question": res.get("question") or "", "status": res.get("status") or "",
            "abstention_reason": ((res.get("abstention") or {}).get("reason")) or "",
            "answer_text": (res.get("answer") or "").replace("\r", " "),
            "claim_status_labels": "; ".join(f"{c.get('claimId')}={c.get('verificationStatus')}" for c in claims),
            "cited_ids": "; ".join(sorted({i for c in claims for i in (c.get("evidenceIds") or [])})),
            "usefulness_1_to_5": "", "clarity_1_to_5": "", "notes": "",
        })
    cols = ["item", "run", "req", "concurrency_level", "question", "status", "abstention_reason", "answer_text",
            "claim_status_labels", "cited_ids", "cited_entity_ids", "usefulness_1_to_5", "clarity_1_to_5", "notes"]
    return rows, cols
