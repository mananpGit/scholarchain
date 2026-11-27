#!/usr/bin/env python3
"""Offline self-test of the experiment commands' control logic. Owner: experiment-engineer.

  python3 -I experiments/collectors/offline_selftest.py

No socket is opened and no AWS, Terraform, model or embedding call is made: the API client, the
preflight, the ECS observer and the CloudWatch collector are replaced by in-process fakes, and
raw output goes to a temporary directory that is deleted afterwards. The fake API throttles like
an API Gateway token bucket (scaled-down timings). Everything it produces is SYNTHETIC test
input; none of it is a result.

Checks (D): the paid cap holds per level; 429s are retried and recorded; 202 jobs are polled to
200; job and explain lookups are made; every configured level appears in outcome.json; the
derivation runs on the output. Checks (F): the run waits for the observed stop, measures
recovery, and records idempotency before and after.
"""

from __future__ import annotations

import importlib.util
import json
import sys
import tempfile
import threading
import time
from pathlib import Path

HERE = Path(__file__).resolve().parent
REPO = HERE.parents[1]
sys.path.insert(0, str(HERE))
sys.path.insert(0, str(REPO / "experiments" / "analysis"))
import sc_exp as X  # noqa: E402

UNDER_TEST = "77d33763eb9982d3ad972d59fb4a02738989756b"  # a real commit of this repository (public)
ORIG_PREFLIGHT = X.preflight
ORIG_SAME = X.same_production_code
from typing import Dict  # noqa: E402


def load(path: Path, name: str):
    spec = importlib.util.spec_from_file_location(name, path)
    mod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mod)  # type: ignore
    return mod


class FakeApi:
    """Token bucket (rate per second, burst) on POST /v1/query; jobs finish after job_seconds."""

    def __init__(self, rate: float, burst: int, job_seconds: float):
        self.rate, self.burst, self.job_seconds = rate, burst, job_seconds
        self.tokens = float(burst)
        self.last = time.monotonic()
        self.lock = threading.Lock()
        self.jobs = {}
        self.keys = {}
        self.n = 0
        self.down_until = 0.0
        self.paid = 0
        self.log = []
        self.timeout = 1.0  # same attribute as sc_exp.Api
        self.extra_text = ""  # F7: synthetic identifiers placed into answers and /metrics

    def _resp(self, status, body=None, headers=None):
        r = X.Resp()
        r.t_send_utc = X.utc_now()
        r.t_send = X.mono()
        r.status = status
        r.body = (json.dumps(body) if isinstance(body, (dict, list)) else (body or "")).encode()
        r.headers = headers or {}
        r.t_recv = X.mono() + 0.001
        return r

    def restart(self, outage: float):
        with self.lock:
            self.jobs.clear()
            self.keys.clear()
            self.down_until = time.monotonic() + outage

    def call(self, method, path, body=None, headers=None, auth=True):
        now = time.monotonic()
        with self.lock:
            self.log.append((method, path, bool((headers or {}).get("Idempotency-Key"))))
            if method == "GET" and path.startswith("/v1/graph/nodes/"):
                return self._resp(200, {"nodeId": path.split("/")[4]})
            if now < self.down_until:
                r = self._resp(503, {"message": "Service Unavailable"})
                return r
            if method == "POST" and path == "/v1/query":
                self.tokens = min(self.burst, self.tokens + (now - self.last) * self.rate)
                self.last = now
                if self.tokens < 1:
                    return self._resp(429, {"message": "Too Many Requests"})
                self.tokens -= 1
                key = (headers or {}).get("Idempotency-Key")
                if key and key in self.keys:
                    j = self.keys[key]
                    return self._resp(202, {"jobId": j, "queryId": "q" + j}, {"idempotent-replayed": "true"})
                self.n += 1
                self.paid += 1
                j = f"j{self.n}"
                self.jobs[j] = now
                if key:
                    self.keys[key] = j
                return self._resp(202, {"jobId": j, "queryId": "q" + j})
            if method == "GET" and path.startswith("/v1/jobs/") and path.endswith("/result"):
                j = path.split("/")[3]
                if j not in self.jobs:
                    return self._resp(404, {"error": {"code": "JOB_NOT_FOUND"}})
                if now - self.jobs[j] < self.job_seconds:
                    return self._resp(202, {"jobId": j})
                return self._resp(200, {"jobId": j, "queryId": "q" + j, "evidenceIds": ["e1"], "result": {"status": "ANSWERED", "abstention": None, "latencyMillis": 50, "usage": {"inputTokens": 1, "outputTokens": 1}, "claims": [{}], "answer": "synthetic " + self.extra_text}})
            if method == "GET" and path.startswith("/v1/jobs/"):
                j = path.split("/")[3]
                if j not in self.jobs:
                    return self._resp(404, {"error": {"code": "JOB_NOT_FOUND"}})
                return self._resp(200, {"createdAt": "2000-01-01T00:00:00.000Z", "startedAt": "2000-01-01T00:00:00.010Z", "finishedAt": "2000-01-01T00:00:00.060Z", "state": "succeeded"})
            if method == "GET" and path.startswith("/v1/explain/"):
                if path.split("/")[3][1:] not in self.jobs:
                    return self._resp(404, {"error": {"code": "QUERY_NOT_FOUND"}})
                return self._resp(200, {"workflow": {"outcome": "answered", "stagesExecuted": [{"stage": "plan", "latencyMillis": 10}], "counters": {}}})
            if path in ("/healthz", "/readyz"):
                return self._resp(200, {"status": "ready"})
            if path == "/metrics":
                return self._resp(200, "# fake " + self.extra_text + "\n")
            return self._resp(404, {"error": {"code": "NOT_FOUND"}})


def started() -> threading.Thread:
    t = threading.Thread(target=lambda: None, daemon=True)
    t.start()
    return t


def test_d(tmp: Path) -> list:
    mod = load(REPO / "load-tests" / "query-load" / "run.py", "qload")
    import os

    api = FakeApi(rate=20.0, burst=3, job_seconds=0.05)
    api.extra_text = "synthetic-d1-literal-9x host ip-10-4-5-6.ec2.internal at 10.4.5.6"  # F7
    os.environ["SCHOLARCHAIN_REDACT_LITERALS"] = "synthetic-d1-literal-9x"
    X.RAW_ROOT = tmp / "raw"
    X.preflight = lambda m, run, need_neptune: (run.write_json("preflight.json", {"passed": True, "synthetic": True}), {"api": api, "region": "r", "cluster": "c", "service": "s"})[1]
    X.observe = lambda *a, **k: (started(), threading.Event(), lambda: {})
    X.collect_cloudwatch = lambda run, ctx, a, b, period=60: run.write_json("cloudwatch.json", {"metrics": [], "synthetic": True})
    man = {
        "id": "selftest-d", "seed": 7, "git_commit_under_test": "0" * 40, "dataset_manifest_version": "synthetic",
        "environment": "local", "region": "r",
        "parameters": {"env": "dev", "require_neptune": False, "concurrency_levels": [1, 2, 4, 8], "paid_cap_per_level": 6,
                       "level_max_seconds": 3, "max_attempts_per_level": 500, "backoff_429_seconds": 0.05, "start_jitter_seconds": 0.05,
                       "poll_interval_seconds": 0.02, "poll_max_seconds": 2, "get_429_retries": 2, "http_timeout_seconds": 1,
                       "abort_after_admitted": 5, "cooldown_seconds": 0.1, "ecs_poll_seconds": 1, "cloudwatch_settle_seconds": 0,
                       "cloudwatch_period_seconds": 60, "questions": ["synthetic question"]},
        "resource_limits": {"max_paid_queries": 24, "max_concurrency": 8},
    }
    mfile = REPO / "experiments" / "manifests" / ".selftest-tmp.json"
    X.load_manifest = lambda rel: man
    X.sha256_file = lambda p: "synthetic"
    sys.argv = ["run.py", "--manifest", str(mfile.relative_to(REPO))]  # relative, as the runner passes it
    rc = mod.main()
    runs = list((tmp / "raw" / "selftest-d").iterdir())
    raw = runs[0]
    out = json.loads((raw / "outcome.json").read_text())
    reqs = [json.loads(l) for l in (raw / "requests.jsonl").read_text().splitlines()]
    atts = [json.loads(l) for l in (raw / "attempts.jsonl").read_text().splitlines()]
    import derive_query_load as D  # noqa: E402

    s = D.derive(raw, tmp / "derived-d", 7)
    per_level_paid = [lv["paid_upper_bound"] for lv in out["levels"]]
    del os.environ["SCHOLARCHAIN_REDACT_LITERALS"]
    orig = tmp / "originals" / "selftest-d" / raw.name
    leaks = ("synthetic-d1-literal-9x", "ip-10-4-5-6", "10.4.5.6")
    red_text = (raw / "results.jsonl").read_text() + (raw / "metrics-before.prom").read_text() + (raw / "metrics-after.prom").read_text()
    orig_text = (orig / "results.jsonl").read_text() + (orig / "metrics-before.prom").read_text()
    rm = json.loads((raw / "redaction-manifest.json").read_text())
    return [
        (not any(x in red_text for x in leaks) and "<literal-redacted>" in red_text and "<ip-redacted>" in red_text,
         "F7: D1 results.jsonl and metrics-*.prom are redacted (literal, private host, IP)"),
        (all(x in orig_text for x in leaks), "F7: the unredacted D1 originals stay in the data root's originals/"),
        (any("body_hmac_sha256" in r for r in reqs) and not any("body_sha256" in r for r in reqs),
         "G1: D1 records the unredacted answer body only as body_hmac_sha256, never a plain body_sha256"),
        ({"results.jsonl", "metrics-before.prom", "outcome.json", "requests.jsonl"} <= {e["path"] for e in rm["files"]},
         "F1/F7: redaction-manifest.json lists every collector-written file (incl. outcome.json) with both sha256 values"),
        (rc == 0, f"D exit code 0 (got {rc})"),
        ([lv["level"] for lv in out["levels"]] == [1, 2, 4, 8], "D all four levels recorded"),
        (all(p <= 6 for p in per_level_paid), f"D paid cap per level held {per_level_paid}"),
        (api.paid == sum(per_level_paid), f"D fake API paid count {api.paid} equals recorded upper bound {sum(per_level_paid)}"),
        (any(a["status"] == 429 for a in atts), "D 429s observed and recorded at higher concurrency"),
        (all(r.get("final") == "answered" for r in reqs if "t_admit_send_rel_s" in r), "D admitted requests polled to an answer"),
        (all(r.get("explain_status") == 200 and r.get("job_status") == 200 for r in reqs if r.get("final") == "answered"), "D job and explain lookups made"),
        (s["levels"]["8"]["counts"]["admitted"] == per_level_paid[3], "D derivation counts match"),
    ]


def test_f(tmp: Path) -> list:
    mod = load(REPO / "experiments" / "failure-recovery" / "run.py", "frec")
    api = FakeApi(rate=50.0, burst=10, job_seconds=0.05)
    state = {"victim": "t1", "stopped": False, "new": None}

    def snapshot():
        tasks = []
        if not state["stopped"]:
            tasks.append({"task": "t1", "lastStatus": "RUNNING", "desiredStatus": "RUNNING"})
        else:
            tasks.append({"task": "t1", "lastStatus": "STOPPED", "desiredStatus": "STOPPED", "stoppedAt": X.utc_now()})
            if state["new"] and time.monotonic() > state["new_at"]:
                tasks.append({"task": state["new"], "lastStatus": "RUNNING", "desiredStatus": "RUNNING", "startedAt": X.utc_now()})
        running = sum(1 for t in tasks if t["lastStatus"] == "RUNNING")
        return {"desired": 1, "running": running, "tasks": tasks}

    X.preflight = lambda m, run, need_neptune: (run.write_json("preflight.json", {"passed": True, "synthetic": True}), {"api": api, "region": "r", "cluster": "c", "service": "s"})[1]
    X.observe = lambda *a, **k: (started(), threading.Event(), snapshot)
    orig_step = mod.Rep.step

    def step(self, name, **kv):
        orig_step(self, name, **kv)
        if name == "ready_for_injection":  # the human's stop, simulated
            def inject():
                time.sleep(0.2)
                api.restart(0.3)
                state["stopped"] = True
                state["new"] = "t2"
                state["new_at"] = time.monotonic() + 0.2
            threading.Thread(target=inject, daemon=True).start()
        if name == "recovered":  # next repetition starts from a single running task again
            pass

    mod.Rep.step = step
    man = {
        "id": "selftest-f", "seed": 3, "git_commit_under_test": "0" * 40, "dataset_manifest_version": "synthetic",
        "environment": "local", "region": "r",
        "parameters": {"env": "dev", "require_neptune": False, "repetitions": 1, "question": "synthetic", "probe_interval_seconds": 0.05,
                       "baseline_seconds": 0.2, "inject_wait_seconds": 5, "recovery_max_seconds": 5, "recovered_consecutive": 3,
                       "poll_interval_seconds": 0.02, "poll_max_seconds": 2, "cooldown_seconds": 0, "ecs_poll_seconds": 1, "http_timeout_seconds": 1},
        "resource_limits": {"max_paid_queries": 3, "max_task_stops": 1},
    }
    X.load_manifest = lambda rel: man
    sys.argv = ["run.py", "--manifest", "x"]
    rc = mod.main()
    raw = list((tmp / "raw" / "selftest-f").iterdir())[0]
    steps = {json.loads(l)["step"]: json.loads(l) for l in (raw / "steps.jsonl").read_text().splitlines()}
    out = json.loads((raw / "outcome.json").read_text())
    import derive_task_recovery as R  # noqa: E402

    s = R.derive(raw, tmp / "derived-f")
    r0 = s["repetitions"][0]
    return [
        (rc == 0, f"F exit code 0 (got {rc})"),
        (steps["idempotency_before"]["recognised"] is True, "F replay before failure recognised"),
        (steps["idempotency_after"]["recognised"] is False, "F replay after restart not recognised (in-memory state lost)"),
        (steps["job_lookup_after_recovery"]["status"] == 404, "F pre-failure job is 404 after restart"),
        (out["paid_upper_bound"] == 2 and api.paid == 2, f"F paid count 2 (recorded {out['paid_upper_bound']}, fake {api.paid})"),
        (r0.get("outage_by_probes_s") is not None, "F outage measured from probes"),
    ]


def test_d2(tmp: Path) -> list:
    mod = load(REPO / "load-tests" / "scaling-observation" / "run.py", "scaling")
    api = FakeApi(rate=50.0, burst=10, job_seconds=0.05)
    t_start = time.monotonic()

    def snapshot():  # synthetic: scale-out 0.5 s into the run, scale-in 1.5 s later
        el = time.monotonic() - t_start
        d = 2 if 0.6 <= el < 2.0 else 1
        r = 2 if 0.8 <= el < 2.2 else 1
        return {"desired": d, "running": r, "tasks": []}

    X.preflight = lambda m, run, need_neptune: (run.write_json("preflight.json", {"passed": True, "synthetic": True}), {"api": api, "region": "r", "cluster": "c", "service": "s", "cpu_target_percent": 20})[1]
    X.observe = lambda *a, **k: (started(), threading.Event(), snapshot)
    X.collect_scaling_activities = lambda run, ctx, name="scaling-activities.json": run.write_json(name, {"activities": [], "synthetic": True})
    man = {
        "id": "selftest-d2", "seed": 5, "git_commit_under_test": "0" * 40, "dataset_manifest_version": "synthetic",
        "environment": "local", "region": "r",
        "parameters": {"env": "dev", "require_neptune": False, "node_id": "res:synthetic", "routes": ["healthz", "readyz", "graph_node", "graph_neighbors"],
                       "route_rate_rps": 20, "max_inflight_per_route": 8, "baseline_seconds": 0.3, "load_seconds": 1.0,
                       "post_load_max_seconds": 5, "post_load_settle_seconds": 0.5, "post_load_no_scaleout_seconds": 3,
                       "ecs_poll_seconds": 0.1, "cloudwatch_settle_seconds": 0, "cloudwatch_period_seconds": 60, "http_timeout_seconds": 1,
                       "expect_autoscaling": {"max_capacity": 2, "cpu_target_percent": 20}},
        "resource_limits": {"max_paid_queries": 0, "max_ecs_tasks": 2, "max_request_rate_rps": 100},
    }
    X.load_manifest = lambda rel: man
    sys.argv = ["run.py", "--manifest", "x"]
    rc = mod.main()
    raw = list((tmp / "raw" / "selftest-d2").iterdir())[0]
    out = json.loads((raw / "outcome.json").read_text())
    stateful = [c for c in api.log if c[0] != "GET" or c[2] or c[1].startswith(("/v1/query", "/v1/jobs", "/v1/evidence", "/v1/explain")) or "cursor" in c[1]]
    routes = {json.loads(l)["route"] for l in (raw / "requests.jsonl").read_text().splitlines()}
    return [
        (rc == 0, f"D2 exit code 0 (got {rc})"),
        (not stateful and api.paid == 0, f"D2 called only stateless GET routes, no paid query ({len(api.log)} calls)"),
        (routes == {"healthz", "readyz", "graph_node", "graph_neighbors"}, "D2 drove all four stateless routes"),
        (out["scale_out_observed"] is True and out["post_load_end_reason"] == "scaled in and settled", f"D2 scale-out seen and settle detected ({out['post_load_end_reason']})"),
    ]


def test_preflight(tmp: Path) -> list:
    """The real preflight with faked terraform output, read-only AWS answers and API."""
    sha = "a" * 40
    deployed = {"max": 2, "target": 20.0, "desired": 1, "running": 1}

    def fake_aws(region, service, op, *args, timeout=60):
        if op == "describe-services":
            return {"services": [{"status": "ACTIVE", "desiredCount": deployed["desired"], "runningCount": deployed["running"], "taskDefinition": "td"}]}
        if op == "describe-task-definition":
            return {"taskDefinition": {"revision": 3, "containerDefinitions": [{"image": "repo:" + sha, "environment": [{"name": "SCHOLARCHAIN_DYNAMODB_TABLE_X", "value": "tbl"}]}]}}
        if op == "describe-scalable-targets":
            return {"ScalableTargets": [] if deployed["max"] is None else [{"MinCapacity": 1, "MaxCapacity": deployed["max"]}]}
        if op == "describe-scaling-policies":
            return {"ScalingPolicies": [] if deployed["max"] is None else [{"PolicyType": "TargetTrackingScaling", "TargetTrackingScalingPolicyConfiguration": {"TargetValue": deployed["target"], "PredefinedMetricSpecification": {"PredefinedMetricType": "ECSServiceAverageCPUUtilization"}}}]}
        raise AssertionError(op)

    X.aws = fake_aws
    X.need_tools = lambda *t: None
    X.terraform_outputs = lambda env: {"environment": "dev", "region": "r", "image_tag": sha, "service_url": "https://example.invalid",
                                       "cost_gates": {"service": True, "ingress": True, "neptune": False}, "ecs_cluster_name": "c", "ecs_service_name": "s"}
    api = FakeApi(rate=50, burst=10, job_seconds=0.01)
    X.Api = lambda base, key, timeout: api
    import os
    os.environ[X.API_KEY_ENV] = "synthetic-not-a-key"
    X.RAW_ROOT = tmp / "raw"

    def run_pf(expect, single=True):
        m = {"id": "selftest-pf", "region": "r", "git_commit_under_test": sha,
             "parameters": {"env": "dev", "expect_autoscaling": expect, "require_single_task_at_start": single}}
        try:
            ORIG_PREFLIGHT(m, X.RawRun("selftest-pf"), need_neptune=False)
            return True
        except X.PreconditionFailed:
            return False

    r1 = run_pf({"max_capacity": 2, "cpu_target_percent": 20})
    r2 = run_pf({"max_capacity": 1, "cpu_target_percent": None})
    deployed["target"] = 60.0
    r3 = run_pf({"max_capacity": 2, "cpu_target_percent": 20})
    deployed.update(max=None)
    r4 = run_pf({"max_capacity": 1, "cpu_target_percent": None})
    deployed.update(desired=2, running=2)
    r5 = run_pf({"max_capacity": 1, "cpu_target_percent": None})
    del os.environ[X.API_KEY_ENV]
    import hashlib

    url_sha = hashlib.sha256(b"https://example.invalid").hexdigest()
    pf_text = "".join(p.read_text() for p in (tmp / "raw" / "selftest-pf").rglob("preflight.json"))
    return [
        (url_sha not in pf_text and "base_url_hmac_sha256" in pf_text and "base_url_sha256" not in pf_text,
         "G1: preflight records the service URL (an AWS host name) only as an HMAC, never its plain sha256"),
        (r1, "preflight passes: deployed max 2 / target 20 as expected (D2)"),
        (not r2, "preflight refuses D1/F when deployed max is 2"),
        (not r3, "preflight refuses D2 when the deployed CPU target is not the manifest's"),
        (r4, "preflight accepts max 1 expectation when no scalable target exists"),
        (not r5, "preflight refuses when more than one task runs at start"),
    ]


def test_emr_capacity(tmp: Path) -> list:
    """The A/B collector against a fake, read-only EMR/CloudWatch/S3 (scripted cluster life)."""
    mod = load(REPO / "experiments" / "collectors" / "emr_capacity.py", "emrcap")
    man = json.loads((REPO / "experiments" / "manifests" / "b-emr-spark-scaleout-dev.json").read_text())
    man["parameters"].update(sample_interval_seconds=0.05, cluster_wait_minutes=0.05, max_collect_minutes=0.2, cloudwatch_settle_seconds=0)
    X.load_manifest = lambda rel: man
    X.sha256_file = lambda p: "synthetic"
    X.RAW_ROOT = tmp / "raw"
    import os

    os.environ["SCHOLARCHAIN_EXPERIMENT_OUTPUT"] = str(tmp / "emr-output")
    os.environ["SCHOLARCHAIN_REDACT_LITERALS"] = "synthetic-export-bucket-7q"
    calls = []
    st = {"lc": 0, "dc": 0, "li": 0}
    import hashlib as _hl

    # H5: real-shaped digests over inputs that hold the redacted bucket (account ID) and literal.
    bucket = "scholarchain-dev-emr-123456789012"
    r1_hex = _hl.sha256(("scholarchain/run/v2|Round1GraphBuild|" + "1" * 40 + f"|s3a://{bucket}/inputs/phase6/j09").encode()).hexdigest()[:32]
    hx_hex = _hl.sha256(f"J09|file:///Users/fakeuser/scholarchain/x|s3a://{bucket}".encode()).hexdigest()[:32]
    pub_r1_cfg = man["parameters"]["phase6_emr_reference"]["round1_config_hash"]  # public (committed manifest)
    leaky = json.dumps({"status": "COMPLETE", "outputUri": "s3a://scholarchain-dev-emr-123456789012/pipeline/dev/x",
                        "runId": "run:" + r1_hex, "configHash": pub_r1_cfg, "inputs": {"hadoopExportRunId": "run:" + hx_hex},
                        "params": {"exportBucket": "synthetic-export-bucket-7q"},
                        "host": "ip-10-1-2-3.us-east-2.compute.internal", "ip": "10.1.2.3", "path": "/Users/fakeuser/work/scholarchain",
                        "role": "arn:aws:iam::123456789012:role/x", "totalShuffleReadBytes": 176650000000,
                        "logger": "org.apache.spark.internal.Logging"})
    leaky_sha = _hl.sha256(leaky.encode()).hexdigest()  # what Spark's round 2 would record about round 1
    r3_params = {"phase6.round1.manifest-sha256": leaky_sha, "phase6.round1.run-id": "run:" + r1_hex,
                 "phase6.export.target": "s3a://synthetic-export-bucket-7q/x", "phase6.input": f"s3a://{bucket}/pipeline"}
    r3_cfg = _hl.sha256(json.dumps(r3_params, sort_keys=True).encode()).hexdigest()  # Round 2-4 configHash over those params
    r3_hex = _hl.sha256(("run|Round3|" + r3_cfg + "|" + bucket).encode()).hexdigest()[:32]
    round3 = json.dumps({"status": "COMPLETE", "runId": "run:" + r3_hex, "configHash": "sha256:" + r3_cfg, "params": r3_params,
                         "inputs": {"round1RunId": "run:" + r1_hex, "round1ManifestSha256": leaky_sha}}, indent=2)

    def fake_aws(region, service, op, *args, timeout=60):
        calls.append((service, op))
        if not op.startswith(("describe-", "list-", "get-")):
            raise AssertionError(f"mutating call {service} {op}")
        if op == "get-caller-identity":
            return {"Account": "123456789012"}
        if op == "list-bootstrap-actions":  # what aws-cli 2.38.x does: no such emr subcommand (WO-2 c)
            raise X.AwsError("emr list-bootstrap-actions exit 252: ParamValidation: argument operation: Found invalid choice 'list-bootstrap-actions'")
        if op == "list-clusters":
            st["lc"] += 1
            return {"Clusters": [] if st["lc"] < 2 else [{"Id": "j-TEST", "Name": "scholarchain-dev-pipeline", "Status": {"State": "STARTING", "Timeline": {"CreationDateTime": "2000-01-01T00:00:00+00:00"}}}]}
        if op == "describe-cluster":
            # The CLI's describe-cluster carries Cluster.BootstrapActions. The first call is the
            # collector's bootstrap read; it does not advance the scripted cluster life.
            st["dcall"] = st.get("dcall", 0) + 1
            if st["dcall"] > 1:
                st["dc"] += 1
            state = "RUNNING" if st["dc"] < 6 else "TERMINATED"
            return {"Cluster": {"Id": "j-TEST", "Name": "scholarchain-dev-pipeline", "LogUri": "s3n://bucket-123456789012/logs/", "ReleaseLabel": "emr-spark-8.1.0",
                                "Status": {"State": state, "Timeline": {"CreationDateTime": "2000-01-01T00:00:00+00:00"}}, "Tags": [{"Key": "Project", "Value": "scholarchain"}],
                                "BootstrapActions": [{"Name": "scholarchain-node-provenance-and-hard-lifetime", "ScriptPath": "s3://bucket-123456789012/bootstrap/x.sh",
                                                      "Args": ["dev", UNDER_TEST, "150"]}]}}
        if op == "list-instance-fleets":
            t = 1 if 2 <= st["dc"] < 5 else 0
            return {"InstanceFleets": [{"Id": "f-core", "InstanceFleetType": "CORE", "TargetOnDemandCapacity": 2, "ProvisionedOnDemandCapacity": 2},
                                       {"Id": "f-task", "InstanceFleetType": "TASK", "TargetOnDemandCapacity": t, "ProvisionedOnDemandCapacity": t}]}
        if op == "list-instances":
            st["li"] += 1
            if st["li"] == 3:
                raise X.AwsError("list-instances throttled (synthetic)")
            return {"Instances": [{"Id": "ci-1", "Ec2InstanceId": "i-1", "InstanceFleetId": "f-core", "InstanceType": "m5.2xlarge", "PrivateDnsName": "ip-10-0-0-1.internal",
                                   "PrivateIpAddress": "10.0.0.1", "Status": {"State": "RUNNING", "Timeline": {"CreationDateTime": "2000-01-01T00:00:00+00:00"}}}]}
        if op == "list-steps":
            # F1: round 4 always carries the export bucket in its arguments and failure details.
            # G1: round 2 carries the plain sha256 of round 1's ORIGINAL run-manifest.json.
            return {"Steps": [{"Id": "s-1", "Name": "x-a01-round-1", "Config": {"Jar": "command-runner.jar", "Args": ["spark-submit", "s3a://bucket-123456789012/pipeline/dev/x",
                                                                                                                  "--round1-manifest-sha256", leaky_sha]},
                               "Status": {"State": "COMPLETED", "Timeline": {"StartDateTime": "2000-01-01T00:01:00+00:00", "EndDateTime": "2000-01-01T00:02:00+00:00"}}},
                              {"Id": "s-4", "Name": "x-a01-round-4", "Config": {"Jar": "command-runner.jar", "Args": ["spark-submit", "--round1-run-id", "run:" + r1_hex,
                                                                                                                  "--export-bucket", "synthetic-export-bucket-7q",
                                                                                                                  "--export-uri", "s3a://synthetic-export-bucket-7q/scholarchain/x"]},
                               "Status": {"State": "FAILED", "StateChangeReason": {"Message": "write to synthetic-export-bucket-7q denied"},
                                          "FailureDetails": {"Reason": "AccessDenied", "Message": "s3://synthetic-export-bucket-7q/scholarchain/x", "LogFile": "s3://bucket-123456789012/logs/x"},
                                          "Timeline": {"StartDateTime": "2000-01-01T00:03:00+00:00"}}}]}
        if op == "get-managed-scaling-policy":
            return {"ManagedScalingPolicy": {"ComputeLimits": {"UnitType": "InstanceFleetUnits", "MinimumCapacityUnits": 2, "MaximumCapacityUnits": 3}}}
        if op == "list-metrics":
            return {"Metrics": [{"MetricName": "IsIdle"}, {"MetricName": "ContainerPending"}]}
        if op == "get-metric-data":
            return {"MetricDataResults": [{"Label": "ContainerPending.Maximum", "StatusCode": "Complete", "Timestamps": ["2000-01-01T00:01:00+00:00"], "Values": [2.0]}]}
        if op == "list-objects-v2":
            prefix = args[args.index("--prefix") + 1]
            if prefix.startswith("logs/"):
                return {"Contents": [{"Key": "logs/j-TEST/steps/s-1/stderr.gz", "Size": 10}]}
            return {"Contents": [{"Key": prefix + "a01/round-1/run-manifest.json", "Size": 5}, {"Key": prefix + "a01/round-1/stage-metrics.tsv", "Size": 5},
                                 {"Key": prefix + "a01/round-2/run-manifest.json", "Size": 5},
                                 {"Key": prefix + "a01/round-3/run-manifest.json", "Size": 5},
                                 {"Key": prefix + "a01/../../../../../../escape/run-manifest.json", "Size": 5},
                                 {"Key": prefix + "a01/eventlogs/app-1", "Size": 10},
                                 {"Key": prefix + f"a01/round-1/tables/x/run={r1_hex}/part-0.parquet", "Size": 999}]}
        if op == "get-object":
            key = args[args.index("--key") + 1]
            Path(args[-1]).write_text(round3 if key.endswith("round-3/run-manifest.json") else leaky if key.endswith("round-1/run-manifest.json") else
                                      "WARN ip-10-9-8-7.ec2.internal 192.168.0.12 /home/fakeuser/x 123456789012\n"
                                      '{"round1": {"manifestSha256": "' + leaky_sha + '"}}\n' if "eventlogs" in key else "synthetic")
            return {}
        raise AssertionError(op)

    X.aws = fake_aws
    mod.STATE.update(signal=None, hard=False)
    sys.argv = ["emr_capacity.py", "--manifest", "experiments/manifests/b-emr-spark-scaleout-dev.json", "--discover"]
    rc = mod.main()
    raw = list((tmp / "raw" / "b-emr-spark-scaleout-dev").iterdir())[0]
    samples = [json.loads(l) for l in (raw / "samples.jsonl").read_text().splitlines()]
    gaps = [json.loads(l) for l in (raw / "gaps.jsonl").read_text().splitlines()]
    out = json.loads((raw / "outcome.json").read_text())
    alltext = "".join(p.read_text(errors="replace") for p in raw.rglob("*") if p.is_file())
    import derive_emr_run as E  # noqa: E402

    s = E.derive(raw, tmp / "derived-emr")
    del os.environ["SCHOLARCHAIN_EXPERIMENT_OUTPUT"]
    del os.environ["SCHOLARCHAIN_REDACT_LITERALS"]
    import getpass
    import hashlib

    import redact as RD

    lit = "synthetic-export-bucket-7q"
    key = RD.load_key(RD.key_path_for())
    lit_hmac = RD.hmac_hex(key, lit)
    originals = tmp / "originals" / "b-emr-spark-scaleout-dev" / raw.name
    rm = json.loads((raw / "redaction-manifest.json").read_text())
    entry = next(e for e in rm["files"] if e["path"] == "evidence/a01/round-1/run-manifest.json")
    red_rm = json.loads((raw / "evidence" / "a01" / "round-1" / "run-manifest.json").read_text())
    boot = json.loads((raw / "bootstrap-actions.json").read_text())
    escaped = [p for p in tmp.rglob("escape") if p.is_dir()]
    # F2: no plain sha256 of a low-entropy item anywhere in the raw run.
    items = ["123456789012", lit, getpass.getuser(), str(REPO.resolve()), str(REPO.absolute())]
    plain = [hashlib.sha256(i.encode()).hexdigest() for i in items]
    final_steps = (raw / "final-steps.json").read_text()
    orig_samples = (originals / "samples.jsonl").read_text()
    # F1: the whole raw run, collector-written records included, publishes cleanly with the literal.
    pub_err: List[str] = []
    pub_rc = run_publish(["--run-dir", str(raw), "--redact-literal", lit, "--dest-root", str(pub_dest(tmp))], pub_err)
    if pub_rc != 0:
        print("EMR publish refused:\n" + pub_err[0][:3000])
    pub_rc_nolit = run_publish(["--run-dir", str(raw), "--dest-root", str(pub_dest(tmp))])
    # G1: plain sha256 of every original file of this run whose bytes differ from the published
    # copy (an original identical to its published copy is no oracle: anyone can hash the copy),
    # searched in every published file.
    import gzip as _gz

    def _unz(b: bytes) -> bytes:
        try:
            return _gz.decompress(b) if b[:2] == b"\x1f\x8b" else b
        except Exception:
            return b

    orig_hashes = set()
    differing = 0
    for op in originals.rglob("*"):
        if op.is_file():
            ob = op.read_bytes()
            rp = raw / op.relative_to(originals)
            rb = rp.read_bytes() if rp.is_file() else b""
            if ob != rb:
                orig_hashes.add(hashlib.sha256(ob).hexdigest())
            if _unz(ob) != _unz(rb):
                orig_hashes.add(hashlib.sha256(_unz(ob)).hexdigest())
                differing += 1
    published_run = pub_dest(tmp) / "b-emr-spark-scaleout-dev" / raw.name
    pub_text = ""
    pub_files = 0
    for pp in published_run.rglob("*"):
        if pp.is_file():
            pub_files += 1
            pub_text += pp.read_bytes().decode("utf-8", "replace") + _unz(pp.read_bytes()).decode("utf-8", "replace")
    orig_plain_in_pub = [h for h in orig_hashes if h in pub_text]
    # H1/H2 (H5 test): run IDs and the Round 3 configHash, computed over bucket-bearing inputs.
    tok_r1 = RD.hmac_hex(key, "run:" + r1_hex)[:32]
    p_r1 = json.loads((published_run / "evidence" / "a01" / "round-1" / "run-manifest.json").read_text()) if pub_rc == 0 else {}
    p_r3 = json.loads((published_run / "evidence" / "a01" / "round-3" / "run-manifest.json").read_text()) if pub_rc == 0 else {}
    p_steps = (published_run / "final-steps.json").read_text() if pub_rc == 0 else ""
    p_listing = (published_run / "s3-listing.json").read_text() if pub_rc == 0 else ""
    h_plain_left = [n for n, v in (("round-1 runId", r1_hex), ("hadoop export runId", hx_hex), ("round-3 runId", r3_hex), ("round-3 configHash", r3_cfg))
                    if v in pub_text or v.upper() in pub_text]
    joins_ok = (p_r1.get("runId") == "run:hmac-" + tok_r1 and p_r3.get("inputs", {}).get("round1RunId") == "run:hmac-" + tok_r1
                and f'"run:hmac-{tok_r1}"' in p_steps and f"run=hmac-{tok_r1}/" in p_listing
                and p_r3.get("params", {}).get("phase6.round1.run-id") == "run:hmac-" + tok_r1)
    r1_cfg_row = next((r for r in s["rounds"] if r.get("round") == "round-1"), {})
    return [
        (lit not in final_steps and "<literal-redacted>" in final_steps and lit in orig_samples,
         "F1: round-4 step arguments, reason and failure details holding the literal are redacted in final-steps.json and samples.jsonl; the original keeps them"),
        (pub_rc == 0 and (pub_dest(tmp) / "b-emr-spark-scaleout-dev" / raw.name / "final-steps.json").exists(),
         "F1: the EMR raw run (samples, final-*, gaps, outcome, bootstrap actions) publishes cleanly with the literal supplied"),
        (pub_rc_nolit == 3, "F2: publish refuses the A/B run when its literal (recorded as HMAC) is not supplied"),
        (not any(h in alltext for h in plain), "F2: no file of the raw run holds a plain sha256 of the account ID, literal, user name or repo path"),
        (rm.get("literals_hmac_sha256") == [lit_hmac] and "literals_sha256" not in rm
         and all(r.get("hmac_sha256") for r in rm["rules"] if r["rule"] in ("extra-literal", "account-literal", "repo-path", "user-literal")),
         "F2: keyed items are recorded as HMAC-SHA256 under the data-root key, and the literal HMAC matches with the right key"),
        (man["parameters"].get("require_redact_literal") is True and rc == 0,
         "collector with require_redact_literal starts when a literal is set (SCHOLARCHAIN_REDACT_LITERALS)"),
        (lit not in alltext and red_rm["params"]["exportBucket"] == "<literal-redacted>",
         "literal (EMR collector): the export bucket from SCHOLARCHAIN_REDACT_LITERALS is redacted in downloaded files"),
        (not any(s_ in alltext for s_ in ("123456789012", "ip-10-1-2-3", "10.1.2.3", "fakeuser", "ip-10-9-8-7", "192.168.0.12")),
         "BX1: no fake account ID, host name, IP or user path survives in the raw run"),
        ("fakeuser" in (originals / "evidence" / "a01" / "round-1" / "run-manifest.json").read_text(), "BX1: the unredacted original stays in the data root's originals/"),
        (entry["hmac_sha256_original"] == RD.hmac_file(key, originals / "evidence" / "a01" / "round-1" / "run-manifest.json")
         and "original_sha256" not in entry
         and entry["redacted_sha256"] == hashlib_sha(raw / "evidence" / "a01" / "round-1" / "run-manifest.json"),
         "G1: redaction manifest records the original only as HMAC under the key, and the redacted copy's sha256"),
        (not orig_plain_in_pub and pub_files > 10 and differing >= 4,
         f"G1: no published file of the EMR run (JSON, logs, SHA256SUMS; {pub_files} files) holds the plain sha256 of any of the {differing} originals that differ from their copies ({len(orig_plain_in_pub)} found)"),
        (leaky_sha not in final_steps and "hmac-sha256:" + RD.hmac_hex(key, leaky_sha) in final_steps and "--round1-manifest-sha256" in final_steps,
         "G1: a --round1-manifest-sha256 step argument (plain sha256 of an original) is replaced by its HMAC"),
        (leaky_sha not in pub_text and '"manifestSha256": "hmac-sha256:' in pub_text, "G1: a Spark manifestSha256 value inside a downloaded file is replaced by its HMAC"),
        (pub_rc == 0 and not h_plain_left, f"H1/H2: no run ID (round 1, Hadoop export, round 3) or Round 3 configHash survives publish unkeyed (left: {h_plain_left})"),
        (joins_ok, "H1: one run ID rewrites to the same run:hmac-<32 hex> in run-manifest.json, a later round's inputs and params, the step arguments, and run=hmac-<same> in s3-listing.json (joins hold)"),
        (p_r3.get("configHash") == "hmac-sha256:" + RD.hmac_hex(key, "sha256:" + r3_cfg) and p_r1.get("configHash") == pub_r1_cfg,
         "H2: the Round 3 configHash becomes hmac-sha256:<HMAC>; the Round 1 configHash equal to the public Phase 6 value stays plain"),
        (r1_cfg_row.get("config_hash_equals_phase6") is True, "H2: A/B reproduction check: derive_emr_run still compares the Round 1 configHash with the Phase 6 reference (equal, plain)"),
        (red_rm["totalShuffleReadBytes"] == 176650000000 and red_rm["logger"] == "org.apache.spark.internal.Logging", "BX1: 12-digit metrics and Java class names are not corrupted"),
        (not any("123456789012" in json.dumps(r) for r in rm["rules"]), "BX1: rules recorded without the literal account ID"),
        (any(g["kind"] == "unsafe_key_refused" for g in gaps) and not escaped, "BX6: a key with .. is refused and nothing is written outside the run"),
        ((raw / "SHA256SUMS").exists(), "raw run ends with SHA256SUMS"),
        (boot.get("deployed_image_tag") == UNDER_TEST and boot.get("lifetime_matches_manifest") is True and "error" not in boot,
         "bootstrap args (call succeeds): deployed image_tag recorded, lifetime 150 matches"),
        (("emr", "list-bootstrap-actions") not in calls and boot.get("source") == "emr describe-cluster Cluster.BootstrapActions"
         and not any(g.get("call", "").startswith("describe-cluster (bootstrap") or g.get("call") == "list-bootstrap-actions" for g in gaps),
         "WO-2: bootstrap actions are read from describe-cluster, never the nonexistent list-bootstrap-actions subcommand; no bootstrap gap"),
        (rc == 0, f"EMR collector exit 0 (got {rc})"),
        (samples[0]["kind"] == "discovery" and any(x.get("kind") == "sample" for x in samples), "discovery then samples"),
        (out["stop_reason"] == "cluster TERMINATED", f"stops on cluster termination ({out['stop_reason']})"),
        (any(g["kind"] == "call_failed" and g["call"] == "list-instances" for g in gaps), "failed call recorded as a gap"),
        (all(op.startswith(("describe-", "list-", "get-")) for _, op in calls), "only describe/list/get calls"),
        ("ip-10-0-0-1" not in alltext and "10.0.0.1" not in alltext and "123456789012" not in alltext, "no DNS name, IP or account ID stored"),
        ((raw / "evidence" / "a01" / "round-1" / "run-manifest.json").exists() and (raw / "step-logs" / "s-1" / "stderr.gz").exists(), "evidence and step logs fetched"),
        (not (raw / "evidence" / "a01" / "round-1" / "tables").exists(), "table data not fetched"),
        (json.loads((raw / "cloudwatch-emr.json").read_text())["requested_not_available"] != [], "unavailable metric names listed"),
        (s["scaling"]["scale_out_observed"] is True, "derivation sees the TASK scale cycle"),
        (s["scaling"].get("task_start_mode") == "starts_at_0", "F4: a TASK fleet starting at 0 (this fixture) keeps the starts-at-0 derivation"),
        (any("stderr.gz" in u for u in s["unreadable_raw_files"]), "a non-gzip step log is reported as unreadable, not counted as zero"),
        (any(r["round"] == "round-2" and r.get("status") == "UNREADABLE run-manifest.json" for r in s["rounds"])
         and s["rounds"][0].get("stage_metrics") == "UNREADABLE stage-metrics.tsv", "corrupt round evidence is reported per round"),
    ]


def test_derive_start1(tmp: Path) -> list:
    """F4: derive_emr_run.py on SYNTHETIC B version 2 raw runs whose TASK fleet starts at 1 unit
    (the existing EMR fixture, test_emr_capacity, starts at 0). Case N: the starting node is
    released before round 1 (gate passed), one scale cycle in round 1. Case G: the round-1 gate
    bound is hit (starting node still present at round-1 submit), with and without
    gate-notes.txt; the scale cycle happens in round 2."""
    import contextlib
    import io

    import derive_emr_run as E  # noqa: E402

    def t(m, s=0):
        return "2000-01-01T00:%02d:%02d.000Z" % (m, s)

    bm = json.loads((REPO / "experiments" / "manifests" / "b-emr-spark-scaleout-dev.json").read_text(encoding="utf-8"))
    summaries = {}

    def build(name, task_req, task_prov, steps, inst, pending, gate_notes, policy=True, task_fleet=True):
        """gate_notes: None (no file) or the file's text. policy=False: the scaling compute limits
        never appear (no apply-complete proxy). task_fleet=False: no TASK fleet at all (A's shape).
        run-meta.json carries B's real resource_limits and price table (the copy the collector
        makes), with sample_interval_seconds 60 to match these minute samples."""
        raw = tmp / "derive-start1" / name
        raw.mkdir(parents=True)
        samples = []
        for minute in range(0, 60):
            fl = [{"id": "f-core", "type": "CORE", "target_on_demand": 2, "provisioned_on_demand": 2}]
            ms = None
            if minute >= 2 and task_fleet:  # TASK fleet and scaling policy appear after the cluster (apply-complete proxy t(2))
                fl.append({"id": "f-task", "type": "TASK", "target_on_demand": task_req(minute), "provisioned_on_demand": task_prov(minute)})
                ms = {"UnitType": "InstanceFleetUnits", "MinimumCapacityUnits": 2, "MaximumCapacityUnits": 3} if policy else None
            rec = {"kind": "sample", "seq": minute + 1, "t_utc": t(minute), "cluster_view": {"state": "RUNNING"}, "fleets": fl,
                   "instances": [{"id": "ci-1", "fleet": "f-core", "state": "RUNNING"}]}
            if ms:
                rec["managed_scaling"] = ms
            else:
                rec["managed_scaling_absent"] = True
            samples.append(rec)
        (raw / "samples.jsonl").write_text("".join(json.dumps(s) + "\n" for s in samples))
        (raw / "gaps.jsonl").write_text("")
        (raw / "final-steps.json").write_text(json.dumps(steps))
        (raw / "final-fleets.json").write_text(json.dumps(samples[-1]["fleets"]))
        (raw / "final-instances.json").write_text(json.dumps([{"id": "ci-p", "type": "m5.xlarge", "created": t(0), "ended": t(59)},
                                                              {"id": "ci-1", "fleet": "f-core", "type": "m5.2xlarge", "created": t(0), "ended": t(59)}] + inst))
        (raw / "final-cluster.json").write_text(json.dumps({"created": t(0), "ended": t(59)}))
        (raw / "cloudwatch-emr.json").write_text(json.dumps({"results": [{"label": "ContainerPending.Maximum", "points": pending}]}))
        (raw / "run-meta.json").write_text(json.dumps({"experiment_id": "synthetic-b-v2", "resource_limits": bm["resource_limits"],
                                                       "parameters": {"sample_interval_seconds": 60,
                                                                      "price_estimates_usd_per_hour": bm["parameters"]["price_estimates_usd_per_hour"]}}))
        (raw / "outcome.json").write_text(json.dumps({"outcome": "collected", "ended_utc": t(59)}))
        if gate_notes is not None:
            (raw / "gate-notes.txt").write_text(gate_notes)
        with contextlib.redirect_stdout(io.StringIO()):
            summaries[name] = E.derive(raw, tmp / "derive-start1-out" / name)
        return summaries[name]["scaling"]

    def step(sid, rd, c, s, e):
        def ts(x):
            return t(*x) if isinstance(x, tuple) else t(x)
        return {"id": sid, "name": f"exp-run-a01-{rd}", "state": "COMPLETED", "created": ts(c), "started": ts(s), "ended": ts(e),
                "args": ["spark-submit", "--num-executors", "6"]}

    # m-e: identifier-like free text a human might add to gate-notes.txt (a cluster ID, a host name,
    # an IP). None of it may reach any derived output. FREE_MARKERS are checked in every file the
    # derivation writes, for every fixture that has a gate-notes.txt.
    free_markers = ("j-FREETEXT7Q3Z", "ip-10-9-8-7.ec2.internal", "10.9.8.7")
    free_tokens = ("freetext7q3z", "ip-10-9-8-7", "10.9.8.7")

    def notes(result, bound="00:16:00 UTC (prepare+10)", free_text=True):
        return ("ready: 00:01:00 UTC\nlast prepare end: 00:06:00 UTC\nbound: " + bound + "\ngate start: 00:06:30 UTC\n"
                "gate end: 00:12:00 UTC\nlast target: 1, last provisioned: 1\nremaining lifetime at round-1 submit: 130 min\n"
                + ("operator note: cluster j-FREETEXT7Q3Z, task node ip-10-9-8-7.ec2.internal (10.9.8.7) still listed\n" if free_text else "")
                + (f"result: {result}\n" if result else "bound hit (synthetic, old format without a result line)\n"))

    prep = {"id": "s-p", "name": "exp-run-a01-inspect-yarn", "state": "COMPLETED", "created": t(4), "started": t(4), "ended": t(6), "args": ["bash"]}
    start_node = {"id": "ci-s", "fleet": "f-task", "type": "m5.2xlarge", "created": t(1), "ready": t(3)}
    # Case N: starting node requested 0 at 00:07, provisioned 0 at 00:09, ended 00:09; round 1
    # created 00:12, started 00:13, ended 00:35; pending 00:14; TASK requested 1 at 00:15, 0 at
    # 00:40; scale-out node created 00:16, ready 00:18, ended 00:41. An earlier pending point at
    # 00:05 (before round 1) must be ignored.
    ev_n = build("normal", lambda m: 1 if m < 7 or 15 <= m < 40 else 0, lambda m: 1 if m < 9 or 17 <= m < 41 else 0,
                 [prep, step("s-1", "round-1", 12, 13, 35)],
                 [dict(start_node, ended=t(9)), {"id": "ci-t", "fleet": "f-task", "type": "m5.2xlarge", "created": t(16), "ready": t(18), "ended": t(41)}],
                 [{"t": t(5), "v": 3}, {"t": t(6), "v": 0}, {"t": t(14), "v": 2}, {"t": t(20), "v": 0}], None)
    # M3 race: the human submits round 1 at 00:12:40, right after seeing provisioned 0 and before
    # the collector's next sample, which first shows provisioned 0 at 00:13 (20 s later, inside one
    # sample interval). Otherwise as case N (cycle: pending 00:14, requested 1 at 00:15).
    race = (lambda m: 1 if m < 7 or 15 <= m < 40 else 0, lambda m: 1 if m < 13 or 17 <= m < 41 else 0,
            [prep, step("s-1", "round-1", (12, 40), 13, 35)],
            [dict(start_node, ended=t(13)), {"id": "ci-t", "fleet": "f-task", "type": "m5.2xlarge", "created": t(16), "ready": t(18), "ended": t(41)}],
            [{"t": t(14), "v": 2}, {"t": t(20), "v": 0}])
    ev_r = build("race-no-notes", *race, None)
    ev_rn = build("race-notes-passed", *race, notes("passed"))
    # gate-notes.txt is authoritative: the note says passed, the samples first show provisioned 0
    # at 00:14, 80 s after the 00:12:40 submit (beyond one 60 s interval).
    ev_rd = build("notes-passed-samples-late", lambda m: 1 if m < 7 or 15 <= m < 40 else 0, lambda m: 1 if m < 14 or 17 <= m < 41 else 0,
                  race[2], race[3], race[4], notes("passed"))
    # No apply-complete proxy: the scaling compute limits never appear in the samples; otherwise case N.
    ev_p = build("no-proxy", lambda m: 1 if m < 7 or 15 <= m < 40 else 0, lambda m: 1 if m < 9 or 17 <= m < 41 else 0,
                 [prep, step("s-1", "round-1", 12, 13, 35)],
                 [dict(start_node, ended=t(9)), {"id": "ci-t", "fleet": "f-task", "type": "m5.2xlarge", "created": t(16), "ready": t(18), "ended": t(41)}],
                 [{"t": t(14), "v": 2}, {"t": t(20), "v": 0}], None, policy=False)
    # Detection by instance only: the starting node (created 00:01) ended at 00:01:50, before the
    # first TASK sample (00:02), which already shows requested 0 and provisioned 0.
    ev_i = build("instance-only", lambda m: 1 if 15 <= m < 40 else 0, lambda m: 1 if 17 <= m < 41 else 0,
                 [prep, step("s-1", "round-1", 12, 13, 35)],
                 [dict(start_node, ready=t(1, 30), ended=t(1, 50)), {"id": "ci-t", "fleet": "f-task", "type": "m5.2xlarge", "created": t(16), "ready": t(18), "ended": t(41)}],
                 [{"t": t(14), "v": 2}, {"t": t(20), "v": 0}], notes("passed"))
    # m5 (a): end points exactly at round-1 submit (00:12): TASK provisioned first 0 at 00:12 and
    # the starting node ended 00:12. x <= submit counts as before submit, so both are reported.
    ev_b0 = build("end-at-submit", lambda m: 1 if m < 7 or 15 <= m < 40 else 0, lambda m: 1 if m < 12 or 17 <= m < 41 else 0,
                  [prep, step("s-1", "round-1", 12, 13, 35)],
                  [dict(start_node, ended=t(12)), {"id": "ci-t", "fleet": "f-task", "type": "m5.2xlarge", "created": t(16), "ready": t(18), "ended": t(41)}],
                  [{"t": t(14), "v": 2}, {"t": t(20), "v": 0}], None)
    # m5 (b1): provisioned 0 at 00:09 (before submit 00:12), the starting node ended 00:13 (after).
    ev_m1 = build("mixed-end-late", lambda m: 1 if m < 7 or 15 <= m < 40 else 0, lambda m: 1 if m < 9 or 17 <= m < 41 else 0,
                  [prep, step("s-1", "round-1", 12, 13, 35)],
                  [dict(start_node, ended=t(13)), {"id": "ci-t", "fleet": "f-task", "type": "m5.2xlarge", "created": t(16), "ready": t(18), "ended": t(41)}],
                  [{"t": t(14), "v": 2}, {"t": t(20), "v": 0}], None)
    # m5 (b2): provisioned 0 at 00:09 (before submit), requested first 0 at 00:14 and the starting
    # node ended 00:13 (both after submit).
    ev_m2 = build("mixed-req-end-late", lambda m: 1 if m < 14 or 15 <= m < 40 else 0, lambda m: 1 if m < 9 or 17 <= m < 41 else 0,
                  [prep, step("s-1", "round-1", 12, 13, 35)],
                  [dict(start_node, ended=t(13)), {"id": "ci-t", "fleet": "f-task", "type": "m5.2xlarge", "created": t(16), "ready": t(18), "ended": t(41)}],
                  [{"t": t(14), "v": 2}, {"t": t(20), "v": 0}], None)

    def late_reason(ev, names):
        return ("not observed before round-1 submit (" + str(ev.get("round1_submit_utc")) + "): " + ", ".join(names) +
                " first seen after it, so that delay would include round-1 time and is null; round-1 gate per " + str((ev.get("round1_gate") or {}).get("source")))
    # m4: no TASK fleet at all (A's shape): no fleet, no policy, no task instance.
    ev_a = build("no-task-fleet", lambda m: 0, lambda m: 0, [prep, step("s-1", "round-1", 12, 13, 35)], [], [{"t": t(14), "v": 0}], None,
                 policy=False, task_fleet=False)
    # Case G: the starting node stays until 00:38 (requested 0 at 00:37), so it is present at
    # round-1 submit (00:12). Round 2 created 00:38, started 00:39, ended 00:55; pending 00:40;
    # TASK requested 1 at 00:42, 0 at 00:58; node created 00:43, ready 00:45, ended 00:59.
    g_args = (lambda m: 1 if m < 37 or 42 <= m < 58 else 0, lambda m: 1 if m < 38 or 44 <= m < 59 else 0,
              [prep, step("s-1", "round-1", 12, 13, 35), step("s-2", "round-2", 38, 39, 55)],
              [dict(start_node, ended=t(38)), {"id": "ci-t2", "fleet": "f-task", "type": "m5.2xlarge", "created": t(43), "ready": t(45), "ended": t(59)}],
              [{"t": t(14), "v": 0}, {"t": t(40), "v": 2}, {"t": t(46), "v": 0}])
    ev_g = build("bound-hit-notes", *g_args, notes("bound hit: prepare+10"))
    ev_g2 = build("bound-hit-no-notes", *g_args, None)
    ev_g3 = build("bound-hit-old-notes", *g_args, notes(None))
    ev_gr = build("bound-hit-ready25", *g_args, notes("bound hit: ready+25", bound="00:26:00 UTC (ready+25)"))
    notes_fixtures = sorted(n for n in summaries if (tmp / "derive-start1" / n / "gate-notes.txt").is_file())
    leaked = {}
    for n in notes_fixtures:
        out_dir = tmp / "derive-start1-out" / n
        files = sorted(p for p in out_dir.rglob("*") if p.is_file())
        # n1: case-insensitive, and each marker's distinctive token on its own, so a lower-cased
        # or partial copy of the free text also counts as a leak.
        texts = [(p, p.read_bytes().decode("utf-8", errors="replace").lower()) for p in files]
        hits = [f"{p.name}:{m}" for p, txt in texts for m in free_markers + free_tokens if m.lower() in txt]
        if hits or not files:
            leaked[n] = hits or ["no derived files"]
    written = sorted(p.name for p in (tmp / "derive-start1-out" / "bound-hit-notes").rglob("*") if p.is_file())
    isi_rd = ev_rd.get("initial_scale_in") or {}
    isi_r = ev_r.get("initial_scale_in") or {}
    isi_n, isi_g = ev_n.get("initial_scale_in") or {}, ev_g.get("initial_scale_in") or {}
    cyc_g = (ev_g.get("cycles_after_round1_submit") or [{}])[0]
    with contextlib.redirect_stdout(io.StringIO()):
        st0 = E.self_test()
    return [
        (ev_n.get("task_start_mode") == "starts_at_1" and ev_n["task_start_detection"]["by_first_sample"] is True,
         "F4: a TASK fleet whose first sample shows requested 1 is detected as starting at 1"),
        (ev_n.get("apply_complete_proxy_utc", "").startswith("2000-01-01T00:02:00"), f"F4: apply-complete proxy = first sample with the TASK fleet and scaling limits (got {ev_n.get('apply_complete_proxy_utc')})"),
        (isi_n.get("observed") is True and isi_n.get("provisioned_0_s") == 420.0 and isi_n.get("requested_0_s") == 300.0
         and isi_n.get("starting_instance_end_s") == 420.0 and isi_n.get("starting_instance_lifetime_s") == 480.0,
         f"F4 normal: initial scale-in 00:02 -> provisioned 0 at 00:09 = 420 s, requested 0 at 00:07 = 300 s, starting node ended 420 s, lifetime 480 s (got {isi_n})"),
        (ev_n.get("round1_gate", {}).get("bound_hit") is False, "F4 normal: round-1 gate passed (provisioned 0 before round-1 submit, no gate-notes.txt)"),
        (ev_n.get("scale_out_request_s") == 60.0 and ev_n.get("scale_out_ready_s") == 240.0,
         f"F4 normal: round-1 scale-out from the first cycle after round-1 submit: pending 00:14 -> requested 00:15 = 60 s, -> ready 00:18 = 240 s; the starting node and the 00:05 pending point are not used (got {ev_n.get('scale_out_request_s')}, {ev_n.get('scale_out_ready_s')})"),
        (ev_n.get("holding_step") == "exp-run-a01-round-1" and ev_n.get("scale_in_request_s") == 300.0 and ev_n.get("scale_in_release_s") == 360.0,
         f"F4 normal: holding step round-1; scale-in 00:35 -> requested 0 at 00:40 = 300 s, -> node ended 00:41 = 360 s; the initial scale-in is not used (got {ev_n.get('holding_step')}, {ev_n.get('scale_in_request_s')}, {ev_n.get('scale_in_release_s')})"),
        (ev_g.get("round1_gate", {}).get("bound_hit") is True and ev_g["round1_gate"]["gate_notes_present"] is True,
         "F4 bound hit: gate-notes.txt and the samples mark the round-1 gate bound as hit"),
        (all(ev_g.get(k) is None for k in ("scale_out_request_s", "scale_out_ready_s", "scale_in_request_s", "scale_in_release_s", "holding_step"))
         and str(ev_g.get("round1_scale_out", "")).startswith("null: round-1 gate bound hit"),
         "F4 bound hit: round-1 delays are explicit nulls with the reason (null scale-out), never numbers from the starting node"),
        (isi_g.get("observed") is False and isi_g.get("provisioned_0_s") is None and isi_g.get("censored_at_utc", "").startswith("2000-01-01T00:12:00"),
         f"F4 bound hit: initial scale-in not observed, censored at round-1 submit 00:12 (got {isi_g})"),
        (cyc_g.get("holding_step") == "exp-run-a01-round-2" and cyc_g.get("scale_out_request_s") == 120.0 and cyc_g.get("scale_out_ready_s") == 300.0
         and cyc_g.get("scale_in_request_s") == 180.0 and cyc_g.get("scale_in_release_s") == 240.0 and cyc_g.get("task_instance") == "ci-t2",
         f"F4 bound hit: the later round's cycle is reported as usual in cycles_after_round1_submit (round-2: 120 / 300 / 180 / 240 s; got {cyc_g})"),
        (ev_g2.get("round1_gate", {}).get("bound_hit") is True and ev_g2["round1_gate"]["gate_notes_present"] is False and ev_g2.get("scale_out_request_s") is None,
         "F4 bound hit without gate-notes.txt: detected from the samples (provisioned never 0 before round-1 submit); delays null"),
        (ev_g["round1_gate"].get("source", "").startswith("gate-notes.txt") and ev_g["round1_gate"].get("gate_notes_bound") == "prepare+10"
         and ev_g["round1_gate"].get("reason") == "gate-notes.txt: bound hit: prepare+10" and ev_g["round1_gate"].get("samples_agree") is True,
         f"M3: gate-notes.txt 'result: bound hit: prepare+10' is the authoritative source and names the bound; the samples agree (got {ev_g.get('round1_gate')})"),
        (ev_gr["round1_gate"].get("bound_hit") is True and ev_gr["round1_gate"].get("gate_notes_bound") == "ready+25",
         "M3: 'result: bound hit: ready+25' is read as a bound hit naming ready+25"),
        (ev_g3["round1_gate"].get("bound_hit") is True and ev_g3["round1_gate"].get("gate_notes_parse") == "no result line"
         and ev_g3["round1_gate"].get("source", "").startswith("samples") and any("could not be used" in n for n in ev_g3.get("notes", [])),
         "M3: a gate-notes.txt without a result line is reported and the outcome is inferred from the samples (bound hit here)"),
        (not any("synthetic" in json.dumps(v) for v in (ev_g, ev_g3, ev_rn)),
         "M3: the free text of gate-notes.txt is never copied into the derived scaling events"),
        (len(notes_fixtures) >= 6 and not leaked and {"scaling-events.json", "summary.json", "tables.md", "capacity.csv", "rounds.csv"} <= set(written),
         f"m-e: identifier-like free text in gate-notes.txt ({', '.join(free_markers)}; case-insensitive, and the tokens {', '.join(free_tokens)} alone) appears in no derived output (every file written, "
         f"incl. scaling-events.json, summary.json, tables.md) for any of the {len(notes_fixtures)} gate-notes fixtures (leaks: {leaked}; files: {written})"),
        (ev_r["round1_gate"].get("bound_hit") is False and ev_r["round1_gate"].get("gate_notes_present") is False
         and ev_r["round1_gate"].get("source", "").startswith("samples") and ev_r["round1_gate"].get("sample_tolerance_s") == 60.0,
         f"M3 race: round 1 submitted 00:12:40 after the human saw provisioned 0, first sample with provisioned 0 at 00:13 (inside one 60 s interval): gate passed, not a bound hit (got {ev_r.get('round1_gate')})"),
        (ev_r.get("scale_out_request_s") == 60.0 and ev_r.get("scale_out_ready_s") == 240.0 and ev_r.get("scale_in_request_s") == 300.0
         and ev_r.get("scale_in_release_s") == 360.0 and ev_r.get("holding_step") == "exp-run-a01-round-1",
         f"M3 race: the round-1 delays are kept, not nulled (60 / 240 / 300 / 360 s; got {ev_r.get('scale_out_request_s')}, {ev_r.get('scale_out_ready_s')}, {ev_r.get('scale_in_request_s')}, {ev_r.get('scale_in_release_s')})"),
        (isi_r.get("observed") is False and isi_r.get("provisioned_0_s") is None and isi_r.get("starting_instance_end_s") is None
         and isi_r.get("requested_0_s") == 300.0 and isi_r.get("censored_at_utc") is None and isi_r.get("starting_instance_lifetime_s") == 720.0
         and "TASK provisioned 0" in str(isi_r.get("reason", "")) and "round-1 time" in str(isi_r.get("reason", ""))
         and ev_r["round1_gate"].get("bound_hit") is False,
         f"m-c (replaces M3 race 660 s): provisioned 0 first sampled at 00:13, 20 s after the 00:12:40 submit, so the initial scale-in to it would include round-1 time: null with the reason (gate still passed within the tolerance); requested 0 at 00:07 = 300 s kept (got {isi_r})"),
        (isi_rd.get("observed") is False and isi_rd.get("provisioned_0_s") is None and isi_rd.get("starting_instance_end_s") is None
         and isi_rd.get("requested_0_s") == 300.0 and isi_rd.get("censored_at_utc") is None and isi_rd.get("left_censored") is False
         and "TASK provisioned 0" in str(isi_rd.get("reason", "")) and "round-1 time" in str(isi_rd.get("reason", ""))
         and ev_rd["round1_gate"].get("samples_task_provisioned_0_utc", "").startswith("2000-01-01T00:14:00"),
         f"m-c: note says passed but provisioned 0 is first sampled at 00:14 (after round-1 submit + tolerance): provisioned_0_s is null with the reason, never 720 s including round-1 time; requested 0 at 00:07 = 300 s kept (got {isi_rd})"),
        (ev_rn["round1_gate"].get("bound_hit") is False and ev_rn["round1_gate"].get("source", "").startswith("gate-notes.txt")
         and ev_rn["round1_gate"].get("samples_agree") is True and ev_rn.get("scale_out_request_s") == 60.0,
         "M3 race with gate-notes.txt 'result: passed': the note decides, the samples agree, the delays are kept"),
        (ev_rd["round1_gate"].get("bound_hit") is False and ev_rd["round1_gate"].get("samples_agree") is False
         and ev_rd["round1_gate"].get("samples_released_by_round1_submit_plus_tolerance") is False and ev_rd.get("scale_out_request_s") == 60.0
         and any("disagree" in n for n in ev_rd.get("notes", [])),
         f"M3: gate-notes.txt 'result: passed' is authoritative over samples that show provisioned 0 only 80 s after submit; the disagreement is reported (got {ev_rd.get('round1_gate')})"),
        (ev_p.get("apply_complete_proxy_utc") is None and ev_p["round1_gate"].get("bound_hit") is False
         and "no apply-complete proxy" in ev_p["round1_gate"].get("reason", "") and "not 0" not in ev_p["round1_gate"].get("reason", ""),
         f"M3 no proxy: the gate is inferred from the TASK samples (passed) with its own reason, not 'did not reach 0' (got {ev_p['round1_gate'].get('reason')})"),
        ((ev_p.get("initial_scale_in") or {}).get("observed") is False and (ev_p.get("initial_scale_in") or {}).get("censored_at_utc") is None
         and str((ev_p.get("initial_scale_in") or {}).get("reason", "")).startswith("no apply-complete proxy sample")
         and ev_p.get("scale_out_request_s") == 60.0 and ev_p.get("scale_out_ready_s") == 240.0,
         f"M3 no proxy: initial scale-in not observed because it has no start (not censored); round-1 delays kept (got {ev_p.get('initial_scale_in')})"),
        (ev_i.get("task_start_mode") == "starts_at_1" and ev_i["task_start_detection"].get("by_first_sample") is False
         and ev_i["task_start_detection"].get("task_instance_before_round1") is True,
         "M3 instance only: first TASK sample 0, a TASK instance created before round 1: detected as starting at 1 by the instance"),
        ((ev_i.get("initial_scale_in") or {}).get("observed") is False and (ev_i.get("initial_scale_in") or {}).get("left_censored") is True
         and "left-censored" in str((ev_i.get("initial_scale_in") or {}).get("reason", "")),
         f"m4: instance-only (left-censored) initial scale-in is not observed: observed False because provisioned_0_s is null; left_censored and the reason kept (got {ev_i.get('initial_scale_in')})"),
        (all((ev.get("initial_scale_in") or {}).get("observed") is not True or isinstance((ev.get("initial_scale_in") or {}).get("provisioned_0_s"), float)
             for ev in (ev_n, ev_r, ev_rn, ev_rd, ev_p, ev_i, ev_g, ev_g2, ev_g3, ev_gr, ev_b0, ev_m1, ev_m2)),
         "m4: invariant over every starts-at-1 fixture: initial_scale_in.observed is True only when provisioned_0_s is reported"),
        ((ev_b0.get("initial_scale_in") or {}) == {"definition": (ev_b0.get("initial_scale_in") or {}).get("definition"), "left_censored": False,
                                                    "provisioned_0_s": 600.0, "requested_0_s": 300.0, "starting_instance_end_s": 600.0,
                                                    "observed": True, "censored_at_utc": None, "starting_instance_lifetime_s": 660.0}
         and str(ev_b0.get("round1_submit_utc", "")).startswith("2000-01-01T00:12:00") and ev_b0["round1_gate"].get("bound_hit") is False,
         f"m5 (a): end points exactly at round-1 submit 00:12 count as before it: provisioned 0 = 600 s, starting node end = 600 s, requested 0 = 300 s, observed, no reason (got {ev_b0.get('initial_scale_in')})"),
        ((ev_m1.get("initial_scale_in") or {}) == {"definition": (ev_m1.get("initial_scale_in") or {}).get("definition"), "left_censored": False,
                                                    "provisioned_0_s": 420.0, "requested_0_s": 300.0, "starting_instance_end_s": None,
                                                    "observed": True, "censored_at_utc": None, "starting_instance_lifetime_s": 720.0,
                                                    "reason": late_reason(ev_m1, ["starting node end"])}
         and ev_m1["round1_gate"].get("bound_hit") is False,
         f"m5 (b1): provisioned 0 at 00:09 before submit = 420 s, observed; the starting node end (00:13, after submit) is null and is the only end point the reason names (got {ev_m1.get('initial_scale_in')})"),
        ((ev_m2.get("initial_scale_in") or {}) == {"definition": (ev_m2.get("initial_scale_in") or {}).get("definition"), "left_censored": False,
                                                    "provisioned_0_s": 420.0, "requested_0_s": None, "starting_instance_end_s": None,
                                                    "observed": True, "censored_at_utc": None, "starting_instance_lifetime_s": 720.0,
                                                    "reason": late_reason(ev_m2, ["TASK requested 0", "starting node end"])}
         and "TASK provisioned 0" not in str((ev_m2.get("initial_scale_in") or {}).get("reason", "")) and ev_m2["round1_gate"].get("bound_hit") is False,
         f"m5 (b2): provisioned 0 at 00:09 before submit = 420 s, observed; requested 0 (00:14) and the starting node end (00:13), both after submit, are null and named, provisioned 0 is not (got {ev_m2.get('initial_scale_in')})"),
        ((ev_i.get("initial_scale_in") or {}).get("left_censored") is True and (ev_i.get("initial_scale_in") or {}).get("provisioned_0_s") is None
         and (ev_i.get("initial_scale_in") or {}).get("starting_instance_lifetime_s") == 50.0 and ev_i["round1_gate"].get("bound_hit") is False
         and (ev_i.get("starting_task_instance") or {}).get("id") == "ci-s" and (ev_i.get("cycles_after_round1_submit") or [{}])[0].get("task_instance") == "ci-t"
         and ev_i.get("scale_out_request_s") == 60.0,
         f"M3 instance only: released before the first TASK sample (left-censored, no delay; starting node lifetime 50 s); the round-1 cycle uses the new node (got {ev_i.get('initial_scale_in')})"),
        (ev_a.get("task_start_mode") == "starts_at_0" and ev_a.get("transitions") == [] and ev_a.get("task_instances") == []
         and ev_a.get("scale_out_observed") is False and "round1_gate" not in ev_a and ev_a.get("scale_out_request_s") is None,
         "m4: no TASK fleet at all (A's shape): the starts-at-0 derivation, no transitions, no scale-out, no round-1 gate"),
        (all(s["cost_estimate"].get("ceiling_usd") == 6.0 == bm["resource_limits"]["cost_ceiling_usd"]
             and s["cost_estimate"].get("prices_used") == bm["parameters"]["price_estimates_usd_per_hour"] for s in summaries.values()),
         "fix round 2: the derivation compares with B's manifest ceiling (6.0 USD) and prices with B's price table, as copied into run-meta.json"),
        (st0 == 0, "F4: derive_emr_run.py --self-test (TASK fleet starting at 0, A and B version 1 shape) still passes unchanged"),
    ]


def test_emr_bootstrap_failure(tmp: Path) -> list:
    """WO-2 (c), human rule: a failed bootstrap-actions read records a gap and never aborts the
    collector; samples, final snapshots, outcome and SHA256SUMS are still written."""
    import contextlib
    import io
    import os

    mod = load(REPO / "experiments" / "collectors" / "emr_capacity.py", "emrcap_bootfail")
    man = json.loads((REPO / "experiments" / "manifests" / "b-emr-spark-scaleout-dev.json").read_text())
    man["parameters"].update(sample_interval_seconds=0.05, cluster_wait_minutes=0.05, max_collect_minutes=0.2, cloudwatch_settle_seconds=0)
    X.load_manifest = lambda rel: man
    X.sha256_file = lambda p: "synthetic"
    X.RAW_ROOT = tmp / "bootfail-raw"
    os.environ["SCHOLARCHAIN_EXPERIMENT_OUTPUT"] = str(tmp / "bootfail-output")
    os.environ["SCHOLARCHAIN_REDACT_LITERALS"] = "synthetic-export-bucket-7q"
    calls = []
    st = {"dc": 0}

    def fake_aws(region, service, op, *args, timeout=60):
        calls.append((service, op))
        if not op.startswith(("describe-", "list-", "get-")):
            raise AssertionError(f"mutating call {service} {op}")
        if op == "get-caller-identity":
            return {"Account": "123456789012"}
        if op == "describe-cluster":
            st["dc"] += 1
            if st["dc"] == 1:  # the collector's bootstrap read (first describe-cluster with --cluster-id)
                raise X.AwsError("emr describe-cluster exit 254: AccessDenied for elasticmapreduce:ListBootstrapActions (synthetic)")
            return {"Cluster": {"Id": "j-BOOT", "Name": "scholarchain-dev-pipeline", "LogUri": "s3n://bucket-123456789012/logs/",
                                "Status": {"State": "TERMINATED", "Timeline": {"CreationDateTime": "2000-01-01T00:00:00+00:00"}}}}
        if op == "list-instance-fleets":
            return {"InstanceFleets": []}
        if op in ("list-instances", "list-steps"):
            return {"Instances": [], "Steps": []}
        if op == "get-managed-scaling-policy":
            return {}
        if op == "list-metrics":
            return {"Metrics": []}
        if op == "get-metric-data":
            return {"MetricDataResults": []}
        if op == "list-objects-v2":
            return {"Contents": []}
        raise AssertionError(op)

    X.aws = fake_aws
    mod.STATE.update(signal=None, hard=False)
    sys.argv = ["emr_capacity.py", "--manifest", "experiments/manifests/b-emr-spark-scaleout-dev.json", "--cluster-id", "j-BOOT"]
    err = None
    rc = None
    with contextlib.redirect_stdout(io.StringIO()):
        try:
            rc = mod.main()
        except Exception as e:  # an abort is exactly what this test must not see
            err = f"{type(e).__name__}: {e}"
    del os.environ["SCHOLARCHAIN_EXPERIMENT_OUTPUT"]
    del os.environ["SCHOLARCHAIN_REDACT_LITERALS"]
    runs = list((tmp / "bootfail-raw" / "b-emr-spark-scaleout-dev").iterdir()) if (tmp / "bootfail-raw" / "b-emr-spark-scaleout-dev").is_dir() else []
    raw = runs[0] if runs else tmp / "bootfail-missing"
    gaps = [json.loads(l) for l in (raw / "gaps.jsonl").read_text().splitlines()] if (raw / "gaps.jsonl").is_file() else []
    boot = json.loads((raw / "bootstrap-actions.json").read_text()) if (raw / "bootstrap-actions.json").is_file() else {}
    samples = (raw / "samples.jsonl").read_text().splitlines() if (raw / "samples.jsonl").is_file() else []
    out = json.loads((raw / "outcome.json").read_text()) if (raw / "outcome.json").is_file() else {}
    written = all((raw / f).is_file() for f in ("final-cluster.json", "final-steps.json", "outcome.json", "SHA256SUMS", "run-meta.json"))
    return [
        (err is None and rc == 0, f"WO-2: the collector does not abort when the bootstrap-actions read fails (rc={rc}, exception={err})"),
        (any(g.get("kind") == "call_failed" and g.get("call") == "describe-cluster (bootstrap actions)" for g in gaps),
         "WO-2: the failed bootstrap-actions read is recorded as a call_failed gap"),
        ("error" in boot and "deployed_image_tag" not in boot, "WO-2: bootstrap-actions.json records the error and no invented values"),
        (len(samples) >= 1 and out.get("stop_reason") == "cluster TERMINATED" and written,
         "WO-2: after the failure the collector samples, stops on termination, and writes final snapshots, outcome and SHA256SUMS"),
        ("123456789012" not in json.dumps(gaps) + json.dumps(boot), "WO-2: the recorded error is redacted (no account ID)"),
        (("emr", "list-bootstrap-actions") not in calls, "WO-2: list-bootstrap-actions is never called"),
    ]


def test_emr_requires_literal(tmp: Path) -> list:
    """A/B (parameters.require_redact_literal): no literal -> exit 3, no file, no AWS call."""
    import contextlib
    import io
    import os

    mod = load(REPO / "experiments" / "collectors" / "emr_capacity.py", "emrcap_req")
    man = json.loads((REPO / "experiments" / "manifests" / "a-emr-spark-min-capacity-dev.json").read_text())
    X.load_manifest = lambda rel: man
    X.RAW_ROOT = tmp / "req-raw"
    os.environ["SCHOLARCHAIN_EXPERIMENT_OUTPUT"] = str(tmp / "req-output")
    os.environ.pop("SCHOLARCHAIN_REDACT_LITERALS", None)
    calls = []
    X.aws = lambda *a, **k: calls.append(a) or {}
    mod.STATE.update(signal=None, hard=False)
    sys.argv = ["emr_capacity.py", "--manifest", "experiments/manifests/a-emr-spark-min-capacity-dev.json", "--discover"]
    out = io.StringIO()
    with contextlib.redirect_stdout(out):
        rc = mod.main()
    del os.environ["SCHOLARCHAIN_EXPERIMENT_OUTPUT"]
    return [
        (man["parameters"].get("require_redact_literal") is True, "A sets require_redact_literal (pinned at approval)"),
        (rc == 3 and "no redaction literal set" in out.getvalue(), "collector refuses with exit 3 when no redaction literal is set"),
        (not calls and not (tmp / "req-raw").exists() and not (tmp / "req-output").exists(),
         "the refusal happens before any AWS call and before any file or directory is created"),
    ]


def hashlib_sha(p: Path) -> str:
    import hashlib

    return hashlib.sha256(p.read_bytes()).hexdigest()


def git_in(d: Path, *a: str):
    import os
    import subprocess

    return subprocess.run(["git", "-C", str(d), *a], capture_output=True, text=True,
                          env={**os.environ, "GIT_AUTHOR_NAME": "t", "GIT_AUTHOR_EMAIL": "t@example.invalid",
                               "GIT_COMMITTER_NAME": "t", "GIT_COMMITTER_EMAIL": "t@example.invalid"})


def pub_dest(tmp: Path) -> Path:
    """A temporary git work tree standing in for the repository, with an ignore rule for the
    .log suffix like the real .gitignore; publish destinations go under its experiments/results/raw."""
    repo = tmp / "pubrepo"
    if not repo.exists():
        repo.mkdir()
        git_in(repo, "init", "-q")
        (repo / ".gitignore").write_text("*" + ".log\n")
    return repo / "experiments" / "results" / "raw"


def run_publish(argv, capture=None) -> int:
    import contextlib
    import io

    import publish_raw as P

    err = io.StringIO()
    with contextlib.redirect_stdout(io.StringIO()), contextlib.redirect_stderr(err):
        rc = P.main(argv)
    if capture is not None:
        capture.append(err.getvalue())
    return rc


def test_render_steps(tmp: Path) -> list:
    mod = load(REPO / "experiments" / "emr-spark" / "render_steps.py", "render")
    import contextlib
    import io

    def run(argv):
        buf = io.StringIO()
        sys.argv = ["render_steps.py"] + argv
        code = 0
        with contextlib.redirect_stdout(buf), contextlib.redirect_stderr(io.StringIO()):
            try:
                code = mod.main()
            except SystemExit as e:
                code = e.code
            except Exception:  # F10: a traceback is exit 1 for the CLI, never the documented 3
                code = 1
        return code, buf.getvalue()

    base = ["--manifest", "experiments/manifests/a-emr-spark-min-capacity-dev.json", "--bucket", "synthetic-bucket", "--run-name", "20000101T000000Z-abcdef"]
    ph_repo = tmp / "repo-placeholder"
    (ph_repo / "experiments" / "manifests").mkdir(parents=True)
    mph = json.loads((REPO / "experiments" / "manifests" / "a-emr-spark-min-capacity-dev.json").read_text())
    mph["parameters"]["inputs_prefix"] = "<INPUTS_PREFIX>/phase6"
    (ph_repo / "experiments" / "manifests" / "a-emr-spark-min-capacity-dev.json").write_text(json.dumps(mph))
    mod.REPO = ph_repo
    c0, _ = run(["prepare"] + base)
    mod.REPO = REPO  # the real, committed manifests from here on
    c1, out1 = run(["prepare"] + base)
    c2, out2 = run(["round", "--round", "r1"] + base)
    root = "s3a://synthetic-bucket/pipeline/dev/a-emr-spark-min-capacity-dev/20000101T000000Z-abcdef/a01"

    def run_manifest(name, digit, rdir, at=root, extra=None, **over):
        """A synthetic upstream run-manifest.json in the REAL writer shape. Round 1
        (Round1GraphBuild): outputUri and tablesUri. Rounds 2, 2-flagged, 3 (Round2/Round3
        GraphAnalytics): NO outputUri; checkpoint.dir = <output-uri>/checkpoints. Every round:
        counts is a FLAT object, tables under keys "table.<name>" = {rows, parquetFiles,
        contentHashSum, uri = <output-uri>/tables/<name>}, beside scalar and object counts
        without a uri. `over` replaces top-level keys (None deletes)."""
        d = f"{at}/{rdir}"
        j = {"stage": rdir, "status": "COMPLETE", "runId": "run:" + digit * 32, "configHash": "sha256:" + "0" * 64}
        if rdir == "round-1":
            j.update(outputUri=d, tablesUri=f"{d}/tables")
        else:
            j["checkpoint"] = {"dir": f"{d}/checkpoints", "reliableEvery": 5, "localEveryIteration": True}
        j["counts"] = {"researcher.mentions": 7, "gaps.venue.rowsBySource": {"openalex": 3},
                       "table.researcher": {"rows": 3, "parquetFiles": 1, "contentHashSum": "11", "uri": f"{d}/tables/researcher"},
                       "table.coauthor_edge": {"rows": 2, "parquetFiles": 1, "contentHashSum": "22", "uri": f"{d}/tables/coauthor_edge"}}
        j.update(extra or {})
        for k, v in over.items():
            if v is None:
                j.pop(k, None)
            else:
                j[k] = v
        p_ = tmp / name
        p_.write_bytes(json.dumps(j, indent=2).encode())
        return p_

    up = run_manifest("r1.json", "1", "round-1")
    c3, out3 = run(["round", "--round", "r2", "--upstream", f"r1={up}"] + base)
    bad = run_manifest("r1-other.json", "1", "round-1", at=root.replace("/a01", "/a02"))
    c4, _ = run(["round", "--round", "r2", "--upstream", f"r1={bad}"] + base)
    c5, _ = run(["round", "--round", "r3", "--upstream", f"r1={up}"] + base)
    bbase = list(base)
    bbase[1] = "experiments/manifests/b-emr-spark-scaleout-dev.json"
    c6, out6 = run(["round", "--round", "r1", "--yarn-memory-mb", "24576", "--yarn-vcores", "8"] + bbase)
    c6_missing, _ = run(["round", "--round", "r1"] + bbase)
    # BX2: a yarn node -list -showDetails log with the PRIMARY's and both CORE nodes' values.
    core_hosts = "ip-10-0-1-2.us-east-2.compute.internal ip-10-0-1-3.us-east-2.compute.internal"
    node_log = ("Total Nodes:3\n         Node-Id\t     Node-State\tNode-Http-Address\tNumber-of-Running-Containers\n"
                "ip-10-0-0-5.us-east-2.compute.internal:8041\t        RUNNING\tip-10-0-0-5.us-east-2.compute.internal:8042\t0\n"
                "Detailed Node Information :\n\tConfigured Resources : <memory:12288, vCores:4>\n\tNode-Labels :\n"
                "ip-10-0-1-2.us-east-2.compute.internal:8041\t        RUNNING\tip-10-0-1-2.us-east-2.compute.internal:8042\t0\n"
                "Detailed Node Information :\n\tConfigured Resources : <memory:24576, vCores:8>\n\tNode-Labels :\n"
                "ip-10-0-1-3.us-east-2.compute.internal:8041\t        RUNNING\tip-10-0-1-3.us-east-2.compute.internal:8042\t0\n"
                "Detailed Node Information :\n\tConfigured Resources : <memory:24576, vCores:8>\n\tNode-Labels :\n")
    yarn_site = ("    <name>yarn.nodemanager.resource.memory-mb</name>\n    <value>11111</value>\n--\n"
                 "    <name>yarn.nodemanager.resource.cpu-vcores</name>\n    <value>2</value>\n")
    log_ok = tmp / "inspect-yarn.txt"
    log_ok.write_text(node_log + yarn_site)
    c7, out7 = run(["round", "--round", "r1", "--prepare-log", str(log_ok), "--core-hosts", core_hosts] + bbase)
    c7_nohosts, _ = run(["round", "--round", "r1", "--prepare-log", str(log_ok)] + bbase)
    c7_onehost, _ = run(["round", "--round", "r1", "--prepare-log", str(log_ok), "--core-hosts", "ip-10-0-1-2.us-east-2.compute.internal"] + bbase)
    log_bad = tmp / "inspect-yarn-bad.txt"
    head, tail = node_log.rsplit("<memory:24576, vCores:8>", 1)  # change only the second core node
    log_bad.write_text(head + "<memory:28672, vCores:8>" + tail)
    c8, _ = run(["round", "--round", "r1", "--prepare-log", str(log_bad), "--core-hosts", core_hosts] + bbase)
    # BX3: the out-of-range flag needs sizing-notes.txt in the raw run (data root).
    rd = tmp / "dataroot" / "raw" / "b-emr-spark-scaleout-dev" / "20000101T000000Z-abcdef"
    rd.mkdir(parents=True)
    rd_empty = tmp / "dataroot2" / "raw" / "b-emr-spark-scaleout-dev" / "20000101T000000Z-abcdef"
    rd_empty.mkdir(parents=True)
    c9, _ = run(["round", "--round", "r1", "--yarn-memory-mb", "32768", "--yarn-vcores", "8"] + bbase)
    c9_nofile, _ = run(["round", "--round", "r1", "--yarn-memory-mb", "16384", "--yarn-vcores", "8", "--raw-run-dir", str(rd_empty), "--sizing-out-of-range-recorded"] + bbase)
    c9_nodir, _ = run(["round", "--round", "r1", "--yarn-memory-mb", "16384", "--yarn-vcores", "8", "--sizing-out-of-range-recorded"] + bbase)
    (rd / "sizing-notes.txt").write_text("measured 16384 MiB / 8 vcores on both core nodes; request 3; reason: outside the expected range (synthetic test)\n")
    rec = ["--raw-run-dir", str(rd), "--sizing-out-of-range-recorded"]
    c10, out10 = run(["round", "--round", "r1", "--yarn-memory-mb", "32768", "--yarn-vcores", "8"] + rec + bbase)
    c11, out11 = run(["round", "--round", "r1", "--yarn-memory-mb", "16384", "--yarn-vcores", "8"] + rec + bbase)
    c12, out12 = run(["round", "--round", "r1", "--yarn-memory-mb", "24576", "--yarn-vcores", "4"] + rec + bbase)
    log_drc = tmp / "inspect-yarn-drc.txt"
    log_drc.write_text(log_ok.read_text() + "    <name>yarn.scheduler.capacity.resource-calculator</name>\n    <value>org.apache.hadoop.yarn.util.resource.DominantResourceCalculator</value>\n")
    c15, out15 = run(["round", "--round", "r1", "--prepare-log", str(log_drc), "--core-hosts", core_hosts] + bbase)
    c16, _ = run(["round", "--round", "r1", "--yarn-memory-mb", "30000", "--yarn-vcores", "4"] + bbase)
    # Nits: missing --upstream file and malformed --upstream value.
    c17, _ = run(["round", "--round", "r2", "--upstream", f"r1={tmp / 'does-not-exist.json'}"] + base)
    c18, _ = run(["round", "--round", "r2", "--upstream", str(up)] + base)
    # Round 2-flagged: program arguments exactly as PHASE6-EMR-RUNBOOK.md section 4.3 (EMR column).
    up2 = run_manifest("r2.json", "2", "round-2", extra={"originalRound2": None, "round1": {"uri": f"{root}/round-1", "runId": "run:" + "1" * 32}})
    c13, out13 = run(["round", "--round", "r2f", "--upstream", f"r1={up}", "--upstream", f"r2={up2}"] + base)

    def prog(out, code):
        a_ = json.loads(out)[0]["Args"] if code == 0 else []
        return a_[a_.index("--class"):] if a_ else []

    prog13 = prog(out13, c13)
    sha1, sha2 = hashlib_sha(up), hashlib_sha(up2)
    jar = "/home/hadoop/scholarchain-spark-0.1.0-0df545cf.jar"
    common = ["--git-commit", "4c5123cd9f75473965b6dea0556c691080a91650", "--git-dirty", "true", "--include-probabilistic-merges", "both",
              "--shuffle-partitions", "64"]
    r1_args = ["--round1-uri", f"{root}/round-1", "--round1-run-id", "run:" + "1" * 32, "--round1-manifest-sha256", sha1]
    want3 = (["--class", "scholarchain.spark.phase6.Round2GraphAnalytics", jar] + r1_args
             + ["--output-uri", f"{root}/round-2", "--maximum-team-work-cap", "100", "--checkpoint-every", "5", "--max-iterations", "200"] + common)
    want13 = (["--class", "scholarchain.spark.phase6.Round2GraphAnalytics", jar] + r1_args
              + ["--output-uri", f"{root}/round-2-flagged", "--maximum-team-work-cap", "100", "--checkpoint-every", "5", "--max-iterations", "200"]
              + common
              + ["--previous-round2-uri", f"{root}/round-2", "--previous-round2-run-id", "run:" + "2" * 32, "--previous-round2-manifest-sha256", sha2])
    # Rounds 3 and 4 (runbook 4.4 and 4.5): upstream round-2-flagged and round-3 in the real shape.
    up2f = run_manifest("r2f.json", "3", "round-2-flagged",
                        extra={"originalRound2": {"uri": f"{root}/round-2", "runId": "run:" + "2" * 32, "manifestSha256": sha2},
                               "round1": {"uri": f"{root}/round-1", "runId": "run:" + "1" * 32}})
    up3 = run_manifest("r3.json", "4", "round-3", extra={"round1": {"uri": f"{root}/round-1"}, "round2Flagged": {"uri": f"{root}/round-2-flagged"}})
    sha2f, sha3 = hashlib_sha(up2f), hashlib_sha(up3)
    r2f_args = ["--round2-uri", f"{root}/round-2-flagged", "--round2-run-id", "run:" + "3" * 32, "--round2-manifest-sha256", sha2f]
    c19, out19 = run(["round", "--round", "r3", "--upstream", f"r1={up}", "--upstream", f"r2f={up2f}"] + base)
    want19 = ["--class", "scholarchain.spark.phase6.Round3GraphAnalytics", jar] + r1_args + r2f_args + ["--output-uri", f"{root}/round-3"] + common
    c20, out20 = run(["round", "--round", "r4", "--upstream", f"r1={up}", "--upstream", f"r2f={up2f}", "--upstream", f"r3={up3}",
                      "--round4-export-bucket", "synthetic-export-bucket"] + base)
    want20 = (["--class", "scholarchain.spark.phase6.Round4Exports", jar] + r1_args + r2f_args
              + ["--round3-uri", f"{root}/round-3", "--round3-run-id", "run:" + "4" * 32, "--round3-manifest-sha256", sha3,
                 "--output-uri", f"{root}/round-4", "--export-bucket", "synthetic-export-bucket"] + common)
    # WO-2 refusals: upstream round 2 whose output location or tables are not this attempt's round-2.
    r2_a02 = run_manifest("r2-a02.json", "2", "round-2", at=root.replace("/a01", "/a02"))
    c21, _ = run(["round", "--round", "r2f", "--upstream", f"r1={up}", "--upstream", f"r2={r2_a02}"] + base)
    r2_noloc = run_manifest("r2-noloc.json", "2", "round-2", checkpoint=None)
    c22, _ = run(["round", "--round", "r2f", "--upstream", f"r1={up}", "--upstream", f"r2={r2_noloc}"] + base)
    good_counts = json.loads(up2.read_text())["counts"]
    stray = dict(good_counts, **{"table.coauthor_edge": dict(good_counts["table.coauthor_edge"], uri=f"{root}/round-1/tables/coauthor_edge")})
    r2_stray = run_manifest("r2-stray-table.json", "2", "round-2", counts=stray)
    c23, _ = run(["round", "--round", "r2f", "--upstream", f"r1={up}", "--upstream", f"r2={r2_stray}"] + base)
    r2_nosuffix = run_manifest("r2-nosuffix.json", "2", "round-2", checkpoint={"dir": f"{root}/round-2", "reliableEvery": 5})
    c24, _ = run(["round", "--round", "r2f", "--upstream", f"r1={up}", "--upstream", f"r2={r2_nosuffix}"] + base)
    r2_cpstr = run_manifest("r2-checkpoint-string.json", "2", "round-2", checkpoint=f"{root}/round-2/checkpoints")
    c25, _ = run(["round", "--round", "r2f", "--upstream", f"r1={up}", "--upstream", f"r2={r2_cpstr}"] + base)
    r2_notables = run_manifest("r2-no-tables.json", "2", "round-2", counts={"researcher.mentions": 7})
    c26, _ = run(["round", "--round", "r2f", "--upstream", f"r1={up}", "--upstream", f"r2={r2_notables}"] + base)
    r1_stray = run_manifest("r1-stray-table.json", "1", "round-1",
                            counts=dict(json.loads(up.read_text())["counts"], **{"table.researcher": {"rows": 3, "uri": f"{root.replace('/a01', '/a02')}/round-1/tables/researcher"}}))
    c27, _ = run(["round", "--round", "r2", "--upstream", f"r1={r1_stray}"] + base)
    # F9/F10/F11: upstream() refusals and the trailing-slash acceptance.
    c28, _ = run(["round", "--round", "r2f", "--upstream", f"r1={up}", "--upstream", f"r2={up2f}"] + base)  # round-2-flagged given as r2
    c29, _ = run(["round", "--round", "r3", "--upstream", f"r1={up}", "--upstream", f"r2f={up2}"] + base)  # round-2 given as r2f
    r1_a010 = run_manifest("r1-a010.json", "1", "round-1", at=root.replace("/a01", "/a010"))
    c30, _ = run(["round", "--round", "r2", "--upstream", f"r1={r1_a010}"] + base)
    r1_other_run = run_manifest("r1-other-run.json", "1", "round-1", at=root.replace("20000101T000000Z-abcdef", "20000101T000000Z-123456"))
    c31, _ = run(["round", "--round", "r2", "--upstream", f"r1={r1_other_run}"] + base)
    r1_failed = run_manifest("r1-failed.json", "1", "round-1", status="FAILED")
    c32, _ = run(["round", "--round", "r2", "--upstream", f"r1={r1_failed}"] + base)
    (tmp / "r1-array.json").write_text(json.dumps([json.loads(up.read_text())]))
    c33, _ = run(["round", "--round", "r2", "--upstream", f"r1={tmp / 'r1-array.json'}"] + base)
    (tmp / "r1-string.json").write_text(json.dumps("COMPLETE"))
    c34, _ = run(["round", "--round", "r2", "--upstream", f"r1={tmp / 'r1-string.json'}"] + base)
    r1_intid = run_manifest("r1-int-runid.json", "1", "round-1", runId=12345)
    c35, _ = run(["round", "--round", "r2", "--upstream", f"r1={r1_intid}"] + base)
    r1_slash = run_manifest("r1-slash.json", "1", "round-1", outputUri=f"{root}/round-1/")
    c36, out36 = run(["round", "--round", "r2", "--upstream", f"r1={r1_slash}"] + base)
    r2_slash = run_manifest("r2-slash.json", "2", "round-2", checkpoint={"dir": f"{root}/round-2/checkpoints/", "reliableEvery": 5})
    c36b, _ = run(["round", "--round", "r2f", "--upstream", f"r1={up}", "--upstream", f"r2={r2_slash}"] + base)
    r1_with_cp = run_manifest("r1-with-checkpoint.json", "1", "round-1", checkpoint={"dir": f"{root}/round-1/checkpoints"})
    c37, _ = run(["round", "--round", "r2", "--upstream", f"r1={r1_with_cp}"] + base)
    r2_with_out = run_manifest("r2-with-outputuri.json", "2", "round-2", outputUri=f"{root}/round-2")
    c38, _ = run(["round", "--round", "r2f", "--upstream", f"r1={up}", "--upstream", f"r2={r2_with_out}"] + base)
    # A manifest whose round list leaves out round-2-flagged is refused.
    bad_repo = tmp / "repo-badrounds"
    (bad_repo / "experiments" / "manifests").mkdir(parents=True)
    mb = json.loads((REPO / "experiments" / "manifests" / "a-emr-spark-min-capacity-dev.json").read_text())
    mb["parameters"]["rounds_in_order"] = [x for x in mb["parameters"]["rounds_in_order"] if x["round"] != "round-2-flagged"]
    (bad_repo / "experiments" / "manifests" / "a-emr-spark-min-capacity-dev.json").write_text(json.dumps(mb))
    mod.REPO = bad_repo
    c14, _ = run(["prepare"] + base)
    mod.REPO = REPO

    def ne(out, code):
        if code != 0:
            return None
        args = json.loads(out)[0]["Args"]
        return args[args.index("--num-executors") + 1]

    prep = json.loads(out1) if c1 == 0 else []
    a1 = prep[1]["Args"] if len(prep) > 1 else []
    a2 = json.loads(out2)[0]["Args"] if c2 == 0 else []
    a3 = json.loads(out3)[0]["Args"] if c3 == 0 else []
    import hashlib

    return [
        (c3 == 0 and prog(out3, c3) == want3, "round-2 renders exactly the runbook 4.2 arguments (round-1 upstream in the real shape)"),
        (c13 == 0 and prog13 == want13, "round-2-flagged renders exactly the runbook 4.3 arguments (round-2 upstream without outputUri, checkpoint.dir and counts tables)"),
        (c19 == 0 and prog(out19, c19) == want19, "round-3 renders exactly the runbook 4.4 arguments (round-2-flagged upstream in the real shape)"),
        (c20 == 0 and prog(out20, c20) == want20, "round-4 renders the runbook 4.5 arguments (round-3 upstream in the real shape)"),
        (c21 == 3, "WO-2: an upstream round-2 whose checkpoint.dir and tables are under attempt a02 is refused"),
        (c22 == 3, "WO-2: an upstream manifest with neither outputUri nor checkpoint.dir is refused"),
        (c23 == 3, "WO-2: an upstream round-2 with one table URI outside round-2/tables/ is refused"),
        (c24 == 3, "WO-2: an upstream checkpoint.dir without the /checkpoints suffix is refused"),
        (c25 == 3, "WO-2: a non-object checkpoint is refused"),
        (c26 == 3, "WO-2: an upstream manifest with no counts table URI is refused"),
        (c27 == 3, "WO-2: a round-1 manifest with a table URI from another attempt is refused (round 1 also carries counts tables)"),
        (c28 == 3, "F9: a round-2-flagged manifest given as --upstream r2= is refused (exit 3)"),
        (c29 == 3, "F9: a round-2 manifest given as --upstream r2f= is refused (exit 3)"),
        (c30 == 3, "F9: an upstream under an a010-style attempt prefix (a01 is a prefix of it) is refused (exit 3)"),
        (c31 == 3, "F9: an upstream under another run's prefix is refused (exit 3)"),
        (c32 == 3, "F9: an upstream with status FAILED (not COMPLETE) is refused (exit 3)"),
        (c33 == 3, f"F9/F10: an upstream whose top-level JSON value is an array is refused with exit 3, not a traceback (got {c33})"),
        (c34 == 3, f"F9/F10: an upstream whose top-level JSON value is a string is refused with exit 3, not a traceback (got {c34})"),
        (c35 == 3, f"F10: an upstream whose runId is not a string is refused with exit 3, not a traceback (got {c35})"),
        (c36 == 0 and prog(out36, c36)[prog(out36, c36).index("--round1-uri") + 1] == f"{root}/round-1",
         "F9: a round-1 outputUri with a trailing slash is accepted, and the URI passed to Spark is built from the prefix"),
        (c36b == 0, "F9: a round-2 checkpoint.dir with a trailing slash is accepted"),
        (c37 == 3, "F11: a round-1 manifest that carries a checkpoint (even at round-1/checkpoints) is refused"),
        (c38 == 3, "F11: a round-2 manifest that carries an outputUri (even at round-2) is refused"),
        (c14 == 3, "a round list without round-2-flagged is refused"),
        (ne(out6, c6) == "6", "B: 24576 MiB / 8 vcores -> 2 per node -> 4 + 2 = 6 executors"),
        (c6_missing == 3, "B refuses without measured values"),
        (ne(out7, c7) == "6", "BX2: only the core nodes' Configured Resources are used (primary 12288/4 and yarn-site 11111/2 ignored) -> 6"),
        (c7_nohosts == 3, "BX2: --prepare-log without --core-hosts is refused"),
        (c7_onehost == 3, "BX2: a core-node count different from the manifest's 2 is refused"),
        (c8 == 3, "BX2: core nodes with disagreeing Configured Resources are refused"),
        (c9 == 3, "B refuses out-of-range memory unless it is recorded"),
        (c9_nofile == 3, "BX3: --sizing-out-of-range-recorded is refused while sizing-notes.txt is missing"),
        (c9_nodir == 3, "BX3: --sizing-out-of-range-recorded without --raw-run-dir is refused"),
        (c17 == 3, "nit: a missing --upstream file exits 3 with a message"),
        (c18 == 3, "nit: an --upstream value without = is refused"),
        (len(prep) == 5 and prep[0]["Name"].endswith("check-lifetime-timer") and "scholarchain-max-lifetime" in prep[0]["Args"][2],
         "BX7: prepare starts with the lifetime-timer check"),
        (ne(out10, c10) == "6", "B: 32768 MiB / 8 vcores recorded -> vcores bound 2 per node -> 6 (memory-only placement flagged)"),
        (c15 == 0 and ne(out15, c15) == "6", "B: 24576 MiB with DominantResourceCalculator in the log needs no recording"),
        (c16 == 3, "B: 28672 MiB in range but unknown calculator with memory-only placement 2 = vcore bound 2 passes; 30000 MiB / 4 vcores (memory 2, vcores 1) is refused unless recorded"),
        (ne(out11, c11) == "3", "B: 16384 MiB recorded out of range -> 1 per node -> 2 + 1 = 3"),
        (ne(out12, c12) == "3", "B: vcores bound the count (4 vcores -> 1 per node -> 3)"),
        (c0 == 3, "renderer refuses while the manifest holds placeholders"),
        (c1 == 0 and [s_["Name"].rsplit("-a01-", 1)[1] for s_ in prep] == ["check-lifetime-timer", "fetch-jar", "check-jar", "inspect-defaults", "inspect-yarn"],
         "prepare renders 5 steps in order"),
        (c1 == 0 and "s3://synthetic-bucket/jars/4c5123cd9f75473965b6dea0556c691080a91650/scholarchain-spark-0.1.0.jar" in a1, "jar fetched from the README jars/<git-sha>/ prefix"),
        (c2 == 0 and "s3a://synthetic-bucket/inputs/phase6/j09/run=7604eeb3714c447fa4d9246095cd5804" in a2, "round-1 reads the README inputs/<input-id>/ prefix"),
        (c2 == 0 and a2[a2.index("--num-executors") + 1] == "4" and f"{root}/round-1" in a2 and "--master" not in a2[a2.index("--class"):], "r1 uses A's 4 executors, the run's output root, no program --master"),
        (c3 == 0 and a3[a3.index("--round1-manifest-sha256") + 1] == hashlib.sha256(up.read_bytes()).hexdigest(), "r2 carries the upstream sha256 of the raw bytes"),
        (c4 == 3, "upstream from another attempt is refused"),
        (c5 == 3, "missing upstream is refused"),
    ]


def test_hadoop_local(tmp: Path) -> list:
    mod = load(REPO / "experiments" / "hadoop-local" / "run.py", "hlocal")
    fake_repo = tmp / "hrepo"
    fake_repo.mkdir()
    fake = fake_repo / "fake_sbt.py"  # run with cwd = the fake repository, named relatively (like `sbt`)
    import hashlib as _hl

    # H5 (H3): a real-shaped run ID and configHash over inputs that hold the home path, and
    # checksums-run*.txt listing the plain sha256 of a sidecar that holds the home path.
    h_cfg = _hl.sha256(b"scholarchain.input.file:///Users/fakeuser/scholarchain/datasets/samples/x.xml=abc 3").hexdigest()
    h_run = _hl.sha256(("J01|" + h_cfg + "|file:///Users/fakeuser/scholarchain/datasets/samples/x.xml").encode()).hexdigest()[:32]
    fake.write_text(
        "import hashlib, json, pathlib, sys\n"
        "base = pathlib.Path.cwd() / 'modules/hadoop/target/bounded-run/raw-dblp-prefix-spread'\n"
        f"RUN = {h_run!r}\n"
        f"CFG = {h_cfg!r}\n"
        "for rn in ('run1', 'run2'):\n"
        "    d = base / rn / 'J01' / ('run=' + RUN)\n"
        "    (d / 'rejected' / 'v1').mkdir(parents=True)\n"
        "    (d / 'rejected' / 'v1' / 'part-r-00000').write_text('a\\nb\\n')\n"
        "    (d / 'part-r-00000').write_text('same data in both runs\\n')\n"
        "    (d / '_provenance.json').write_text(json.dumps({'stage': 'J01', 'datasetId': 'dblp', 'inputRecordCount': 3, 'outputRecordCount': 1, 'rejectedRecordCount': 2,\n"
        "        'runId': 'run:' + RUN, 'configHash': 'sha256:' + CFG,\n"
        "        'inputUris': ['file:///Users/fakeuser/scholarchain/datasets/samples/x.xml'],\n"
        "        'rejectedRecordUris': ['file://' + str(d / 'rejected' / 'v1')]}))\n"
        "    (base / f'counters-{rn}.tsv').write_text('J01\\tdblp\\tscholarchain\\tINPUT\\t3\\n')\n"
        "    root = base / rn\n"
        "    # J1: as PipelineDriver.scala:325/:376, the chain report is named by sha256 of the run IDs joined by newlines.\n"
        "    chain = hashlib.sha256('\\n'.join(['run:' + RUN]).encode()).hexdigest()\n"
        "    (root / f'_pipeline-run-{chain}.json').write_text(json.dumps({'jobs': [{'stage': 'J01', 'runId': 'run:' + RUN,\n"
        "        'inputUris': ['file:///Users/fakeuser/scholarchain/datasets/samples/x.xml']}]}))\n"
        "    print(f'[scholarchain] chain report: {root}/_pipeline-run-{chain}.json')\n"
        "    lines = sorted(f'{hashlib.sha256(p.read_bytes()).hexdigest()}  {p.relative_to(root).as_posix()}' for p in root.rglob('*') if p.is_file())\n"
        "    (base / f'checksums-{rn}.txt').write_text('\\n'.join(lines) + '\\n')\n"
        "print('[info] loading /Users/fakeuser/.sbt from 172.16.5.4 on ip-10-2-3-4.ec2.internal')\n"
        "print('[bounded-run] files run1=1 run2=1 differing=0')\n"
        "print('[bounded-run] counters identical=true')\n"
    )
    import os

    os.environ["SCHOLARCHAIN_EXPERIMENT_OUTPUT"] = str(tmp / "h-output")
    X.FINALIZERS.clear()
    man = json.loads((REPO / "experiments" / "manifests" / "h-hadoop-local-export.json").read_text())
    man["parameters"]["sbt_command"] = [sys.executable, "fake_sbt.py", "hadoop/Test/runMain scholarchain.hadoop.pipeline.LocalBoundedRun raw-dblp-prefix-spread"]
    man["parameters"]["min_free_gib"] = 0
    X.load_manifest = lambda rel: man
    X.sha256_file = lambda p: "synthetic"
    X.RAW_ROOT = tmp / "raw"
    real_repo = X.REPO
    X.REPO = fake_repo
    target = fake_repo / "modules/hadoop/target/bounded-run/raw-dblp-prefix-spread"
    target.mkdir(parents=True)
    sys.argv = ["run.py", "--manifest", "x"]
    rc_refused = mod.main()
    still_there = target.exists()
    target.rmdir()  # synthetic temp directory only
    rc = mod.main()
    X.REPO = real_repo
    runs = list((tmp / "raw" / "h-hadoop-local-export").iterdir())
    refused = [r for r in runs if json.loads((r / "outcome.json").read_text())["outcome"] == "precondition_failed"]
    ran = [r for r in runs if r not in refused]
    out = json.loads((ran[0] / "outcome.json").read_text())
    rej = json.loads((ran[0] / "rejected-lines.json").read_text())
    import derive_hadoop_local as H  # noqa: E402

    s = H.derive(ran[0], tmp / "derived-h")
    runs = ran
    del os.environ["SCHOLARCHAIN_EXPERIMENT_OUTPUT"]
    X.FINALIZERS.clear()
    rawtext = "".join(p.read_text(errors="replace") for p in ran[0].rglob("*") if p.is_file())
    orig_log = (tmp / "originals" / "h-hadoop-local-export" / ran[0].name / "sbt.txt").read_text()
    import redact as RD

    key = RD.load_key(RD.key_path_for())
    tok = RD.hmac_hex(key, "run:" + h_run)[:32]
    side_p = ran[0] / "sidecars" / "run1" / "J01" / f"run=hmac-{tok}" / "_provenance.json"
    side = side_p.read_text() if side_p.exists() else "{}"
    names = [p.name for p in ran[0].rglob("*")]
    # Plain sha256 values the fake LocalBoundedRun listed (of the ORIGINAL sidecars, with the home path).
    orig_sums = {line.split("  ", 1)[0] for rn_ in ("run1", "run2")
                 for line in (tmp / "originals" / "h-hadoop-local-export" / ran[0].name / f"checksums-{rn_}.txt").read_text().splitlines() if line}
    pub_err: List[str] = []
    pub_rc = run_publish(["--run-dir", str(ran[0]), "--dest-root", str(pub_dest(tmp))], pub_err)
    if pub_rc != 0:
        print("H publish refused:\n" + pub_err[0][:2000])
    pub_h = pub_dest(tmp) / "h-hadoop-local-export" / ran[0].name
    pub_text = "".join(p.read_text(errors="replace") + p.relative_to(pub_h).as_posix() for p in pub_h.rglob("*") if p.is_file()) if pub_h.exists() else ""
    c1 = (pub_h / "checksums-run1.txt").read_text() if pub_h.exists() else ""
    sh = H.derive(pub_h, tmp / "derived-h-pub") if pub_h.exists() else {}
    cmp_ = sh.get("checksums_run1_vs_run2") or {}
    # Derived-folder hex check (G1 round 3): the derivation of the published H run passes; an
    # unknown digest added to a copy of it is refused.
    import shutil as _sh

    err_d: List[str] = []
    rc_d = run_publish(["--check-derived", str(tmp / "derived-h-pub"), "--raw-root", str(pub_dest(tmp))], err_d) if pub_h.exists() else -1
    if rc_d != 0 and err_d:
        print("derived check refused:\n" + err_d[0][:1500])
    if (tmp / "derived-h-pub").exists():
        _sh.copytree(tmp / "derived-h-pub", tmp / "derived-h-bad")
        (tmp / "derived-h-bad" / "extra.json").write_text(json.dumps({"x": "7" * 64}) + "\n")
    err_db: List[str] = []
    rc_db = run_publish(["--check-derived", str(tmp / "derived-h-bad"), "--raw-root", str(pub_dest(tmp))], err_db)
    h_chain = _hl.sha256(("run:" + h_run).encode()).hexdigest()
    tok_chain = RD.hmac_hex(key, "pipeline-run:" + h_chain)[:32]
    c2 = (pub_h / "checksums-run2.txt").read_text() if pub_h.exists() else ""
    sbt_pub = (pub_h / "sbt.txt").read_text() if pub_h.exists() else ""
    return [
        (pub_rc == 0 and h_chain not in pub_text and h_chain.upper() not in pub_text
         and f"_pipeline-run-hmac-{tok_chain}.json" in c1 and f"_pipeline-run-hmac-{tok_chain}.json" in c2 and f"_pipeline-run-hmac-{tok_chain}.json" in sbt_pub,
         "J1: the Hadoop chain-report name (sha256 of the run IDs) is rewritten to _pipeline-run-hmac-<32 hex> in both checksum listings and the sbt log; no plain chain hash survives publish; the names still join"),
        (rc_d == 0, "derived check: --check-derived passes the derivation of the published H run (raw-file sha256 values, commits, rewritten IDs)"),
        (rc_db == 3 and ("7" * 64) not in err_db[0] and "extra.json" in err_db[0], "derived check: an unknown digest in a derived file is refused (never printed)"),
        (pub_rc == 0 and not [v for v in orig_sums | {h_run, h_cfg} if v in pub_text or v.upper() in pub_text] and len(orig_sums) >= 4,
         "H3/H1 (H5 test): the published H run holds no plain checksums-run*.txt value (sidecars with the home path), run ID or configHash, in contents or file names"),
        (all(line.startswith("hmac-sha256:") for line in c1.splitlines() if line) and f"run=hmac-{tok}/" in c1,
         "H3: every checksums-run1.txt value is hmac-sha256:<hex> and its paths carry run=hmac-<32 hex>"),
        (cmp_.get("value_form") == "keyed (hmac-sha256)" and cmp_.get("files_run1") == cmp_.get("files_run2") == 4
         and cmp_.get("differing") == [f"J01/run=hmac-{tok}/_provenance.json"],
         "H3: run1-versus-run2 checksum comparison still works on the published, rewritten values (data equal; only the path-bearing sidecar differs)"),
        (sh.get("jobs") == 1 and not sh.get("jobs_differing_between_runs") and json.loads(side).get("runId") == f"run:hmac-{tok}",
         "H1: H sidecar runId and its directory name rewrite to the same token; jobs still match run1 to run2"),
        ("sbt.txt" in names and not any(n.endswith(".log") for n in names), "F3 (H): the sbt output is sbt.txt; no .log name in the raw run"),
        ("sbt.txt" in names and not any(n.endswith(".log") for n in names), "F3 (H): the sbt output is sbt.txt; no .log name in the raw run"),
        (not any(s_ in rawtext for s_ in ("fakeuser", "172.16.5.4", "ip-10-2-3-4", str(fake_repo))),
         "BX1 (H): no user path, IP, host name or repository path survives in the raw run (sbt.txt and sidecars)"),
        ("fakeuser" in orig_log and "<user>" in (ran[0] / "sbt.txt").read_text(), "BX1 (H): the original sbt.txt stays in the data root; the raw copy is redacted"),
        ("<repo>" in side and json.loads(side)["inputRecordCount"] == 3, "BX1 (H): sidecar paths redacted, counts intact"),
        ((ran[0] / "redaction-manifest.json").exists() and (ran[0] / "SHA256SUMS").exists(), "H run records redaction-manifest.json and SHA256SUMS"),
        (rc_refused == 3 and still_there, "Hadoop wrapper refuses while the mode directory exists and deletes nothing"),
        (rc == 0 and out["outcome"] == "passed", f"Hadoop wrapper passes on the fake run (rc {rc})"),
        (side_p.exists(), "sidecars copied (under the rewritten run=hmac- directory name)"),
        (sum(r["lines"] for r in rej) == 4, "rejected lines counted (2 per run)"),
        (s["jobs"] == 1 and not s["jobs_differing_between_runs"], "derivation: one job, equal across runs"),
    ]


def test_interrupt(tmp: Path) -> list:
    """SIGTERM mid-run on the H wrapper: interrupted outcome recorded, sbt child stopped."""
    import os
    import signal

    mod = load(REPO / "experiments" / "hadoop-local" / "run.py", "hlocal_int")
    fake_repo = tmp / "irepo"
    fake_repo.mkdir()
    marker = tmp / "child-alive"
    fake = fake_repo / "slow_sbt.py"
    fake.write_text(f"import pathlib, time\npathlib.Path({str(marker)!r}).write_text('started')\nprint('[bounded-run] starting', flush=True)\ntime.sleep(60)\n")
    man = json.loads((REPO / "experiments" / "manifests" / "h-hadoop-local-export.json").read_text())
    man["parameters"]["sbt_command"] = [sys.executable, "slow_sbt.py", "hadoop/Test/runMain scholarchain.hadoop.pipeline.LocalBoundedRun raw-dblp-prefix-spread"]
    man["parameters"]["min_free_gib"] = 0
    man["id"] = "selftest-interrupt"
    X.load_manifest = lambda rel: man
    X.sha256_file = lambda p: "synthetic"
    X.RAW_ROOT = tmp / "raw"
    real_repo = X.REPO
    X.REPO = fake_repo
    X.CURRENT_RUNS.clear()
    X.CHILD_PROCESSES.clear()
    X.FINALIZERS.clear()
    os.environ["SCHOLARCHAIN_EXPERIMENT_OUTPUT"] = str(tmp / "int-output")
    old_int, old_term = signal.getsignal(signal.SIGINT), signal.getsignal(signal.SIGTERM)
    X.install_signal_handlers()

    def fire():
        deadline = time.monotonic() + 20
        while not marker.exists() and time.monotonic() < deadline:
            time.sleep(0.05)
        os.kill(os.getpid(), signal.SIGTERM)

    threading.Thread(target=fire, daemon=True).start()
    sys.argv = ["run.py", "--manifest", "x"]
    t0 = time.monotonic()
    try:
        rc = mod.main()
    except KeyboardInterrupt as e:
        rc = X.record_interrupt(str(e))
    took = time.monotonic() - t0
    signal.signal(signal.SIGINT, old_int)
    signal.signal(signal.SIGTERM, old_term)
    X.REPO = real_repo
    raw = list((tmp / "raw" / "selftest-interrupt").iterdir())[0]
    out = json.loads((raw / "outcome.json").read_text())
    child_stopped = all(p.poll() is not None for p in X.CHILD_PROCESSES)
    # An existing outcome is never overwritten.
    keep = X.RawRun("selftest-interrupt-keep")
    keep.write_json("outcome.json", {"outcome": "completed"})
    X.record_interrupt("SIGINT")
    kept = json.loads((keep.dir / "outcome.json").read_text())["outcome"] == "completed"
    X.CURRENT_RUNS.clear()
    X.CHILD_PROCESSES.clear()
    X.FINALIZERS.clear()
    del os.environ["SCHOLARCHAIN_EXPERIMENT_OUTPUT"]
    return [
        ((raw / "SHA256SUMS").exists() and (raw / "redaction-manifest.json").exists(), "interrupted run: redacted partial log published, SHA256SUMS written"),
        (rc == 4 and out["outcome"] == "interrupted" and out["signal"] == "SIGTERM", f"SIGTERM mid-run: exit 4, outcome interrupted ({out.get('outcome')}, rc {rc})"),
        (child_stopped and took < 30, f"the sbt child is stopped, the wrapper returns promptly ({took:.1f}s)"),
        ((raw / "sbt.txt").exists() and "[bounded-run] starting" in (raw / "sbt.txt").read_text(), "partial sbt.txt is kept"),
        (kept, "an existing outcome.json is not overwritten"),
    ]


def test_redact_rules(tmp: Path) -> list:
    import gzip as _gz

    import redact as RD

    rules = RD.build_rules(["123456789012"], repo=tmp / "fake-repo", user="fakeuser")
    text = ("bucket scholarchain-dev-emr-999999999999/x role arn:aws:iam::123456789012:role/r host ip-10-1-2-3.us-east-2.compute.internal "
            "ip 10.1.2.3 home /Users/fakeuser/a and /home/hadoop/j.jar user fakeuser repo " + str((tmp / "fake-repo").resolve()) + "/m "
            "bytes 176650000000 class org.apache.spark.internal.Logging version 2.13.17 run run:123456789012abcdef0123456789abcdef")
    counts: Dict[str, int] = {}
    out = RD.redact_text(text, rules, counts)
    again = RD.redact_text(text, rules)
    src = tmp / "in.gz"
    with _gz.open(src, "wt") as f:
        f.write(text + "\n")
    kfix = b"2" * 64  # synthetic key
    e1 = RD.redact_file(src, tmp / "out1.gz", rules, kfix)
    e2 = RD.redact_file(src, tmp / "out2.gz", rules, kfix)
    nokey_refused = False
    try:
        RD.redact_file(src, tmp / "out3.gz", rules, None)
    except RD.KeyProblem:
        nokey_refused = not (tmp / "out3.gz").exists()
    # G5: dict keys are redacted too, and keys that collide after redaction are kept apart.
    g5 = RD.scrub_obj({"ip-10-1-1-1.ec2.internal": {"10.2.2.2": 1}, "ip-10-3-3-3.ec2.internal": 2, "plain": "x 10.4.4.4"}, RD.build_rules([]))
    g5_text = json.dumps(g5)
    # G1: hashes of originals that other programs wrote, in their JSON, key=value and argument forms.
    hx = "ab" * 32
    rk = RD.build_rules([], key=kfix)
    ref_forms = ['"manifestSha256": "' + hx + '"', '"round1ManifestSha256":"sha256:' + hx + '"', "--round1-manifest-sha256 " + hx,
                 '"--previous-round2-manifest-sha256", "' + hx + '"', "--round1-manifest-sha256=" + hx]
    ref_ok = all(hx not in RD.redact_text(s_, rk) and "hmac-sha256:" + RD.hmac_hex(kfix, hx) in RD.redact_text(s_, rk) for s_ in ref_forms)
    own_kept = RD.redact_text('"manifest_sha256": "' + hx + '"', rk) == '"manifest_sha256": "' + hx + '"'
    import hashlib
    import os

    lit = "synthetic-export-bucket-7q"
    k1, k2 = b"0" * 64, b"1" * 64  # synthetic keys
    lit_rules = RD.build_rules([], literals=[lit], key=k1)
    lit_out = RD.redact_text(f"--export-bucket {lit} and s3a://{lit}/scholarchain/phase-06/export", lit_rules)
    described = json.dumps(RD.describe_rules(lit_rules))
    # F6: numbers that only look like account IDs survive; bucket and path forms do not.
    keep6 = ["0.123456789012", "10.1234/123456789012", "10.1234/123456789012/abc", "p 0.123456789012-x"]
    gone6 = ["scholarchain-dev-emr-123456789012", "s3://123456789012-logs/x", "logs/123456789012/", "bucket.123456789012", "::123456789012:role"]
    r6 = RD.build_rules([])
    keep6_ok = all(RD.redact_text(s_, r6) == s_ for s_ in keep6)
    gone6_ok = all("123456789012" not in RD.redact_text(s_, r6) for s_ in gone6)
    # F2: the key file is created with mode 600, looser permissions are refused, a missing key is refused.
    kdir = tmp / "keytest"
    kfile = kdir / RD.KEY_NAME
    RD.load_key(kfile, create=True)
    mode_ok = (os.stat(kfile).st_mode & 0o777) == 0o600
    os.chmod(kfile, 0o644)
    loose_refused = False
    try:
        RD.load_key(kfile)
    except RD.KeyProblem:
        loose_refused = True
    missing_refused = False
    try:
        RD.load_key(kdir / "absent.key")
    except RD.KeyProblem:
        missing_refused = True
    inrepo_refused = False
    try:
        RD.load_key(REPO / "experiments" / "never-created.key", create=True)
    except RD.KeyProblem:
        inrepo_refused = True
    short_refused = False
    try:
        RD.build_rules([], literals=["abc12"])
    except RD.LiteralError:
        short_refused = True
    empty_refused = False
    try:
        RD.check_literals(["   "])
    except RD.LiteralError:
        empty_refused = True
    return [
        (lit not in lit_out and lit_out.count("<literal-redacted>") == 2, "literal: every occurrence replaced by a fixed token"),
        (lit not in described and hashlib.sha256(lit.encode()).hexdigest() not in described and RD.hmac_hex(k1, lit) in described
         and RD.literal_hashes(lit_rules) == [RD.hmac_hex(k1, lit)] and RD.hmac_hex(k2, lit) != RD.hmac_hex(k1, lit),
         "F2: a literal is recorded only as HMAC-SHA256 under the key (no plain sha256; another key gives another value)"),
        (keep6_ok, "F6: 0.123456789012, 10.1234/123456789012 (with or without a path after it) survive account-in-name"),
        (gone6_ok, "F6: bucket names, s3 bucket-first names, path segments and ARN-like forms with the account are still redacted"),
        (mode_ok and loose_refused and missing_refused, "F2: key created with mode 600; a key with mode 644 is refused; a missing key is refused"),
        (inrepo_refused and not (REPO / "experiments" / "never-created.key").exists(), "F2: a key path inside the repository is refused and nothing is created"),
        (short_refused and empty_refused, "literal: values under 6 characters and empty values are refused"),
        (not any(s_ in out for s_ in ("::123456789012:", "emr-999999999999", "ip-10-1-2-3", "10.1.2.3", "fakeuser", str((tmp / "fake-repo").resolve())))
         and out.count("123456789012") == 1,  # only inside the hex run ID, which is kept on purpose
         "redaction: account (literal and in a bucket name), ARN, private host, IP, home user, user name and repo path removed"),
        ("176650000000" in out and "org.apache.spark.internal.Logging" in out and "2.13.17" in out and "run:123456789012abcdef0123456789abcdef" in out,
         "redaction: 12-digit metrics, Java class names, versions and hex run IDs kept"),
        (out == again and e1["redacted_sha256"] == e2["redacted_sha256"], "redaction is deterministic (same text, same gzip bytes)"),
        ("original_sha256" not in e1 and e1["hmac_sha256_original"] == RD.hmac_file(kfix, src) and e1["hmac_sha256_original"] != hashlib_sha(src) and nokey_refused,
         "G1: redact_file records hmac_sha256_original (not the plain sha256) and refuses without a key, writing nothing"),
        (not any(x in g5_text for x in ("ip-10-1-1-1", "10.2.2.2", "ip-10-3-3-3", "10.4.4.4")) and len(g5) == 3
         and "<private-host-redacted>#2" in g5 and g5["plain"] == "x <ip-redacted>",
         "G5: scrub_obj redacts dict keys as well as values; colliding keys are kept apart (#2)"),
        (ref_ok and own_kept, "G1: manifestSha256 / --*-manifest-sha256 values (5 spellings) become their HMAC; the public manifest_sha256 of the committed experiment manifest is kept"),
        (all("123456789012" not in json.dumps(r) for r in RD.describe_rules(rules)), "recorded rules never contain the literal values"),
    ]


def test_publish(tmp: Path) -> list:
    import os

    def make_run(root: Path, exp: str, name: str, extra: str = "", files=None) -> Path:
        run = root / "raw" / exp / name
        run.mkdir(parents=True)
        (run / "samples.jsonl").write_text('{"x": 1}\n' + extra)
        (run / "sub").mkdir()
        (run / "sub" / "a.txt").write_text("clean\n")
        for rel, text in (files or {}).items():
            (run / rel).write_text(text)
        sums = "".join(f"{hashlib_sha(p)}  {p.relative_to(run).as_posix()}\n" for p in sorted(run.rglob("*")) if p.is_file())
        (run / "SHA256SUMS").write_text(sums)
        return run

    run_pub = run_publish
    dest = pub_dest(tmp)
    good = make_run(tmp / "out-good", "selftest-pub", "20000101T000000Z-aaaaaa")
    (good / "sizing-notes.txt").write_text("late note, nothing sensitive\n")
    rc1 = run_pub(["--output", str(tmp / "out-good"), "--dest-root", str(dest)])
    copied = dest / "selftest-pub" / "20000101T000000Z-aaaaaa"
    rc2 = run_pub(["--output", str(tmp / "out-good"), "--dest-root", str(dest)])
    leaky = make_run(tmp / "out-leak", "selftest-pub", "20000101T000000Z-bbbbbb", extra="host ip-10-1-2-3.ec2.internal /Users/fakeuser/x\n")
    rc3 = run_pub(["--output", str(tmp / "out-leak"), "--dest-root", str(dest)])
    tampered = make_run(tmp / "out-tamper", "selftest-pub", "20000101T000000Z-cccccc")
    (tampered / "sub" / "a.txt").write_text("changed\n")
    rc4 = run_pub(["--output", str(tmp / "out-tamper"), "--dest-root", str(dest)])
    # A run that recorded an extra literal: refused without it, published with it.
    import redact as RD

    lit = "synthetic-export-bucket-7q"
    key = RD.load_key(RD.key_path_for())
    litrun = make_run(tmp / "out-lit", "selftest-pub", "20000101T000000Z-eeeeee")
    (litrun / "redaction-manifest.json").write_text(json.dumps({"literals_hmac_sha256": [RD.hmac_hex(key, lit)]}))  # a late file
    # F2: with the key missing, a run that records literals is refused with exit 3.
    saved_key = os.environ[RD.KEY_ENV]
    os.environ[RD.KEY_ENV] = str(tmp / "keytest" / "absent.key")
    errk: List[str] = []
    rck = run_pub(["--output", str(tmp / "out-lit"), "--dest-root", str(dest), "--redact-literal", lit], errk)
    rck_copied = (dest / "selftest-pub" / "20000101T000000Z-eeeeee").exists()
    os.environ[RD.KEY_ENV] = saved_key
    rc5 = run_pub(["--output", str(tmp / "out-lit"), "--dest-root", str(dest)])
    rc5_copied = (dest / "selftest-pub" / "20000101T000000Z-eeeeee").exists()
    rc6 = run_pub(["--output", str(tmp / "out-lit"), "--dest-root", str(dest), "--redact-literal", lit])
    rc6_short = run_pub(["--output", str(tmp / "out-lit"), "--dest-root", str(dest), "--redact-literal", "abc"])
    # A literal that survived in a file is reported like any other leak.
    litleak = make_run(tmp / "out-litleak", "selftest-pub", "20000101T000000Z-ffffff", extra=f"bucket {lit}\n")
    err7: List[str] = []
    rc7 = run_pub(["--output", str(tmp / "out-litleak"), "--dest-root", str(dest), "--redact-literal", lit], err7)
    # Item 3: an IP-like string refuses the whole publish, naming file, line and rule, never the value; nothing is copied.
    iprun = make_run(tmp / "out-ip", "selftest-pub", "20000101T000000Z-111111", extra="answer mentions 10.20.30.40 here\n")
    clean2 = make_run(tmp / "out-ip", "selftest-pub", "20000101T000000Z-222222")
    err8: List[str] = []
    rc8 = run_pub(["--output", str(tmp / "out-ip"), "--dest-root", str(dest)], err8)
    # An A/B run (require_redact_literal) whose redaction manifest records zero literals is refused.
    zero = make_run(tmp / "out-zero", "selftest-pub", "20000101T000000Z-444444")
    (zero / "run-meta.json").write_text(json.dumps({"parameters": {"require_redact_literal": True}}))
    (zero / "redaction-manifest.json").write_text(json.dumps({"literals_hmac_sha256": []}))
    err10: List[str] = []
    rc10 = run_pub(["--output", str(tmp / "out-zero"), "--dest-root", str(dest), "--redact-literal", lit], err10)
    # A file that cannot be scanned refuses (never skipped).
    badgz = make_run(tmp / "out-badgz", "selftest-pub", "20000101T000000Z-333333")
    (badgz / "broken.gz").write_bytes(b"\x1f\x8bnot really gzip")
    err9: List[str] = []
    rc9 = run_pub(["--output", str(tmp / "out-badgz"), "--dest-root", str(dest)], err9)
    # F3: a destination git ignores (the .log suffix) refuses; nothing is copied.
    ign = make_run(tmp / "out-ign", "selftest-pub", "20000101T000000Z-555555", files={"console" + ".log": "plain text\n"})
    err11: List[str] = []
    rc11 = run_pub(["--output", str(tmp / "out-ign"), "--dest-root", str(dest)], err11)
    # F3: outside any git work tree the check cannot run: fail closed.
    rc11b = run_pub(["--run-dir", str(make_run(tmp / "out-nogit", "selftest-pub", "20000101T000000Z-565656")), "--dest-root", str(tmp / "not-a-repo")])
    # F5: SHA256SUMS naming a path with .., an absolute path, or a malformed line refuses (exit 3).
    dotdot = make_run(tmp / "out-dotdot", "selftest-pub", "20000101T000000Z-666666")
    with open(dotdot / "SHA256SUMS", "a") as f:
        f.write(f"{'0' * 64}  ../../escape.txt\n")
    err12: List[str] = []
    rc12 = run_pub(["--output", str(tmp / "out-dotdot"), "--dest-root", str(dest)], err12)
    absol = make_run(tmp / "out-abs", "selftest-pub", "20000101T000000Z-676767")
    with open(absol / "SHA256SUMS", "a") as f:
        f.write(f"{'0' * 64}  /etc/hosts\n")
    rc12b = run_pub(["--output", str(tmp / "out-abs"), "--dest-root", str(dest)])
    malformed = make_run(tmp / "out-malformed", "selftest-pub", "20000101T000000Z-777777")
    with open(malformed / "SHA256SUMS", "a") as f:
        f.write("not-a-hash sub/a.txt\n")
    err13: List[str] = []
    rc13 = run_pub(["--output", str(tmp / "out-malformed"), "--dest-root", str(dest)], err13)
    # F5: the scan covers file names (and so SHA256SUMS, which lists them).
    leakname = make_run(tmp / "out-leakname", "selftest-pub", "20000101T000000Z-888888", files={"host-ip-10-7-7-7.ec2.internal.txt": "clean\n"})
    err14: List[str] = []
    rc14 = run_pub(["--output", str(tmp / "out-leakname"), "--dest-root", str(dest)], err14)
    # F5: the copy goes through a temporary sibling that is renamed; none is left behind.
    leftovers = [p.name for p in (dest / "selftest-pub").iterdir() if p.name.startswith(".publish-tmp-")]
    # F4: supervised re-redaction. A leaky note refuses; reredact.py writes a NEW run (-rr1) with a
    # re-redaction note; publish takes it only with --accept-reredacted; the source is untouched.
    import reredact as RR

    src = make_run(tmp / "out-rr", "selftest-pub", "20000101T000000Z-999999")
    (src / "sizing-notes.txt").write_text("measured on ip-10-8-8-8.ec2.internal (typed by mistake)\n")  # a late note with a host name
    # The source's own record lists the plain sha256 of its (leaky) copy, as redaction-manifest.json does.
    (src / "redaction-manifest.json").write_text(json.dumps({"files": [{"path": "sizing-notes.txt", "redacted_sha256": hashlib_sha(src / "sizing-notes.txt"),
                                                                        "upper_ref": hashlib_sha(src / "sizing-notes.txt").upper()}],  # H4
                                                             "literals_hmac_sha256": []}, indent=2) + "\n")
    src_sums_before = hashlib_sha(src / "SHA256SUMS")
    src_note_before = hashlib_sha(src / "sizing-notes.txt")
    rc15 = run_pub(["--output", str(tmp / "out-rr"), "--dest-root", str(dest)])
    import contextlib
    import io

    with contextlib.redirect_stdout(io.StringIO()), contextlib.redirect_stderr(io.StringIO()):
        rc16 = RR.main(["--run-dir", str(src), "--reason", "host name typed into sizing notes"])
    rr = src.parent / (src.name + "-rr1")
    note = json.loads((rr / "REREDACTION.json").read_text()) if (rr / "REREDACTION.json").exists() else {}
    rc17 = run_pub(["--output", str(tmp / "out-rr"), "--dest-root", str(dest)])
    err18: List[str] = []
    rc18 = run_pub(["--output", str(tmp / "out-rr"), "--dest-root", str(dest), "--accept-reredacted"], err18)
    # G1 (rr): no published file of the rr run holds the plain sha256 of the source's SHA256SUMS or
    # of any source file whose bytes differ from its new copy (identical bytes are no oracle).
    pub_rr = dest / "selftest-pub" / rr.name
    src_hashes = {src_sums_before}
    for sp in src.rglob("*"):
        if sp.is_file() and sp.name not in ("SHA256SUMS",):
            cp = rr / sp.relative_to(src)
            if not cp.is_file() or cp.read_bytes() != sp.read_bytes():
                src_hashes.add(hashlib_sha(sp))
    rr_text = "".join(p.read_text(errors="replace") for p in pub_rr.rglob("*") if p.is_file()) if pub_rr.exists() else ""
    upper_gone = hashlib_sha(src / "sizing-notes.txt").upper() not in rr_text and pub_rr.exists()
    # Publish-time hex check (G1 round 2): an unknown hex field (either case) is refused with its
    # label; --accept-hex with that label publishes it and records the acceptance; allowlisted and
    # HMAC fields pass.
    import hashlib
    import re as _re
    import secrets as _sec

    def accept_strings(err: str) -> List[str]:
        return _re.findall(r"--accept-hex '(\{[^']*\})'", err)

    v1, v2, v3 = "ab" * 20 + "cd" * 6, "ef" * 26, _sec.token_hex(20)
    hx_unknown = make_run(tmp / "out-hex1", "selftest-hex", "20000101T000000Z-cccc01",
                          files={"notes.jsonl": json.dumps({"mystery": v1}) + "\n" + json.dumps({"mystery": v2}) + "\n",
                                 f"x-{v3}.txt": "named by a digest\n"})
    hx_upper = make_run(tmp / "out-hex2", "selftest-hex", "20000101T000000Z-cccc02", files={"other.json": json.dumps({"m": "AB" * 20}) + "\n"})
    err24: List[str] = []
    rc24 = run_pub(["--run-dir", str(hx_unknown), "--dest-root", str(dest)], err24)
    rc24u = run_pub(["--run-dir", str(hx_upper), "--dest-root", str(dest)])
    acc_all = accept_strings(err24[0])
    acc_objs = [json.loads(s_) for s_ in acc_all]
    acc_line1 = next((s_ for s_, o in zip(acc_all, acc_objs) if o["pos"] == "line:1:$.mystery"), "")
    # J2: accepting only the first value leaves the second (same file, same key) refused.
    only_first = ["--accept-hex", acc_line1]
    rc25a = run_pub(["--run-dir", str(hx_unknown), "--dest-root", str(dest)] + only_first)
    # J2: a stated count that differs from the matches is refused.
    wrong_count = [json.dumps({**o, "count": o["count"] + 1}, sort_keys=True) for o in acc_objs]
    err25b: List[str] = []
    rc25b = run_pub(["--run-dir", str(hx_unknown), "--dest-root", str(dest)] + sum((["--accept-hex", s_] for s_ in wrong_count), []), err25b)
    # J2: an acceptance for another run is refused (and does not cover this one).
    other_run = [json.dumps({**o, "run": "selftest-hex/20000101T000000Z-cccc99"}, sort_keys=True) for o in acc_objs]
    rc25c = run_pub(["--run-dir", str(hx_unknown), "--dest-root", str(dest)] + sum((["--accept-hex", s_] for s_ in other_run), []))
    # J2: a missing count is refused at parse time.
    no_count = [json.dumps({k: v for k, v in acc_objs[0].items() if k != "count"})] if acc_objs else ["{}"]
    rc25d = run_pub(["--run-dir", str(hx_unknown), "--dest-root", str(dest), "--accept-hex", no_count[0]])
    # J2: the exact acceptances publish it; the record holds HMACs and positions, no raw value.
    rc25 = run_pub(["--run-dir", str(hx_unknown), "--dest-root", str(dest)] + sum((["--accept-hex", s_] for s_ in acc_all), []))
    acc = dest / "selftest-hex" / "20000101T000000Z-cccc01" / "PUBLISH-HEX-ACCEPTED.txt"
    acc_text = acc.read_text() if acc.exists() else ""
    # J3: an allowlisted key in a file that does not produce it is refused; manifest_sha256 must be
    # the sha256 of the committed manifest the run names.
    hx_wrongfile = make_run(tmp / "out-hex5", "selftest-hex", "20000101T000000Z-cccc05", files={"ids.json": json.dumps({"redacted_sha256": "1" * 64}) + "\n"})
    rc28 = run_pub(["--run-dir", str(hx_wrongfile), "--dest-root", str(dest)])
    mrel = "experiments/manifests/h-hadoop-local-export.json"
    good_meta = json.dumps({"manifest": mrel, "manifest_sha256": hashlib_sha(REPO / mrel), "parameters": {"questions": ["what is synthetic?"]}}) + "\n"
    bad_meta = json.dumps({"manifest": mrel, "manifest_sha256": "2" * 64}) + "\n"
    hx_meta_ok = make_run(tmp / "out-hex6", "selftest-hex", "20000101T000000Z-cccc06",
                          files={"run-meta.json": good_meta,
                                 "requests.jsonl": json.dumps({"questionSha256": "sha256:" + hashlib.sha256(b"what is synthetic?").hexdigest()}) + "\n"})
    hx_meta_bad = make_run(tmp / "out-hex7", "selftest-hex", "20000101T000000Z-cccc07", files={"run-meta.json": bad_meta})
    hx_q_bad = make_run(tmp / "out-hex8", "selftest-hex", "20000101T000000Z-cccc08",
                        files={"run-meta.json": good_meta, "requests.jsonl": json.dumps({"questionSha256": "3" * 64}) + "\n"})
    err29: List[str] = []
    rc29 = run_pub(["--run-dir", str(hx_meta_ok), "--dest-root", str(dest)], err29)
    rc30 = run_pub(["--run-dir", str(hx_meta_bad), "--dest-root", str(dest)])
    rc30q = run_pub(["--run-dir", str(hx_q_bad), "--dest-root", str(dest)])
    # J4: a SHA256SUMS below the run root gets no exemption.
    hx_sub = make_run(tmp / "out-hex9", "selftest-hex", "20000101T000000Z-cccc09", files={"sub/SHA256SUMS": f"{'4' * 64}  x\n"})
    err31: List[str] = []
    rc31 = run_pub(["--run-dir", str(hx_sub), "--dest-root", str(dest)], err31)
    # J5: a plain digest injected into a file publish_raw writes itself (SHA256SUMS.late) after the
    # first check is caught by the check of the complete temporary copy; the copy is removed.
    import publish_raw as P

    hx_late = make_run(tmp / "out-hex10", "selftest-hex", "20000101T000000Z-cccc10")
    (hx_late / "sizing-notes.txt").write_text("late note\n")
    real_hp = P.hex_problems

    def injecting(root, *a_, **k_):
        if root.name.startswith(".publish-tmp-"):
            with open(root / "SHA256SUMS.late", "a") as f:
                f.write(f"{'5' * 64}  note-{'6' * 40}.txt\n")
        return real_hp(root, *a_, **k_)

    P.hex_problems = injecting
    err32: List[str] = []
    try:
        rc32 = run_pub(["--run-dir", str(hx_late), "--dest-root", str(dest)], err32)
    finally:
        P.hex_problems = real_hp
    j5_left = [p.name for p in (dest / "selftest-hex").iterdir() if p.name.startswith(".publish-tmp-")]
    j5_published = (dest / "selftest-hex" / "20000101T000000Z-cccc10").exists()
    ok_fields = {"redaction-manifest.json": json.dumps({"files": [{"path": "sub/a.txt", "redacted_sha256": "1" * 64, "hmac_sha256_original": _sec.token_hex(32)}],
                                                        "rules": [{"rule": "user-literal", "hmac_sha256": _sec.token_hex(32)}], "literals_hmac_sha256": []}) + "\n",
                 "ecs.jsonl": json.dumps({"tasks": [_sec.token_hex(16)], "message": f"(service s) has started 1 tasks: (task {_sec.token_hex(16)})."}) + "\n",
                 "ids.json": json.dumps({"node": "res:" + _sec.token_hex(16), "job": "job_" + _sec.token_hex(16), "commit": UNDER_TEST,
                                         "cfg": "hmac-sha256:" + _sec.token_hex(32), "run": "run:hmac-" + _sec.token_hex(16),
                                         "jar": "0df545cfeda9c7c5f8d16428a831380fea1d4527fb9868994294940350eadcbb"}) + "\n"}
    hx_ok = make_run(tmp / "out-hex3", "selftest-hex", "20000101T000000Z-cccc03", files=ok_fields)
    err26: List[str] = []
    rc26 = run_pub(["--run-dir", str(hx_ok), "--dest-root", str(dest)], err26)
    # An unkeyed run ID or configHash left in a file is caught by the leak scan as well.
    hx_run = make_run(tmp / "out-hex4", "selftest-hex", "20000101T000000Z-cccc04",
                      files={"m.json": json.dumps({"runId": "run:" + _sec.token_hex(16), "configHash": "sha256:" + _sec.token_hex(32)}) + "\n"})
    err27: List[str] = []
    rc27 = run_pub(["--run-dir", str(hx_run), "--dest-root", str(dest)], err27)
    rr_rec = (pub_rr / "redaction-manifest.json").read_text() if (pub_rr / "redaction-manifest.json").exists() else ""
    # G1: a run whose record still carries a plain original hash is refused.
    plainrec = make_run(tmp / "out-plainrec", "selftest-pub", "20000101T000000Z-aaaa01",
                        files={"redaction-manifest.json": json.dumps({"files": [{"path": "sub/a.txt", "original_sha256": "0" * 64}]}) + "\n"})
    err19: List[str] = []
    rc19 = run_pub(["--run-dir", str(plainrec), "--dest-root", str(dest)], err19)
    # G4: a source file changed after its SHA256SUMS: reredact refuses and writes nothing.
    tsrc = make_run(tmp / "out-tamper-rr", "selftest-pub", "20000101T000000Z-aaaa02")
    (tsrc / "sub" / "a.txt").write_text("changed after SHA256SUMS\n")
    gone = make_run(tmp / "out-missing-rr", "selftest-pub", "20000101T000000Z-aaaa03")
    (gone / "sub" / "a.txt").unlink()  # synthetic fixture in the temporary directory
    err20 = io.StringIO()
    with contextlib.redirect_stdout(io.StringIO()), contextlib.redirect_stderr(err20):
        rc20 = RR.main(["--run-dir", str(tsrc), "--reason", "synthetic"])
        rc20b = RR.main(["--run-dir", str(gone), "--reason", "synthetic"])
    # G3: a negated pattern ("!keep.log" after "*.log") un-ignores a path; it is not refused.
    with open(dest.parents[2] / ".gitignore", "a") as f:
        f.write("!keep" + ".log\n")
    neg = make_run(tmp / "out-neg", "selftest-pub", "20000101T000000Z-aaaa04", files={"keep" + ".log": "plain text\n"})
    err21: List[str] = []
    rc21 = run_pub(["--run-dir", str(neg), "--dest-root", str(dest)], err21)
    # G2: an error injected mid-copy of the SECOND run: the temporary copy is removed, the first
    # run stays published and is listed, exit 3; a KeyboardInterrupt is cleaned up and re-raised.
    import shutil as _sh

    make_run(tmp / "out-g2", "selftest-g2", "20000101T000000Z-bbbb01")
    make_run(tmp / "out-g2", "selftest-g2", "20000101T000000Z-bbbb02")
    real_copy = _sh.copyfileobj
    calls = {"n": 0}

    def failing_copy(fs, fd, *a, **k):
        calls["n"] += 1
        if calls["n"] == 5:  # run 1 copies 3 files; the 2nd file of run 2 fails
            raise OSError("synthetic disk error")
        return real_copy(fs, fd, *a, **k)

    _sh.copyfileobj = failing_copy
    err22: List[str] = []
    try:
        rc22 = run_pub(["--output", str(tmp / "out-g2"), "--dest-root", str(dest)], err22)
    finally:
        _sh.copyfileobj = real_copy
    g2dir = dest / "selftest-g2"
    g2_left = [p.name for p in g2dir.iterdir() if p.name.startswith(".publish-tmp-")] if g2dir.exists() else ["missing"]
    make_run(tmp / "out-g2k", "selftest-g2k", "20000101T000000Z-bbbb03")

    def interrupting_copy(fs, fd, *a, **k):
        raise KeyboardInterrupt()

    _sh.copyfileobj = interrupting_copy
    reraised = False
    try:
        run_pub(["--output", str(tmp / "out-g2k"), "--dest-root", str(dest)])
    except KeyboardInterrupt:
        reraised = True
    finally:
        _sh.copyfileobj = real_copy
    g2k_left = [p.name for p in (dest / "selftest-g2k").iterdir()] if (dest / "selftest-g2k").exists() else []
    # G2: a leftover temporary copy (from a killed publish) refuses the next publish.
    (dest / "selftest-g2k" / ".publish-tmp-20000101T000000Z-bbbb03-abcdef").mkdir(parents=True)
    err23: List[str] = []
    rc23 = run_pub(["--output", str(tmp / "out-g2k"), "--dest-root", str(dest)], err23)
    (dest / "selftest-g2k" / ".publish-tmp-20000101T000000Z-bbbb03-abcdef").rmdir()  # synthetic fixture only
    return [
        (rc24 == 3 and len(acc_all) == 4 and acc_line1 and not any(v in err24[0] for v in (v1, v2, v3)) and rc24u == 3
         and not (dest / "selftest-hex" / "20000101T000000Z-cccc02").exists(),
         "hex check: unknown hex (lower or upper case, in content, in a file name and in SHA256SUMS' path column) is refused; "
         "the refusal prints one exact acceptance per place (value HMAC and position), never the value"),
        (rc25a == 3, "J2: accepting the first value leaves a second value under the same file and key refused"),
        (rc25b == 3 and "states count" in err25b[0], "J2: an acceptance whose stated count differs from the matches is refused"),
        (rc25c == 3, "J2: an acceptance for a different run is refused and covers nothing here"),
        (rc25d == 3, "J2: an acceptance without a count is refused"),
        (rc25 == 0 and acc_text.count("\tcount=1") == 4 and not any(v in acc_text for v in (v1, v2, v3))
         and not [m_.group(0) for m_ in _re.finditer(r"(?<![0-9a-fA-F:])[0-9A-Fa-f]{32,}", acc_text) if not acc_text[max(0, m_.start() - 5):m_.start()].endswith(("hmac=", "256:"))],
         "J2: the exact acceptances publish it; PUBLISH-HEX-ACCEPTED.txt records run, path, position, value HMAC and count, and no raw hex (a hex file name is recorded as its HMAC)"),
        (rc28 == 3, "J3: an allowlisted key (redacted_sha256) in a file that does not produce it is refused"),
        (rc29 == 0, "J3: manifest_sha256 equal to the committed manifest's sha256 and questionSha256 of a question in the run's parameters pass"
         + ("" if rc29 == 0 else f" [{err29[0][:300]}]")),
        (rc30 == 3 and rc30q == 3, "J3: a wrong manifest_sha256 value and a questionSha256 of no question in the run are refused"),
        (rc31 == 3 and "sub/SHA256SUMS" in err31[0], "J4: a SHA256SUMS below the run root gets no exemption (its plain digest is refused)"),
        (rc32 == 3 and "complete copy" in err32[0] and not j5_left and not j5_published,
         "J5: a plain digest injected into a file publish_raw writes itself is caught by the check of the complete temporary copy; the copy is removed"),
        (rc26 == 0, "hex check: allowlisted fields pass (redacted_sha256, HMAC fields, ECS task IDs, StableIds, service IDs, a repository commit, the public jar sha256, hmac forms)"
         + ("" if rc26 == 0 else f" [{err26[0][:300]}]")),
        (rc27 == 3 and "rule run-id-ref" in err27[0] and "rule config-hash" in err27[0],
         "an unkeyed run ID or configHash is refused by the leak scan (run-id-ref, config-hash rules)"),
        (upper_gone, "H4: an UPPER-case digest of a re-redaction source file is rewritten too"),
        (pub_rr.exists() and not [h for h in src_hashes if h in rr_text] and "hmac-sha256:" in rr_rec,
         f"G1: the published rr run holds no plain sha256 of the source's SHA256SUMS or of the {len(src_hashes) - 1} changed source files (records carry HMACs)"),
        ('"source_sha256"' not in json.dumps(note) and '"source_sha256sums_sha256"' not in json.dumps(note)
         and note.get("source_sha256sums_hmac_sha256") == RD.hmac_file(key, src / "SHA256SUMS")
         and all(f_.get("source_hmac_sha256") for f_ in note.get("files", [])),
         "G1: REREDACTION.json records the source files and the source SHA256SUMS only as HMACs under the key"),
        (rc19 == 3 and "plain hash of an original" in err19[0] and "original_sha256" in err19[0]
         and not (dest / "selftest-pub" / "20000101T000000Z-aaaa01").exists(),
         "G1: publish refuses a run whose redaction record still carries a plain original_sha256"),
        (rc20 == 3 and rc20b == 3 and "missing or changed" in err20.getvalue()
         and not (tsrc.parent / (tsrc.name + "-rr1")).exists() and not (gone.parent / (gone.name + "-rr1")).exists(),
         "G4: reredact refuses (exit 3, nothing written) when a source file differs from or is missing from its SHA256SUMS"),
        (note.get("source_late_files") == ["redaction-manifest.json", "sizing-notes.txt"] and "source_verified" in note,
         "G4: REREDACTION.json lists the source's late files and records the verification"),
        (rc21 == 0 and (dest / "selftest-pub" / "20000101T000000Z-aaaa04" / ("keep" + ".log")).exists(),
         "G3: a path un-ignored by a negated (!) pattern is not counted as ignored and is published"),
        (rc22 == 3 and not g2_left and (g2dir / "20000101T000000Z-bbbb01").exists() and not (g2dir / "20000101T000000Z-bbbb02").exists()
         and "OSError" in err22[0] and "Already published in this call (kept, verified): selftest-g2/20000101T000000Z-bbbb01" in err22[0],
         "G2: an OSError mid-copy removes the temporary copy, exits 3 and lists the run already published"),
        (reraised and g2k_left == [], "G2: a KeyboardInterrupt mid-copy removes the temporary copy and is re-raised"),
        (rc23 == 3 and "leftover temporary copy" in err23[0], "G2: a leftover .publish-tmp-* directory refuses the next publish"),
        (rck == 3 and "redaction key missing" in errk[0] and not rck_copied,
         "F2: publish refuses with exit 3 and a clear message when the HMAC key is missing"),
        (rc11 == 3 and "is ignored by git" in err11[0] and ".gitignore:1:" in err11[0] and not (dest / "selftest-pub" / "20000101T000000Z-555555").exists(),
         "F3: an ignored destination name refuses, naming the path and the ignore rule source; nothing is copied"),
        (rc11b == 3, "F3: a destination outside a git work tree refuses (fail closed)"),
        (rc12 == 3 and "outside the run" in err12[0] and rc12b == 3 and not (tmp / "out-dotdot" / "raw" / "escape.txt").exists(),
         "F5: SHA256SUMS lines with .. or an absolute path refuse with exit 3"),
        (rc13 == 3 and "malformed" in err13[0], "F5: a malformed SHA256SUMS line refuses with exit 3"),
        (rc14 == 3 and "file name (name withheld)" in err14[0] and "ip-10-7-7-7" not in err14[0], "F5: a host name in a file name (and in SHA256SUMS) refuses, the name is withheld"),
        (not leftovers, "F5: publish copies into a temporary sibling and renames it; no temporary directory is left"),
        (rc15 == 3, "F4: a run whose hand-written note holds a host name is refused"),
        (rc16 == 0 and note.get("source_run") == src.name
         and "ip-10-8-8-8" not in (rr / "sizing-notes.txt").read_text() and (rr / "SHA256SUMS").exists(),
         "F4: reredact.py writes a NEW redacted run (-rr1) with REREDACTION.json and its own SHA256SUMS"),
        (hashlib_sha(src / "SHA256SUMS") == src_sums_before and hashlib_sha(src / "sizing-notes.txt") == src_note_before,
         "F4: the source run, its note and its SHA256SUMS are untouched"),
        (rc17 == 3, "F4: publish refuses a re-redacted run without --accept-reredacted"),
        (rc18 == 0 and (dest / "selftest-pub" / rr.name / "REREDACTION.json").exists() and not (dest / "selftest-pub" / src.name).exists(),
         "F4: with --accept-reredacted the re-redacted run is published (chain verified) and the superseded source is not"),
        (rc5 == 3 and not rc5_copied, "literal: publish refuses a run that recorded a literal when it is not supplied"),
        (rc6_short == 3, "literal: publish refuses a too-short literal"),
        (rc6 == 0 and (dest / "selftest-pub" / "20000101T000000Z-eeeeee").exists(), "literal: publish proceeds when the same literal is supplied"),
        (rc7 == 3 and "samples.jsonl:2: rule extra-literal" in err7[0] and lit not in err7[0], "literal: a surviving literal is reported as file:line:rule, never the value"),
        (rc8 == 3 and "samples.jsonl:2: rule ipv4" in err8[0] and "10.20.30.40" not in err8[0]
         and not (dest / "selftest-pub" / "20000101T000000Z-111111").exists() and not (dest / "selftest-pub" / "20000101T000000Z-222222").exists(),
         "item 3: an IP-like string refuses the WHOLE publish, names file, line and rule, never the value; nothing is copied (not even a clean run)"),
        (rc9 == 3 and "cannot scan broken.gz" in err9[0], "an unscannable file refuses the publish instead of being skipped"),
        (rc10 == 3 and "list zero literals" in err10[0] and not (dest / "selftest-pub" / "20000101T000000Z-444444").exists(),
         "publish refuses an A/B run (require_redact_literal) that recorded zero literals"),
        (rc1 == 0 and (copied / "sub" / "a.txt").exists() and (copied / "SHA256SUMS").exists(), "publish: copies a verified run with its SHA256SUMS"),
        ((copied / "SHA256SUMS.late").exists() and "sizing-notes.txt" in (copied / "SHA256SUMS.late").read_text(), "publish: late hand-written files hashed into SHA256SUMS.late"),
        (rc2 == 3, "publish: an existing target is never overwritten"),
        (rc3 == 3 and not (dest / "selftest-pub" / "20000101T000000Z-bbbbbb").exists(), "publish: a leak (host name, user path) refuses and copies nothing"),
        (rc4 == 3 and not (dest / "selftest-pub" / "20000101T000000Z-cccccc").exists(), "publish: a sha256 mismatch refuses"),
    ]


def test_provenance(tmp: Path) -> list:
    import subprocess

    import stats_common as SC

    g = tmp / "gitrepo"
    (g / "experiments" / "analysis").mkdir(parents=True)
    (g / "experiments" / "analysis" / "x.py").write_text("print(1)\n")

    def git(*a):
        return subprocess.run(["git", "-C", str(g), *a], capture_output=True, text=True,
                              env={**__import__("os").environ, "GIT_AUTHOR_NAME": "t", "GIT_AUTHOR_EMAIL": "t@example.invalid",
                                   "GIT_COMMITTER_NAME": "t", "GIT_COMMITTER_EMAIL": "t@example.invalid"})

    git("init", "-q")
    git("add", ".")
    git("commit", "-q", "-m", "synthetic")
    clean = SC.analysis_provenance(g)
    (g / "experiments" / "analysis" / "x.py").write_text("print(2)\n")
    dirty = SC.analysis_provenance(g)
    out = tmp / "derived-prov"
    out.mkdir()
    (out / "a.csv").write_text("x\n1\n")
    raw = tmp / "o" / "raw" / "selftest-prov" / "20000101T000000Z-dddddd"
    raw.mkdir(parents=True)
    doc = SC.finalize_derived(out, "experiments/analysis/x.py", raw)
    return [
        (clean["dirty"] is False and clean["analysis_last_commit"] == clean["head_commit"] and len(clean["head_commit"] or "") == 40,
         "provenance: committed analysis code -> its commit, dirty false"),
        (dirty["dirty"] is True and dirty["dirty_files"] == ["experiments/analysis/x.py"], "provenance: a modified analysis file -> dirty true"),
        ((out / "provenance.json").exists() and doc["outputs"][0]["path"] == "a.csv" and "analysis_code" in doc and "/" not in doc["raw_run"].split(" ")[0][:-1].replace("selftest-prov/", ""),
         "provenance.json lists each output with sha256, the analysis code, and the raw run as <id>/<run> (no absolute path)"),
        (SC.default_out(raw) == (tmp / "o").resolve() / "derived" / "selftest-prov" / "20000101T000000Z-dddddd", "derived output defaults to the data root when the raw run is there"),
    ]


def test_identity() -> list:
    import subprocess

    def full(ref):
        p = subprocess.run(["git", "-C", str(REPO), "rev-parse", ref], capture_output=True, text=True)
        return p.stdout.strip() if p.returncode == 0 else ""

    under = "77d33763eb9982d3ad972d59fb4a02738989756b"
    head = full("HEAD")
    older = full("b57d634")  # before fe65a3a, which changed modules/ (77d3376 itself changed only infra)
    same_head, _ = ORIG_SAME(under, head)
    same_old, why_old = ORIG_SAME(under, older)
    bad, _ = ORIG_SAME(under, "not-a-sha")
    return [
        (same_head, "B2: HEAD has the same modules/, project/ and build.sbt as git_commit_under_test -> accepted"),
        (not same_old and "differ" in why_old, "B2: a commit with different modules/ -> refused"),
        (not bad, "B2: a malformed image tag -> refused"),
    ]


def test_packaging(tmp: Path) -> list:
    """F8: packaging/ is one of the production paths; a packaging-only difference is refused."""
    g = tmp / "f8repo"
    (g / "modules" / "m").mkdir(parents=True)
    (g / "packaging").mkdir()
    (g / "docs").mkdir()
    (g / "modules" / "m" / "A.scala").write_text("object A\n")
    (g / "packaging" / "Dockerfile").write_text("FROM scratch\n")
    (g / "docs" / "x.md").write_text("x\n")
    git_in(g, "init", "-q")
    git_in(g, "add", ".")
    git_in(g, "commit", "-q", "-m", "c1")
    c1 = git_in(g, "rev-parse", "HEAD").stdout.strip()
    (g / "docs" / "x.md").write_text("y\n")
    git_in(g, "commit", "-q", "-am", "docs only")
    c2 = git_in(g, "rev-parse", "HEAD").stdout.strip()
    (g / "packaging" / "Dockerfile").write_text("FROM scratch\nUSER 1000\n")
    git_in(g, "commit", "-q", "-am", "packaging only")
    c3 = git_in(g, "rev-parse", "HEAD").stdout.strip()
    real = X.REPO
    X.REPO = g
    try:
        same_docs, _ = ORIG_SAME(c1, c2)
        same_pack, why = ORIG_SAME(c1, c3)
    finally:
        X.REPO = real
    return [
        ("packaging" in X.PRODUCTION_PATHS, "F8: PRODUCTION_PATHS includes packaging"),
        (same_docs, "F8: a docs-only difference keeps the image identity"),
        (not same_pack and "packaging/" in why, "F8: a packaging-only difference is refused"),
    ]


def test_key_refusal(tmp: Path) -> list:
    """F2: a collector refuses (exit 3) before creating its run when the key's mode is looser than 600."""
    import os

    import redact as RD

    loose = tmp / "loosekey" / RD.KEY_NAME
    loose.parent.mkdir()
    loose.write_text("f" * 64)
    os.chmod(loose, 0o640)
    saved = os.environ[RD.KEY_ENV]
    os.environ[RD.KEY_ENV] = str(loose)
    X.RAW_ROOT = tmp / "loose-raw"
    code = None
    try:
        X.RawRun("selftest-loose")
    except SystemExit as e:
        code = e.code
    finally:
        os.environ[RD.KEY_ENV] = saved
    return [(code == 3 and not (tmp / "loose-raw").exists(), "F2: a key file with mode 640 is refused (exit 3) and no run directory is created")]


def test_redact_cli(tmp: Path) -> list:
    import contextlib
    import io

    import redact as RD

    src = tmp / "apply-error.txt"
    src.write_text("Error: arn:aws:emr:us-east-2:123456789012:cluster/j-X ValidationException on ip-10-0-0-9.ec2.internal\n")
    outdir = tmp / "cli-raw"
    outdir.mkdir()
    with contextlib.redirect_stdout(io.StringIO()), contextlib.redirect_stderr(io.StringIO()):
        rc_ok = RD.main(["--in", str(src), "--out", str(outdir / "apply-error.txt"), "--account-id", "123456789012"])
        rc_in_repo = RD.main(["--in", str(src), "--out", str(REPO / "experiments" / "results" / "raw" / "x.txt")])
    red = (outdir / "apply-error.txt").read_text()
    return [
        (rc_ok == 0 and "123456789012" not in red and "ip-10-0-0-9" not in red and (outdir / "apply-error.txt.redaction.json").exists(),
         "redact CLI: a hand-saved apply output is published redacted, with its record"),
        (rc_in_repo == 3, "redact CLI: an --out inside the repository is refused (window stays commit-free)"),
    ]


def test_no_absolute_paths(tmp: Path) -> list:
    """Every file the commands wrote into a raw run or a derived directory (the published kinds)
    holds no absolute path: not the home directory, not the temporary data root standing in for
    <data root>. Originals (never published) and the tests' own fixtures are excluded."""
    import os

    home = str(Path.home())
    roots = {str(tmp), str(tmp.resolve())}
    bad = []
    checked = 0
    for p in tmp.rglob("*"):
        if not p.is_file():
            continue
        parts = p.relative_to(tmp).parts
        if "originals" in parts or not any(x in ("raw", "derived") or x.startswith("derived-") for x in parts):
            continue
        if any(x in ("dataroot", "dataroot2") for x in parts) or parts[0].startswith("out-") and "published" not in parts:
            continue  # hand-made fixtures of the publish and renderer tests
        checked += 1
        data = p.read_bytes()
        try:
            import gzip as _gz

            if data[:2] == b"\x1f\x8b":
                data = _gz.decompress(data)
        except Exception:
            pass
        text = data.decode("utf-8", "replace")
        if home in text or any(r in text for r in roots):
            bad.append(str(p.relative_to(tmp)))
    del os
    return [(checked > 20 and not bad, f"no published-kind file holds an absolute or home path ({checked} files checked; offenders: {bad[:5]})")]


def test_validate_manifest(tmp: Path) -> list:
    """m3 (B version 2 fix round 2): validate_manifest.py makes a placeholder under parameters or
    resource_limits an ERROR (exit 1), the runner's scope; outside that scope it is not checked.
    It keeps requiring approval.approved = false, which is why B runs it before the approval
    commit (operator_commands 0)."""
    import contextlib
    import io
    import os
    import shutil

    V = load(HERE / "validate_manifest.py", "validate_manifest_t")
    rel = "experiments/manifests/b-emr-spark-scaleout-dev.json"
    real = V.check(rel)
    repo = tmp / "repo-validate"
    (repo / "datasets").mkdir(parents=True)
    (repo / "experiments" / "manifests").mkdir(parents=True)
    (repo / "experiments" / "collectors").mkdir(parents=True)
    shutil.copy(REPO / "datasets" / "dataset-manifest.yaml", repo / "datasets" / "dataset-manifest.yaml")
    shutil.copy(REPO / "experiments" / "collectors" / "emr_capacity.py", repo / "experiments" / "collectors" / "emr_capacity.py")
    os.chmod(repo / "experiments" / "collectors" / "emr_capacity.py", 0o755)
    base = json.loads((REPO / rel).read_text(encoding="utf-8"))

    def variant(mut):
        m = json.loads(json.dumps(base))
        mut(m)
        (repo / rel).write_text(json.dumps(m))
        V.REPO = repo
        try:
            sys.argv = ["validate_manifest.py", rel]
            with contextlib.redirect_stdout(io.StringIO()) as buf:
                rc = V.main()
            return rc, buf.getvalue()
        finally:
            V.REPO = REPO

    rc_ok, _ = variant(lambda m: None)
    rc_p, out_p = variant(lambda m: m["parameters"].__setitem__("inputs_prefix", "<INPUTS_PREFIX>/phase6"))
    rc_r, out_r = variant(lambda m: m["resource_limits"].__setitem__("cost_ceiling_note", "<CEILING> pending"))
    rc_o, _ = variant(lambda m: m.__setitem__("run_window", m["run_window"] + " <OUTSIDE_SCOPE>"))
    rc_a, out_a = variant(lambda m: m["approval"].__setitem__("approved", True))
    return [
        (real == [], f"m3: the committed B manifest passes validate_manifest.py (got {real})"),
        (rc_ok == 0, "m3: an unchanged copy of B passes in the temporary repository"),
        (rc_p == 1 and "FAIL" in out_p and "<INPUTS_PREFIX>" in out_p, "m3: a placeholder under parameters is an error (exit 1), not a warning"),
        (rc_r == 1 and "<CEILING>" in out_r, "m3: a placeholder under resource_limits is an error (exit 1)"),
        (rc_o == 0, "m3: a placeholder outside parameters and resource_limits is out of the runner's scope and not refused"),
        (rc_a == 1 and "approval.approved must be false" in out_a,
         "m3: the 'approved must be false' rule is unchanged, so B runs the validator before its approval commit (operator_commands 0)"),
    ]


def main() -> int:
    import os

    import redact as RD

    with tempfile.TemporaryDirectory() as td:
        tmp = Path(td)
        # The data-root HMAC key for every synthetic run (outside the repository; created by the first run).
        os.environ[RD.KEY_ENV] = str(tmp / "keyroot" / RD.KEY_NAME)
        checks = (test_identity() + test_packaging(tmp) + test_d(tmp) + test_f(tmp) + test_d2(tmp) + test_preflight(tmp)
                  + test_emr_requires_literal(tmp) + test_emr_capacity(tmp) + test_derive_start1(tmp) + test_emr_bootstrap_failure(tmp) + test_render_steps(tmp)
                  + test_hadoop_local(tmp) + test_interrupt(tmp) + test_redact_rules(tmp) + test_publish(tmp) + test_provenance(tmp)
                  + test_key_refusal(tmp) + test_redact_cli(tmp) + test_validate_manifest(tmp))
        del os.environ[RD.KEY_ENV]
        checks += test_no_absolute_paths(tmp)  # last: scans what every test above wrote
    for ok, m in checks:
        print(("PASS " if ok else "FAIL ") + m)
    return 0 if all(ok for ok, _ in checks) else 1


if __name__ == "__main__":
    sys.exit(main())
