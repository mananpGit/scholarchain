#!/usr/bin/env python3
"""EMR capacity collector for experiments A and B. Owner: experiment-engineer.

Run by a HUMAN, either through the approved runner (the A and B manifests name this file as
command[0]):
    scripts/run-experiment.sh --manifest experiments/manifests/<id>.json --mode run
or standalone against a known cluster (no runner, for a re-collection):
    python3 experiments/collectors/emr_capacity.py --manifest <manifest> --cluster-id <j-...>

READ-ONLY. Every AWS call goes through sc_exp.aws, which refuses any operation that is not
describe-*, list-* or get-* (S3 objects are read with s3api get-object). Nothing is started,
stopped, scaled, uploaded or deleted. It never submits a step.

Cluster: with --cluster-id the ID is used as given. With --discover (what the manifests use,
because the ID exists only after the human's apply) the collector polls `emr list-clusters
--created-after <collector start>` for parameters.cluster_name, every sample_interval_seconds, for
at most cluster_wait_minutes. Start it BEFORE `terraform apply`, so that a create-time failure
(for example a ValidationException on instance fleets or managed scaling) is observed and
recorded as a finding (a TERMINATED_WITH_ERRORS cluster with its reason, or no cluster at all).

Where it writes: the raw run in the runner's data root ($SCHOLARCHAIN_EXPERIMENT_OUTPUT/raw/<id>/<run>/,
never the repository during the run window; experiments/collectors/publish_raw.py publishes it after
the window). Every downloaded file AND every record the collector writes (samples.jsonl, gaps.jsonl,
final-*.json, bootstrap-actions.json, outcome.json and the rest) is kept unredacted in
$SCHOLARCHAIN_EXPERIMENT_OUTPUT/originals/ and only its copy redacted with the run's rules,
including the run-time literals, enters the raw run (experiments/collectors/redact.py,
redaction-manifest.json); destinations are resolved and must stay inside their base.

Samples (append-only JSONL, raw/<id>/<run>/samples.jsonl), every sample_interval_seconds:
  describe-cluster (state, reason, timeline, release, collection type, applications),
  list-instance-fleets (target/provisioned On-Demand and Spot capacity, state, per fleet),
  list-instances (ID, fleet, type, market, state, timeline; NO DNS names or IP addresses),
  list-steps (name, state, timeline, failure details, arguments redacted),
  get-managed-scaling-policy (compute limits).
A call that fails is recorded in the sample ("errors") and as a gap line in gaps.jsonl; a sample
that starts later than gap_factor * interval after the previous one is recorded as a gap too.
Nothing is silently dropped.

Stops on: the cluster reaching TERMINATED or TERMINATED_WITH_ERRORS (after one final sample),
SIGINT or SIGTERM (clean stop, then finalisation; a second signal skips finalisation), or
max_collect_minutes. Finalisation (each part recorded, a failed part never hides the others):
  final-*.json snapshots; available-metrics.json (cloudwatch list-metrics for the cluster, which
  confirms at run time which metric names exist); cloudwatch-emr.json (get-metric-data for
  parameters.cloudwatch_metrics); evidence/ (run-manifest.json, stage-metrics.tsv,
  export-manifest.json under the run's output root, event logs up to a byte cap); step-logs/
  (stdout.gz, stderr.gz, controller.gz of every step, up to a byte cap); s3-listing.json (keys and
  sizes only; the bucket name is not stored); outcome.json.

Exit codes: 0 collected (whatever the cluster did: a failed cluster is a result); 3 refused
(bad manifest or arguments); 4 no cluster observed or a collection failure.
"""

from __future__ import annotations

import argparse
import datetime as dt
import json
import os
import signal
import sys
import time
from pathlib import Path
from typing import Any, Dict, List, Optional

sys.path.insert(0, str(Path(__file__).resolve().parent))
import redact as R  # noqa: E402
import sc_exp as X  # noqa: E402

TERMINAL = {"TERMINATED", "TERMINATED_WITH_ERRORS"}
STATE: Dict[str, Any] = {"signal": None, "hard": False}


def _on_signal(signum, _frame) -> None:
    if STATE["signal"] is not None:
        STATE["hard"] = True
    STATE["signal"] = signal.Signals(signum).name


def _get(d: Any, *path: str) -> Any:
    for p in path:
        if not isinstance(d, dict):
            return None
        d = d.get(p)
    return d


def _ts(v: Any) -> Optional[str]:
    return None if v is None else str(v)


def fleet_view(f: Dict[str, Any]) -> Dict[str, Any]:
    return {
        "id": f.get("Id"),
        "name": f.get("Name"),
        "type": f.get("InstanceFleetType"),
        "target_on_demand": f.get("TargetOnDemandCapacity"),
        "target_spot": f.get("TargetSpotCapacity"),
        "provisioned_on_demand": f.get("ProvisionedOnDemandCapacity"),
        "provisioned_spot": f.get("ProvisionedSpotCapacity"),
        "state": _get(f, "Status", "State"),
        "reason": X.redact(str(_get(f, "Status", "StateChangeReason", "Message") or ""))[:300] or None,
        "created": _ts(_get(f, "Status", "Timeline", "CreationDateTime")),
        "ready": _ts(_get(f, "Status", "Timeline", "ReadyDateTime")),
        "ended": _ts(_get(f, "Status", "Timeline", "EndDateTime")),
    }


def instance_view(i: Dict[str, Any]) -> Dict[str, Any]:
    # Whitelist: no PublicDnsName, PrivateDnsName, PublicIpAddress or PrivateIpAddress.
    return {
        "id": i.get("Id"),
        "ec2": i.get("Ec2InstanceId"),
        "fleet": i.get("InstanceFleetId"),
        "group": i.get("InstanceGroupId"),
        "type": i.get("InstanceType"),
        "market": i.get("Market"),
        "state": _get(i, "Status", "State"),
        "reason_code": _get(i, "Status", "StateChangeReason", "Code"),
        "created": _ts(_get(i, "Status", "Timeline", "CreationDateTime")),
        "ready": _ts(_get(i, "Status", "Timeline", "ReadyDateTime")),
        "ended": _ts(_get(i, "Status", "Timeline", "EndDateTime")),
    }


def step_view(s: Dict[str, Any]) -> Dict[str, Any]:
    fd = _get(s, "Status", "FailureDetails") or {}
    return {
        "id": s.get("Id"),
        "name": s.get("Name"),
        "state": _get(s, "Status", "State"),
        "action_on_failure": s.get("ActionOnFailure"),
        "reason": X.redact(str(_get(s, "Status", "StateChangeReason", "Message") or ""))[:300] or None,
        "failure": {k: X.redact(str(fd.get(k)))[:500] for k in ("Reason", "Message", "LogFile") if fd.get(k)} or None,
        "created": _ts(_get(s, "Status", "Timeline", "CreationDateTime")),
        "started": _ts(_get(s, "Status", "Timeline", "StartDateTime")),
        "ended": _ts(_get(s, "Status", "Timeline", "EndDateTime")),
        "jar": _get(s, "Config", "Jar"),
        "args": [X.redact(str(a))[:400] for a in (_get(s, "Config", "Args") or [])],
    }


def cluster_view(c: Dict[str, Any]) -> Dict[str, Any]:
    return {
        "id": c.get("Id"),
        "name": c.get("Name"),
        "state": _get(c, "Status", "State"),
        "reason_code": _get(c, "Status", "StateChangeReason", "Code"),
        "reason": X.redact(str(_get(c, "Status", "StateChangeReason", "Message") or ""))[:500] or None,
        "created": _ts(_get(c, "Status", "Timeline", "CreationDateTime")),
        "ready": _ts(_get(c, "Status", "Timeline", "ReadyDateTime")),
        "ended": _ts(_get(c, "Status", "Timeline", "EndDateTime")),
        "release": c.get("ReleaseLabel"),
        "collection_type": c.get("InstanceCollectionType"),
        "applications": [a.get("Name") for a in c.get("Applications") or []],
        "normalized_instance_hours": c.get("NormalizedInstanceHours"),
        "auto_terminate": c.get("AutoTerminate"),
        "tags": {t.get("Key"): t.get("Value") for t in c.get("Tags") or [] if t.get("Key") in ("Project", "Environment")},
    }


class Collector:
    def __init__(self, run: X.RawRun, manifest: Dict[str, Any]):
        self.run = run
        self.m = manifest
        self.p = manifest["parameters"]
        self.region = manifest["region"]
        self.interval = float(self.p["sample_interval_seconds"])
        self.gap_factor = float(self.p.get("gap_factor", 1.5))
        self.cluster_id: Optional[str] = None
        self.log_uri: Optional[str] = None
        self.started_utc = X.utc_now()
        self.started_dt = dt.datetime.now(dt.timezone.utc)
        self.seq = 0
        self.last_t: Optional[float] = None
        self.last_state: Optional[str] = None
        self.redactor: Optional[R.Redactor] = None

    # ------------------------------------------------------------ helpers
    def gap(self, kind: str, **kv: Any) -> None:
        rec = {"t_utc": X.utc_now(), "kind": kind}
        rec.update(kv)
        self.run.append_jsonl("gaps.jsonl", rec)

    def call(self, rec: Dict[str, Any], name: str, *args: str) -> Optional[Dict[str, Any]]:
        try:
            return X.aws(self.region, "emr", name, *args)
        except X.AwsError as e:
            rec.setdefault("errors", {})[name] = str(e)
            self.gap("call_failed", seq=rec.get("seq"), call=name, error=str(e))
            return None

    def sleep_until(self, t_due: float) -> None:
        while STATE["signal"] is None:
            left = t_due - X.mono()
            if left <= 0:
                return
            time.sleep(min(left, 1.0))

    # ------------------------------------------------------------ discovery
    def discover(self) -> Optional[str]:
        name = self.p["cluster_name"]
        since = (self.started_dt - dt.timedelta(seconds=int(self.p.get("discovery_skew_seconds", 120)))).strftime("%Y-%m-%dT%H:%M:%SZ")
        deadline = X.mono() + 60.0 * float(self.p["cluster_wait_minutes"])
        while STATE["signal"] is None and X.mono() < deadline:
            t0 = X.mono()
            rec: Dict[str, Any] = {"t_utc": X.utc_now(), "kind": "discovery", "cluster_name": name}
            try:
                r = X.aws(self.region, "emr", "list-clusters", "--created-after", since)
                found = sorted(
                    [c for c in r.get("Clusters", []) if c.get("Name") == name],
                    key=lambda c: str(_get(c, "Status", "Timeline", "CreationDateTime")),
                )
                rec["candidates"] = [{"id": c.get("Id"), "state": _get(c, "Status", "State")} for c in found]
                if found:
                    if len(found) > 1:
                        self.gap("ambiguous_discovery", candidates=rec["candidates"], chosen=found[0].get("Id"))
                    self.run.append_jsonl("samples.jsonl", rec)
                    return found[0].get("Id")
            except X.AwsError as e:
                rec["errors"] = {"list-clusters": str(e)}
                self.gap("call_failed", call="list-clusters", error=str(e))
            self.run.append_jsonl("samples.jsonl", rec)
            self.sleep_until(t0 + self.interval)
        return None

    # ------------------------------------------------------------ sampling
    def sample(self) -> Dict[str, Any]:
        self.seq += 1
        now = X.mono()
        rec: Dict[str, Any] = {"t_utc": X.utc_now(), "kind": "sample", "seq": self.seq, "cluster": self.cluster_id}
        if self.last_t is not None and now - self.last_t > self.gap_factor * self.interval:
            self.gap("late_sample", seq=self.seq, seconds_since_previous=round(now - self.last_t, 1), expected=self.interval)
        self.last_t = now
        cid = self.cluster_id or ""
        c = self.call(rec, "describe-cluster", "--cluster-id", cid)
        if c is not None:
            cl = c.get("Cluster") or {}
            rec["cluster_view"] = cluster_view(cl)
            self.log_uri = self.log_uri or cl.get("LogUri")
            self.last_state = rec["cluster_view"]["state"]
        f = self.call(rec, "list-instance-fleets", "--cluster-id", cid)
        if f is not None:
            rec["fleets"] = [fleet_view(x) for x in f.get("InstanceFleets", [])]
        i = self.call(rec, "list-instances", "--cluster-id", cid)
        if i is not None:
            rec["instances"] = [instance_view(x) for x in i.get("Instances", [])]
        s = self.call(rec, "list-steps", "--cluster-id", cid)
        if s is not None:
            rec["steps"] = [step_view(x) for x in s.get("Steps", [])]
        ms = self.call(rec, "get-managed-scaling-policy", "--cluster-id", cid)
        if ms is not None:
            rec["managed_scaling"] = _get(ms, "ManagedScalingPolicy", "ComputeLimits")
            if not rec["managed_scaling"]:
                rec["managed_scaling_absent"] = True
        self.run.append_jsonl("samples.jsonl", rec)
        return rec

    # ------------------------------------------------------------ finalisation
    def bucket(self) -> Optional[str]:
        if not self.log_uri:
            return None
        u = self.log_uri.split("://", 1)[-1]
        return u.split("/", 1)[0] or None

    def finalize_part(self, outcome: Dict[str, Any], name: str, fn) -> None:
        try:
            outcome["finalize"][name] = fn() or "ok"
        except Exception as e:  # each part is recorded; one failure never hides the others
            outcome["finalize"][name] = f"failed: {X.redact(str(e))[:300]}"
            self.gap("finalize_failed", part=name, error=X.redact(str(e))[:300])

    def final_snapshots(self) -> str:
        cid = self.cluster_id or ""
        rec: Dict[str, Any] = {}
        c = self.call(rec, "describe-cluster", "--cluster-id", cid)
        self.run.write_json("final-cluster.json", cluster_view((c or {}).get("Cluster") or {}) if c else {"errors": rec.get("errors")})
        i = self.call(rec, "list-instances", "--cluster-id", cid)
        self.run.write_json("final-instances.json", [instance_view(x) for x in (i or {}).get("Instances", [])] if i else {"errors": rec.get("errors")})
        s = self.call(rec, "list-steps", "--cluster-id", cid)
        self.run.write_json("final-steps.json", [step_view(x) for x in (s or {}).get("Steps", [])] if s else {"errors": rec.get("errors")})
        f = self.call(rec, "list-instance-fleets", "--cluster-id", cid)
        self.run.write_json("final-fleets.json", [fleet_view(x) for x in (f or {}).get("InstanceFleets", [])] if f else {"errors": rec.get("errors")})
        return "ok" if not rec.get("errors") else "partial: " + ", ".join(sorted(rec["errors"]))

    def cloudwatch(self) -> str:
        cid = self.cluster_id or ""
        lm = X.aws(self.region, "cloudwatch", "list-metrics", "--namespace", "AWS/ElasticMapReduce", "--dimensions", f"Name=JobFlowId,Value={cid}")
        available = sorted({m.get("MetricName") for m in lm.get("Metrics", [])})
        self.run.write_json("available-metrics.json", {"namespace": "AWS/ElasticMapReduce", "dimension": "JobFlowId", "metric_names": available})
        wanted = self.p["cloudwatch_metrics"]
        queries = []
        for n, (name, stat) in enumerate((w["name"], s) for w in wanted for s in w["stats"]):
            queries.append({
                "Id": f"m{n}",
                "Label": f"{name}.{stat}",
                "MetricStat": {"Metric": {"Namespace": "AWS/ElasticMapReduce", "MetricName": name, "Dimensions": [{"Name": "JobFlowId", "Value": cid}]},
                               "Period": int(self.p.get("cloudwatch_period_seconds", 60)), "Stat": stat},
                "ReturnData": True,
            })
        start = (self.started_dt - dt.timedelta(minutes=10)).strftime("%Y-%m-%dT%H:%M:%SZ")
        end = (dt.datetime.now(dt.timezone.utc) + dt.timedelta(minutes=1)).strftime("%Y-%m-%dT%H:%M:%SZ")
        r = X.aws(self.region, "cloudwatch", "get-metric-data", "--metric-data-queries", json.dumps(queries), "--start-time", start, "--end-time", end, timeout=120)
        results = []
        for q in r.get("MetricDataResults", []):
            pts = sorted(zip([str(t) for t in q.get("Timestamps", [])], q.get("Values", [])))
            results.append({"label": q.get("Label"), "status": q.get("StatusCode"), "points": [{"t": t, "v": v} for t, v in pts]})
        requested = {f"{w['name']}" for w in wanted}
        self.run.write_json(
            "cloudwatch-emr.json",
            {"window": {"start": start, "end": end}, "period": int(self.p.get("cloudwatch_period_seconds", 60)), "results": results,
             "requested_not_available": sorted(requested - set(available))},
        )
        return f"ok ({len(available)} metric names available)"

    def download(self, bucket: str, key: str, rel: str) -> bool:
        """Downloads one object: the ORIGINAL goes under the originals directory (outside the
        repository), the REDACTED copy under the raw run at the same relative path. Both
        destinations are resolved and must stay inside their base (BX6): a key with `..`, an
        absolute key, or anything else that would escape is refused and recorded as a gap."""
        assert self.redactor is not None
        try:
            orig = self.redactor.original_path(rel)
            self.redactor.safe_dest(self.run.dir, rel)
        except ValueError as e:
            self.gap("unsafe_key_refused", key=X.redact(key)[:300], error=str(e)[:300])
            return False
        orig.parent.mkdir(parents=True, exist_ok=True)
        if orig.exists():
            raise FileExistsError(str(orig))  # create-only
        X.aws(self.region, "s3api", "get-object", "--bucket", bucket, "--key", key, str(orig), timeout=600)
        self.redactor.publish(rel)
        return True

    def list_keys(self, bucket: str, prefix: str) -> List[Dict[str, Any]]:
        r = X.aws(self.region, "s3api", "list-objects-v2", "--bucket", bucket, "--prefix", prefix, timeout=300)
        return [{"key": o["Key"], "size": o.get("Size", 0)} for o in r.get("Contents", []) or []]

    def evidence(self, run_name_for_outputs: str) -> str:
        b = self.bucket()
        if not b:
            return "skipped: no cluster LogUri (no cluster observed)"
        root = self.p["output_root_template"].format(env=self.p["env"], id=self.m["id"], run=run_name_for_outputs).rstrip("/") + "/"
        keys = self.list_keys(b, root)
        logs = self.list_keys(b, f"logs/{self.cluster_id}/steps/") if self.cluster_id else []
        self.run.write_json("s3-listing.json", {"output_root": root, "objects": keys, "step_log_objects": logs})
        small = [k for k in keys if k["key"].endswith(("run-manifest.json", "stage-metrics.tsv", "export-manifest.json"))]
        got_small = sum(1 for k in small if self.download(b, k["key"], "evidence/" + k["key"][len(root):]))
        ev = [k for k in keys if "/eventlogs/" in k["key"] and not k["key"].endswith("/")]
        cap = int(self.p["max_eventlog_bytes"])
        ev_total = sum(k["size"] for k in ev)
        fetched_ev = 0
        if ev_total <= cap:
            for k in ev:
                fetched_ev += 1 if self.download(b, k["key"], "evidence/" + k["key"][len(root):]) else 0
        else:
            self.gap("eventlogs_not_fetched", total_bytes=ev_total, cap=cap, objects=len(ev))
        lcap = int(self.p["max_step_log_bytes"])
        lsel = [k for k in logs if k["key"].endswith(("stdout.gz", "stderr.gz", "controller.gz"))]
        ltotal = sum(k["size"] for k in lsel)
        got_logs = 0
        if ltotal <= lcap:
            for k in lsel:
                got_logs += 1 if self.download(b, k["key"], "step-logs/" + k["key"].split("/steps/", 1)[1]) else 0
        else:
            self.gap("step_logs_not_fetched", total_bytes=ltotal, cap=lcap)
        return f"ok ({got_small}/{len(small)} manifests/metrics, {fetched_ev}/{len(ev)} event-log objects, {got_logs}/{len(lsel)} step logs; all redacted copies)"

    def bootstrap_args(self) -> None:
        """Read-only: the bootstrap action's arguments (<environment> <image_tag> <lifetime
        minutes>, emr.tf bootstrap_action). Records the deployed image_tag and whether the hard
        lifetime equals the manifest's tfvars value; a mismatch is recorded as a gap.

        Source: `aws emr describe-cluster`, field Cluster.BootstrapActions. AWS CLI v2 has no
        `emr list-bootstrap-actions` subcommand (exit 252 "Found invalid choice" in every EMR
        run so far; the installed CLI's command index lists no such emr command, though the
        ListBootstrapActions API is in its service model). The CLI's describe-cluster output
        carries BootstrapActions (CLI example output), which the API's Cluster shape does not, so
        the CLI adds them itself. Element shape assumed {Name, ScriptPath, Args} (the API Command
        shape): UNVERIFIED against a live cluster.

        Human rule: any failure here records a gap and never aborts the collector."""
        rec: Dict[str, Any] = {"t_utc": X.utc_now(), "source": "emr describe-cluster Cluster.BootstrapActions"}
        try:
            r = X.aws(self.region, "emr", "describe-cluster", "--cluster-id", self.cluster_id or "")
            cl = r.get("Cluster") if isinstance(r, dict) else None
            acts = cl.get("BootstrapActions") if isinstance(cl, dict) else None
            if not isinstance(acts, list):
                raise ValueError("describe-cluster output has no Cluster.BootstrapActions list")
            acts = [a for a in acts if isinstance(a, dict)]
            rec["actions"] = [{"name": a.get("Name"), "args": [X.redact(str(x))[:200] for x in a.get("Args") or []]} for a in acts]
            lt = next((a for a in acts if "lifetime" in str(a.get("Name", ""))), None)
            lt_args = (lt or {}).get("Args") or []
            if lt and isinstance(lt_args, list) and len(lt_args) >= 3:
                rec["deployed_image_tag"] = str(lt_args[1])
                rec["lifetime_minutes"] = str(lt_args[2])
                want = str((self.p.get("tfvars") or {}).get("emr_max_lifetime_minutes"))
                rec["lifetime_matches_manifest"] = rec["lifetime_minutes"] == want
                if not rec["lifetime_matches_manifest"]:
                    self.gap("lifetime_mismatch", bootstrap=rec["lifetime_minutes"], manifest=want)
            else:
                rec["note"] = "no bootstrap action with 'lifetime' in its name and 3 arguments"
        except Exception as e:  # AwsError, malformed output, anything: a gap, never an abort
            err = X.redact(str(e))[:500]
            rec["error"] = err
            self.gap("call_failed", call="describe-cluster (bootstrap actions)", error=err)
        try:
            self.run.write_json("bootstrap-actions.json", rec)
        except Exception as e:
            self.gap("finalize_failed", part="bootstrap-actions.json", error=X.redact(str(e))[:300])


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--manifest", required=True)
    g = ap.add_mutually_exclusive_group(required=True)
    g.add_argument("--cluster-id")
    g.add_argument("--discover", action="store_true")
    ap.add_argument("--output-run-name", help="standalone re-collection: the run name whose S3 output root to fetch")
    ap.add_argument("--originals-dir", help="standalone only: where unredacted originals go (outside the repository); "
                                            "under the runner the default is $SCHOLARCHAIN_EXPERIMENT_OUTPUT/originals")
    ap.add_argument("--redact-literal", action="append", default=[],
                    help="extra literal to redact in every downloaded and every written file (repeatable, at least 6 characters; recorded only as an HMAC). "
                         "Under the runner use $SCHOLARCHAIN_REDACT_LITERALS (comma-separated): the command array is pinned in the manifest")
    a = ap.parse_args()
    m = X.load_manifest(a.manifest)
    p = m["parameters"]
    try:
        literals = R.check_literals(list(a.redact_literal) + R.env_literals())  # refuse before anything is created
    except R.LiteralError as e:
        print(f"[emr-capacity] REFUSED: {e}", flush=True)
        return 3
    # Human decision: A and B (parameters.require_redact_literal, pinned at approval) must not start
    # without a literal, because round 4 always writes the export bucket name. Checked before any
    # file is created and before any AWS call; no literal value is ever printed.
    if p.get("require_redact_literal") is True and not literals:
        print(f"[emr-capacity] REFUSED: no redaction literal set: export {R.LITERALS_ENV} with the round-4 export bucket value "
              f"(or pass --redact-literal); nothing was created and no AWS call was made", flush=True)
        return 3
    for k in ("cluster_name", "sample_interval_seconds", "cluster_wait_minutes", "max_collect_minutes", "output_root_template",
              "cloudwatch_metrics", "max_eventlog_bytes", "max_step_log_bytes", "env"):
        if k not in p:
            print(f"[emr-capacity] REFUSED: parameters.{k} is missing", flush=True)
            return 3
    if a.cluster_id and not a.cluster_id.startswith("j-"):
        print("[emr-capacity] REFUSED: --cluster-id must look like j-...", flush=True)
        return 3
    signal.signal(signal.SIGINT, _on_signal)
    signal.signal(signal.SIGTERM, _on_signal)
    accounts: List[str] = []
    sts_error: Optional[str] = None
    try:  # read-only; the account ID is used only to redact it, and is recorded only as an HMAC
        ident = X.aws(m["region"], "sts", "get-caller-identity")
        if ident.get("Account"):
            accounts.append(str(ident["Account"]))
    except X.AwsError as e:
        sts_error = str(e)
    # F1: every record this collector writes (samples, gaps, final snapshots, bootstrap actions,
    # outcome) goes through the run's rules, including the literals; originals stay in the data root.
    run = X.RawRun(m["id"], account_ids=accounts, literals=list(a.redact_literal), originals_dir=a.originals_dir)
    out_run = a.output_run_name or run.name
    print(f"[emr-capacity] pid={os.getpid()} raw={run.rel()}", flush=True)
    print(f"[emr-capacity] RUN NAME {out_run}: Spark output root = <emr bucket>/{p['output_root_template'].format(env=p['env'], id=m['id'], run=out_run)}/<attempt>/", flush=True)
    col = Collector(run, m)
    col.redactor = run.redactor
    if sts_error is not None:
        col.gap("call_failed", call="sts get-caller-identity", error=sts_error, note="account literal not known; the account-in-name rule still applies")
    run.write_json(
        "run-meta.json",
        {
            "experiment_id": m["id"],
            "manifest": a.manifest,
            "manifest_sha256": X.sha256_file(X.REPO / a.manifest),
            "git_commit_under_test": m["git_commit_under_test"],
            "dataset_manifest_version": m["dataset_manifest_version"],
            "environment": m["environment"],
            "region": m["region"],
            "seed": m["seed"],
            "parameters": p,
            "resource_limits": m["resource_limits"],
            "started_utc": col.started_utc,
            "raw_dir": run.label(),  # relative (<id>/<run> under raw/); never an absolute path
            "output_run_name": out_run,
            "cluster_mode": "given" if a.cluster_id else "discover",
        },
    )
    outcome: Dict[str, Any] = {"finalize": {}}
    if a.cluster_id:
        col.cluster_id = a.cluster_id
    else:
        print(f"[emr-capacity] waiting up to {p['cluster_wait_minutes']} min for cluster '{p['cluster_name']}' created after start; run the apply now", flush=True)
        col.cluster_id = col.discover()
    if not col.cluster_id:
        outcome.update(outcome="no_cluster_observed", stop_reason=STATE["signal"] or "cluster_wait_minutes passed", ended_utc=X.utc_now(),
                       note="Recorded as a finding. If the apply failed at create time, the human publishes a redacted copy of the apply output here as apply-error.txt with experiments/collectors/redact.py (the original stays outside the repository).")
        run.write_json("outcome.json", outcome)
        run.close()
        print(f"[emr-capacity] NO CLUSTER OBSERVED ({outcome['stop_reason']}); recorded", flush=True)
        return 4
    print(f"[emr-capacity] cluster {col.cluster_id}; sampling every {col.interval:.0f}s (stop: cluster terminated, SIGINT/SIGTERM, or {p['max_collect_minutes']} min)", flush=True)
    col.bootstrap_args()  # deployed image_tag and hard-lifetime minutes, read-only
    deadline = X.mono() + 60.0 * float(p["max_collect_minutes"])
    stop_reason = None
    while True:
        t0 = X.mono()
        col.sample()
        if col.last_state in TERMINAL:
            stop_reason = f"cluster {col.last_state}"
        elif STATE["signal"]:
            stop_reason = f"signal {STATE['signal']}"
        elif X.mono() >= deadline:
            stop_reason = "max_collect_minutes"
        if stop_reason:
            break
        col.sleep_until(t0 + col.interval)
        if STATE["signal"] and not stop_reason:
            stop_reason = f"signal {STATE['signal']}"
            col.sample()  # one last sample at the stop
            break
    print(f"[emr-capacity] stop: {stop_reason}; finalising (a second signal skips this)", flush=True)
    outcome.update(stop_reason=stop_reason, cluster_id=col.cluster_id, last_cluster_state=col.last_state, samples=col.seq)
    if not STATE["hard"]:
        col.finalize_part(outcome, "final_snapshots", col.final_snapshots)
    if not STATE["hard"]:
        settle = float(p.get("cloudwatch_settle_seconds", 0))
        if settle and STATE["signal"] is None:
            print(f"[emr-capacity] waiting {settle:.0f}s for CloudWatch", flush=True)
            col.sleep_until(X.mono() + settle)
        col.finalize_part(outcome, "cloudwatch", col.cloudwatch)
    if not STATE["hard"]:
        col.finalize_part(outcome, "evidence", lambda: col.evidence(out_run))
    if STATE["hard"]:
        outcome["finalize"]["skipped"] = "second signal: remaining finalisation skipped"
    outcome.update(outcome="collected", ended_utc=X.utc_now())
    run.write_json("outcome.json", outcome)
    run.close()  # redaction-manifest.json (every file, incl. outcome.json), then SHA256SUMS
    print(f"[emr-capacity] done: {outcome['stop_reason']}; raw={run.rel()}", flush=True)
    return 0


if __name__ == "__main__":
    sys.exit(main())
