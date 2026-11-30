#!/usr/bin/env python3
"""Self-test of the Phase 16 offline evaluation on SYNTHETIC fixtures only. Owner: experiment-engineer.

  python3 -I experiments/evaluation/p16/selftest.py                  run the checks (reads fixtures/, writes only to a temp dir)
  python3 -I experiments/evaluation/p16/selftest.py --write-fixtures  (re)create fixtures/ (create-only: refuses if it exists)

No real input is read: every input is under experiments/evaluation/p16/fixtures/. Temporary
outputs go to tempfile.mkdtemp() (the session temp directory) and are removed at the end.
Exit 0 all checks pass, 1 any check fails.
"""

from __future__ import annotations

import hashlib
import json
import os
import shutil
import sys
import tempfile
from pathlib import Path
from typing import Any, Callable, Dict, List

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))
import common as C  # noqa: E402

FIX = HERE / "fixtures"
REL = "experiments/evaluation/p16/fixtures"


def h(n: int, prefix: str) -> str:
    return f"{prefix}:" + hashlib.md5(f"{prefix}{n}".encode()).hexdigest()


R1, R2, R3, R4 = (h(i, "res") for i in range(1, 5))
W1, W2, W3 = (h(i, "work") for i in range(1, 4))
E1, E2, E3, E4 = (h(i, "edge") for i in range(1, 5))
RUN = "run:" + "0" * 32
D1_RUNS = ["20261126T135950Z-749c1c", "20261126T141634Z-da4249"]
E_RUNS = ["20261128T211227Z-abd8b1", "20261128T212103Z-0f868b"]


def _w(p: Path, text: str) -> None:
    p.parent.mkdir(parents=True, exist_ok=True)
    with open(p, "x", encoding="utf-8", newline="\n") as f:
        f.write(text)


def _tsv(rows: List[List[Any]]) -> str:
    return "".join("\t".join(str(x) for x in r) + "\n" for r in rows)


def write_fixtures(root: Path) -> None:
    if root.exists():
        raise SystemExit("selftest: REFUSED: fixtures/ exists (create-only)")
    # ---- group 1: phase-05-like evidence
    p5 = root / "phase05"
    lab_cols = ["row_id", "split", "resolution_kind", "left_record_id", "right_record_id", "label", "label_notes"]
    dec_cols = ["row_id", "stratum", "resolution_kind", "match_path", "outcome", "left_record_id", "right_record_id"]
    rows = [  # row, split, kind, path, outcome, label
        ("rq-01", "held-out", "researcher-identity", "exact-id", "ACCEPTED", "same"),
        ("rq-02", "held-out", "researcher-identity", "exact-id", "REJECTED", "different"),
        ("rq-03", "held-out", "researcher-identity", "probabilistic", "ACCEPTED", "same"),
        ("rq-04", "held-out", "researcher-identity", "probabilistic", "ACCEPTED", "different"),
        ("rq-05", "held-out", "researcher-identity", "probabilistic", "UNRESOLVED", "same"),
        ("rq-06", "held-out", "researcher-identity", "exact-id", "CONFLICT", "different"),
        ("rq-07", "held-out", "researcher-identity", "probabilistic", "REJECTED", "unsure"),
        ("rq-08", "held-out", "researcher-identity", "deterministic-bibliographic", "REJECTED", "same"),
        ("rq-09", "calibration", "researcher-identity", "probabilistic", "ACCEPTED", "different"),
        ("rq-10", "held-out", "work", "deterministic-bibliographic", "ACCEPTED", "same"),
        ("rq-11", "held-out", "work", "exact-id", "REJECTED", "different"),
    ]
    _w(p5 / "review-queue-v1-labeled.tsv", _tsv([lab_cols] + [[r[0], r[1], r[2], f"mnt:l{r[0]}", f"mnt:r{r[0]}", r[5], ""] for r in rows]))
    _w(p5 / "review-queue-v1-decisions.tsv", _tsv([dec_cols] + [[r[0], "s-" + r[3], r[2], r[3], r[4], f"mnt:l{r[0]}", f"mnt:r{r[0]}"] for r in rows]))
    _w(p5 / "review-queue-v1-strata.tsv", _tsv([["stratum", "population"], ["s-exact-id", 10]]))
    rep = {"splits": {"held-out": 10, "calibration": 1},
           "heldOutResults": {
               "researcher-identity": {"overall": {"unweighted": {"labelled": 7, "confusion": {
                   "same": {"ACCEPTED": 2, "REJECTED": 1, "UNRESOLVED": 1, "CONFLICT": 0},
                   "different": {"ACCEPTED": 1, "REJECTED": 1, "UNRESOLVED": 0, "CONFLICT": 1}},
                   "precision": 2 / 3, "recall": 0.5, "decidedRecall": 2 / 3, "f1": 4 / 7, "coverage": 5 / 7}}},
               "work": {"overall": {"unweighted": {"labelled": 2, "confusion": {
                   "same": {"ACCEPTED": 1, "REJECTED": 0, "UNRESOLVED": 0, "CONFLICT": 0},
                   "different": {"ACCEPTED": 0, "REJECTED": 1, "UNRESOLVED": 0, "CONFLICT": 0}},
                   "precision": 0.5, "recall": 1, "decidedRecall": 1, "f1": 1, "coverage": 1}}}}}  # work precision deliberately wrong
    _w(p5 / "evaluation-report.json", json.dumps(rep, indent=2, sort_keys=True) + "\n")
    counts = {"researcher-identity": {"exact-id": {"ACCEPTED": 5, "REJECTED": 3, "UNRESOLVED": 0, "CONFLICT": 2},
                                      "deterministic-bibliographic": {"ACCEPTED": 4, "REJECTED": 1, "UNRESOLVED": 0, "CONFLICT": 0},
                                      "probabilistic": {"ACCEPTED": 1, "REJECTED": 10, "UNRESOLVED": 4, "CONFLICT": 0},
                                      "llm-adjudicated": {"ACCEPTED": 0, "REJECTED": 0, "UNRESOLVED": 1, "CONFLICT": 0}},
              "work": {"exact-id": {"ACCEPTED": 1, "REJECTED": 6, "UNRESOLVED": 0, "CONFLICT": 0},
                       "deterministic-bibliographic": {"ACCEPTED": 2, "REJECTED": 0, "UNRESOLVED": 0, "CONFLICT": 0},
                       "probabilistic": {"ACCEPTED": 0, "REJECTED": 0, "UNRESOLVED": 0, "CONFLICT": 0},
                       "llm-adjudicated": {"ACCEPTED": 0, "REJECTED": 0, "UNRESOLVED": 0, "CONFLICT": 0}}}
    _w(p5 / "run-report.json", json.dumps({"decisionsByKindPathOutcome": counts, "unresolvedRate": 5 / 40}, indent=2, sort_keys=True) + "\n")
    mpm = [["path_order", "resolution_kind", "match_path", "accepted", "rejected", "unresolved", "conflict", "total"]]
    for kind, paths in counts.items():
        for i, (mp, c) in enumerate(paths.items(), 1):
            mpm.append([i, kind, mp, c["ACCEPTED"], c["REJECTED"], c["UNRESOLVED"], c["CONFLICT"], sum(c.values())])
    _w(p5 / "match-path-metrics.tsv", _tsv(mpm))
    _w(p5 / "blocking-recall.tsv", _tsv([["metric", "value"], ["silver-definition", "text"], ["fuzzy-path-silver-recall", "0.7"]]))

    # ---- group 2: a prep dir
    pr = root / "prep"
    rc = ":ID,:LABEL,displayName:String,maximumTeamWorksUri:String,metricsWindowStart:Int,metricsWindowEnd:Int,publicationCount:Long,distinctCoauthorCount:Long,sourceRunId:String\n"
    for i, r in enumerate((R1, R2, R3, R4), 1):
        rc += f'"{r}","RESEARCHER","Person {i}","s3://fixture-example/team#researcherId={r}",1000,2027,3,{4 + i},"{RUN}"\n'
    _w(pr / "nodes" / "researcher.csv", rc)
    wc = ":ID,:LABEL,title:String,sourceRunId:String\n"
    for w in (W1, W2, W3, W2):  # W2 twice: one duplicate node ID
        wc += f'"{w}","WORK","T","{RUN}"\n'
    _w(pr / "nodes" / "work.csv", wc)
    ac = ":ID,:START_ID,:END_ID,:TYPE,year:Int\n"
    for e, s_, t in ((h(11, "edge"), R1, W1), (h(12, "edge"), R2, W1), (h(13, "edge"), R3, W2), (h(14, "edge"), R1, "work:" + "f" * 32)):
        ac += f'"{e}","{s_}","{t}","AUTHORED",2020\n'
    _w(pr / "edges" / "authored.csv", ac)
    cc = ":ID,:START_ID,:END_ID,:TYPE,jointPublicationCount:Long,windowStart:Int,windowEnd:Int,representativeWorkIds:String,supportingWorksUri:String\n"
    for e, a, b, j in ((E1, R1, R2, 2), (E2, R1, R3, 1), (E3, R1, R2, 1)):
        form = "in" if e == E2 else "supp"  # E2's CSV cell holds the mapping's INPUT URI: must fail (F12)
        cc += f'"{e}","{a}","{b}","COAUTHORED_WITH",{j},1000,2027,"{W1}","s3://fixture-example/{form}#edgeId={e}"\n'
    _w(pr / "edges" / "coauthored_with.csv", cc)
    sup = "".join(json.dumps({"edgeId": e, "windowStart": 1000, "windowEnd": 2027, "inputSupportingWorksUri": f"s3://fixture-example/in#edgeId={e}",
                              "supportingWorksUri": f"s3://fixture-example/supp#edgeId={e}"}) + "\n" for e in (E1, E2, E3))
    _w(pr / "provenance" / "supporting-works-uri-mapping.jsonl", sup)
    team = "".join(json.dumps({"researcherId": r, "windowStart": 1000, "windowEnd": 2027, "inputMaximumTeamWorksUri": "x",
                               "maximumTeamWorksUri": f"s3://fixture-example/team#researcherId={r}"}) + "\n" for r in (R1, R2, R3, R4))
    _w(pr / "provenance" / "maximum-team-works-uri-mapping.jsonl", team)
    _w(pr / "rejected" / "rejected-records.jsonl", "")
    files = []
    counters = {}
    for sub in ("nodes", "edges"):
        for p in sorted((pr / sub).glob("*.csv")):
            n = len(C.read_csv(p))
            files.append({"path": f"{sub}/{p.name}", "sha256": "sha256:" + C.sha256_file(p), "rows": n})
            counters[f"written.{sub}/{p.name}"] = n
    _w(pr / "load-report.json", json.dumps({"files": files, "counters": counters, "rejectedRecordCount": 0, "exportRunId": RUN,
                                             "exportRoot": "s3://fixture-example/should-never-be-copied"}, indent=2, sort_keys=True) + "\n")

    # ---- repo-like tree for groups 3, 4, 5, 6
    rr = root / "repo"
    pq_cols = "question_id,type,mode,labels_complete,n_relevant,n_results,covered,fused_inputs,mrr,hit_at_1,recall_at_10,ndcg_at_10,precision_at_10\n"
    for k, run in enumerate(E_RUNS):
        vec_q1 = "0.0" if k == 0 else "0.2"
        pq = pq_cols + (f"Q1,collaborator,graph_only,True,4,4,True,,1.0,1.0,1.0,1.0,0.4\n"
                        f"Q1,collaborator,vector_only,True,4,4,True,,0.0,0.0,{vec_q1},0.0,0.0\n"
                        f"Q1,collaborator,fused_rrf,True,4,4,True,graph+vector,1.0,1.0,0.5,0.6,0.2\n"
                        f"Q2,topic,vector_only,False,2,2,True,,0.5,0.0,0.5,0.4,\n"
                        f"Q2,topic,fused_rrf,False,2,2,True,vector,0.5,0.0,0.5,0.4,\n")
        _w(rr / "derived/e-retrieval-modes-dev" / run / "per-question.csv", pq)
        vm = (0.0 + 0.5) / 2 if k == 0 else (0.2 + 0.5) / 2
        summ = {"modes": {"graph_only": {"recall_at_10": {"mean": 1.0}}, "vector_only": {"recall_at_10": {"mean": vm}},
                          "fused_rrf": {"recall_at_10": {"mean": 0.5}}}, "community_index": "fixture", "outcome": "completed"}
        _w(rr / "derived/e-retrieval-modes-dev" / run / "summary.json", json.dumps(summ, indent=2, sort_keys=True) + "\n")
    _w(rr / "derived/e-retrieval-modes-dev" / E_RUNS[1] / "reproduction-20261128T211227Z-abd8b1-20261128T212103Z-0f868b.json",
       json.dumps({"verdict": "REPRODUCIBLE", "comparisons": []}) + "\n")
    _w(rr / "benchmark.json", json.dumps({"schema": "fixture-benchmark", "version": "0.0.1", "status": "FIXTURE"}) + "\n")

    def ev(eid: str, kind: str, subjects: List[str], facts: Dict[str, Any], src: List[str], cls: str = "deterministic") -> Dict[str, Any]:
        return {"evidenceId": eid, "kind": kind, "class": cls, "subjects": subjects, "sourceRecordIds": src, "facts": facts, "window": "1000-2027"}

    answers = [
        {"req": "L1-V0-1", "level": 1, "status": "ANSWERED", "answer": "Person 1 ranks 1st (value 5).",
         "claims": [{"claimId": "clm:1", "verificationStatus": "VERIFIED", "evidenceIds": ["evd:rank", "evd:met"], "text": "Person 1 ranks 1st (unique; value 5)."}],
         "ev": [ev("evd:rank", "ranking", [R1], {"metric": "distinct-coauthor-count", "value": 5}, [R1, RUN]),
                ev("evd:met", "metric", [R1], {"publicationCount": 3, "distinctCoauthorCount": 6}, [R1, RUN])]},
        {"req": "L1-V0-2", "level": 1, "status": "ABSTAINED", "answer": "", "abstention": {"reason": "PLAN_INVALID"}, "claims": [], "ev": []},
        {"req": "L4-V0-1", "level": 4, "status": "ANSWERED", "answer": "excerpt hidden",
         "claims": [{"claimId": "clm:3", "verificationStatus": "DATASET_EXCERPT_UNVERIFIED", "evidenceIds": ["evd:sem"], "text": "[hidden]"}],
         "ev": [ev("evd:sem", "semantic-context", [], {"entityId": "work:" + "e" * 32}, ["work:" + "e" * 32], cls="semantic")]},
        {"req": "L4-V1-1", "level": 4, "status": "ANSWERED", "answer": "Person 1 and Person 2 coauthored T.",
         "claims": [{"claimId": "clm:4", "verificationStatus": "VERIFIED", "evidenceIds": ["evd:pair"], "text": "Person 1 and Person 2 coauthored."}],
         "ev": [ev("evd:pair", "coauthor", [R1, R2], {}, [W1])]},
    ]
    for k, run in enumerate(D1_RUNS):
        res_lines, req_lines = [], []
        for i, a in enumerate(answers):
            result = {"status": a["status"], "answer": a["answer"], "question": "Which two researchers coauthored?", "claims": a["claims"],
                      "abstention": a.get("abstention"),
                      "evidenceBundle": {"deterministicEvidence": [e for e in a["ev"] if e["class"] == "deterministic"],
                                         "semanticContext": [e for e in a["ev"] if e["class"] == "semantic"]}}
            res_lines.append(json.dumps({"req": a["req"], "level": a["level"], "body": {"result": result}}, sort_keys=True))
            req_lines.append(json.dumps({"req": a["req"], "level": a["level"], "final": "answered", "question_index": 0,
                                         "e2e_ms_from_admit": 1000.0 * (i + 1) + 100 * k}, sort_keys=True))
        req_lines.append(json.dumps({"req": "L4-V2-1", "level": 4, "final": "abandoned_throttled", "question_index": 0, "e2e_ms_from_admit": None}))
        base = rr / "rawruns/d1-query-load-1task-dev" / run
        _w(base / "results.jsonl", "\n".join(res_lines) + "\n")
        _w(base / "requests.jsonl", "\n".join(req_lines) + "\n")
    _w(rr / "derived/d1-query-load-1task-dev" / D1_RUNS[1] / "summary.json", json.dumps({"levels": {"1": {"admitted_rps": 0.2}}}) + "\n")
    _w(rr / "derived/d1-query-load-1task-dev" / D1_RUNS[0] / "summary.json",
       json.dumps({"levels": {"1": {"admitted_rps": 0.1, "error_rate": 0.0, "latency_from_admit_ms": {"p50": 1000.0, "p95": 2000.0}},
                              "4": {"admitted_rps": 0.4, "error_rate": 0.0}},
                   "cost_estimate": {"total_usd": 0.25, "prices_used": {"nat_usd_per_hour": 0.045}},
                   "cluster_note": "j-FIXTURE strings are never harvested"}, indent=2, sort_keys=True) + "\n")
    _w(rr / "docs/agent-runs/phase-15/human-gate.md",
       "Billing as of a day: AWS 21.58 USD (forecast 22.30), Anthropic API 2.33 USD, Voyage 0 USD (tokens). Total about 23.91 USD.\nD2: no scale-out in either run.\n")
    _w(rr / "docs/agent-runs/phase-08/vector-ingestion-evidence.md",
       "- elapsedSeconds 36.89, documentsPerSecond 5.42.\n- Dry run, LOCAL/FIXTURE: elapsedSeconds 2.88\n")
    ar = rr / "docs/agent-runs"
    _w(ar / "phase-01/agent-report.md", "STATUS: BLOCKED-ON\nOWNER: build-engineer\nMANUAL ACTION REQUIRED: push main\nagent-fence: BLOCKED for agent x\n")
    _w(ar / "phase-01/storage-engineer-report.md", "STATUS: COMPLETE\nMANUAL ACTION REQUIRED: none\ndangerous-command-guard: BLOCKED by floor\n")
    _w(ar / "phase-02/repair-01.md", "repair notes\n")
    _w(ar / "phase-02/human-gate.md", "The human rewrote section 3.\n")
    _w(ar / "phase-05/repair-commands-and-exit-codes.txt", "not a repair report (F18)\n")
    _w(ar / "phase-05/review-queue-v1-labeling-guide.md", "not a review (F18)\n")
    # Real-format review excerpts (short lines copied from docs/agent-runs, phases 10-13).
    _w(ar / "phase-10/review-and-fixes.md", "--- Round 1: REQUEST CHANGES (0 blocker, 2 major, 10 minor) ---\n    - Final verdict: APPROVE.\n")
    _w(ar / "phase-11/code-reviewer-report.md", "STATUS: COMPLETE. Final verdict: APPROVE.\n"
       "The reviews used high, medium, low and trivial. Status is as of the end of Phase 11, including the human's decisions.\n"
       "  MANUAL ACTION REQUIRED: (as raised in the reviews; the human's later outcomes are in agent-report.md)\n")
    _w(ar / "phase-12/code-reviewer-report.md", "    | 1 | Terraform IAM and exposure | REQUEST CHANGES, no blockers: S1 to S4 should-fix, N1 to N9, unverified risks (a) to (e) |\n")
    _w(ar / "phase-13/code-reviewer-report.md", "## Verdict\nREQUEST_CHANGES. No code defect blocks the change. One process item (F1) and several should-fix items.\n")

    # ---- group 7: real sbt console excerpts (the build forks tests, so only per-suite lines exist)
    real = (C.REPO / "docs/agent-runs/phase-03/sbt-check-final.txt").read_text(encoding="utf-8", errors="replace").splitlines()[19:35]
    real += (C.REPO / "docs/agent-runs/phase-05/phase-05-evidence/repair-11-logs/sbt-check.log").read_text(encoding="utf-8", errors="replace").splitlines()[97:115]
    _w(root / "sbt-check-real-excerpt.txt", "\n".join(real) + "\n")
    _w(root / "sbt-check-real-excerpt.exit", "0\n")
    # Constructed in the same format (no failing real log is in the repository): one failing spark suite.
    _w(root / "sbt-check-constructed-failure.txt",
       "Test run scholarchain.spark.phase6.Round3AlgorithmsSuite started\n"
       "Test run scholarchain.spark.phase6.Round3AlgorithmsSuite finished: 1 failed, 0 ignored, 3 total 0.2s\n")
    _w(root / "junit/modules/spark/target/test-reports/TEST-scholarchain.spark.phase6.GraphAlgorithmsSuite.xml",
       '<?xml version="1.0" encoding="UTF-8"?>\n<testsuite name="scholarchain.spark.phase6.GraphAlgorithmsSuite" tests="2" failures="0">\n'
       '  <testcase classname="scholarchain.spark.phase6.GraphAlgorithmsSuite" name="components: two disjoint pairs, a singleton, and a 5-node chain" time="0.5"/>\n'
       '  <testcase classname="scholarchain.spark.phase6.GraphAlgorithmsSuite" name="coreness: K4" time="0.01"/>\n</testsuite>\n')
    _w(root / "junit/modules/spark/target/test-reports/TEST-scholarchain.spark.phase6.Round3AlgorithmsSuite.xml",
       '<?xml version="1.0" encoding="UTF-8"?>\n<testsuite name="scholarchain.spark.phase6.Round3AlgorithmsSuite" tests="3" failures="1">\n'
       '  <testcase classname="scholarchain.spark.phase6.Round3AlgorithmsSuite" name="communities: ties go to the smallest label, and reruns are identical" time="0.1"/>\n'
       '  <testcase classname="scholarchain.spark.phase6.Round3AlgorithmsSuite" name="bridges by hand: x joins two K4s; participation and cross-community degree" time="0.1"/>\n'
       '  <testcase classname="scholarchain.spark.phase6.Round3AlgorithmsSuite" name="shortest path: a cross-component pair is never reached" time="0.1"><failure message="boom"/></testcase>\n</testsuite>\n')

    # ---- the fixture manifest (same id; every input path points into fixtures/)
    man = {"schema": "scholarchain-experiment-manifest.v1", "id": "p16-offline-eval", "seed": 7,
           "parameters": {"prep_dir": f"{REL}/prep", "g1_evidence_dir": f"{REL}/phase05", "g2_sample_nodes": 3, "g2_sample_edges": 3,
                          "g3_derived_root": f"{REL}/repo/derived/e-retrieval-modes-dev", "g3_benchmark": f"{REL}/repo/benchmark.json",
                          "g4_raw_root": f"{REL}/repo/rawruns/d1-query-load-1task-dev", "g4_runs": D1_RUNS,
                          "g3_headline_runs": E_RUNS, "g3_excluded_runs": ["20261128T210849Z-cbd74e"],
                          "g5_repo_root": f"{REL}/repo", "g5_derived_root": "derived", "g5_raw_root": "rawruns",
                          "g5_sets": {"D1": {"experiment": "d1-query-load-1task-dev", "runs": D1_RUNS}},
                          "g6_runs_root": f"{REL}/repo/docs/agent-runs", "g6_git": False,
                          "group_seed_offsets": {"g1": 1, "g2": 2, "g3": 3, "g4": 4, "g5": 5, "g6": 6, "g7": 7, "rating": 40},
                          "rating_sheet_items": 3, "g6_hand_check_sample": 3}}
    _w(root / "manifest-fixture.json", json.dumps(man, indent=2, sort_keys=True) + "\n")


# --------------------------------------------------------------------- checks


class T:
    def __init__(self) -> None:
        self.fails: List[str] = []
        self.n = 0

    def ok(self, cond: bool, msg: str) -> None:
        self.n += 1
        print(("PASS " if cond else "FAIL ") + msg)
        if not cond:
            self.fails.append(msg)


def approx(a: Any, b: float) -> bool:
    return a is not None and abs(float(a) - b) < 1e-9


def main(argv: List[str]) -> int:
    if "--write-fixtures" in argv:
        write_fixtures(FIX)
        print(f"selftest: wrote {REL}")
        return 0
    if not FIX.is_dir():
        print("selftest: fixtures/ missing; run with --write-fixtures first", file=sys.stderr)
        return 1
    t = T()
    tmp = Path(tempfile.mkdtemp(prefix="p16-selftest-"))
    try:
        man = C.read_json(FIX / "manifest-fixture.json")
        P = man["parameters"]
        # ---- common
        t.ok(C.wilson(0, 0) is None, "wilson(0,0) is None")
        w = C.wilson(5, 10)
        t.ok(w is not None and abs(w[0] - 0.2366) < 1e-3 and abs(w[1] - 0.7634) < 1e-3, "wilson(5,10) = [0.237, 0.763]")
        b1, b2 = C.boot_mean_ci([1, 2, 3, 4], 3), C.boot_mean_ci([1, 2, 3, 4], 3)
        t.ok(b1 == b2 and approx(b1["mean"], 2.5), "bootstrap mean is seeded and deterministic")
        t.ok(C.label_path(C.REPO / "x" / "y") == "x/y" and C.label_path(Path("/nonexistent-root/q")) == "<outside>/q", "paths are repo-relative or <outside>")

        # ---- group 1
        import g1_entity_resolution as G1
        r1 = G1.run(C.REPO / P["g1_evidence_dir"], 1)
        rs = r1["held_out_results"]["researcher-identity"]
        t.ok(rs["labelled_rows"] == 7 and rs["unsure_rows"] == 1, "G1 researcher: 7 labelled, 1 unsure, calibration excluded")
        o = rs["overall"]
        t.ok(approx(o["precision"], 2 / 3) and approx(o["recall"], 0.5) and approx(o["decided_recall"], 2 / 3) and approx(o["coverage"], 5 / 7),
             "G1 researcher precision 2/3, recall 1/2, decided recall 2/3, coverage 5/7")
        t.ok(approx(o["f1"], 4 / 7), "G1 F1 = 4/7")
        t.ok(o["precision_wilson95"] is not None, "G1 overall carries a Wilson interval")
        t.ok(rs["by_match_path"]["exact-id"]["precision_wilson95"] is None, "G1 exact-id interval not quoted (identifier-shared labels)")
        t.ok(rs["by_match_path"]["probabilistic"]["recall_wilson95"] is not None, "G1 probabilistic interval quoted")
        mism = {m["where"] for m in r1["cross_check_evaluation_report"]["mismatches"]}
        t.ok("work.overall.precision" in mism and "researcher-identity.overall.precision" not in mism, "G1 cross-check reports the planted mismatch only where planted")
        pop = r1["population_decision_counts"]
        t.ok(pop["unresolved_rate_matches_run_report"] and all(x["match"] for x in pop["match_path_metrics_tsv_vs_run_report"]), "G1 decision counts agree with run-report and the TSV")
        t.ok(not r1["join"]["record_id_mismatches"] and not r1["join"]["rows_only_in_labels"], "G1 join is clean")

        # ---- group 7 parser (feeds group 2): real sbt excerpts, forked-test format
        import g7_repro as G7
        sb = G7.parse_sbt((FIX / "sbt-check-real-excerpt.txt").read_text(), "fixture", 0, G7.parse_junit(FIX / "junit"))
        core, er = sb["per_module"].get("core", {}), sb["per_module"].get("entity-resolution", {})
        t.ok(core.get("suites") == 5 and core.get("total") == 182 and core.get("failed") == 0, "G7 parse (real excerpt): core 5 suites, 182 tests, 0 failed")
        t.ok(er.get("suites") == 6 and er.get("total") == 68, "G7 parse (real excerpt): package er -> entity-resolution, 6 suites, 68 tests")
        t.ok(sb["suites_started_not_finished"] == ["scholarchain.core.StableIdSuite"], "G7 parse: a suite started but not finished is listed")
        t.ok(sb["build_passed"] is True and "0.065s" not in json.dumps(sb), "G7 parse: exit 0 -> passed; durations dropped")
        sf = G7.parse_sbt((FIX / "sbt-check-constructed-failure.txt").read_text(), "fixture", 1)
        t.ok(sf["per_module"]["spark"]["failed"] == 1 and sf["build_passed"] is False, "G7 parse (constructed, same format): a failed suite counted")
        t.ok(G7.parse_sbt("", "x", "timeout")["build_passed"] is False, "G7 parse: a timeout exit is a failed build")
        t.ok(len(sb["tests"]) == 5 and sum(1 for x in sb["tests"] if x["status"] == "failed") == 1, "G7 JUnit XML: 5 per-test results, 1 failed")

        # ---- group 2
        import g2_graph as G2
        sys.path.insert(0, str(C.REPO / "experiments" / "collectors"))
        import redact as R
        keyf = tmp / "keydir" / "test.key"
        key = R.load_key(keyf, create=True)
        r2 = G2.run(C.REPO / P["prep_dir"], 2, 3, 3, sb, key)
        t.ok(r2["csv_checksums_vs_load_report"]["all_match"], "G2 CSV sha256 match load-report")
        t.ok(all(x["hmac_sha256"] and "sha256" not in x for x in r2["inputs"]), "G2 prep files pinned by HMAC only (no plain sha256)")
        t.ok(r2["referential_integrity"]["dangling_end"] == 1 and r2["referential_integrity"]["dangling_start"] == 0, "G2 one dangling edge end")
        t.ok(r2["duplicates"]["duplicate_node_ids"] == 1 and r2["duplicates"]["duplicate_start_end_type_window"] == 1, "G2 one duplicate node ID and one duplicate edge key")
        t.ok(r2["orphans_by_label"]["RESEARCHER"]["orphans"] == 1, "G2 one orphan researcher")
        ca = r2["coauthor_edge_support"]
        t.ok(ca["supported_by_shared_authored_work"] == 2 and ca["coauthored_with_edges"] == 3, "G2 coauthor support 2 of 3")
        t.ok(ca["shared_work_count_at_least_jointPublicationCount"] == 1, "G2 shared >= jointPublicationCount 1 of 3 (subset effect)")
        pa = r2["provenance_audit"]
        t.ok(pa["researcher_nodes_sampled"] == 3 and pa["researcher_nodes_mapping_checks_pass"] == 3, "G2 stratified audit: 3 RESEARCHER nodes, mapping checks pass")
        e2 = next(x for x in pa["edges"] if x["id"] == E2)
        t.ok(pa["coauthor_edges_mapping_checks_pass"] == 2 and e2["csv_uri_equals_mapping_input_uri_only"] and not e2["mapping_backed_checks_pass"],
             "G2 an input-URI-only match fails the mapping check (F12)")
        t.ok(pa["all_nodes_source_run_id_equals_load_report_export_run_id"] is True, "G2 sourceRunId equals exportRunId (boolean)")
        t.ok(pa["format_only"]["other_nodes"] == 3 and "what_is_checked" in pa, "G2 format-only checks reported separately")
        t.ok(G2.run(C.REPO / P["prep_dir"], 2, 3, 3, sb, key)["provenance_audit"] == pa, "G2 audit sample is seeded and deterministic")
        bm = r2["small_graph_algorithm_tests"]["by_metric"]
        t.ok(bm["component"]["result"] == "fail" and bm["k-core"]["result"] == "pass" and bm["path"]["failed"] == 1 and bm["bridge"]["result"] == "pass",
             "G2 spark JUnit tests mapped to metrics with pass/fail")
        t.ok(G2.bucket_literals(C.REPO / P["prep_dir"]) == ["fixture-example"], "G2 bucket literals collected in memory from load-report and provenance")
        t.ok("fixture-example" not in C.dumps(r2) and "s3://" not in C.dumps(r2), "G2 output carries no URI or bucket from the inputs")

        # ---- group 3
        import g3_retrieval as G3
        r3 = G3.run(C.REPO / P["g3_derived_root"], C.REPO / P["g3_benchmark"], 3, P["g3_headline_runs"], P["g3_excluded_runs"])
        a0 = r3["per_run"][E_RUNS[0]]["by_group"]["all"]
        t.ok(approx(a0["graph_only"]["recall_at_10"]["mean"], 1.0) and approx(a0["vector_only"]["recall_at_10"]["mean"], 0.25), "G3 recall@10 means per mode")
        t.ok(a0["vector_only"]["precision_at_10"]["n"] == 1, "G3 precision only over labels_complete rows")
        t.ok(approx(r3["run2_minus_run1"]["all"]["vector_only"]["recall_at_10"]["run2_minus_run1"], 0.1), "G3 run-2 minus run-1 delta")
        t.ok(not r3["cross_check_summary_json"]["mismatches"], "G3 means match the fixture summary.json")
        t.ok(r3["per_question_csv_byte_identical_across_runs"] is False and r3["excluded_runs"][0]["run"] == "20261128T210849Z-cbd74e",
             "G3 runs read from the manifest; per-question byte identity reported")

        # ---- group 4
        import g4_answers as G4
        r4 = G4.run(C.REPO / P["g4_raw_root"], C.REPO / P["prep_dir"], P["g4_runs"])
        q = r4["per_run"][D1_RUNS[0]]
        al = q["answer_level_support"]
        t.ok(q["claims"] == 3 and q["distinct_claim_ids"] == 3 and "claim_support_rate_wilson95" not in q, "G4 claims and distinct claim IDs; no per-claim Wilson interval")
        t.ok(al["answers_with_claims"] == 3 and al["answers_all_claims_verified"] == 2 and al["answers_no_claim_verified"] == 1 and approx(al["mean_per_answer_support_rate"], 2 / 3),
             "G4 answer-level support (answer is the unit)")
        t.ok(q["abstentions"] == 1 and q["abstentions_by_reason"] == {"PLAN_INVALID": 1}, "G4 abstentions by reason")
        ia = q["identifier_accuracy"]
        t.ok(ia["ids_checked"] == 5 and ia["ids_in_node_csvs"] == 4, "G4 identifier accuracy 4 of 5")
        t.ok(q["numerical_accuracy"]["checkable_numbers"] == 4 and q["numerical_accuracy"]["matching_csv"] == 3, "G4 numerical accuracy 3 of 4 checkable")
        rows, cols = G4.emit_rating_sheet(C.REPO / P["g4_raw_root"], P["g4_runs"], 9, 3)
        t.ok(len(rows) == 3 and all(r["usefulness_1_to_5"] == "" for r in rows) and "cited_entity_ids" in cols, "G4 rating sheet: blank ratings, entity ID column")
        try:
            G4.run(tmp / "nope", C.REPO / P["prep_dir"], P["g4_runs"])
            t.ok(False, "G4 fails on a missing input")
        except FileNotFoundError:
            t.ok(True, "G4 fails on a missing input")

        # ---- group 5
        import g5_performance as G5
        r5 = G5.run(C.REPO / P["g5_repo_root"], 5, P["g5_sets"], P["g5_derived_root"], P["g5_raw_root"])
        h_ = r5["measured_from_derived"]
        t.ok(any(x["json_path"] == "levels.1.latency_from_admit_ms.p50" and x["value"] == 1000.0 for x in h_), "G5 harvests p50 from a derived summary")
        t.ok(any(x["json_path"] == "cost_estimate.total_usd" and x["kind"].startswith("estimate") for x in h_), "G5 cost values labelled estimates")
        t.ok(not any("prices_used" in (x["json_path"] or "") for x in h_) and not any(isinstance(x["value"], str) for x in h_), "G5 skips price tables and strings")
        qf = {x["quote"]: x["found"] for x in r5["quoted"]}
        t.ok(qf.get("AWS 21.58 USD (forecast 22.30)") is True and qf.get("cycle 3 request at 58.7 s with no instance") is False, "G5 quotes verified verbatim")
        d1 = r5["d1_offline"]
        lv = d1["levels"]["4"]
        t.ok(lv["p50_ms_by_run"] == {D1_RUNS[0]: 3000.0, D1_RUNS[1]: 3100.0} and approx(lv["p50_run_to_run_spread_ms"], 100.0), "G5 D1 p50 per run per level and run-to-run spread")
        t.ok("all 10 requests asked one question" in d1["why_no_resampling_by_question"] and "bootstrap" not in json.dumps(d1["levels"]), "G5 states one question; no bootstrap")
        t.ok(lv["p99"]["tag"] == "not measurable now" and "mixes concurrency levels" in d1["all_levels_pooled"]["note"], "G5 p99 not estimable; pooled figure labelled")
        try:
            G5.run(C.REPO / P["g5_repo_root"], 5, {"D1": {"experiment": "missing-exp", "runs": ["r"]}}, P["g5_derived_root"], P["g5_raw_root"])
            t.ok(False, "G5 fails on a missing input")
        except FileNotFoundError:
            t.ok(True, "G5 fails on a missing input")

        # ---- group 6 (real-format review excerpts; cut metrics absent)
        import g6_factory as G6
        files = sorted(p for p in (C.REPO / P["g6_runs_root"]).rglob("*") if p.is_file())
        r6 = G6.run(C.REPO / P["g6_runs_root"], C.REPO, 6, 3, git=False, files=files)
        tt = r6["totals"]
        t.ok(tt == {"blocked_on": 1, "manual_actions": 2, "repair_files": 2}, f"G6 approximate totals: 1 BLOCKED-ON, 2 manual actions, 2 repair files (phase-05 .txt excluded) {tt}")
        t.ok(set(r6["cut"]) == {"first_pass_acceptance", "reviewer_findings_by_severity", "refusal_counts"} and "first_pass_acceptance" not in r6 and r6["label"] == "approximate",
             "G6 cut metrics are absent and named")
        t.ok(r6["per_agent"].get("build-engineer", {}).get("blocked_on") == 1, "G6 agent attribution by OWNER line")
        t.ok(r6["hand_check_sample"]["size"] == 3 and G6.run(C.REPO / P["g6_runs_root"], C.REPO, 6, 3, git=False, files=files)["hand_check_sample"] == r6["hand_check_sample"], "G6 hand-check sample seeded")

        # ---- scan
        import scan_outputs as SC
        leak = tmp / "leak"
        leak.mkdir()
        (leak / "a.txt").write_text("id 123456789012 here\nbucket s3://some-bucket/x\nhost abc.us-east-1.amazonaws.com\narn:aws:iam::x\nproj-data-000123-phase6\n")
        (leak / "b.txt").write_text("clean res:" + "a" * 32 + " count 744068 hash " + "1234567890123456" + "ab" * 24 + " float 0.123456789012 proj-dev-emr\n")
        res = SC.scan_paths([leak], [])
        rules_a = {f["rule"] for f in res["findings"] if f["file"] == "a.txt"}
        t.ok({"aws-account-id", "s3-uri", "aws-host", "arn", "bucket-like"} <= rules_a, "scan flags account ID, s3 URI, AWS host, ARN, bucket-like name")
        t.ok(not any(f["file"] == "b.txt" for f in res["findings"]), "scan passes IDs, counts, hex digests, floats (and misses proj-dev-emr without a literal)")
        t.ok(not SC.scan_paths([leak / "b.txt"], ["proj-dev-emr"])["clean"], "a literal closes the bucket-like gap (F7)")
        t.ok("123456789012" not in json.dumps(res), "scan never records the matched value")

        # ---- driver end to end: two stage subprocesses, scan with prep literals, pre-write gate, freeze into a temp dest
        import run as D
        os.environ["SCHOLARCHAIN_REDACTION_KEY_FILE"] = str(keyf)
        sbt_json = tmp / "sbt.json"
        C.write_json(sbt_json, sb)
        t.ok(D.check_inputs({"inputs": [{"path": "experiments/evaluation/p16/common.py", "sha256": "0" * 64}]}) != [], "manifest input checksum mismatch detected (F14)")
        rc_in = D.main(["all", "--manifest", str(FIX / "manifest-fixture.json"), "--run-id", "20261129T000000Z-abc123", "--scratch", str(C.REPO / "experiments" / "p16-x")])
        t.ok(rc_in == 3 and not (C.REPO / "experiments" / "p16-x").exists(), "driver refuses a scratch dir inside the repository (F16)")
        dest = tmp / "dest"
        rc = D.main(["all", "--manifest", str(FIX / "manifest-fixture.json"), "--run-id", "20261129T000000Z-abc123", "--scratch", str(tmp / "scr"),
                     "--sbt-summary", str(sbt_json), "--dest-root", str(dest)])
        rawd = dest / "raw" / "p16-offline-eval" / "20261129T000000Z-abc123"
        derd = dest / "derived" / "p16-offline-eval" / "20261129T000000Z-abc123"
        t.ok(rc == 0 and (rawd / "SHA256SUMS").is_file() and (derd / "tables.md").is_file() and (derd / "provenance.json").is_file(), f"driver all: frozen raw and derived (rc {rc})")
        det = C.read_json(rawd / "determinism.json") if (rawd / "determinism.json").is_file() else {}
        t.ok(det.get("verdict") == "BYTE-IDENTICAL" and det.get("files_compared") == 11, "two stages in separate processes (each with its own random hash seed) byte-identical")
        # N1: a stage that crashes before writing index.json (here: seed offsets missing from the manifest) must not freeze.
        bad_man = json.loads((FIX / "manifest-fixture.json").read_text())
        del bad_man["parameters"]["group_seed_offsets"]["g7"]
        (tmp / "bad-manifest.json").write_text(json.dumps(bad_man))
        dest_bad = tmp / "dest-bad"
        rc_crash = D.main(["all", "--manifest", str(tmp / "bad-manifest.json"), "--run-id", "20261129T000000Z-abc125", "--scratch", str(tmp / "scr3"),
                           "--dest-root", str(dest_bad)])
        t.ok(rc_crash == 1 and not dest_bad.exists() and not (tmp / "scr3" / "a" / "index.json").exists(),
             "N1: stages that crash before index.json lead to no freeze (exit 1, nothing written)")
        sj = C.read_json(rawd / "scan.json") if (rawd / "scan.json").is_file() else {}
        t.ok(sj.get("a", {}).get("extra_literals_supplied", 0) >= 1 and "fixture-example" not in json.dumps(sj), "scan used the prep bucket literal without recording it")
        texts = "".join(p.read_text() for d in (rawd, derd) if d.is_dir() for p in d.iterdir() if p.name != "run-meta.json")
        t.ok(texts and str(C.REPO) not in texts and "/Users/" not in texts and "fixture-example" not in texts, "no absolute path or bucket in any frozen file")
        del os.environ["SCHOLARCHAIN_REDACTION_KEY_FILE"]
        rc_nokey = D.main(["all", "--manifest", str(FIX / "manifest-fixture.json"), "--run-id", "20261129T000000Z-abc124", "--scratch", str(tmp / "scr2"), "--dest-root", str(dest)])
        t.ok(rc_nokey == 3, "driver refuses to freeze without the redaction key (prep pinning)")
        rcs = D.main(["rating-sheet", "--manifest", str(FIX / "manifest-fixture.json"), "--out", str(tmp / "sheet.csv"), "--rubric", str(tmp / "rubric.md")])
        t.ok(rcs == 0 and "distinct answer texts" in (tmp / "rubric.md").read_text(), "rating-sheet: rubric states the number of distinct answer texts")
        x, y = tmp / "cx", tmp / "cy"
        x.mkdir()
        y.mkdir()
        (x / "t.md").write_text("analysis code " + "a" * 40 + " (HEAD " + "b" * 40 + ", dirty=false)\nrow 1\n")
        (y / "t.md").write_text("analysis code " + "c" * 40 + " (HEAD " + "d" * 40 + ", dirty=false)\nrow 1\n")
        cd = G7.compare_dirs(x, y)
        t.ok(not cd["byte_identical"] and cd["identical_after_masking"], "G7 regen compare: byte difference only in analysis provenance is masked")
    finally:
        shutil.rmtree(tmp, ignore_errors=True)
    print(f"selftest: {t.n - len(t.fails)}/{t.n} passed")
    return 1 if t.fails else 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
