#!/usr/bin/env python3
"""Derivation for experiment E (retrieval modes). Owner: experiment-engineer. Stdlib only.

  python3 -I experiments/analysis/derive_retrieval_modes.py --raw <raw run dir> [--out DIR]
      [--manifest-file F] [--benchmark-file F]
  python3 -I experiments/analysis/derive_retrieval_modes.py --self-test

Reads the raw run (run-meta.json, graph.jsonl, vectors.jsonl, embeddings.jsonl, probe.json,
outcome.json) and the labels of the committed question set. The labels are trusted only through
the chain recorded in the raw run: sha256(manifest file) must equal run-meta.json manifest_sha256,
and sha256(question set) must equal that manifest's parameters.question_set_sha256. When the
working-tree manifest has changed since the run, pass --manifest-file (for example the runner's
copy <data root>/experiments/<id>/<stamp>/manifest.json); --benchmark-file likewise.

Per in-scope question and mode (graph_only, vector_only, fused_rrf):
  - ranked list: results in returned order, the seed removed, deduplicated by ID (best rank kept;
    for vectors, chunks of one researcher collapse to one entry), uncitable hits dropped;
  - fused_rrf: reciprocal rank fusion, score(d) = sum over input lists of 1 / (k + rank), k from
    the manifest (60), ties broken by ID ascending; inputs are the modes available for the question
    (a topic: or inst: seed has no graph list, so fused equals vector order there; recorded);
  - recall@K, nDCG@K (graded gain 2^g - 1 where relevance_grades exist, binary otherwise), MRR,
    hit@1, precision@K only where labels_complete is true;
  - a row with status error counts as an empty list (metric 0); not_run and not_applicable are
    excluded from that mode and counted.
Aggregates: mean with a seeded bootstrap 95% CI over questions, coverage (share of questions with a
non-empty list), paired bootstrap CIs of fused minus each single mode, graph/vector top-10 Jaccard,
latency (sc stats_common.describe), Voyage tokens, error counts, and the same metrics by type group
(collaborator labels come from the COAUTHORED_WITH edges the graph route ranks: graph_only there is a
correctness check, not comparative evidence).

Outputs (create-only), next to the raw run (stats_common.default_out): summary.json,
per-question.csv, tables.md, provenance.json. No plain hash other than the sha256 of raw and
derived files is written (the hex allowlist's derived rule).
"""

from __future__ import annotations

import argparse
import hashlib
import json
import math
import random
import sys
import tempfile
from pathlib import Path
from typing import Any, Dict, List, Optional, Sequence, Tuple

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))
import stats_common as S  # noqa: E402

MODES = ("graph_only", "vector_only", "fused_rrf")
IN_SCOPE_TYPES = ("collaborator", "community", "topic", "institution")
BOOT = 2000


# ---------------------------------------------------------------- ranking and metrics


def clean_list(ids: Sequence[Optional[str]], seed: Optional[str]) -> List[str]:
    """Order kept; None (uncitable) and the seed dropped; duplicates collapse to the best rank."""
    out: List[str] = []
    seen = set()
    for i in ids:
        if not i or i == seed or i in seen:
            continue
        seen.add(i)
        out.append(i)
    return out


def rrf(lists: Sequence[Sequence[str]], k: int) -> List[str]:
    score: Dict[str, float] = {}
    for lst in lists:
        for r, d in enumerate(lst, start=1):
            score[d] = score.get(d, 0.0) + 1.0 / (k + r)
    return sorted(score, key=lambda d: (-score[d], d))


def recall_at(lst: Sequence[str], rel: Sequence[str], k: int) -> float:
    return len(set(lst[:k]) & set(rel)) / len(rel) if rel else 0.0


def precision_at(lst: Sequence[str], rel: Sequence[str], k: int) -> float:
    return len(set(lst[:k]) & set(rel)) / k


def ndcg_at(lst: Sequence[str], rel: Sequence[str], k: int, grades: Optional[Dict[str, int]] = None) -> float:
    def gain(d: str) -> float:
        if d not in rel:
            return 0.0
        g = grades.get(d, 1) if grades else 1
        return float(2 ** g - 1)

    dcg = sum(gain(d) / math.log2(i + 2) for i, d in enumerate(lst[:k]))
    ideal = sorted((gain(d) for d in rel), reverse=True)[:k]
    idcg = sum(g / math.log2(i + 2) for i, g in enumerate(ideal))
    return dcg / idcg if idcg > 0 else 0.0


def mrr(lst: Sequence[str], rel: Sequence[str]) -> float:
    for i, d in enumerate(lst, start=1):
        if d in rel:
            return 1.0 / i
    return 0.0


def question_metrics(lst: Sequence[str], q: Dict[str, Any], ks: Sequence[int]) -> Dict[str, Any]:
    rel = list(q.get("relevant") or [])
    grades = q.get("relevance_grades") if isinstance(q.get("relevance_grades"), dict) else None
    out: Dict[str, Any] = {"n_results": len(lst), "covered": bool(lst), "mrr": mrr(lst, rel),
                           "hit_at_1": 1.0 if lst and lst[0] in rel else 0.0}
    for k in ks:
        out[f"recall_at_{k}"] = recall_at(lst, rel, k)
        out[f"ndcg_at_{k}"] = ndcg_at(lst, rel, k, grades)
        if q.get("labels_complete") is True:
            out[f"precision_at_{k}"] = precision_at(lst, rel, k)
    return out


def boot_mean(xs: Sequence[float], seed: int) -> Dict[str, Any]:
    xs = [float(x) for x in xs]
    n = len(xs)
    if n == 0:
        return {"n": 0, "mean": None, "ci95": None}
    m = sum(xs) / n
    if n < 2:
        return {"n": n, "mean": round(m, 6), "ci95": None}
    rng = random.Random(seed)
    bs = sorted(sum(xs[rng.randrange(n)] for _ in range(n)) / n for _ in range(BOOT))
    return {"n": n, "mean": round(m, 6), "ci95": [round(S.nearest_rank(bs, 2.5), 6), round(S.nearest_rank(bs, 97.5), 6)]}


def jaccard(a: Sequence[str], b: Sequence[str]) -> Optional[float]:
    sa, sb = set(a), set(b)
    return len(sa & sb) / len(sa | sb) if (sa | sb) else None


# ---------------------------------------------------------------- derivation core


def per_question(raw: Path, bench: Dict[str, Any], params: Dict[str, Any]) -> Tuple[List[Dict[str, Any]], Dict[str, Any]]:
    """The ranked lists and metrics per question and mode; plus the bookkeeping."""
    ks = [int(k) for k in params.get("metric_k") or [5, 10]]
    rrf_k = int((params.get("fusion") or {}).get("k", 60))
    graph = {r["question_id"]: r for r in S.read_jsonl(raw / "graph.jsonl")}
    vec = {r["question_id"]: r for r in S.read_jsonl(raw / "vectors.jsonl")}
    rows: List[Dict[str, Any]] = []
    book: Dict[str, Any] = {"excluded": {m: {} for m in MODES}, "errors": {m: {} for m in MODES}, "fused_inputs": {}, "overlap_top10": {}}
    for q in bench.get("questions") or []:
        if q.get("type") not in IN_SCOPE_TYPES:
            continue
        qid, seed = q["id"], q.get("seed_node_id")
        lists: Dict[str, Optional[List[str]]] = {}
        for mode, src, key in (("graph_only", graph, "items"), ("vector_only", vec, "hits")):
            r = src.get(qid)
            st = r.get("status") if r else "missing"
            if st == "ok":
                ids = [it.get("node_id") if key == "items" else it.get("result_id") for it in r.get(key) or []]
                lists[mode] = clean_list(ids, seed)
            elif st == "error":
                lists[mode] = []
                kind = r.get("kind") or r.get("stage") or "error"
                book["errors"][mode][kind] = book["errors"][mode].get(kind, 0) + 1
            else:
                lists[mode] = None
                book["excluded"][mode][st] = book["excluded"][mode].get(st, 0) + 1
        inputs = [m for m in ("graph_only", "vector_only") if lists[m] is not None]
        book["fused_inputs"][qid] = inputs
        lists["fused_rrf"] = rrf([lists[m] for m in inputs], rrf_k) if inputs else None  # type: ignore[misc]
        if lists["fused_rrf"] is None:
            book["excluded"]["fused_rrf"]["no input"] = book["excluded"]["fused_rrf"].get("no input", 0) + 1
        if lists["graph_only"] is not None and lists["vector_only"] is not None:
            book["overlap_top10"][qid] = jaccard(lists["graph_only"][:10], lists["vector_only"][:10])
        for mode in MODES:
            lst = lists[mode]
            if lst is None:
                continue
            row = {"question_id": qid, "type": q["type"], "mode": mode, "labels_complete": q.get("labels_complete"),
                   "n_relevant": len(q.get("relevant") or []), "fused_inputs": "+".join(inputs) if mode == "fused_rrf" else ""}
            row.update(question_metrics(lst, q, ks))
            rows.append(row)
    return rows, book


def aggregate(rows: List[Dict[str, Any]], ks: Sequence[int], seed: int) -> Dict[str, Any]:
    names = ["mrr", "hit_at_1"] + [f"{m}_at_{k}" for k in ks for m in ("recall", "ndcg")] + [f"precision_at_{k}" for k in ks]
    out: Dict[str, Any] = {}
    for mode in MODES:
        mr = [r for r in rows if r["mode"] == mode]
        d: Dict[str, Any] = {"n_questions": len(mr), "coverage": (sum(1 for r in mr if r["covered"]) / len(mr)) if mr else None}
        for nm in names:
            xs = [r[nm] for r in mr if nm in r]
            if xs or not nm.startswith("precision"):
                d[nm] = boot_mean(xs, seed)
        out[mode] = d
    return out


def paired(rows: List[Dict[str, Any]], a: str, b: str, metric: str, seed: int) -> Dict[str, Any]:
    A = {r["question_id"]: r[metric] for r in rows if r["mode"] == a}
    B = {r["question_id"]: r[metric] for r in rows if r["mode"] == b}
    common = sorted(set(A) & set(B))
    return boot_mean([A[q] - B[q] for q in common], seed)


def latency(raw: Path, seed: int) -> Dict[str, Any]:
    g = [r.get("ms") for r in S.read_jsonl(raw / "graph.jsonl") if r.get("status") in ("ok", "error")]
    e = [r.get("ms") for r in S.read_jsonl(raw / "embeddings.jsonl")]
    v = [r.get("ms") for r in S.read_jsonl(raw / "vectors.jsonl") if r.get("stage") == "query"]
    return {"graph_http_ms": S.describe([x for x in g if x is not None], seed),
            "voyage_http_ms": S.describe([x for x in e if x is not None], seed),
            "s3vectors_cli_wall_ms": S.describe([x for x in v if x is not None], seed),
            "note": "graph: HTTP round trip through API Gateway; Voyage: HTTP round trip; S3 Vectors: aws CLI wall time including process start (not comparable to in-service latency)"}


def probe_mapping(probe: Dict[str, Any]) -> Optional[Dict[str, Any]]:
    """The probe's graph mapping check (run.py probe step 3), as counts; None when the raw run
    predates it or the check did not run."""
    mc = probe.get("mapping_check")
    if not isinstance(mc, dict) or "checks" not in mc:
        return None
    return {"ids_total": mc.get("ids"), "ids_checked": mc.get("checked"), "ids_mapped": mc.get("mapped"),
            "first_unmapped": mc.get("first_unmapped"), "unmapped_by_kind": mc.get("unmapped_by_kind"),
            "graph_route_failures": mc.get("graph_route_failures"), "work_ids_not_checkable": len(mc.get("not_checkable") or [])}


def derive_core(raw: Path, out: Path, bench: Dict[str, Any], params: Dict[str, Any], seed: int, chain: Dict[str, Any]) -> Dict[str, Any]:
    ks = [int(k) for k in params.get("metric_k") or [5, 10]]
    rows, book = per_question(raw, bench, params)
    groups = {"collaborator": [r for r in rows if r["type"] == "collaborator"],
              "non_collaborator": [r for r in rows if r["type"] != "collaborator"]}
    emb = S.read_jsonl(raw / "embeddings.jsonl")
    probe = S.read_json(raw / "probe.json") or {}
    outcome = S.read_json(raw / "outcome.json") or {}
    ov = [x for x in book["overlap_top10"].values() if x is not None]
    summary = {
        "schema": "scholarchain-derived-retrieval-modes.v1",
        "raw_run": S.raw_label(raw),
        "inputs": S.inputs_manifest(raw),
        "label_chain": chain,
        "outcome": outcome.get("outcome"),
        "community_index": probe.get("community_index"),
        "probe_stop": probe.get("stop"),
        "probe_mapping": probe_mapping(probe),
        "mode": probe.get("mode"),
        "metric_k": ks,
        "fusion": {"method": "rrf", "k": int((params.get("fusion") or {}).get("k", 60)), "tie_break": "ID ascending"},
        "modes": aggregate(rows, ks, seed),
        "by_group": {g: aggregate(rs, ks, seed) for g, rs in groups.items()},
        "paired": {f"fused_rrf_minus_{b}": {m: paired(rows, "fused_rrf", b, m, seed) for m in ("recall_at_10", "ndcg_at_10") if 10 in ks}
                   for b in ("graph_only", "vector_only")},
        "overlap_top10_jaccard": {"per_question": book["overlap_top10"], "mean": boot_mean(ov, seed)},
        "excluded": book["excluded"],
        "errors": book["errors"],
        "fused_inputs": book["fused_inputs"],
        "latency": latency(raw, seed),
        "voyage_tokens": {"total": sum(r.get("tokens") or 0 for r in emb), "requests": len(emb)},
        "notes": [
            "Collaborator labels are the COAUTHORED_WITH neighbours the graph route ranks: graph_only on collaborator questions is a correctness check, not comparative evidence (benchmark threat 1).",
            "Topic and institution seeds are not traversable researcher nodes: no graph list, so fused_rrf equals vector_only order there (fused_inputs).",
            "precision@K is reported only for questions whose labels_complete is true.",
            "A mode row with status error counts as an empty list (0); not_run and not_applicable rows are excluded and counted under excluded.",
        ],
    }
    if "recall_at_10" not in summary["modes"]["graph_only"]:
        summary["notes"].append("metric_k has no 10: the manifest tolerances on *_at_10 are NOT COMPARABLE")
    S.make_out_dir(out)
    S.write_json(out / "summary.json", summary)
    cols = ["question_id", "type", "mode", "labels_complete", "n_relevant", "n_results", "covered", "fused_inputs", "mrr", "hit_at_1"] + \
        [f"{m}_at_{k}" for k in ks for m in ("recall", "ndcg", "precision")]
    S.write_csv(out / "per-question.csv", rows, cols)
    md = ["# E retrieval modes: " + S.raw_label(raw), "", S.prov_line(), "", f"community index: {(probe.get('community_index') or {}).get('chosen')} ({(probe.get('community_index') or {}).get('reason')})", "",
          f"probe mapping check: {summary['probe_mapping']}", ""]
    trows = []
    for g, agg in [("all", summary["modes"])] + list(summary["by_group"].items()):
        for mode in MODES:
            a = agg[mode]
            trows.append({"group": g, "mode": mode, "n": a["n_questions"], "coverage": a["coverage"],
                          "recall@10": (a.get("recall_at_10") or {}).get("mean"), "ndcg@10": (a.get("ndcg_at_10") or {}).get("mean"),
                          "mrr": a["mrr"]["mean"], "hit@1": a["hit_at_1"]["mean"]})
    md.append(S.md_table(trows, ["group", "mode", "n", "coverage", "recall@10", "ndcg@10", "mrr", "hit@1"]))
    md.append("\n" + "\n".join("- " + n for n in summary["notes"]) + "\n")
    S.write_text(out / "tables.md", "\n".join(md))
    S.finalize_derived(out, "experiments/analysis/derive_retrieval_modes.py", raw)
    return summary


def verify_chain(raw: Path, manifest_file: Optional[Path], benchmark_file: Optional[Path]) -> Tuple[Dict[str, Any], Dict[str, Any], Dict[str, Any], Dict[str, Any]]:
    meta = S.read_json(raw / "run-meta.json")
    if not isinstance(meta, dict):
        raise SystemExit("run-meta.json missing or unreadable")
    mf = manifest_file or (S.REPO / str(meta.get("manifest") or ""))
    if not mf.is_file():
        raise SystemExit("manifest file not found; pass --manifest-file")
    if S.sha256_file(mf) != meta.get("manifest_sha256"):
        raise SystemExit("sha256 of the manifest file differs from run-meta.json manifest_sha256; pass --manifest-file with the manifest the run used (the runner's copy manifest.json)")
    man = json.loads(mf.read_text(encoding="utf-8"))
    p = man.get("parameters") or {}
    bf = benchmark_file or (S.REPO / str(p.get("question_set_path") or ""))
    if not bf.is_file():
        raise SystemExit("question set file not found; pass --benchmark-file")
    if hashlib.sha256(bf.read_bytes()).hexdigest() != p.get("question_set_sha256"):
        raise SystemExit("sha256 of the question set differs from the manifest's question_set_sha256; pass --benchmark-file with the committed file")
    bench = json.loads(bf.read_text(encoding="utf-8"))
    chain = {"manifest": str(meta.get("manifest")), "manifest_matches_run_meta": True,
             "question_set": str(p.get("question_set_path")), "question_set_matches_manifest": True,
             "manifest_source": "--manifest-file" if manifest_file else "repository working tree",
             "question_set_source": "--benchmark-file" if benchmark_file else "repository working tree"}
    return meta, man, bench, chain


# ---------------------------------------------------------------- self-test


def _approx(a: float, b: float) -> bool:
    return abs(a - b) < 1e-4


def self_test() -> int:
    A, B, C, D = ("res:" + c * 32 for c in "abcd")
    checks: List[Tuple[bool, str]] = []
    f = rrf([[A, B, C], [C, A, D]], 60)
    checks.append((f == [A, C, B, D], "RRF order on a hand-computed case (a .032522, c .032266, b .016129, d .015873)"))
    checks.append((rrf([[B], [A]], 60) == [A, B], "RRF tie broken by ID ascending"))
    checks.append((rrf([[B, A]], 60) == [B, A], "RRF with one input keeps its order"))
    checks.append((_approx(recall_at([A, B, C], [A, C], 2), 0.5) and _approx(recall_at([A, B, C], [A, C], 3), 1.0), "recall@K"))
    checks.append((_approx(ndcg_at([B, A], [A], 2), 1 / math.log2(3)), "binary nDCG@2 = 0.6309"))
    checks.append((_approx(ndcg_at([A, B], [A, B], 2, {A: 1, B: 3}), (1 + 7 / math.log2(3)) / (7 + 1 / math.log2(3))), "graded nDCG@2 = 0.7098"))
    checks.append((_approx(mrr([B, A], [A]), 0.5) and mrr([B], [A]) == 0.0, "MRR"))
    qm = question_metrics([B, A], {"relevant": [A], "labels_complete": True}, [1])
    checks.append((qm["hit_at_1"] == 0.0 and _approx(qm["precision_at_1"], 0.0), "hit@1 and precision@1"))
    checks.append((clean_list([A, A, None, B, "res:" + "e" * 32], "res:" + "e" * 32) == [A, B], "seed excluded, duplicates and uncitable dropped"))
    em = question_metrics([], {"relevant": [A]}, [5])
    checks.append((em["recall_at_5"] == 0 and em["mrr"] == 0 and em["covered"] is False and "precision_at_5" not in em,
                   "an empty mode gives metric 0 and coverage false; no precision without complete labels"))
    bm = boot_mean([1.0, 0.0, 1.0, 1.0], 7)
    checks.append((bm["mean"] == 0.75 and bm["ci95"][0] <= 0.75 <= bm["ci95"][1] and boot_mean([1.0, 0.0, 1.0, 1.0], 7) == bm, "seeded bootstrap mean CI is deterministic"))

    # End to end on a synthetic raw run, then the tolerance paths through compare_runs.
    with tempfile.TemporaryDirectory() as td:
        tmp = Path(td)
        raw = tmp / "output" / "raw" / "e-selftest" / "20260101T000000Z-abc123"
        raw.mkdir(parents=True)
        q1 = {"id": "C01", "type": "collaborator", "seed_node_id": D, "window": None, "modes": ["graph", "vector", "fused"],
              "relevant": [A, B], "relevance_grades": {A: 3, B: 1}, "labels_complete": True, "label_provenance": {"x": 1}, "question": "q"}
        q2 = {"id": "T01", "type": "topic", "seed_node_id": "topic:" + "f" * 32, "window": None, "modes": ["vector", "fused"],
              "relevant": ["work:" + "1" * 32], "labels_complete": False, "label_provenance": {"x": 1}, "question": "t"}
        q3 = {"id": "A01", "type": "abstention", "seed_node_id": D, "window": None, "modes": ["answer"], "relevant": [], "labels_complete": None,
              "label_provenance": {"x": 1}, "question": "a"}
        bench = {"schema": "scholarchain-retrieval-benchmark.v1", "questions": [q1, q2, q3]}
        bfile = tmp / "bench.json"
        bfile.write_text(json.dumps(bench), encoding="utf-8")
        man = json.loads((S.REPO / "experiments" / "manifests" / "e-retrieval-modes-dev.json").read_text(encoding="utf-8"))
        man["parameters"]["question_set_sha256"] = S.sha256_file(bfile)
        mfile = tmp / "manifest.json"
        mfile.write_text(json.dumps(man), encoding="utf-8")
        S.write_json(raw / "run-meta.json", {"manifest": "experiments/manifests/e-retrieval-modes-dev.json", "manifest_sha256": S.sha256_file(mfile)})
        with open(raw / "graph.jsonl", "x", encoding="utf-8") as fh:
            fh.write(json.dumps({"question_id": "C01", "status": "ok", "ms": 10.0, "items": [{"node_id": A}, {"node_id": C}]}) + "\n")
            fh.write(json.dumps({"question_id": "T01", "status": "not_applicable"}) + "\n")
        with open(raw / "vectors.jsonl", "x", encoding="utf-8") as fh:
            fh.write(json.dumps({"question_id": "C01", "status": "ok", "stage": "query", "ms": 5.0,
                                 "hits": [{"result_id": D}, {"result_id": B}, {"result_id": B}, {"result_id": None}]}) + "\n")
            fh.write(json.dumps({"question_id": "T01", "status": "error", "stage": "query", "kind": "aws_cli", "ms": 5.0}) + "\n")
        with open(raw / "embeddings.jsonl", "x", encoding="utf-8") as fh:
            fh.write(json.dumps({"question_id": "C01", "ms": 3.0, "tokens": 9}) + "\n")
        S.write_json(raw / "probe.json", {"community_index": {"chosen": "researcher-profile-v1", "reason": "synthetic"}, "stop": None, "mode": "full",
                                          "mapping_check": {"ids": 2, "checked": 2, "mapped": 2, "first_unmapped": None, "unmapped_by_kind": {},
                                                            "graph_route_failures": 0, "checks": [{"id": A, "http_status": 200, "mapped": True},
                                                                                                  {"id": B, "http_status": 200, "mapped": True}],
                                                            "not_checkable": [{"id": "work:" + "1" * 32, "reason": "synthetic"}]}})
        S.write_json(raw / "outcome.json", {"outcome": "completed"})
        try:
            verify_chain(raw, None, bfile)
            checks.append((False, "a manifest whose sha256 differs from run-meta.json is refused"))
        except SystemExit:
            checks.append((True, "a manifest whose sha256 differs from run-meta.json is refused"))
        try:
            verify_chain(raw, mfile, tmp / "manifest.json")
            checks.append((False, "a question set whose sha256 differs from the manifest is refused"))
        except SystemExit:
            checks.append((True, "a question set whose sha256 differs from the manifest is refused"))
        meta, m2, b2, chain = verify_chain(raw, mfile, bfile)
        out = tmp / "output" / "derived" / "e-selftest" / raw.name
        summ = derive_core(raw, out, b2, m2["parameters"], int(m2["seed"]), chain)
        g, v, fz = (summ["modes"][m] for m in MODES)
        checks.append((g["n_questions"] == 1 and _approx(g["recall_at_10"]["mean"], 0.5), "graph_only: C01 recall@10 0.5; T01 not_applicable excluded"))
        checks.append((v["n_questions"] == 2 and _approx(v["recall_at_10"]["mean"], 0.25) and _approx(v["coverage"], 0.5),
                       "vector_only: seed removed, chunks deduped; error row counts as 0 and not covered"))
        checks.append((summ["fused_inputs"] == {"C01": ["graph_only", "vector_only"], "T01": ["vector_only"]}, "fused inputs recorded per question"))
        checks.append((_approx(fz["recall_at_10"]["mean"], 0.5) and summ["errors"]["vector_only"] == {"aws_cli": 1}, "fused_rrf over C01 and T01; error kinds counted"))
        checks.append(("precision_at_5" in g and "precision_at_5" in summ["by_group"]["collaborator"]["graph_only"], "precision only where labels are complete"))
        checks.append((summ["probe_mapping"] == {"ids_total": 2, "ids_checked": 2, "ids_mapped": 2, "first_unmapped": None, "unmapped_by_kind": {},
                                                 "graph_route_failures": 0, "work_ids_not_checkable": 1} and summ["mode"] == "full"
                       and probe_mapping({"stop": None}) is None, "probe mapping check carried into summary.json as counts (None for an older raw run)"))
        checks.append((all((out / n).is_file() for n in ("summary.json", "per-question.csv", "tables.md", "provenance.json")), "all derived outputs written"))
        try:
            derive_core(raw, out, b2, m2["parameters"], 1, chain)
            checks.append((False, "derived directory is create-only"))
        except FileExistsError:
            checks.append((True, "derived directory is create-only"))
        sys.path.insert(0, str(S.REPO / "experiments" / "collectors"))
        import compare_runs as CR  # noqa: E402
        import hex_allowlist as HX  # noqa: E402

        tols = man["reproduction"]["tolerances"]
        rep = CR.compare(tols, summ, json.loads(json.dumps(summ)))
        checks.append((rep["verdict"] == "REPRODUCIBLE" and len(rep["comparisons"]) >= len(tols), "every manifest tolerance path resolves in compare_runs (summary against itself: REPRODUCIBLE)"))
        fnd = HX.check_run(out, mode="derived", byte_hashes=HX.file_hashes(raw, out))
        checks.append((not fnd, f"hex allowlist (derived mode) finds nothing in the derived outputs ({len(fnd)} findings)"))
    for ok, msg in checks:
        print(("PASS " if ok else "FAIL ") + msg)
    return 0 if all(ok for ok, _ in checks) else 1


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--raw")
    ap.add_argument("--out")
    ap.add_argument("--manifest-file")
    ap.add_argument("--benchmark-file")
    ap.add_argument("--self-test", action="store_true")
    a = ap.parse_args()
    if a.self_test:
        return self_test()
    if not a.raw:
        raise SystemExit("--raw is required")
    raw = Path(a.raw).resolve()
    meta, man, bench, chain = verify_chain(raw, Path(a.manifest_file).resolve() if a.manifest_file else None,
                                           Path(a.benchmark_file).resolve() if a.benchmark_file else None)
    out = Path(a.out).resolve() if a.out else S.default_out(raw)
    s = derive_core(raw, out, bench, man.get("parameters") or {}, int(man.get("seed", 0)), chain)
    print(f"derived: {S.raw_label(raw)} -> {out.name} (outcome {s.get('outcome')})")
    return 0


if __name__ == "__main__":
    sys.exit(main())
