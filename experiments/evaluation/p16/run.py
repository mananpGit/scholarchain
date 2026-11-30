#!/usr/bin/env python3
"""Phase 16 offline evaluation driver. Owner: experiment-engineer. Offline: no network, no AWS,
no credentials, no LLM calls. Reads only the inputs named in the manifest.

  run.py stage   --manifest M --stage DIR [--sbt-summary F] [--regen F]
        run every group into DIR (a scratch directory outside experiments/results/); result files
        are deterministic; run timing goes to DIR/run-meta.json only.
  run.py all     --manifest M --run-id ID --scratch DIR [--sbt-summary F] [--regen F]
        stage twice (DIR/a, DIR/b), compare byte-for-byte (excluding run-meta.json), scan both for
        identifiers (scan_outputs.py), and only when both checks pass, freeze stage a into
        experiments/results/raw/p16-offline-eval/<ID>/ (create-only, SHA256SUMS) and write the
        derived tables into experiments/results/derived/p16-offline-eval/<ID>/ (create-only,
        referencing the raw files by path and sha256). A failed check freezes nothing and exits 1.
  run.py rating-sheet --manifest M [--out F] [--rubric F]
        write the blank human rating sheet (20 seeded D1 answers) and its rubric (create-only),
        then scan both.

Exit codes: 0 ok, 1 a check failed (nothing frozen), 2 usage, 3 refused (path or precondition).
"""

from __future__ import annotations

import argparse
import getpass
import hashlib
import json
import os
import platform
import shutil
import sys
import time
import traceback
from pathlib import Path
from typing import Any, Dict, List, Optional

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))
import common as C  # noqa: E402
import compare_run_dirs  # noqa: E402
import scan_outputs  # noqa: E402

sys.path.insert(0, str(C.REPO / "experiments" / "collectors"))
import redact as R  # noqa: E402

REPO = C.REPO
EXP_ID = "p16-offline-eval"
RAW_ROOT = REPO / "experiments" / "results" / "raw" / EXP_ID
DER_ROOT = REPO / "experiments" / "results" / "derived" / EXP_ID
def seed_offsets(m: Dict[str, Any]) -> Dict[str, int]:
    """From the manifest (parameters.group_seed_offsets), never a hard-coded copy (code review F15)."""
    o = (m.get("parameters") or {}).get("group_seed_offsets")
    need = {"g1", "g2", "g3", "g4", "g5", "g6", "g7", "rating"}
    if not isinstance(o, dict) or not need <= set(o):
        raise SystemExit("run: REFUSED: manifest parameters.group_seed_offsets must name " + ", ".join(sorted(need)))
    return {k: int(v) for k, v in o.items()}


def check_inputs(m: Dict[str, Any]) -> List[str]:
    """Every manifest input with a 64-hex sha256 must match the file now (code review F14)."""
    bad = []
    for e in m.get("inputs") or []:
        h = e.get("sha256") or ""
        if not __import__("re").fullmatch(r"[0-9a-f]{64}", h):
            continue
        p = REPO / e["path"]
        if not p.is_file():
            bad.append(f"{e['path']}: missing")
        elif C.sha256_file(p) != h:
            bad.append(f"{e['path']}: sha256 differs from the manifest")
    return bad


def load_key() -> bytes:
    """The data-root redaction key, through experiments/collectors/redact.py (human decision 4):
    $SCHOLARCHAIN_REDACTION_KEY_FILE names it. Never printed or written; no key backup is opened."""
    return R.load_key(R.key_path_for(None), create=False)


def load_manifest(rel: str) -> Dict[str, Any]:
    p = (REPO / rel) if not Path(rel).is_absolute() else Path(rel)
    m = json.loads(p.read_text(encoding="utf-8"))
    if m.get("id") != EXP_ID:
        raise SystemExit(f"run: REFUSED: manifest id is not {EXP_ID}")
    return m


def _refuse_results(p: Path) -> None:
    q = Path(p).resolve()
    res = (REPO / "experiments" / "results").resolve()
    if q == res or res in q.parents:
        raise SystemExit("run: REFUSED: a stage directory must not be under experiments/results/")


def _scrub(msg: str) -> str:
    try:
        user = getpass.getuser()
    except Exception:
        user = None
    rules = R.build_rules(repo=REPO, user=user)
    return R.redact_text(msg, rules)


def _prep(m: Dict[str, Any]) -> Path:
    p = Path(os.path.expanduser(m["parameters"]["prep_dir"]))
    return p if p.is_absolute() else REPO / p


def stage(m: Dict[str, Any], out: Path, sbt_summary: Optional[Path], regen: Optional[Path]) -> Dict[str, Any]:
    _refuse_results(out)
    if _inside_repo(out):
        raise SystemExit("run: REFUSED: a stage directory must be outside the repository")
    out.mkdir(parents=True, exist_ok=False)
    P = m["parameters"]
    seed = int(m["seed"])
    s = {k: seed + v for k, v in seed_offsets(m).items()}
    bad_inputs = check_inputs(m)
    if bad_inputs:
        C.write_json(out / "input-check-error.json", {"mismatches": bad_inputs})
        raise SystemExit("run: REFUSED: manifest input checksums do not match: " + "; ".join(bad_inputs))
    try:
        key: Optional[bytes] = load_key()
    except (R.KeyProblem, OSError) as e:
        key = None
        key_problem = type(e).__name__
    prep = _prep(m)
    t0 = time.time()
    timing: Dict[str, float] = {}
    status: Dict[str, str] = {}
    sbt = C.read_json(sbt_summary) if sbt_summary and Path(sbt_summary).is_file() else None

    def do(name: str, fn) -> None:
        t = time.time()
        try:
            fn()
            status[name] = "ok"
        except Exception as e:  # a failed group is recorded and reported, never hidden
            status[name] = "failed"
            C.write_json(out / f"{name}-error.json", {"group": name, "error_type": type(e).__name__, "error": _scrub(str(e))[:500],
                                                      "trace_tail": [_scrub(l) for l in traceback.format_exc().splitlines()[-4:]]})
        timing[name] = round(time.time() - t, 3)

    def g1() -> None:
        import g1_entity_resolution as G
        r = G.run(REPO / P["g1_evidence_dir"], s["g1"])
        rows = r.pop("_per_row")
        C.write_json(out / "g1-entity-resolution.json", r)
        C.write_csv(out / "g1-per-row.csv", rows, ["row_id", "split", "kind", "stratum", "match_path", "outcome", "label"])

    def g2() -> None:
        import g2_graph as G
        if key is None:
            raise RuntimeError(f"prep files cannot be pinned: redaction key not available ({key_problem}); set SCHOLARCHAIN_REDACTION_KEY_FILE")
        r = G.run(prep, s["g2"], P["g2_sample_nodes"], P["g2_sample_edges"], sbt, key)
        C.write_json(out / "g2-graph.json", r)

    def g3() -> None:
        import g3_retrieval as G
        C.write_json(out / "g3-retrieval.json", G.run(REPO / P["g3_derived_root"], REPO / P["g3_benchmark"], s["g3"], P["g3_headline_runs"], P.get("g3_excluded_runs") or []))

    def g4() -> None:
        import g4_answers as G
        C.write_json(out / "g4-answers.json", G.run(REPO / P["g4_raw_root"], prep, P["g4_runs"]))

    def g5() -> None:
        import g5_performance as G
        r = G.run(REPO / P.get("g5_repo_root", "."), s["g5"], P["g5_sets"], P.get("g5_derived_root", "experiments/results/derived"),
                  P.get("g5_raw_root", "experiments/results/raw"))
        C.write_json(out / "g5-performance.json", r)
        C.write_csv(out / "g5-measured.csv", r["measured_from_derived"], ["set", "run", "json_path", "value", "kind", "tag", "source"])

    def g6() -> None:
        import g6_factory as G
        root = REPO / P.get("g6_runs_root", "docs/agent-runs")
        use_git = bool(P.get("g6_git", True))
        # Real runs read git-tracked files only; the fixture tree is untracked, so the fixture manifest sets g6_git false.
        files = None if use_git else sorted(p for p in root.rglob("*") if p.is_file() and p.suffix in (".md", ".txt"))
        r = G.run(root, REPO, s["g6"], P["g6_hand_check_sample"], use_git, files)
        C.write_json(out / "g6-factory.json", r)
        C.write_csv(out / "g6-hand-check-sample.csv", r["hand_check_sample"]["sample"], ["kind", "file", "line"])

    def g7() -> None:
        doc: Dict[str, Any] = {"schema": "scholarchain-p16-g7-reproducibility.v1"}
        if sbt:
            doc["clean_checkout_build"] = {k: sbt.get(k) for k in ("source", "exit_code", "build_passed", "per_module", "sbt_totals_lines", "tests_total", "tests_failed", "suites_started_not_finished")}
            doc["clean_checkout_build"].update(C.tag_measured(C.label_path(Path(sbt_summary)), note="sbt check run once on git archive HEAD (g7_repro.py clean-build)"))
        else:
            doc["clean_checkout_build"] = C.tag_not_measurable("no sbt summary input supplied for this run")
        if regen and Path(regen).is_file():
            rg = C.read_json(regen)
            doc["regeneration"] = rg
            doc["regeneration_source"] = C.tag_measured(C.label_path(Path(regen)))
        else:
            doc["regeneration"] = C.tag_not_measurable("no regeneration input supplied for this run")
        doc["bounded_pipeline_replay"] = C.tag_not_measurable("stack torn down after the Saturday window and EMR submit is human-only; partial evidence: Phase 14 records and the S7 drift check (docs/agent-runs/phase-15/human-gate.md)")
        doc["deployment_from_approved_plan"] = C.tag_not_measurable("stack torn down; a human runs every plan and apply; partial evidence: Phase 14 records and the S7 clean drift check (docs/agent-runs/phase-15/human-gate.md Overview)")
        doc["h_local_rerun"] = C.tag_not_measurable("wrapper cut under the Phase 16 time box; experiments/hadoop-local/run.py is human-run only (data-loss guard) and the published H checksums are keyed HMACs that need the data-root key")
        doc["determinism"] = "two stage runs compared byte-for-byte by compare_run_dirs.py (run-meta.json excluded); the report is frozen next to the results as determinism.json"
        C.write_json(out / "g7-reproducibility.json", doc)

    groups = P.get("groups") or ["g1", "g2", "g3", "g4", "g5", "g6", "g7"]
    for name, fn in (("g1", g1), ("g2", g2), ("g3", g3), ("g4", g4), ("g5", g5), ("g6", g6), ("g7", g7)):
        if name in groups:
            do(name, fn)
        else:
            status[name] = "not run (manifest groups)"
    files = [{"path": p.name, "sha256": C.sha256_file(p)} for p in sorted(out.iterdir()) if p.is_file()]
    head = os.popen(f"git -C '{REPO}' rev-parse HEAD").read().strip() or None
    C.write_json(out / "index.json", {"schema": "scholarchain-p16-index.v1", "experiment": EXP_ID, "seed": seed, "group_seeds": s,
                                      "group_status": status, "files": files, "git_head": head,
                                      "manifest": "experiments/manifests/p16-offline-eval.json",
                                      "manifest_sha256": C.sha256_file(REPO / "experiments" / "manifests" / "p16-offline-eval.json")
                                      if (REPO / "experiments" / "manifests" / "p16-offline-eval.json").is_file() else None})
    meta = {"schema": "scholarchain-p16-run-meta.v1", "started_unix": round(t0, 3), "wall_seconds": round(time.time() - t0, 3),
            "group_seconds": timing, "python": platform.python_version(), "note": "excluded from the determinism comparison"}
    with open(out / "run-meta.json", "x", encoding="utf-8") as f:
        json.dump(meta, f, indent=2, sort_keys=True)
        f.write("\n")
    return status


def tables(raw_dir: Path) -> str:
    def j(name: str) -> Any:
        p = raw_dir / name
        return C.read_json(p) if p.is_file() else None

    L = [f"# Phase 16 offline evaluation: {EXP_ID}/{raw_dir.name}", "",
         "Derived from the raw files listed in provenance.json (path and sha256). Every value below is tagged in the raw JSON as measured, computed offline, or not measurable now.", ""]
    g1 = j("g1-entity-resolution.json")
    if g1:
        L += ["## Group 1: entity resolution (held-out split)", "", "| kind | path | labelled | precision | precision 95% | recall | recall 95% | F1 | coverage |", "| --- | --- | --- | --- | --- | --- | --- | --- | --- |"]
        for kind, kr in g1["held_out_results"].items():
            rows = [("all", kr["overall"])] + list(kr["by_match_path"].items())
            for name, s in rows:
                L.append(f"| {kind} | {name} | {s.get('labelled')} | {_f(s.get('precision'))} | {_ci(s.get('precision_wilson95'))} | {_f(s.get('recall'))} | {_ci(s.get('recall_wilson95'))} | {_f(s.get('f1'))} | {_f(s.get('coverage'))} |")
        xc = g1["cross_check_evaluation_report"]
        L += ["", f"Cross-check against evaluation-report.json: {xc['matched']} of {xc['checked']} values match; mismatches: {len(xc['mismatches'])} (reported, not reconciled).", ""]
    g2 = j("g2-graph.json")
    if g2:
        ri, du, ca, pa = g2["referential_integrity"], g2["duplicates"], g2["coauthor_edge_support"], g2["provenance_audit"]
        L += ["## Group 2: graph correctness (input held outside the repo)", "",
              f"- CSV sha256 equal to load-report.json: {g2['csv_checksums_vs_load_report']['all_match']}",
              f"- edges {ri['edges']}, dangling start {ri['dangling_start']}, dangling end {ri['dangling_end']}, integrity rate {_f(ri['integrity_rate'])}",
              f"- duplicate node IDs {du['duplicate_node_ids']}, duplicate edge IDs {du['duplicate_edge_ids']}, duplicate (start,end,type,window) {du['duplicate_start_end_type_window']}",
              f"- coauthor support rate {_f(ca['support_rate'])} {_ci(ca['support_rate_wilson95'])} of {ca['coauthored_with_edges']}; shared-work count >= jointPublicationCount {_f(ca['shared_work_count_at_least_jointPublicationCount_rate'])} (subset effect)",
              f"- mapping-backed provenance checks (not a trace to source records): RESEARCHER nodes {pa['researcher_nodes_mapping_checks_pass']}/{pa['researcher_nodes_sampled']}, COAUTHORED_WITH edges {pa['coauthor_edges_mapping_checks_pass']}/{pa['coauthor_edges_sampled']}; sourceRunId equals exportRunId for all nodes: {pa['all_nodes_source_run_id_equals_load_report_export_run_id']}", ""]
    g3 = j("g3-retrieval.json")
    if g3:
        L += ["## Group 3: retrieval (headline runs; probe excluded)", "", "| run | group | mode | metric | n | mean | 95% CI |", "| --- | --- | --- | --- | --- | --- | --- |"]
        for rn, pr in g3["per_run"].items():
            for grp in ("all", "collaborator", "non_collaborator"):
                for mode, ms in pr["by_group"].get(grp, {}).items():
                    for met, d in ms.items():
                        L.append(f"| {rn} | {grp} | {mode} | {met} | {d.get('n')} | {_f(d.get('mean'))} | {_ci(d.get('ci95'))} |")
        L += ["", "Limits: " + " ".join(g3["limits"]), ""]
    g4 = j("g4-answers.json")
    if g4:
        L += ["## Group 4: answer quality (D1; the answer is the unit)", "", "| run | answers | answers with claims | all claims verified | mean per-answer support | claims | distinct claim IDs | withheld rate (pooled) | abstentions | ID accuracy | numbers checked | numbers matching |", "| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |"]
        for rn, r in g4["per_run"].items():
            al = r["answer_level_support"]
            L.append(f"| {rn} | {r['answers']} | {al['answers_with_claims']} | {al['answers_all_claims_verified']} | {_f(al['mean_per_answer_support_rate'])} | {r['claims']} | {r['distinct_claim_ids']} | {_f(r['claim_withheld_rate'])} | {r['abstentions']} {r['abstentions_by_reason']} | {_f(r['identifier_accuracy']['rate'])} | {r['numerical_accuracy']['checkable_numbers']} | {r['numerical_accuracy']['matching_csv']} |")
        L += ["", f"Live answer window: {g4['live_answer_window']['status']} (estimate: {g4['live_answer_window']['estimate']['stack_time']}, {g4['live_answer_window']['estimate']['aws_usd']}, {g4['live_answer_window']['estimate']['anthropic_usd']}, {g4['live_answer_window']['estimate']['human_effort']}).", ""]
    g5 = j("g5-performance.json")
    if g5:
        d1 = g5["d1_offline"]
        L += ["## Group 5: D1 latency per run and concurrency level (answered requests only; nearest rank)", "",
              d1["why_no_resampling_by_question"] + ". Uncertainty is the run-to-run spread.", "",
              "| level | answered by run | p50 ms by run | p50 spread | p95 ms by run | p95 spread |", "| --- | --- | --- | --- | --- | --- |"]
        for lv, d in d1["levels"].items():
            L.append(f"| {lv} | {d['answered_by_run']} | {d['p50_ms_by_run']} | {_f(d['p50_run_to_run_spread_ms'])} | {d['p95_ms_by_run']} | {_f(d['p95_run_to_run_spread_ms'])} |")
        L += ["", "p99: not estimable at any level (n < 100). The all-levels pooled figures in the raw JSON mix concurrency levels.", "",
              f"Quotes verified in their sources: {sum(1 for q in g5['quoted'] if q['found'])} of {len(g5['quoted'])}.", ""]
    g6 = j("g6-factory.json")
    if g6:
        t = g6["totals"]
        L += ["## Group 6: agentic factory (approximate; self-reported, keyword counts)", "",
              f"- BLOCKED-ON lines {t['blocked_on']}, non-none MANUAL ACTION REQUIRED lines {t['manual_actions']}, repair files {t['repair_files']} (all approximate)",
              "- Cut: first-pass acceptance, reviewer severity counts, refusal counts (not reliable by keyword; see g6-factory.json 'cut')", ""]
    g7 = j("g7-reproducibility.json")
    if g7:
        cb = g7["clean_checkout_build"]
        L += ["## Group 7: reproducibility", "", f"- clean-checkout build: {cb.get('build_passed', cb.get('tag'))}", ""]
    d = j("determinism.json")
    if d:
        L += [f"Determinism (two stage runs): {d['verdict']}.", ""]
    return "\n".join(L) + "\n"


def _f(v: Any) -> str:
    if v is None:
        return "n/a"
    if isinstance(v, float):
        return f"{v:.4g}"
    return str(v)


def _ci(v: Any) -> str:
    if not v:
        return "n/a"
    return f"[{_f(v[0])}, {_f(v[1])}]"


def _inside_repo(p: Path) -> bool:
    r, q = REPO.resolve(), Path(p).resolve()
    return q == r or r in q.parents


def _print_scan(name: str, res: Dict[str, Any]) -> None:
    """Counts and rule names only, never matched values or line text."""
    by_rule: Dict[str, int] = {}
    for f in res["findings"]:
        by_rule[f["rule"]] = by_rule.get(f["rule"], 0) + 1
    print(f"run: scan {name}: {res['files_scanned']} file(s), {len(res['findings'])} finding(s) {json.dumps(by_rule, sort_keys=True)}, "
          f"{res['extra_literals_supplied']} literal(s)")


def cmd_all(a: argparse.Namespace, m: Dict[str, Any]) -> int:
    scratch = Path(a.scratch)
    if _inside_repo(scratch):
        print("run: REFUSED: --scratch must be outside the repository", file=sys.stderr)
        return 3
    if a.dest_root:
        if _inside_repo(Path(a.dest_root)):
            print("run: REFUSED: --dest-root must be outside the repository", file=sys.stderr)
            return 3
        raw_final, der_final = Path(a.dest_root) / "raw" / EXP_ID / a.run_id, Path(a.dest_root) / "derived" / EXP_ID / a.run_id
    else:
        raw_final, der_final = RAW_ROOT / a.run_id, DER_ROOT / a.run_id
    if raw_final.exists() or der_final.exists():
        print("run: REFUSED: the raw or derived run directory exists (create-only)", file=sys.stderr)
        return 3
    bad = check_inputs(m)
    if bad:
        print("run: REFUSED: manifest input checksums do not match: " + "; ".join(bad), file=sys.stderr)
        return 3
    try:
        load_key()
    except (R.KeyProblem, OSError) as e:
        print(f"run: REFUSED: prep files cannot be pinned without the redaction key ({type(e).__name__}); set SCHOLARCHAIN_REDACTION_KEY_FILE", file=sys.stderr)
        return 3
    # Human decision 3: bucket hosts from the prep dir, in memory only, as scan literals.
    lits = R.check_literals(sorted(set(R.env_literals()) | set(__import__("g2_graph").bucket_literals(_prep(m)))))
    if not lits:
        print("run: REFUSED: no bucket literal found in the prep dir; the scan would not cover bucket names", file=sys.stderr)
        return 3
    scratch.mkdir(parents=True, exist_ok=True)
    ra, rb = scratch / "a", scratch / "b"
    # F9: the two stages run in separate processes, each with its own independent random hash seed
    # (-I implies -E, so PYTHONHASHSEED would be ignored and is not set), so an accidental
    # dependence on set or dict iteration order shows up as a difference between the stages.
    status = {}
    for d in (ra, rb):
        cmd = [sys.executable, "-I", str(HERE / "run.py"), "stage", "--manifest", a.manifest, "--stage", str(d)]
        if a.sbt_summary:
            cmd += ["--sbt-summary", a.sbt_summary]
        if a.regen:
            cmd += ["--regen", a.regen]
        p = __import__("subprocess").run(cmd, cwd=str(REPO))
        status[d.name] = p.returncode
    # N1: a stage that crashed before writing index.json must never count as identical.
    missing = [d.name for d in (ra, rb) if not (d / "index.json").is_file()]
    if missing:
        print(f"run: NOT FROZEN: index.json missing in stage(s) {missing} (the stage did not complete); stage exit codes {status}", file=sys.stderr)
        return 1
    det = compare_run_dirs.compare(ra, rb, compare_run_dirs.DEFAULT_EXCLUDE)
    scan_a, scan_b = scan_outputs.scan_paths([ra], lits), scan_outputs.scan_paths([rb], lits)
    _print_scan("stage a", scan_a)
    _print_scan("stage b", scan_b)
    print(f"run: determinism {det['verdict']}; stage exit codes {status}")
    if det["verdict"] != "BYTE-IDENTICAL" or not scan_a["clean"] or not scan_b["clean"] or not ra.is_dir():
        for f in det["differ"]:
            print(f"run: DIFFERS {f['file']}", file=sys.stderr)
        print("run: NOT FROZEN (a check failed); the stage directories stay in the scratch directory for inspection", file=sys.stderr)
        return 1
    # F8: build ALL outputs (raw and derived) in a temporary folder, scan there, and only then write
    # to the create-only folders.
    tmp = scratch / "freeze"
    traw, tder = tmp / "raw" / a.run_id, tmp / "derived" / a.run_id
    traw.mkdir(parents=True, exist_ok=False)
    tder.mkdir(parents=True, exist_ok=False)
    for p in sorted(ra.iterdir()):
        if p.is_file():
            shutil.copyfile(p, traw / p.name)
    C.write_json(traw / "determinism.json", det)
    strip = lambda r: {k: v for k, v in r.items() if k != "findings"} | {"findings": len(r["findings"])}
    C.write_json(traw / "scan.json", {"a": strip(scan_a), "b": strip(scan_b), "literal_source": "bucket hosts from <prep-dir> (count only)"})
    C.write_text(traw / "SHA256SUMS", "".join(f"{C.sha256_file(p)}  {p.name}\n" for p in sorted(traw.iterdir()) if p.is_file()))
    C.write_text(tder / "tables.md", tables(traw))
    prov = {"schema": "scholarchain-derived-provenance.v1", "script": "experiments/evaluation/p16/run.py",
            "raw_run": f"{EXP_ID}/{a.run_id} (repository experiments/results/raw)",
            "raw_files": [{"path": f"experiments/results/raw/{EXP_ID}/{a.run_id}/{p.name}", "sha256": C.sha256_file(p)} for p in sorted(traw.iterdir()) if p.is_file()],
            "analysis_code": C.S.analysis_provenance()}
    C.write_json(tder / "provenance.json", prov)
    gate = scan_outputs.scan_paths([tmp], lits)
    _print_scan("pre-write (gate)", gate)
    if not gate["clean"]:
        print("run: NOT FROZEN: the pre-write scan found identifiers", file=sys.stderr)
        return 1
    raw_final.mkdir(parents=True, exist_ok=False)
    der_final.mkdir(parents=True, exist_ok=False)
    for src, dst in ((traw, raw_final), (tder, der_final)):
        for p in sorted(src.iterdir()):
            shutil.copyfile(p, dst / p.name)  # dst was just created empty: nothing is overwritten
    final = scan_outputs.scan_paths([raw_final, der_final], lits)
    _print_scan("post-write", final)
    print(f"run: frozen {C.label_path(raw_final)} and {C.label_path(der_final)}")
    if any(v != 0 for v in status.values()):
        print("run: at least one group failed (see <group>-error.json); frozen as found, exit 1", file=sys.stderr)
        return 1
    return 0 if final["clean"] else 1



RUBRIC = """# Human rating rubric for the Phase 16 D1 answer sample

File: experiments/evaluation/p16/human-rating-sheet.csv (20 answers drawn with the manifest seed
from the two published D1 runs; experiments/manifests/p16-offline-eval.json). Ratings are blank.
The rater is a human who did not write the answers. Rate each row on its own; do not change any
column except usefulness_1_to_5, clarity_1_to_5 and notes.

Usefulness (1-5): does the answer help someone who asked the question?
  1 no useful content, or wrong about what it claims
  2 mostly unhelpful; the useful part is hard to find
  3 partly answers the question; important parts missing
  4 answers the question with minor gaps
  5 fully answers the question, within what the evidence supports
  An abstention that is the right call for the evidence can score 3-5; say why in notes.

Clarity (1-5): can a reader tell what is claimed and how sure the system is?
  1 confusing or contradictory
  2 hard to follow; verified and unverified statements are mixed up
  3 understandable with effort
  4 clear, with minor wording problems
  5 clear and concise; verified and unverified content clearly separated

Notes: free text. Do not paste host names, account IDs, bucket names or personal data.
Caveat: D1 repeated one question, so the sample covers one question only.
"""


def cmd_rating(a: argparse.Namespace, m: Dict[str, Any]) -> int:
    import g4_answers as G
    P = m["parameters"]
    rows, cols = G.emit_rating_sheet(REPO / P["g4_raw_root"], P["g4_runs"], int(m["seed"]) + seed_offsets(m)["rating"], int(P["rating_sheet_items"]))
    out = Path(a.out) if a.out else HERE / "human-rating-sheet.csv"
    rub = Path(a.rubric) if a.rubric else HERE / "human-rating-rubric.md"
    text = C.csv_text(rows, cols)
    distinct = len({r["answer_text"] for r in rows})
    rubric = RUBRIC + (f"Caveat: the {len(rows)} rows hold only {distinct} distinct answer texts; rate each row anyway, and note when a row repeats an earlier text.\n"
                       "Column cited_entity_ids lists the res:/work:/ven:/inst:/topic: IDs of the evidence items each answer's claims cite; cited_ids lists the evd: evidence IDs.\n")
    import g2_graph
    prep_lits = g2_graph.bucket_literals(_prep(m)) if (_prep(m) / "load-report.json").is_file() else []
    lits = R.check_literals(sorted(set(R.env_literals()) | set(prep_lits)))
    if not lits:
        print("run: REFUSED: no bucket literal available for the scan", file=sys.stderr)
        return 3
    rules = scan_outputs.build(lits)
    bad = scan_outputs.scan_text(text, rules) + scan_outputs.scan_text(rubric, rules)
    print(f"run: rating sheet scan used {len(lits)} literal(s)")
    if bad:
        for line, rule in bad:
            print(f"run: SCAN FINDING rating sheet line {line}: {rule}", file=sys.stderr)
        print("run: rating sheet NOT written", file=sys.stderr)
        return 1
    C.write_text(out, text)
    C.write_text(rub, rubric)
    print(f"run: wrote {C.label_path(out)} ({len(rows)} rows) and {C.label_path(rub)}; scan clean")
    return 0


def main(argv: Optional[List[str]] = None) -> int:
    ap = argparse.ArgumentParser()
    sub = ap.add_subparsers(dest="cmd", required=True)
    for name in ("stage", "all", "rating-sheet"):
        p = sub.add_parser(name)
        p.add_argument("--manifest", required=True)
        if name in ("stage", "all"):
            p.add_argument("--sbt-summary")
            p.add_argument("--regen")
        if name == "stage":
            p.add_argument("--stage", required=True)
        if name == "all":
            p.add_argument("--run-id", required=True)
            p.add_argument("--scratch", required=True)
            p.add_argument("--dest-root", help=argparse.SUPPRESS)  # self-test only: final folders under a temp dir
        if name == "rating-sheet":
            p.add_argument("--out")
            p.add_argument("--rubric")
    a = ap.parse_args(argv)
    m = load_manifest(a.manifest)
    if a.cmd == "stage":
        st = stage(m, Path(a.stage), Path(a.sbt_summary) if a.sbt_summary else None, Path(a.regen) if a.regen else None)
        print(json.dumps(st, sort_keys=True))
        return 0 if all(v != "failed" for v in st.values()) else 1
    if a.cmd == "all":
        if not __import__("re").fullmatch(r"[0-9]{8}T[0-9]{6}Z-[0-9a-f]{6}", a.run_id):
            print("run: REFUSED: --run-id must look like 20261129T120000Z-abc123", file=sys.stderr)
            return 2
        return cmd_all(a, m)
    return cmd_rating(a, m)


if __name__ == "__main__":
    sys.exit(main())
