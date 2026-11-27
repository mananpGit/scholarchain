#!/usr/bin/env python3
"""Render `aws emr add-steps` step JSON for experiments A and B. Owner: experiment-engineer.

LOCAL ONLY: reads the manifest and local files, prints JSON to stdout. It makes no AWS call,
writes no file, and submits nothing. The HUMAN redirects the output to a file outside the
repository and submits it:
    python3 experiments/emr-spark/render_steps.py --manifest <m> ... > "$TMPDIR/step.json"
    aws emr add-steps --region us-east-2 --cluster-id <j-...> --steps "file://$TMPDIR/step.json"

Every spark-submit setting comes from the manifest's parameters.spark_submit (single source),
so A and B differ only where their manifests differ. Arguments follow
modules/spark/PHASE6-EMR-RUNBOOK.md sections 3.5 and 4.1-4.5, with two changes required by this
stack: inputs and outputs live in the EMR work bucket (nodes may write only under
pipeline/<env>/, infra/terraform/runtime/iam.tf), and event logs go to S3 (runbook 6.3 option 2).

Upstream identity (runbook 4.0): pass each upstream run-manifest.json as a LOCAL file the human
downloaded with `aws s3 cp` (no reformatting). This tool reads its raw bytes, computes the
sha256, takes runId, and refuses unless the file is one JSON object, runId is a run:<32 hex>
string, the round's shape matches its writer (round 1: no checkpoint; rounds 2, 2-flagged, 3: no
outputUri), status is COMPLETE and the manifest's output location
(outputUri for round 1; checkpoint.dir minus /checkpoints for rounds 2, 2-flagged and 3) is the
expected round of the SAME attempt, and every counts table URI lies under that round's tables/
(runbook retry rule: never mix attempts).

Subcommands:
  prepare   steps, in order: check-lifetime-timer (systemctl list-timers on the primary must show
            scholarchain-max-lifetime; prints MISSING otherwise), fetch-jar (aws s3 cp to the
            primary node), check-jar (sha256sum), inspect-defaults (grep the extraJavaOptions and
            eventLog keys of /etc/spark/conf/spark-defaults.conf), and inspect-yarn (`yarn node
            -list -showDetails` plus the yarn-site.xml NodeManager keys and the capacity-scheduler
            resource calculator; B's sizing is read from its output). Every inspect step ends in
            `|| true`, so no match is not a failure.
  round     one Spark round: --round r1|r2|r2f|r3|r4 with the upstream manifests it needs.
            B (num_executors "measured"): --prepare-log <inspect-yarn stdout(.gz)> with
            --core-hosts <the core nodes' private DNS names>, or --yarn-memory-mb/--yarn-vcores.

Exit codes: 0 rendered; 2 usage; 3 refused (bad upstream manifest, missing or malformed argument,
missing file, sizing outside the recorded rules).
"""

from __future__ import annotations

import argparse
import hashlib
import json
import re
import sys
from pathlib import Path
from typing import Any, Dict, List

REPO = Path(__file__).resolve().parents[2]
RUN_ID = re.compile(r"^run:[0-9a-f]{32}$")
ATTEMPT = re.compile(r"^a[0-9]{2}$")
RUN_NAME = re.compile(r"^[0-9]{8}T[0-9]{6}Z-[0-9a-f]{6}$")
BUCKET = re.compile(r"^[a-z0-9][a-z0-9.-]{1,61}[a-z0-9]$")
JOPTS = "-Duser.timezone=UTC -Duser.language=en -Duser.country=US -Dfile.encoding=UTF-8"
ROUND_DIR = {"r1": "round-1", "r2": "round-2", "r2f": "round-2-flagged", "r3": "round-3", "r4": "round-4"}
CLASS = {
    "r1": "scholarchain.spark.phase6.Round1GraphBuild",
    "r2": "scholarchain.spark.phase6.Round2GraphAnalytics",
    "r2f": "scholarchain.spark.phase6.Round2GraphAnalytics",
    "r3": "scholarchain.spark.phase6.Round3GraphAnalytics",
    "r4": "scholarchain.spark.phase6.Round4Exports",
}
NEEDS = {"r1": [], "r2": ["r1"], "r2f": ["r1", "r2"], "r3": ["r1", "r2f"], "r4": ["r1", "r2f", "r3"]}
# The five steps Phase 6 ran, in order (human-gate.md Runs table; runbook section 4).
ROUND_SEQUENCE = ["r1", "r2", "r2f", "r3", "r4"]


def refuse(msg: str) -> None:
    print(f"render_steps: REFUSED: {msg}", file=sys.stderr)
    sys.exit(3)


def upstream(path: str, rnd: str, prefix_b: str) -> Dict[str, str]:
    try:
        raw = Path(path).read_bytes()
    except OSError as e:
        refuse(f"--upstream {rnd}={path}: cannot read the file ({type(e).__name__}); download the round's run-manifest.json first")
    try:
        j = json.loads(raw.decode("utf-8"))
    except Exception:
        refuse(f"{path} is not JSON")
    # F10: type-check before any .get(), so a non-object (array, string, number) is refused with
    # exit 3 rather than failing with a traceback.
    if not isinstance(j, dict):
        refuse(f"{path}: not a JSON object")
    if j.get("status") != "COMPLETE":
        refuse(f"{path}: status is {j.get('status')!r}, not COMPLETE")
    rid = j.get("runId", "")
    if not isinstance(rid, str) or not RUN_ID.match(rid):
        refuse(f"{path}: runId {rid!r} is not run:<32 hex>")
    # F11: per-round shape of the real writers. Round1GraphBuild writes outputUri and no
    # checkpoint; Round2GraphAnalytics and Round3GraphAnalytics write checkpoint and no outputUri.
    if rnd == "r1" and "checkpoint" in j:
        refuse(f"{path}: a round-1 manifest carries no checkpoint (Round1GraphBuild); this is another round's manifest")
    if rnd != "r1" and "outputUri" in j:
        refuse(f"{path}: a {ROUND_DIR[rnd]} manifest carries no outputUri (only Round1GraphBuild writes it)")
    want = f"{prefix_b}/{ROUND_DIR[rnd]}"
    # Only round 1 writes outputUri (Round1GraphBuild "outputUri"). Rounds 2, 2-flagged and 3
    # write checkpoint.dir = <output-uri>/checkpoints (Round2GraphAnalytics / Round3GraphAnalytics
    # "checkpoint" -> "dir"). Every round writes its tables as FLAT keys "table.<name>" in
    # "counts", each {rows, parquetFiles, contentHashSum, uri = <output-uri>/tables/<name>}
    # (Round1 put(s"table.$name"), Round2 and Round3 likewise), so the table check applies to
    # round 1 as well. Anything unexpected refuses (fail closed). The location is only CHECKED
    # here; the URIs passed to Spark are built from the prefix, never read from the manifest.

    def _out_dir(m: Dict[str, Any]) -> str:
        if "outputUri" in m:  # round 1
            return str(m["outputUri"]).rstrip("/")
        cp_obj = m.get("checkpoint")
        if not isinstance(cp_obj, dict):  # absent, null, or not an object
            return ""
        cp = str(cp_obj.get("dir", "")).rstrip("/")  # rounds 2, 2-flagged, 3
        return cp[: -len("/checkpoints")] if cp.endswith("/checkpoints") else ""

    if _out_dir(j) != want:
        refuse(f"{path}: output location is not {want} (another attempt, round or run; runbook retry rule)")
    cp_obj = j.get("checkpoint")
    if cp_obj is not None and (not isinstance(cp_obj, dict) or str(cp_obj.get("dir", "")).rstrip("/") != want + "/checkpoints"):
        refuse(f"{path}: checkpoint.dir is not {want}/checkpoints")
    counts = j.get("counts")
    if not isinstance(counts, dict):
        refuse(f"{path}: counts is missing or not an object")
    tables = {k: v for k, v in counts.items() if str(k).startswith("table.")}
    uris = [v.get("uri") if isinstance(v, dict) else None for v in tables.values()]
    uris += [v["uri"] for k, v in counts.items() if k not in tables and isinstance(v, dict) and "uri" in v]
    if not uris or any(not isinstance(u, str) or not u.startswith(want + "/tables/") or u == want + "/tables/" for u in uris):
        refuse(f"{path}: table URIs are not all under {want}/tables/")
    return {"id": rid, "sha": hashlib.sha256(raw).hexdigest()}


def _mib(text: str) -> int:
    t = text.strip().lower()
    for suf, mul in (("g", 1024), ("m", 1)):
        if t.endswith(suf):
            return int(t[:-len(suf)]) * mul
    return int(t) // (1024 * 1024)  # bytes


NODE_ROW = re.compile(r"^\s*([A-Za-z0-9][A-Za-z0-9.-]*):\d+\s+(RUNNING|NEW|UNHEALTHY|DECOMMISSIONING|DECOMMISSIONED|LOST|REBOOTED|SHUTDOWN)\b")
CONFIGURED = re.compile(r"Configured Resources\s*:\s*<memory:(\d+),\s*vCores:(\d+)>")


def parse_prepare_log(path: str, core_hosts: List[str], core_nodes: int) -> Dict[str, Any]:
    """NodeManager memory and vcores of the CORE nodes, from the inspect-yarn step output (stdout
    or stdout.gz). Each `Configured Resources : <memory:M, vCores:V>` line of `yarn node -list
    -showDetails` belongs to the node row printed before it (`<host>:<port>  RUNNING ...`). Only
    nodes whose first DNS label matches one of --core-hosts count; their number must equal the
    manifest's core node count and their values must agree, or this refuses. Any other node (the
    primary, a task node) is ignored. yarn-site.xml values are recorded as informational only.
    Format UNTESTED on emr-spark-8.1.0; --yarn-memory-mb/--yarn-vcores remain the fallback."""
    p = Path(path)
    try:
        raw = p.read_bytes()
    except OSError as e:
        refuse(f"--prepare-log {path}: cannot read the file ({type(e).__name__})")
    if raw[:2] == b"\x1f\x8b":
        import gzip

        raw = gzip.decompress(raw)
    text = raw.decode("utf-8", errors="replace")
    if not core_hosts:
        refuse("--prepare-log needs --core-hosts (the core nodes' private DNS names, from aws emr list-instances --instance-fleet-type CORE)")
    wanted = {h.strip().split(".", 1)[0].lower() for h in core_hosts if h.strip()}
    per_node: Dict[str, tuple] = {}
    current = None
    for line in text.splitlines():
        row = NODE_ROW.match(line)
        if row:
            current = row.group(1).split(".", 1)[0].lower()
            continue
        cfg = CONFIGURED.search(line)
        if cfg and current is not None:
            per_node.setdefault(current, (int(cfg.group(1)), int(cfg.group(2))))
    core = {h: v for h, v in per_node.items() if h in wanted}
    if len(core) != core_nodes or len(wanted) != core_nodes:
        refuse(f"found Configured Resources for {len(core)} of the {core_nodes} core nodes named by --core-hosts "
               f"({len(per_node)} nodes in the log); need exactly {core_nodes}")
    values = set(core.values())
    if len(values) != 1:
        refuse(f"core nodes disagree on Configured Resources {sorted(values)}; pass --yarn-memory-mb/--yarn-vcores after checking")
    (mem_v, vc_v), = values
    info: Dict[str, Any] = {}
    for name, val in re.findall(r"<name>\s*([\w.\-]+)\s*</name>\s*(?:--\s*)?<value>\s*(\d+)\s*</value>", text):
        if name in ("yarn.nodemanager.resource.memory-mb", "yarn.nodemanager.resource.cpu-vcores"):
            info[name] = int(val)  # informational only (primary's file; not the source of the sizing)
    out: Dict[str, Any] = {"core_nodes_parsed": len(core), "other_nodes_ignored": len(per_node) - len(core), "yarn_site_informational": info}
    rc = re.findall(r"<name>\s*yarn\.scheduler\.capacity\.resource-calculator\s*</name>\s*(?:--\s*)?<value>\s*([\w.$]+)\s*</value>", text)
    if rc:
        out["resource_calculator"] = rc[0]
    mx = re.findall(r"<name>\s*yarn\.scheduler\.maximum-allocation-mb\s*</name>\s*(?:--\s*)?<value>\s*(\d+)", text)
    if mx:
        out["max_allocation_mb"] = int(mx[0])
    out["memory_mb"], out["vcores"] = mem_v, vc_v
    return out


def executor_count(p: Dict[str, Any], a: argparse.Namespace, notes_path: Path) -> Dict[str, Any]:
    """A: the fixed Phase 6 count. B (num_executors == "measured"): from the measured
    NodeManager memory and vcores. per_node = min(floor(memory / container), floor(vcores /
    executor_cores)); core capacity = per_node x core nodes; request = core capacity + one task
    node's worth (per_node x task units), so exactly the task node's worth pends. Within the
    expected memory range per_node is 2 and the request is core capacity + 2."""
    s = p["spark_submit"]
    if isinstance(s["num_executors"], int):
        return {"num_executors": s["num_executors"], "rule": "fixed"}
    if s["num_executors"] != "measured":
        refuse("spark_submit.num_executors must be an integer or \"measured\"")
    z = p["sizing"]
    measured: Dict[str, Any] = {}
    if a.prepare_log:
        hosts = [h for h in (a.core_hosts or "").replace(",", " ").split() if h]
        measured = parse_prepare_log(a.prepare_log, hosts, int(z["core_nodes"]))
    if a.yarn_memory_mb is not None:
        measured["memory_mb"] = a.yarn_memory_mb
    if a.yarn_vcores is not None:
        measured["vcores"] = a.yarn_vcores
    if "memory_mb" not in measured or "vcores" not in measured:
        refuse("B needs the measured NodeManager memory and vcores: --prepare-log <inspect-yarn stdout> or --yarn-memory-mb and --yarn-vcores")
    container = _mib(s["executor_memory"]) + _mib(s["executor_memory_overhead"])
    if "max_allocation_mb" in measured and container > measured["max_allocation_mb"]:
        refuse(f"executor container {container} MiB exceeds yarn.scheduler.maximum-allocation-mb {measured['max_allocation_mb']}")
    by_memory = measured["memory_mb"] // container
    by_vcores = measured["vcores"] // int(s["executor_cores"])
    per_node = min(by_memory, by_vcores)
    if per_node < 1:
        refuse(f"no executor of {container} MiB / {s['executor_cores']} vcores fits a node with {measured['memory_mb']} MiB / {measured['vcores']} vcores")
    core_cap = per_node * int(z["core_nodes"])
    n = core_cap + per_node * int(z["task_units"])
    lo, hi = z["expected_memory_mib_range"]
    in_range = lo <= measured["memory_mb"] <= hi
    calc = measured.get("resource_calculator")
    counts_vcores = bool(calc) and "DominantResourceCalculator" in calc
    # A memory-only YARN scheduler (DefaultResourceCalculator) places by memory alone: if that
    # differs from the vcore-bounded count, the pending count is not what the request assumes.
    placement_differs = by_memory != per_node and not counts_vcores
    info = {"num_executors": n, "rule": "measured", "memory_mb": measured["memory_mb"], "vcores": measured["vcores"],
            "resource_calculator": calc, "container_mib": container, "per_node_by_memory": by_memory, "per_node_by_vcores": by_vcores,
            "per_node": per_node, "core_capacity": core_cap, "pending_by_design": n - core_cap,
            "expected_memory_range": [lo, hi], "in_range": in_range, "placement_may_differ": placement_differs}
    needs_record = not in_range or placement_differs
    if needs_record and not a.sizing_out_of_range_recorded:
        why = []
        if not in_range:
            why.append(f"measured NodeManager memory {measured['memory_mb']} MiB is outside {lo}-{hi}")
        if placement_differs:
            why.append(f"a memory-only YARN scheduler would place {by_memory} per node, not {per_node} (resource calculator: {calc or 'unknown'})")
        refuse("; ".join(why) + f". The request is {n} ({per_node} per node). Record the measured values, the request and the reason "
               f"in sizing-notes.txt in the raw run directory (the data-root path the collector printed) BEFORE submitting round-1, "
               f"then re-run with --raw-run-dir <that directory> --sizing-out-of-range-recorded")
    if a.sizing_out_of_range_recorded:
        # BX3: the flag only counts when the record exists (create-only file written by the human).
        if not notes_path.is_file() or notes_path.stat().st_size == 0:
            refuse("--sizing-out-of-range-recorded given, but sizing-notes.txt does not exist in --raw-run-dir or is empty")
        info["sizing_notes"] = "sizing-notes.txt (raw run)"
    return info


def submit_prefix(p: Dict[str, Any], a: argparse.Namespace, b: str, num_executors: int) -> List[str]:
    s = p["spark_submit"]
    drv = (a.defaults_driver_opts + " " if a.defaults_driver_opts else "") + JOPTS
    exe = (a.defaults_executor_opts + " " if a.defaults_executor_opts else "") + JOPTS
    args: List[str] = []
    if a.step_timeout_minutes:
        args += ["timeout", "--kill-after=60", f"{int(a.step_timeout_minutes)}m"]
    args += [
        "spark-submit", "--master", "yarn", "--deploy-mode", "client",
        "--driver-memory", s["driver_memory"], "--num-executors", str(num_executors),
        "--executor-cores", str(s["executor_cores"]), "--executor-memory", s["executor_memory"],
        "--conf", f"spark.executor.memoryOverhead={s['executor_memory_overhead']}",
        "--conf", "spark.dynamicAllocation.enabled=false",
        "--conf", f"spark.default.parallelism={s['default_parallelism']}",
        "--conf", f"spark.sql.shuffle.partitions={s['shuffle_partitions']}",
        "--conf", "spark.sql.ansi.enabled=true",
        "--conf", "spark.sql.legacy.sizeOfNull=true",
        "--conf", "spark.speculation=false",
        "--conf", "spark.eventLog.enabled=true",
        "--conf", f"spark.eventLog.dir={b}/eventlogs/",
        "--conf", f"spark.executor.extraJavaOptions={exe}",
        "--driver-java-options", drv,
    ]
    for extra in s.get("extra_conf", []):
        args += ["--conf", extra]
    return args


def step(name: str, args: List[str]) -> Dict[str, Any]:
    return {"Type": "CUSTOM_JAR", "Name": name, "ActionOnFailure": "CONTINUE", "Jar": "command-runner.jar", "Args": args}


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("command", choices=["prepare", "round"])
    ap.add_argument("--manifest", required=True)
    ap.add_argument("--bucket", required=True, help="EMR work bucket name (terraform output emr_bucket_name)")
    ap.add_argument("--run-name", required=True, help="RUN NAME printed by emr_capacity.py")
    ap.add_argument("--attempt", default="a01")
    ap.add_argument("--round", choices=sorted(ROUND_DIR))
    ap.add_argument("--upstream", action="append", default=[], help="<r1|r2|r2f|r3>=<local run-manifest.json>")
    ap.add_argument("--round4-export-bucket", help="runbook section 4.5 --export-bucket value (round r4 only)")
    ap.add_argument("--defaults-driver-opts", default="", help="value of spark.driver.extraJavaOptions in spark-defaults.conf, if any (inspect-defaults step)")
    ap.add_argument("--defaults-executor-opts", default="", help="value of spark.executor.extraJavaOptions in spark-defaults.conf, if any")
    ap.add_argument("--step-timeout-minutes", type=int, help="optional backstop: wrap spark-submit in coreutils timeout (UNTESTED on this release)")
    ap.add_argument("--prepare-log", help="B: local copy of the inspect-yarn step stdout(.gz); NodeManager memory and vcores are read from it")
    ap.add_argument("--yarn-memory-mb", type=int, help="B: measured yarn.nodemanager.resource.memory-mb (overrides the log)")
    ap.add_argument("--yarn-vcores", type=int, help="B: measured yarn.nodemanager.resource.cpu-vcores (overrides the log)")
    ap.add_argument("--core-hosts", help="B with --prepare-log: the core nodes' private DNS names, comma or space separated "
                                         "(aws emr list-instances --instance-fleet-type CORE); used only to pick their lines, never written")
    ap.add_argument("--raw-run-dir", help="B: the raw run directory in the runner's data root that the collector printed "
                                          "(.../output/raw/<id>/<run name>); sizing-notes.txt is read from there")
    ap.add_argument("--sizing-out-of-range-recorded", action="store_true",
                    help="B: the measured memory is outside the expected range and the human has recorded it in sizing-notes.txt")
    a = ap.parse_args()
    if ".." in a.manifest or not a.manifest.startswith("experiments/manifests/"):
        refuse("manifest must be experiments/manifests/<id>.json")
    m = json.loads((REPO / a.manifest).read_text(encoding="utf-8"))
    p = m["parameters"]
    order = [(x.get("round"), x.get("renderer"), x.get("class")) for x in p.get("rounds_in_order", [])]
    if order != [(ROUND_DIR[k], k, CLASS[k]) for k in ROUND_SEQUENCE]:
        refuse("parameters.rounds_in_order must list the five Phase 6 rounds in order: " + ", ".join(ROUND_DIR[k] for k in ROUND_SEQUENCE))
    for k, v in (("inputs_prefix", p["inputs_prefix"]), ("spark_jar.s3_key", p["spark_jar"]["s3_key"])):
        if "<" in v or ">" in v:
            refuse(f"parameters.{k} still holds a placeholder ({v}); resolve it from infra/terraform/runtime/README.md before the content commit")
    if not BUCKET.match(a.bucket):
        refuse("bad bucket name")
    if not RUN_NAME.match(a.run_name):
        refuse("--run-name must be the <UTC stamp>-<6 hex> name printed by emr_capacity.py")
    if not ATTEMPT.match(a.attempt):
        refuse("--attempt must be aNN")
    root = p["output_root_template"].format(env=p["env"], id=m["id"], run=a.run_name)
    b = f"s3a://{a.bucket}/{root}/{a.attempt}"
    jar_local = f"/home/hadoop/{p['spark_jar']['local_name']}"
    tag = f"{m['id']}-{a.run_name}-{a.attempt}"
    if a.command == "prepare":
        steps = [
            # BX7: first, the hard-lifetime timer from the bootstrap action must exist on the primary.
            step(f"{tag}-check-lifetime-timer", ["bash", "-c", "systemctl list-timers --all 2>&1 | grep scholarchain-max-lifetime || echo 'MISSING: scholarchain-max-lifetime timer not found'"]),
            step(f"{tag}-fetch-jar", ["aws", "s3", "cp", f"s3://{a.bucket}/{p['spark_jar']['s3_key']}", jar_local, "--region", m["region"]]),
            step(f"{tag}-check-jar", ["sha256sum", jar_local]),
            step(f"{tag}-inspect-defaults", ["bash", "-c", "grep -E '^spark\\.(driver|executor)\\.extraJavaOptions|^spark\\.eventLog' /etc/spark/conf/spark-defaults.conf || true"]),
            # Read-only: the YARN memory and vcores each node offers, to check the executor-slot
            # arithmetic in the manifest (B depends on exactly 2 executors fitting per node).
            step(f"{tag}-inspect-yarn", ["bash", "-c", "yarn node -list -showDetails 2>&1 | head -n 80; grep -E -A1 'yarn.nodemanager.resource.(memory-mb|cpu-vcores)|yarn.scheduler.(maximum|minimum)-allocation-mb' /etc/hadoop/conf/yarn-site.xml || true; grep -E -A1 'yarn.scheduler.capacity.resource-calculator' /etc/hadoop/conf/capacity-scheduler.xml || true"]),
        ]
        print(json.dumps(steps, indent=2))
        return 0
    if not a.round:
        refuse("round needs --round")
    ups: Dict[str, Dict[str, str]] = {}
    given: Dict[str, str] = {}
    for u in a.upstream:
        k, sep, v = u.partition("=")
        if not sep or not k or not v:
            refuse(f"--upstream {u!r} is malformed: expected <r1|r2|r2f|r3>=<local run-manifest.json>")
        if k not in ROUND_DIR:
            refuse(f"--upstream {u!r}: {k!r} is not a round key (r1, r2, r2f, r3, r4)")
        if k in given:
            refuse(f"--upstream {k} given twice")
        given[k] = v
    for need in NEEDS[a.round]:
        if need not in given:
            refuse(f"--round {a.round} needs --upstream {need}=<local run-manifest.json>")
        ups[need] = upstream(given[need], need, b)
    extra = set(given) - set(NEEDS[a.round])
    if extra:
        refuse(f"unexpected --upstream for {sorted(extra)}")
    inp = f"s3a://{a.bucket}/{p['inputs_prefix'].rstrip('/')}"
    common = ["--git-commit", p["spark_program_git_commit"], "--git-dirty", "true", "--include-probabilistic-merges", "both",
              "--shuffle-partitions", str(p["spark_submit"]["shuffle_partitions"])]
    r = a.round
    notes_path = Path("/nonexistent/sizing-notes.txt")
    if a.raw_run_dir:
        rd = Path(a.raw_run_dir).resolve()
        if REPO.resolve() == rd or REPO.resolve() in rd.parents:
            refuse("--raw-run-dir must be the raw run in the runner's data root, outside the repository")
        if rd.name != a.run_name or rd.parent.name != m["id"] or not rd.is_dir():
            refuse(f"--raw-run-dir must be the existing directory .../raw/{m['id']}/{a.run_name} printed by the collector")
        notes_path = rd / "sizing-notes.txt"
    elif a.sizing_out_of_range_recorded:
        refuse("--sizing-out-of-range-recorded needs --raw-run-dir (where sizing-notes.txt was written)")
    sizing = executor_count(p, a, notes_path)
    print("render_steps: sizing " + json.dumps(sizing, sort_keys=True), file=sys.stderr)
    args = submit_prefix(p, a, b, sizing["num_executors"]) + ["--class", CLASS[r], jar_local]
    if r == "r1":
        args += ["--er-run-uri", f"{inp}/er-run/run=2d15ada20e845d426f38ea57231e7ad0",
                 "--hadoop-export-uri", f"{inp}/j09/run=7604eeb3714c447fa4d9246095cd5804",
                 "--output-uri", f"{b}/round-1",
                 "--window", "1000-2027", "--window", "2011-2015", "--window", "2016-2020", "--window", "2021-2025"] + common
    else:
        args += ["--round1-uri", f"{b}/round-1", "--round1-run-id", ups["r1"]["id"], "--round1-manifest-sha256", ups["r1"]["sha"]]
        if r in ("r2", "r2f"):
            args += ["--output-uri", f"{b}/{ROUND_DIR[r]}", "--maximum-team-work-cap", "100", "--checkpoint-every", "5", "--max-iterations", "200"] + common
            if r == "r2f":
                args += ["--previous-round2-uri", f"{b}/round-2", "--previous-round2-run-id", ups["r2"]["id"],
                         "--previous-round2-manifest-sha256", ups["r2"]["sha"]]
        else:
            args += ["--round2-uri", f"{b}/round-2-flagged", "--round2-run-id", ups["r2f"]["id"], "--round2-manifest-sha256", ups["r2f"]["sha"]]
            if r == "r3":
                args += ["--output-uri", f"{b}/round-3"] + common
            else:
                if not a.round4_export_bucket or not BUCKET.match(a.round4_export_bucket):
                    refuse("--round r4 needs --round4-export-bucket (runbook section 4.5 value)")
                args += ["--round3-uri", f"{b}/round-3", "--round3-run-id", ups["r3"]["id"], "--round3-manifest-sha256", ups["r3"]["sha"],
                         "--output-uri", f"{b}/round-4", "--export-bucket", a.round4_export_bucket] + common
    print(json.dumps([step(f"{tag}-{ROUND_DIR[r]}", args)], indent=2))
    return 0


if __name__ == "__main__":
    sys.exit(main())
