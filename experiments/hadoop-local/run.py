#!/usr/bin/env python3
"""Local Hadoop export run (environment "local"). Owner: experiment-engineer.

Run ONLY by a human, through the approved runner:
    scripts/run-experiment.sh --manifest experiments/manifests/h-hadoop-local-export.json --mode run

Runs the existing local entry point of the MapReduce chain J01..J09, unchanged:
    sbt -batch "hadoop/Test/runMain scholarchain.hadoop.pipeline.LocalBoundedRun <mode>"
(modules/hadoop/README.md "local bounded run"; modules/hadoop/src/test/scala/scholarchain/
hadoop/pipeline/LocalBoundedRun.scala). LocalBoundedRun runs the chain twice (run1, run2) over the
mode's committed inputs, compares every output checksum and counter, and exits 1 on a difference.
It makes no network call. It runs the Hadoop jobs on LocalJobRunner, NOT on EMR.

DATA-LOSS GUARD: LocalBoundedRun deletes modules/hadoop/target/bounded-run/<mode> before it starts
(LocalBoundedRun.scala:55). For mode raw-dblp-prefix-spread that directory holds the J09 export
that is the Phase 6 Spark Round 1 input of record (PHASE6-EMR-RUNBOOK.md section 2) and the A/B
upload source. This command never deletes anything: it REFUSES to start while that directory
exists. Moving it aside is a human decision (manifest operator_commands), taken only after the
A and B inputs are uploaded.

Recorded into the raw run in the runner's data root (create-only; published into
experiments/results/raw/ only after the run window, by experiments/collectors/publish_raw.py):
run-meta.json, preflight.json, rejected-lines.json, outcome.json, SHA256SUMS, and REDACTED copies
of sbt.txt (the sbt console output; named .txt because .gitignore ignores *.log and publish_raw.py
refuses an ignored name, F3), counters-run*.tsv, checksums-run*.txt and
sidecars/<run>/<job path>/_provenance.json and _job-parameters.json, with redaction-manifest.json.
Digests that could encode a redacted value are rewritten to keyed forms in the published copies
(G1 round 2, experiments/collectors/redact.py hash_rules): run IDs (runId, run=<hex> path segments,
including the sidecars/ directory names) become run:hmac-<32 hex> / run=hmac-<32 hex>, configHash
values become hmac-sha256:<hex>, and every value in checksums-run*.txt becomes hmac-sha256:<hex>.
The mapping is deterministic, so run1 and run2 still compare equal where they were equal.
The unredacted originals (the live sbt.txt, the copied files and every record this wrapper writes;
sidecars hold absolute file:// paths with the user name) stay in
$SCHOLARCHAIN_EXPERIMENT_OUTPUT/originals/ (experiments/collectors/redact.py). The output data
itself stays in modules/hadoop/target/ (not copied).

Exit codes: 0 the bounded run passed; 3 precondition failed (nothing ran); 4 the run failed or
the two runs differed (recorded).
"""

from __future__ import annotations

import argparse
import json
import shutil
import subprocess
import sys
import urllib.parse
from pathlib import Path
from typing import Any, Dict, List

sys.path.insert(0, str(Path(__file__).resolve().parents[2] / "experiments" / "collectors"))
import redact as R  # noqa: E402
import sc_exp as X  # noqa: E402

KNOWN_MODES = ("samples", "raw-dblp-prefix", "raw-dblp-prefix-spread")
SBT_OUT = "sbt.txt"


def git(*args: str) -> str:
    p = subprocess.run(["git", "-C", str(X.REPO), *args], capture_output=True, text=True, timeout=60)
    return p.stdout.strip() if p.returncode == 0 else f"<git {' '.join(args)} failed: {p.returncode}>"


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--manifest", required=True)
    ap.add_argument("--originals-dir", help="standalone only: where unredacted originals go (outside the repository); "
                                            "under the runner the default is $SCHOLARCHAIN_EXPERIMENT_OUTPUT/originals")
    a = ap.parse_args()
    m = X.load_manifest(a.manifest)
    p = m["parameters"]
    mode = p["mode"]
    if mode not in KNOWN_MODES:
        raise SystemExit(f"parameters.mode must be one of {KNOWN_MODES}")
    target = X.REPO / "modules" / "hadoop" / "target" / "bounded-run" / mode
    cmd: List[str] = list(p["sbt_command"])
    if cmd[-1] != f"hadoop/Test/runMain scholarchain.hadoop.pipeline.LocalBoundedRun {mode}":
        raise SystemExit("parameters.sbt_command must end with the LocalBoundedRun runMain for parameters.mode")
    try:
        R.check_literals(R.env_literals())  # $SCHOLARCHAIN_REDACT_LITERALS, if set, must be valid
    except R.LiteralError as e:
        raise SystemExit(f"[hadoop-local] REFUSED: {e}")
    # F1: every record written below goes through the run's rules; originals stay in the data root.
    run = X.RawRun(m["id"], originals_dir=a.originals_dir)
    print(f"[hadoop-local] raw results: {run.rel()}", flush=True)
    red = run.redactor
    originals: List[str] = []  # relative paths kept under originals and published redacted
    state = {"published": False}

    def publish_all() -> None:
        """Redacted copies of every copied original into the raw run (redaction-manifest.json is
        written by run.close() or record_interrupt, after outcome.json). Runs at the end and, on
        SIGINT/SIGTERM, from record_interrupt (a partial sbt.txt is published redacted, never raw)."""
        if state["published"]:
            return
        state["published"] = True
        for rel in originals:
            if red.original_path(rel).exists() and not red.safe_dest(run.dir, red.dest_rel(rel)).exists():
                red.publish(rel)

    X.FINALIZERS.append(publish_all)

    def keep_original(src: Path, rel: str) -> None:
        dst = red.original_path(rel)
        dst.parent.mkdir(parents=True, exist_ok=True)
        with open(src, "rb") as s, open(dst, "xb") as d:
            shutil.copyfileobj(s, d)
        originals.append(rel)

    run.write_json("run-meta.json", {
        "experiment_id": m["id"], "manifest": a.manifest, "manifest_sha256": X.sha256_file(X.REPO / a.manifest),
        "git_commit_under_test": m["git_commit_under_test"], "dataset_manifest_version": m["dataset_manifest_version"],
        "environment": m["environment"], "seed": m["seed"], "parameters": p, "resource_limits": m["resource_limits"],
        "started_utc": X.utc_now(), "raw_dir": run.label(),
        "git_head": git("rev-parse", "HEAD"), "git_status_porcelain_empty": git("status", "--porcelain") == "",
    })
    checks: List[Dict[str, Any]] = []
    exists = target.exists()
    checks.append({"check": f"{target.relative_to(X.REPO)} does not exist (LocalBoundedRun would delete it)", "ok": not exists})
    free_gib = shutil.disk_usage(str(X.REPO)).free / 2**30
    checks.append({"check": f"free disk >= {p['min_free_gib']} GiB", "ok": free_gib >= float(p["min_free_gib"]), "observed_gib": round(free_gib, 1)})
    checks.append({"check": "command available", "ok": shutil.which(cmd[0]) is not None, "observed": cmd[0]})
    ok = all(c["ok"] for c in checks)
    run.write_json("preflight.json", {"at_utc": X.utc_now(), "checks": checks, "passed": ok})
    if not ok:
        run.write_json("outcome.json", {"outcome": "precondition_failed", "failed": [c["check"] for c in checks if not c["ok"]], "ended_utc": X.utc_now()})
        run.close()
        print("[hadoop-local] PRECONDITION FAILED: " + "; ".join(c["check"] for c in checks if not c["ok"]), flush=True)
        return 3
    start_utc, t0 = X.utc_now(), X.mono()
    print(f"[hadoop-local] running: {' '.join(cmd)}", flush=True)
    # The ORIGINAL sbt output goes outside the repository; only its redacted copy enters the raw run.
    sbt_orig = red.original_path(SBT_OUT)
    sbt_orig.parent.mkdir(parents=True, exist_ok=True)
    originals.append(SBT_OUT)
    with open(sbt_orig, "x", encoding="utf-8") as log:
        proc = subprocess.Popen(cmd, cwd=str(X.REPO), stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True)
        X.CHILD_PROCESSES.append(proc)  # stopped by record_interrupt on SIGINT/SIGTERM
        assert proc.stdout is not None
        summary: List[str] = []
        for line in proc.stdout:
            log.write(line)
            log.flush()
            if "[bounded-run]" in line:
                summary.append(run.scrub(line.strip()))
                print(line.rstrip(), flush=True)
        rc = proc.wait()
    wall = round(X.mono() - t0, 1)
    copied: List[str] = []
    for name in ("counters-run1.tsv", "counters-run2.tsv", "checksums-run1.txt", "checksums-run2.txt"):
        src = target / name
        if src.exists():
            keep_original(src, name)
            copied.append(name)
    rejected: List[Dict[str, Any]] = []
    sidecars = 0
    for rn in ("run1", "run2"):
        base = target / rn
        if not base.exists():
            continue
        for sc in sorted(base.rglob("_provenance.json")):
            rel = sc.parent.relative_to(target)
            for fname in ("_provenance.json", "_job-parameters.json"):
                src = sc.parent / fname
                if src.exists():
                    keep_original(src, str(Path("sidecars") / rel / fname))  # holds absolute file:// paths
            sidecars += 1
            try:
                pj = json.loads(sc.read_text(encoding="utf-8"))
            except Exception:
                continue
            for uri in pj.get("rejectedRecordUris") or []:
                path = Path(urllib.parse.urlparse(uri).path) if str(uri).startswith("file:") else None
                files = sorted(path.glob("part-*")) if path and path.is_dir() else ([path] if path and path.is_file() else [])
                lines = 0
                for f in files:
                    with open(f, "rb") as fh:
                        lines += sum(1 for _ in fh)
                rejected.append({"sidecar": str(rel), "uri_path_relative": str(path.relative_to(X.REPO)) if path and str(path).startswith(str(X.REPO)) else None,
                                 "files": len(files), "lines": lines, "found": bool(files)})
    run.write_json("rejected-lines.json", rejected)
    publish_all()
    passed = rc == 0 and any("counters identical=true" in s for s in summary)
    run.write_json("outcome.json", {
        "outcome": "passed" if passed else "failed", "sbt_exit_code": rc, "bounded_run_summary": summary,
        "wall_seconds": wall, "started_utc": start_utc, "ended_utc": X.utc_now(),
        "copied": copied, "sidecar_dirs": sidecars, "rejected_files_counted": len(rejected),
        "note": "Local LocalJobRunner run. No Hadoop job ran on EMR.",
    })
    run.close()  # redaction-manifest.json (every file, incl. outcome.json), then SHA256SUMS
    print(f"[hadoop-local] {'passed' if passed else 'FAILED'} rc={rc} wall={wall}s raw={run.rel()}", flush=True)
    return 0 if passed else 4


if __name__ == "__main__":
    X.install_signal_handlers()
    try:
        sys.exit(main())
    except KeyboardInterrupt as e:  # SIGINT or SIGTERM: stop sbt, record, keep sbt.txt
        sys.exit(X.record_interrupt(str(e)))
