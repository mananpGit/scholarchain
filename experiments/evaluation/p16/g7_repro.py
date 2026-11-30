#!/usr/bin/env python3
"""Group 7: reproducibility. Owner: experiment-engineer. Offline only.

Subcommands
  clean-build --scratch DIR
      git archive HEAD into DIR/src (a clean checkout of the committed tree, no untracked files),
      run `sbt check` there ONCE, and write DIR/sbt-check.txt (console output) and
      DIR/sbt-check.exit (exit code). DIR must be outside the repository. Takes minutes.
  parse-sbt --log FILE [--exit-file FILE] [--out FILE]
      parse sbt/munit console output into per-module pass/fail counts and a per-test list
      (feeds group 2's small-graph mapper). Deterministic: test durations are dropped.
  regen --scratch DIR [--out FILE]
      rerun every experiments/analysis/derive_*.py over each published raw run into DIR/<id>/<run>
      and compare byte-for-byte with experiments/results/derived/<id>/<run>; also compares after
      masking the analysis-code provenance lines (HEAD and analysis commit change with every
      commit), and runs publish_raw.py --check-derived on the committed derived folder.

Not covered here (reported as not measurable now in the results): the bounded EMR pipeline replay
and a deployment from an approved plan (stack torn down; EMR submit is human-only). The H local
rerun wrapper was cut under the Phase 16 time box (see the build report).
"""

from __future__ import annotations

import argparse
import difflib
import json
import os
import re
import shutil
import subprocess
import sys
import tarfile
import io
from pathlib import Path
from typing import Any, Dict, List, Optional

sys.path.insert(0, str(Path(__file__).resolve().parent))
import common as C  # noqa: E402

REPO = C.REPO
DERIVED = REPO / "experiments" / "results" / "derived"
RAW = REPO / "experiments" / "results" / "raw"
SCRIPT_FOR = {
    "a-emr-spark-min-capacity-dev": "derive_emr_run.py",
    "b-emr-spark-scaleout-dev": "derive_emr_run.py",
    "d1-query-load-1task-dev": "derive_query_load.py",
    "d2-scaling-observation-dev": "derive_scaling.py",
    "e-retrieval-modes-dev": "derive_retrieval_modes.py",
    "f-task-recovery-dev": "derive_task_recovery.py",
    "h-hadoop-local-export": "derive_hadoop_local.py",
}
ANSI = re.compile(r"\x1b\[[0-9;]*[A-Za-z]")
# The build forks tests (build.sbt), so the console carries no per-test munit lines; it carries
# per-suite lines of the forked runner:
#   Test run scholarchain.core.MatchDecisionSuite started
#   Test run scholarchain.core.MatchDecisionSuite finished: 0 failed, 0 ignored, 17 total 0.07s
# Per-test names come from the JUnit XML reports (target/test-reports/*.xml) of the scratch build.
RUN_STARTED = re.compile(r"^(?:\[(?:info|error)\]\s+)?Test run\s+([A-Za-z_][\w.$]*)\s+started\s*$")
RUN_FINISHED = re.compile(r"^(?:\[(?:info|error)\]\s+)?Test run\s+([A-Za-z_][\w.$]*)\s+finished:\s+(\d+) failed,\s+(\d+) ignored,\s+(\d+) total")
PACKAGE_MODULE = {"core": "core", "hadoop": "hadoop", "er": "entity-resolution", "entityresolution": "entity-resolution", "spark": "spark",
                  "storage": "storage", "rag": "rag", "services": "services", "tests": "tests"}
TOTAL_LINE = re.compile(r"^(?:\[(?:info|error)\]\s+)?(Passed|Failed): Total (\d+), Failed (\d+), Errors (\d+), Passed (\d+)(?:, Skipped (\d+))?")
MASK_LINES = re.compile(r"(analysis code [0-9a-f]{12,40} \(HEAD [0-9a-f]{12,40}, dirty=(?:true|false)\))")
MASK_KEYS = ("analysis_code", "head_commit", "analysis_last_commit")


def module_of(suite: str) -> str:
    parts = suite.split(".")
    if len(parts) >= 2 and parts[0] == "scholarchain":
        return PACKAGE_MODULE.get(parts[1], parts[1])
    return "(unknown)"


def parse_junit(root: Path) -> List[Dict[str, Any]]:
    """Per-test results from every target/test-reports/*.xml under root (the scratch build)."""
    import xml.etree.ElementTree as ET
    tests: List[Dict[str, Any]] = []
    for p in sorted(Path(root).glob("**/target/test-reports/*.xml")):
        try:
            tree = ET.parse(p)
        except ET.ParseError:
            tests.append({"suite": p.name, "module": "(unknown)", "name": "<unparseable report>", "status": "failed"})
            continue
        for tc in tree.getroot().iter("testcase"):
            suite = tc.get("classname") or ""
            st = "passed"
            if tc.find("failure") is not None or tc.find("error") is not None:
                st = "failed"
            elif tc.find("skipped") is not None:
                st = "ignored"
            tests.append({"suite": suite, "module": module_of(suite), "name": tc.get("name") or "", "status": st})
    tests.sort(key=lambda t: (t["module"], t["suite"], t["name"], t["status"]))
    return tests


def parse_sbt(text: str, source: str, exit_code: Optional[int], junit_tests: Optional[List[Dict[str, Any]]] = None) -> Dict[str, Any]:
    suites: Dict[str, Dict[str, Any]] = {}
    started = set()
    totals = []
    success_line = error_line = 0
    for raw in text.splitlines():
        line = ANSI.sub("", raw).rstrip()
        m = RUN_STARTED.match(line)
        if m:
            started.add(m.group(1))
            continue
        m = RUN_FINISHED.match(line)
        if m:
            s = m.group(1)
            failed, ignored, total = int(m.group(2)), int(m.group(3)), int(m.group(4))
            suites[s] = {"suite": s, "module": module_of(s), "failed": failed, "ignored": ignored, "total": total,
                         "passed": total - failed - ignored}
            continue
        m = TOTAL_LINE.match(line)
        if m:
            totals.append({"kind": m.group(1), "total": int(m.group(2)), "failed": int(m.group(3)), "errors": int(m.group(4)),
                           "passed": int(m.group(5)), "skipped": int(m.group(6) or 0)})
        if line.startswith("[success]"):
            success_line += 1
        if line.startswith("[error]"):
            error_line += 1
    per_module: Dict[str, Dict[str, int]] = {}
    for s in suites.values():
        d = per_module.setdefault(s["module"], {"suites": 0, "total": 0, "passed": 0, "failed": 0, "ignored": 0})
        d["suites"] += 1
        for k in ("total", "passed", "failed", "ignored"):
            d[k] += s[k]
    tests = junit_tests or []
    return {"schema": "scholarchain-p16-sbt-summary.v2", "source": source, "exit_code": exit_code,
            "build_passed": (exit_code == 0) if isinstance(exit_code, int) else False,
            "per_module": dict(sorted(per_module.items())), "suites": [suites[k] for k in sorted(suites)],
            "suites_started_not_finished": sorted(started - set(suites)), "sbt_totals_lines": totals,
            "tests_total": sum(s["total"] for s in suites.values()), "tests_failed": sum(s["failed"] for s in suites.values()),
            "success_lines": success_line, "error_lines": error_line,
            "tests": tests, "tests_source": "JUnit XML target/test-reports/*.xml of the scratch build" if tests else "none supplied",
            "note": "per-suite counts from 'Test run <suite> finished: f failed, i ignored, t total' lines (tests are forked); durations dropped"}


def cmd_parse(a: argparse.Namespace) -> int:
    log = Path(a.log)
    code: Any = None
    if a.exit_file and Path(a.exit_file).is_file():
        v = Path(a.exit_file).read_text().strip()
        code = int(v) if re.fullmatch(r"-?\d+", v) else v  # "timeout" when sbt hit the time limit
    junit = parse_junit(Path(a.junit_root)) if a.junit_root else None
    s = parse_sbt(log.read_text(encoding="utf-8", errors="replace"), a.source or C.label_path(log), code, junit)
    if a.out:
        C.write_json(Path(a.out), s)
    else:
        sys.stdout.write(C.dumps(s))
    return 0


def _outside_repo(p: Path) -> bool:
    r, q = REPO.resolve(), Path(p).resolve()
    return not (q == r or r in q.parents)


def cmd_clean_build(a: argparse.Namespace) -> int:
    scratch = Path(a.scratch)
    if not _outside_repo(scratch):
        print("g7: REFUSED: --scratch must be outside the repository", file=sys.stderr)
        return 3
    src = scratch / "src"
    src.mkdir(parents=True, exist_ok=False)
    arch = subprocess.run(["git", "-C", str(REPO), "archive", "--format=tar", "HEAD"], capture_output=True, timeout=600)
    if arch.returncode != 0:
        print("g7: git archive failed", file=sys.stderr)
        return 4
    with tarfile.open(fileobj=io.BytesIO(arch.stdout)) as t:
        for m in t.getmembers():
            if m.name.startswith("/") or ".." in Path(m.name).parts:
                print("g7: REFUSED: unsafe path in archive", file=sys.stderr)
                return 4
            if m.issym() or m.islnk():
                target = Path(m.name).parent / m.linkname if m.issym() else Path(m.linkname)
                if m.linkname.startswith("/") or ".." in target.parts:
                    print("g7: REFUSED: link in archive points outside the extraction directory", file=sys.stderr)
                    return 4
            if not (m.isfile() or m.isdir() or m.issym() or m.islnk()):
                print("g7: REFUSED: special file in archive", file=sys.stderr)
                return 4
        t.extractall(src)
    head = subprocess.run(["git", "-C", str(REPO), "rev-parse", "HEAD"], capture_output=True, text=True).stdout.strip()
    (scratch / "archived-commit.txt").write_text(head + "\n")
    # Stated limit: "offline" is enforced only through COURSIER_MODE=offline (dependencies from the
    # local cache; a cache miss fails the build and is recorded). Nothing else blocks the network.
    env = dict(os.environ, COURSIER_MODE="offline")
    code = "error"
    with open(scratch / "sbt-check.txt", "w", encoding="utf-8") as f:
        try:
            p = subprocess.run(["sbt", "-batch", "-no-colors", "check"], cwd=str(src), stdout=f, stderr=subprocess.STDOUT,
                               timeout=int(a.timeout), env=env)
            code = str(p.returncode)
        except subprocess.TimeoutExpired:
            code = "timeout"
        finally:
            (scratch / "sbt-check.exit").write_text(f"{code}\n")
    print(f"g7: clean-build exit {code}; log {scratch / 'sbt-check.txt'}; JUnit reports under {src}")
    return 0


def _mask(text: str) -> str:
    text = MASK_LINES.sub("analysis code <masked>", text)
    try:
        obj = json.loads(text)
    except ValueError:
        return text

    def scrub(o: Any) -> Any:
        if isinstance(o, dict):
            return {k: ("<masked>" if k in MASK_KEYS else scrub(v)) for k, v in o.items()}
        if isinstance(o, list):
            return [scrub(x) for x in o]
        return o
    return json.dumps(scrub(obj), indent=2, sort_keys=True)


def _tracked(prefix: str) -> List[str]:
    p = subprocess.run(["git", "-C", str(REPO), "ls-files", "-z", "--", prefix], capture_output=True, timeout=120)
    if p.returncode != 0:
        raise RuntimeError("git ls-files failed")
    return sorted(x for x in p.stdout.decode("utf-8", "replace").split("\0") if x)


def _scrub(msg: str) -> str:
    sys.path.insert(0, str(REPO / "experiments" / "collectors"))
    import getpass
    import redact as R
    try:
        user = getpass.getuser()
    except Exception:
        user = None
    return R.redact_text(msg, R.build_rules(repo=REPO, user=user))


def compare_dirs(a: Path, b: Path, committed: Optional[set] = None) -> Dict[str, Any]:
    """a = committed side (only the files in `committed`, the git-tracked set, when given), b = regenerated."""
    fa = set(committed) if committed is not None else {p.relative_to(a).as_posix() for p in a.rglob("*") if p.is_file()}
    fb = {p.relative_to(b).as_posix() for p in b.rglob("*") if p.is_file()}
    files = []
    for rel in sorted(fa | fb):
        if rel not in fa or rel not in fb:
            files.append({"file": rel, "present": "committed only" if rel in fa else "regenerated only"})
            continue
        ba, bb = (a / rel).read_bytes(), (b / rel).read_bytes()
        same = ba == bb
        masked_same = same or _mask(ba.decode("utf-8", "replace")) == _mask(bb.decode("utf-8", "replace"))
        d = {"file": rel, "byte_identical": same, "identical_after_masking_analysis_provenance": masked_same}
        if not masked_same:
            diff = list(difflib.unified_diff(_mask(ba.decode("utf-8", "replace")).splitlines(), _mask(bb.decode("utf-8", "replace")).splitlines(), lineterm="", n=0))
            d["differing_lines"] = sum(1 for l in diff if l[:1] in "+-" and not l.startswith(("+++", "---")))
        files.append(d)
    return {"files": files, "byte_identical": all(f.get("byte_identical") for f in files),
            "identical_after_masking": all(f.get("identical_after_masking_analysis_provenance") for f in files)}


def cmd_regen(a: argparse.Namespace) -> int:
    scratch = Path(a.scratch)
    if not _outside_repo(scratch):
        print("g7: REFUSED: --scratch must be outside the repository", file=sys.stderr)
        return 3
    scratch.mkdir(parents=True, exist_ok=False)
    results = []
    tracked = _tracked("experiments/results/derived")  # committed files only (git ls-files), never untracked leftovers
    runs: Dict[str, set] = {}
    for rel in tracked:
        parts = rel.split("/")
        if len(parts) >= 6:
            runs.setdefault(parts[3], set()).add(parts[4])
    for exp in sorted(runs):
        script = SCRIPT_FOR.get(exp)
        for run_name in sorted(runs[exp]):
            run_dir = DERIVED / exp / run_name
            raw = RAW / exp / run_dir.name
            entry: Dict[str, Any] = {"experiment": exp, "run": run_dir.name, "script": f"experiments/analysis/{script}" if script else None}
            if not script or not raw.is_dir():
                entry["status"] = "not regenerable: no derive script or no published raw run"
                results.append(entry)
                continue
            out = scratch / exp / run_dir.name
            out.parent.mkdir(parents=True, exist_ok=True)
            cmd = [sys.executable, "-I", str(REPO / "experiments" / "analysis" / script), "--raw", str(raw), "--out", str(out)]
            if exp == "d1-query-load-1task-dev":
                seed = ((C.read_json(run_dir / "summary.json") or {}).get("derivation") or {}).get("bootstrap_seed")
                if seed is not None:
                    cmd += ["--seed", str(seed)]
            p = subprocess.run(cmd, capture_output=True, text=True, timeout=1800, cwd=str(REPO))
            entry["exit_code"] = p.returncode
            if p.returncode != 0:
                entry["status"] = "derive failed"
                entry["stderr_tail"] = [_scrub(l) for l in p.stderr.splitlines()[-3:]]
            else:
                # The E reproduction file lives in the run-2 folder; it is regenerated by compare_runs.py, not by the derive script.
                prefix = f"experiments/results/derived/{exp}/{run_name}/"
                cmpres = compare_dirs(run_dir, out, {r[len(prefix):] for r in tracked if r.startswith(prefix)})
                for f in cmpres["files"]:
                    if f["file"].startswith("reproduction-") and f.get("present") == "committed only":
                        f["note"] = "made by experiments/analysis/compare_runs.py, regenerated separately below"
                entry.update(status="compared", **cmpres)
                entry["plots"] = sorted(f["file"] for f in cmpres["files"] if f["file"].endswith(".png.skipped"))
            results.append(entry)
    # E reproduction file
    e = DERIVED / "e-retrieval-modes-dev"
    rep: Dict[str, Any] = {"status": "skipped"}
    # N5: the two E headline runs come from the p16 manifest (parameters.g3_headline_runs), as in g3.
    e1, e2 = (C.read_json(REPO / a.manifest).get("parameters") or {})["g3_headline_runs"]
    r1, r2 = scratch / "e-retrieval-modes-dev" / e1 / "summary.json", scratch / "e-retrieval-modes-dev" / e2 / "summary.json"
    committed = e / e2 / f"reproduction-{e1}-{e2}.json"
    if r1.is_file() and r2.is_file():
        outp = scratch / "e-reproduction.json"
        p = subprocess.run([sys.executable, "-I", str(REPO / "experiments" / "analysis" / "compare_runs.py"), "--manifest", "experiments/manifests/e-retrieval-modes-dev.json",
                            "--a", str(r1), "--b", str(r2), "--out", str(outp)],  # the REGENERATED summaries
                           capture_output=True, text=True, timeout=600, cwd=str(REPO))
        rep = {"exit_code": p.returncode, "regenerated_verdict": (C.read_json(outp) or {}).get("verdict") if outp.is_file() else None,
               "committed_verdict": (C.read_json(committed) or {}).get("verdict") if committed.is_file() else None}
        if outp.is_file() and committed.is_file():
            rep["byte_identical"] = outp.read_bytes() == committed.read_bytes()
            rep["identical_after_masking"] = _mask(outp.read_text()) == _mask(committed.read_text())
    chk = subprocess.run([sys.executable, "-I", str(REPO / "experiments" / "collectors" / "publish_raw.py"), "--check-derived", str(DERIVED)],
                         capture_output=True, text=True, timeout=1800, cwd=str(REPO))
    doc = {"schema": "scholarchain-p16-g7-regen.v1", "runs": results, "e_reproduction": rep,
           "publish_raw_check_derived": {"exit_code": chk.returncode, "passed": chk.returncode == 0},
           "plots": "plots are .png.skipped placeholders in the committed derived folders: not regenerable (no plotting library was used)",
           "older_manifests_mode_check": "older manifests (A, H, D1, D2, F) refuse scripts/run-experiment.sh --mode check at HEAD after later collector changes (Phase 15 open item 4); reported as is, not run here (a human runs the runner)"}
    if a.out:
        C.write_json(Path(a.out), doc)
    else:
        sys.stdout.write(C.dumps(doc))
    return 0


def main(argv: Optional[List[str]] = None) -> int:
    ap = argparse.ArgumentParser()
    sub = ap.add_subparsers(dest="cmd", required=True)
    p = sub.add_parser("parse-sbt")
    p.add_argument("--log", required=True)
    p.add_argument("--exit-file")
    p.add_argument("--junit-root", help="the scratch build source dir; reads **/target/test-reports/*.xml for per-test names")
    p.add_argument("--source")
    p.add_argument("--out")
    p = sub.add_parser("clean-build")
    p.add_argument("--scratch", required=True)
    p.add_argument("--timeout", default="5400")
    p = sub.add_parser("regen")
    p.add_argument("--scratch", required=True)
    p.add_argument("--out")
    p.add_argument("--manifest", default="experiments/manifests/p16-offline-eval.json", help="p16 manifest; parameters.g3_headline_runs names the two E runs")
    a = ap.parse_args(argv)
    return {"parse-sbt": cmd_parse, "clean-build": cmd_clean_build, "regen": cmd_regen}[a.cmd](a)


if __name__ == "__main__":
    sys.exit(main())
