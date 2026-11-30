"""Group 2: graph correctness over the Neptune load files (input held outside the repo).

<prep-dir> = ~/scholarchain-data/neptune-prep-20261119/ (read-only). Files read: nodes/*.csv,
edges/*.csv, provenance/*.jsonl, rejected/*, load-report.json. Nothing else under the data root.

Output policy: counts, booleans, rates and graph IDs (res:/work:/ven:/inst:/topic:/edge:) only.
No URI, bucket, host or other field value of load-report.json or provenance/*.jsonl is copied out:
URIs are compared for equality and only the boolean is emitted.

Node properties (degree, component, coreness, community) describe the full graph, not this
subset, so they are NOT recomputed here; the small-graph algorithm checks come from the spark test
suites through the sbt summary mapper (map_spark_tests).
"""

from __future__ import annotations

import random
import re
from pathlib import Path
from typing import Any, Dict, List, Optional, Tuple

import common as C

ID_RE = re.compile(r"^(res|work|ven|inst|topic|edge):[0-9a-f]{32}$")
RUN_RE = re.compile(r"^run:(hmac-)?[0-9a-f]{32}$")
METRIC_KEYWORDS = [
    ("k-core", re.compile(r"k-?core|coreness", re.I)),
    ("bridge", re.compile(r"bridge", re.I)),
    ("community", re.compile(r"communit", re.I)),
    ("path", re.compile(r"shortest|path", re.I)),
    ("component", re.compile(r"component", re.I)),
    ("degree", re.compile(r"degree", re.I)),
]
SUITE_METRIC = [("KCore", "k-core"), ("Bridges", "bridge"), ("Communities", "community"), ("ShortestPaths", "path"), ("ConnectedComponents", "component")]
SPARK_SUITES = re.compile(r"(GraphAlgorithmsSuite|Round3AlgorithmsSuite|CoauthorGraphSuite|KCore|Bridges|Communities|ShortestPaths|ConnectedComponents)")


def _csvs(prep: Path, sub: str) -> List[Path]:
    return sorted((prep / sub).glob("*.csv"))


def prep_files(prep: Path) -> List[Path]:
    prep = Path(prep)
    return (sorted((prep / "nodes").glob("*.csv")) + sorted((prep / "edges").glob("*.csv")) + sorted((prep / "provenance").glob("*.jsonl"))
            + sorted(p for p in (prep / "rejected").glob("*") if p.is_file()) + [prep / "load-report.json"])


def bucket_literals(prep: Path) -> List[str]:
    """In memory only (human decision 3): the bucket host of every s3:// value in load-report.json
    and provenance/*.jsonl. The caller passes them to the scan as literals; never printed or written."""
    rx = re.compile(r"s3[an]?://([A-Za-z0-9.\-_]+)")
    found = set()
    prep = Path(prep)
    for p in [prep / "load-report.json"] + sorted((prep / "provenance").glob("*.jsonl")):
        with open(p, encoding="utf-8") as fh:
            for line in fh:
                found.update(rx.findall(line))
    return sorted(x for x in found if len(x) >= 6)


def prep_pins(prep: Path, key: Optional[bytes]) -> List[Dict[str, Any]]:
    """Keyed pin of every prep file (human decision 4): HMAC-SHA256 under the data-root redaction key
    (experiments/collectors/redact.py hmac_file). A plain sha256 is never written for these files."""
    import sys
    sys.path.insert(0, str(C.REPO / "experiments" / "collectors"))
    import redact as R  # experiments/collectors/redact.py
    out = []
    for p in prep_files(prep):
        out.append({"path": C.label_path(p, prep), "bytes": p.stat().st_size, "held": C.OUTSIDE_LABEL,
                    "hmac_sha256": R.hmac_file(key, p) if key else None})
    return out


def run(prep: Path, seed: int, sample_nodes: int = 30, sample_edges: int = 30, sbt_summary: Optional[Dict[str, Any]] = None,
        key: Optional[bytes] = None) -> Dict[str, Any]:
    prep = Path(prep)
    lr_path = prep / "load-report.json"
    lr = C.read_json(lr_path)
    node_files, edge_files = _csvs(prep, "nodes"), _csvs(prep, "edges")
    prov_files = sorted((prep / "provenance").glob("*.jsonl"))
    rej_files = sorted(p for p in (prep / "rejected").glob("*") if p.is_file())
    inputs = prep_pins(prep, key)

    # 1. sha256 of each CSV against load-report.json files[] (booleans only).
    rep_files = {f.get("path"): f for f in (lr.get("files") or [])}
    checks = []
    for p in node_files + edge_files:
        rel = p.relative_to(prep).as_posix()
        rf = rep_files.get(rel)
        mine = "sha256:" + C.sha256_file(p)
        rows_mine = len(C.read_csv(p))  # csv module: quoted fields may hold newlines
        checks.append({"file": C.PREP_LABEL + "/" + rel, "listed_in_load_report": rf is not None,
                       "sha256_matches_load_report": bool(rf) and (rf.get("sha256") == mine or rf.get("sha256") == mine[7:]),
                       "rows_match_load_report": bool(rf) and rf.get("rows") == rows_mine, "rows": rows_mine})
    unlisted = sorted(set(rep_files) - {c["file"][len(C.PREP_LABEL) + 1:] for c in checks})

    # 2. load nodes and edges.
    nodes: Dict[str, str] = {}
    node_dup = 0
    node_rows: Dict[str, Dict[str, str]] = {}
    bad_ids = 0
    for p in node_files:
        for r in C.read_csv(p):
            nid = r.get(":ID")
            if not nid or not ID_RE.match(nid):
                bad_ids += 1
            if nid in nodes:
                node_dup += 1
            else:
                nodes[nid] = r.get(":LABEL") or p.stem.upper()
                node_rows[nid] = dict(r, _file=p.name)
    edges: List[Dict[str, str]] = []
    for p in edge_files:
        for r in C.read_csv(p):
            r = dict(r)
            r["_file"] = p.name
            edges.append(r)
    edge_ids: Dict[str, int] = {}
    for e in edges:
        edge_ids[e.get(":ID")] = edge_ids.get(e.get(":ID"), 0) + 1
    edge_dup_ids = sum(v - 1 for v in edge_ids.values() if v > 1)
    key_count: Dict[Tuple, int] = {}
    for e in edges:
        k = (e.get(":START_ID"), e.get(":END_ID"), e.get(":TYPE"), e.get("windowStart:Int"), e.get("windowEnd:Int"))
        key_count[k] = key_count.get(k, 0) + 1
    dup_keys = sum(v - 1 for v in key_count.values() if v > 1)
    # Undirected duplicate for COAUTHORED_WITH: (a,b) and (b,a) in the same window.
    und: Dict[Tuple, int] = {}
    for e in edges:
        if e.get(":TYPE") == "COAUTHORED_WITH":
            a, b = sorted([e.get(":START_ID") or "", e.get(":END_ID") or ""])
            k = (a, b, e.get("windowStart:Int"), e.get("windowEnd:Int"))
            und[k] = und.get(k, 0) + 1
    und_dup = sum(v - 1 for v in und.values() if v > 1)

    # 3. referential integrity.
    dangling_start = dangling_end = 0
    dangling_by_type: Dict[str, int] = {}
    touched = set()
    for e in edges:
        s, t = e.get(":START_ID"), e.get(":END_ID")
        bad = False
        if s not in nodes:
            dangling_start += 1
            bad = True
        if t not in nodes:
            dangling_end += 1
            bad = True
        if bad:
            dangling_by_type[e.get(":TYPE")] = dangling_by_type.get(e.get(":TYPE"), 0) + 1
        touched.add(s)
        touched.add(t)
    orphans: Dict[str, Dict[str, Any]] = {}
    for nid, lab in nodes.items():
        o = orphans.setdefault(lab, {"nodes": 0, "orphans": 0})
        o["nodes"] += 1
        if nid not in touched:
            o["orphans"] += 1
    for o in orphans.values():
        o["orphan_rate"] = C.ratio(o["orphans"], o["nodes"])

    # 4. coauthor-edge support via authored.csv.
    works_of: Dict[str, set] = {}
    for e in edges:
        if e.get(":TYPE") == "AUTHORED":
            works_of.setdefault(e.get(":START_ID"), set()).add(e.get(":END_ID"))
    co = [e for e in edges if e.get(":TYPE") == "COAUTHORED_WITH"]
    supported = covers = rep_ok = rep_total = 0
    for e in co:
        shared = works_of.get(e.get(":START_ID"), set()) & works_of.get(e.get(":END_ID"), set())
        if shared:
            supported += 1
        try:
            jpc = int(e.get("jointPublicationCount:Long") or 0)
        except ValueError:
            jpc = None
        if jpc is not None and len(shared) >= jpc:
            covers += 1
        reps = [w for w in (e.get("representativeWorkIds:String") or "").split(",") if w]
        for w in reps:
            rep_total += 1
            if w in shared:
                rep_ok += 1
    coauthor = {
        "coauthored_with_edges": len(co),
        "supported_by_shared_authored_work": supported,
        "support_rate": C.ratio(supported, len(co)),
        "support_rate_wilson95": C.wilson(supported, len(co)),
        "shared_work_count_at_least_jointPublicationCount": covers,
        "shared_work_count_at_least_jointPublicationCount_rate": C.ratio(covers, len(co)),
        "representative_work_ids_checked": rep_total,
        "representative_work_ids_authored_by_both": rep_ok,
        "representative_work_ids_authored_by_both_rate": C.ratio(rep_ok, rep_total),
        "subset_effect_note": ("authored.csv holds only the AUTHORED edges of the loaded subset, while jointPublicationCount counts joint "
                               "works in the full graph; a shared-work count below jointPublicationCount is expected for many edges "
                               "and is not by itself an error. The >=1 support rate is the primary check."),
    }
    coauthor.update(C.tag_computed("an edge is supported when its two endpoints share at least one work through AUTHORED edges",
                                   [C.PREP_LABEL + "/edges/coauthored_with.csv", C.PREP_LABEL + "/edges/authored.csv"]))

    # 5. seeded provenance audit.
    prov_supp: Dict[str, Dict[str, Any]] = {}
    prov_team: Dict[str, Dict[str, Any]] = {}
    for p in prov_files:
        for r in C.read_jsonl(p):
            if "edgeId" in r:
                prov_supp[r["edgeId"]] = r
            elif "researcherId" in r:
                prov_team[r["researcherId"]] = r
    counters = lr.get("counters") or {}
    export_run = lr.get("exportRunId")
    rng = random.Random(seed)
    # Stratified, mapping-backed sample (code review F11): only RESEARCHER nodes and COAUTHORED_WITH
    # edges have a per-row provenance mapping, so only they are sampled for tracing. Every other row
    # gets format-only checks over the full population, reported separately.
    res_ids = sorted(n for n, lab in nodes.items() if lab == "RESEARCHER")
    co_edges = sorted((e for e in edges if e.get(":TYPE") == "COAUTHORED_WITH"), key=lambda e: e.get(":ID") or "")
    s_nodes = rng.sample(res_ids, min(sample_nodes, len(res_ids)))
    s_edges = rng.sample(co_edges, min(sample_edges, len(co_edges)))
    audit_nodes = []
    for nid in sorted(s_nodes):
        r = node_rows[nid]
        m = prov_team.get(nid)
        uri = r.get("maximumTeamWorksUri:String") or ""
        a: Dict[str, Any] = {"id": nid, "label": "RESEARCHER", "id_well_formed": bool(ID_RE.match(nid)),
                             "source_run_id_well_formed": bool(RUN_RE.match(r.get("sourceRunId:String") or "")),
                             "source_run_id_equals_load_report_export_run_id": export_run is not None and r.get("sourceRunId:String") == export_run,
                             "file_counted_in_load_report": ("written.nodes/" + r["_file"]) in counters,
                             "provenance_mapping_present": m is not None,
                             # NeptuneBulkPrep writes the MAPPED (output) URI into the CSV; an input-URI match is a failure.
                             "csv_uri_equals_mapping_output_uri": bool(m) and uri == (m.get("maximumTeamWorksUri") or None),
                             "csv_uri_equals_mapping_input_uri_only": bool(m) and uri != (m.get("maximumTeamWorksUri") or None) and uri == (m.get("inputMaximumTeamWorksUri") or None),
                             "mapping_uri_names_this_id": bool(m) and (m.get("maximumTeamWorksUri") or "").endswith("researcherId=" + nid),
                             "window_matches": bool(m) and str(m.get("windowStart")) == (r.get("metricsWindowStart:Int") or "") and str(m.get("windowEnd")) == (r.get("metricsWindowEnd:Int") or "")}
        a["mapping_backed_checks_pass"] = all(a[k] for k in ("id_well_formed", "source_run_id_well_formed", "file_counted_in_load_report", "provenance_mapping_present",
                                                             "csv_uri_equals_mapping_output_uri", "mapping_uri_names_this_id", "window_matches"))
        audit_nodes.append(a)
    audit_edges = []
    for e in sorted(s_edges, key=lambda e: e.get(":ID") or ""):
        eid = e.get(":ID")
        m = prov_supp.get(eid)
        uri = e.get("supportingWorksUri:String") or ""
        a = {"id": eid, "type": "COAUTHORED_WITH", "id_well_formed": bool(ID_RE.match(eid or "")),
             "endpoints_exist": e.get(":START_ID") in nodes and e.get(":END_ID") in nodes,
             "file_counted_in_load_report": ("written.edges/" + e["_file"]) in counters,
             "provenance_mapping_present": m is not None,
             "csv_uri_equals_mapping_output_uri": bool(m) and uri == (m.get("supportingWorksUri") or None),
             "csv_uri_equals_mapping_input_uri_only": bool(m) and uri != (m.get("supportingWorksUri") or None) and uri == (m.get("inputSupportingWorksUri") or None),
             "mapping_uri_names_this_id": bool(m) and (m.get("supportingWorksUri") or "").endswith("edgeId=" + eid),
             "window_matches": bool(m) and str(m.get("windowStart")) == (e.get("windowStart:Int") or "") and str(m.get("windowEnd")) == (e.get("windowEnd:Int") or "")}
        a["mapping_backed_checks_pass"] = all(a[k] for k in ("id_well_formed", "endpoints_exist", "file_counted_in_load_report", "provenance_mapping_present",
                                                             "csv_uri_equals_mapping_output_uri", "mapping_uri_names_this_id", "window_matches"))
        audit_edges.append(a)
    fmt_nodes = [n for n, lab in nodes.items() if lab != "RESEARCHER"]
    fmt_edges = [e for e in edges if e.get(":TYPE") != "COAUTHORED_WITH"]
    all_run_ids = [node_rows[n].get("sourceRunId:String") for n in nodes]
    audit = {"seed": seed,
             "what_is_checked": ("RESEARCHER nodes and COAUTHORED_WITH edges: the CSV URI equals the provenance mapping's OUTPUT URI, the mapping names "
                                 "this ID and window, the ID is well formed, the file is counted in load-report.json. Other labels and types have no "
                                 "per-row mapping: they get format-only checks (well-formed ID, endpoints exist) over the full population. "
                                 "This is not a trace back to source records."),
             "researcher_nodes_sampled": len(audit_nodes), "researcher_nodes_mapping_checks_pass": sum(1 for a in audit_nodes if a["mapping_backed_checks_pass"]),
             "coauthor_edges_sampled": len(audit_edges), "coauthor_edges_mapping_checks_pass": sum(1 for a in audit_edges if a["mapping_backed_checks_pass"]),
             "nodes": audit_nodes, "edges": audit_edges,
             "format_only": {"other_nodes": len(fmt_nodes), "other_nodes_id_well_formed": sum(1 for n in fmt_nodes if ID_RE.match(n or "")),
                             "other_edges": len(fmt_edges), "other_edges_id_well_formed": sum(1 for e in fmt_edges if ID_RE.match(e.get(":ID") or "")),
                             "other_edges_endpoints_exist": sum(1 for e in fmt_edges if e.get(":START_ID") in nodes and e.get(":END_ID") in nodes)},
             "all_nodes_source_run_id_equals_load_report_export_run_id": bool(all_run_ids) and all(x == export_run for x in all_run_ids),
             "mapping_rows": {"supporting_works": len(prov_supp), "maximum_team_works": len(prov_team)}}
    audit.update(C.tag_computed("seeded random.sample, stratified: RESEARCHER node IDs and COAUTHORED_WITH edge rows (each sorted first); URIs and run IDs compared for equality only, never copied",
                                [C.PREP_LABEL + "/provenance/*.jsonl", C.PREP_LABEL + "/load-report.json"]))


    rejected_rows = 0
    for p in rej_files:
        with open(p, encoding="utf-8") as fh:
            rejected_rows += sum(1 for line in fh if line.strip())
    counts_vs_report = {
        "nodes_written_counter_total": sum(v for k, v in counters.items() if k.startswith("written.nodes/")),
        "edges_written_counter_total": sum(v for k, v in counters.items() if k.startswith("written.edges/")),
        "nodes_read": len(nodes) + node_dup, "edges_read": len(edges),
        "rejected_rows_in_files": rejected_rows, "load_report_rejectedRecordCount": lr.get("rejectedRecordCount"),
    }
    counts_vs_report["nodes_match"] = counts_vs_report["nodes_written_counter_total"] == counts_vs_report["nodes_read"]
    counts_vs_report["edges_match"] = counts_vs_report["edges_written_counter_total"] == counts_vs_report["edges_read"]
    counts_vs_report["rejected_match"] = rejected_rows == lr.get("rejectedRecordCount")

    tag = C.tag_computed("full scan of the load CSVs", [C.PREP_LABEL + "/nodes/*.csv", C.PREP_LABEL + "/edges/*.csv"])
    out = {
        "schema": "scholarchain-p16-g2-graph.v1",
        "input_held": C.OUTSIDE_LABEL,
        "inputs": inputs,
        "csv_checksums_vs_load_report": {"files": checks, "all_match": all(c["sha256_matches_load_report"] for c in checks),
                                         "listed_in_report_but_missing": unlisted},
        "counts_vs_load_report": counts_vs_report,
        "referential_integrity": {"edges": len(edges), "dangling_start": dangling_start, "dangling_end": dangling_end,
                                  "edges_with_dangling_endpoint_by_type": dict(sorted(dangling_by_type.items())),
                                  "integrity_rate": C.ratio(len(edges) - sum(dangling_by_type.values()), len(edges)), **tag},
        "duplicates": {"nodes": len(nodes) + node_dup, "duplicate_node_ids": node_dup, "duplicate_node_id_rate": C.ratio(node_dup, len(nodes) + node_dup),
                       "malformed_node_ids": bad_ids,
                       "duplicate_edge_ids": edge_dup_ids, "duplicate_edge_id_rate": C.ratio(edge_dup_ids, len(edges)),
                       "duplicate_start_end_type_window": dup_keys, "duplicate_start_end_type_window_rate": C.ratio(dup_keys, len(edges)),
                       "coauthored_with_undirected_duplicates": und_dup, **tag},
        "orphans_by_label": dict(sorted(orphans.items())),
        "orphan_note": "an orphan is a node with no edge in the loaded edge files; the subset is hop-limited, so orphans can be subset artefacts",
        "coauthor_edge_support": coauthor,
        "provenance_audit": audit,
        "not_recomputed": C.tag_not_measurable("degree, component, coreness and community properties describe the full Phase 6 graph, not this subset; recomputing them on the subset would not test them"),
    }
    out["small_graph_algorithm_tests"] = map_spark_tests(sbt_summary) if sbt_summary else C.tag_not_measurable("no sbt summary input supplied for this run")
    return out


def map_spark_tests(summary: Dict[str, Any]) -> Dict[str, Any]:
    """Map spark small-graph test results (from g7_repro.parse_sbt output) to the metrics degree,
    component, path, community, bridge and k-core. A test can count for more than one metric."""
    tests = [t for t in summary.get("tests", []) if t.get("module") == "spark" and SPARK_SUITES.search(t.get("suite") or "")]
    by_metric: Dict[str, Dict[str, Any]] = {m: {"tests": 0, "passed": 0, "failed": 0, "names": []} for m, _ in METRIC_KEYWORDS}
    unmapped = []
    for t in tests:
        hit = False
        suite_metric = next((m for pat, m in SUITE_METRIC if pat in (t.get("suite") or "")), None)
        for m, rx in METRIC_KEYWORDS:
            if rx.search(t.get("name") or "") or m == suite_metric:
                b = by_metric[m]
                b["tests"] += 1
                b["passed" if t.get("status") == "passed" else "failed"] += 1
                b["names"].append(f"{t.get('suite')}: {t.get('name')}")
                hit = True
        if not hit:
            unmapped.append(f"{t.get('suite')}: {t.get('name')}")
    for m, b in by_metric.items():
        b["names"] = sorted(b["names"])
        b["result"] = "no test found" if b["tests"] == 0 else ("pass" if b["failed"] == 0 else "fail")
    return {"source": summary.get("source"), "spark_suite_tests": len(tests), "by_metric": by_metric, "unmapped_tests": sorted(unmapped),
            **C.tag_computed("keyword mapping of munit test names in the spark graph suites (k-core|coreness, bridge, communit, shortest|path, component, degree)",
                             [summary.get("source") or "sbt summary"])}
