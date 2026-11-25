#!/usr/bin/env python3
"""Experiment D: bounded query load against the deployed API. Owner: experiment-engineer.

Run ONLY by a human, through the approved runner:
    scripts/run-experiment.sh --manifest experiments/manifests/<id>.json --mode run
The runner passes this file the manifest path (command array) and exports
SCHOLARCHAIN_EXPERIMENT_ID / _SEED / _OUTPUT. Every parameter comes from the manifest's
"parameters" and "resource_limits"; nothing is tuned while running.

What it does, in order:
  1. Preflight with free, read-only calls (sc_exp.preflight): Terraform outputs, deployed image
     equals the commit under test, cost gates, ECS service, autoscaling as deployed, /readyz, and
     a graph read of parameters.precheck_node_id (Neptune reachable and loaded). A failed
     precondition is recorded in outcome.json and the run ends with exit 3 before any paid call.
  2. Starts a read-only ECS poller (desired/running/pending task counts) into ecs.jsonl.
  3. Saves GET /metrics (service Prometheus text) before the first level.
  4. For each concurrency level (closed loop, one thread per virtual user): POST /v1/query
     {"question", "mode": "auto"}; a 202 is followed by polling GET /v1/jobs/{id}/result; every
     answered request is followed by GET /v1/jobs/{id} (queue and run timestamps) and
     GET /v1/explain/{queryId} (per-stage latencies). A 429 is the API Gateway throttle (the
     service never returns 429): it is recorded as a measured result, the virtual user waits
     parameters.backoff_429_seconds (+ seeded jitter) and retries the same logical request.
  5. Saves GET /metrics after the last level, waits for CloudWatch to settle, and collects the
     CloudWatch window (ECS CPU/memory, DynamoDB consumed capacity and throttles, Neptune,
     API Gateway) into cloudwatch.json.

Budget enforcement (hard, in code): a request is only sent while it holds a "paid slot". Every
response that is not a 429 counts as paid (an upper bound: some 4xx/5xx made no model call), and
so does a transport error. Slots per level = parameters.paid_cap_per_level; the sum over levels
must not exceed resource_limits.max_paid_queries or the run refuses to start.

Stopping rules (all recorded in outcome.json):
  - a level ends when its paid slots are used, or level_max_seconds passed, or
    max_attempts_per_level attempts were made; in-flight requests then finish (polls are bounded
    by poll_max_seconds);
  - the run aborts (remaining levels NOT RUN, recorded) when the first
    abort_after_admitted admitted requests of a level all ended in 5xx or transport errors.

Raw results (create-only), in the runner's data root during the window
(<output>/raw/<id>/<stamp>-<hex>/; experiments/collectors/publish_raw.py publishes them after it):
  run-meta.json, preflight.json, ecs.jsonl, attempts.jsonl, requests.jsonl, results.jsonl,
  metrics-before.prom, metrics-after.prom, cloudwatch.json, outcome.json, redaction-manifest.json,
  SHA256SUMS. Every one of them (F7: including the answer bodies in results.jsonl and the
  Prometheus text in metrics-*.prom) is written through the run's redaction rules, including any
  run-time literal; the unredacted originals stay in <output>/originals/ and are never published.

Exit codes: 0 all levels ran; 3 precondition failed (no paid call); 4 aborted or failed.
"""

from __future__ import annotations

import argparse
import hashlib
import hmac
import json
import random
import sys
import threading
import time
from pathlib import Path
from typing import Any, Dict, List, Optional

sys.path.insert(0, str(Path(__file__).resolve().parents[2] / "experiments" / "collectors"))
import sc_exp as X  # noqa: E402


class Gate:
    def __init__(self, cap: int):
        self.cap = cap
        self.reserved = 0
        self._lock = threading.Lock()

    def reserve(self) -> bool:
        with self._lock:
            if self.reserved >= self.cap:
                return False
            self.reserved += 1
            return True

    def release(self) -> None:
        with self._lock:
            self.reserved -= 1


class Level:
    def __init__(self, run: X.RawRun, api: X.Api, p: Dict[str, Any], seed: int, conc: int, t0: float):
        self.run, self.api, self.p, self.seed, self.conc, self.t0 = run, api, p, seed, conc, t0
        self.gate = Gate(int(p["paid_cap_per_level"]))
        self.attempts = 0
        self.alock = threading.Lock()
        self.start = X.mono()
        self.deadline = self.start + float(p["level_max_seconds"])
        self.abort = threading.Event()
        self.abort_reason: Optional[str] = None
        self.admitted_outcomes: List[bool] = []  # True = failed (5xx/transport)
        self.olock = threading.Lock()

    def rel(self, t: float) -> float:
        return round(t - self.t0, 3)

    def count_attempt(self) -> bool:
        with self.alock:
            if self.attempts >= int(self.p["max_attempts_per_level"]):
                return False
            self.attempts += 1
            return True

    def log_attempt(self, vu: int, req: str, kind: str, r: X.Resp) -> None:
        self.run.append_jsonl(
            "attempts.jsonl",
            {
                "level": self.conc,
                "vu": vu,
                "req": req,
                "kind": kind,
                "t_send_utc": r.t_send_utc,
                "t_send_rel_s": self.rel(r.t_send),
                "ms": r.ms(),
                "status": r.status,
                "code": X.error_code(r) if r.status != 200 and r.status != 202 else None,
                "error": r.error,
            },
        )

    def get_with_429_retry(self, vu: int, req: str, kind: str, path: str, rng: random.Random) -> X.Resp:
        r = X.Resp()
        for _ in range(int(self.p["get_429_retries"]) + 1):
            r = self.api.call("GET", path)
            self.log_attempt(vu, req, kind, r)
            if r.status != 429:
                return r
            time.sleep(float(self.p["backoff_429_seconds"]) * (1 + rng.random()))
        return r

    def note_admitted(self, failed: bool) -> None:
        n = int(self.p["abort_after_admitted"])
        with self.olock:
            self.admitted_outcomes.append(failed)
            first = self.admitted_outcomes[:n]
            if len(first) == n and all(first) and not self.abort.is_set():
                self.abort_reason = f"the first {n} admitted requests all ended in 5xx or transport errors"
                self.abort.set()

    def vu(self, vu: int) -> None:
        rng = random.Random(f"{self.seed}-{self.conc}-{vu}")
        questions = self.p["questions"]
        backoff = float(self.p["backoff_429_seconds"])
        time.sleep(rng.uniform(0, float(self.p["start_jitter_seconds"])))
        seq = 0
        while not self.abort.is_set():
            seq += 1
            req = f"L{self.conc}-V{vu}-{seq}"
            qi = rng.randrange(len(questions))
            body = {"question": questions[qi], "mode": "auto"}
            t_first: Optional[float] = None
            n429 = 0
            admitted: Optional[X.Resp] = None
            stop_vu = False
            while True:
                if X.mono() >= self.deadline or self.abort.is_set() or not self.gate.reserve():
                    stop_vu = True
                    break
                if not self.count_attempt():
                    self.gate.release()
                    stop_vu = True
                    break
                r = self.api.call("POST", "/v1/query", body)
                self.log_attempt(vu, req, "query", r)
                if t_first is None:
                    t_first = r.t_send
                if r.status == 429:
                    self.gate.release()
                    n429 += 1
                    time.sleep(backoff * (1 + rng.random()))
                    continue
                admitted = r
                break
            if admitted is None:
                if n429 > 0:
                    self.run.append_jsonl(
                        "requests.jsonl",
                        {"level": self.conc, "vu": vu, "req": req, "question_index": qi, "final": "abandoned_throttled", "n429": n429},
                    )
                if stop_vu:
                    return
                continue
            self.finish(vu, req, qi, admitted, t_first or admitted.t_send, n429, rng)

    def finish(self, vu: int, req: str, qi: int, a: X.Resp, t_first: float, n429: int, rng: random.Random) -> None:
        rec: Dict[str, Any] = {
            "level": self.conc,
            "vu": vu,
            "req": req,
            "question_index": qi,
            "n429": n429,
            "t_first_send_rel_s": self.rel(t_first),
            "t_admit_send_rel_s": self.rel(a.t_send),
            "admit_status": a.status,
            "admit_code": X.error_code(a) if a.status not in (200, 202) else None,
            "transport_error": a.error,
            "replayed": a.headers.get("idempotent-replayed") == "true",
            "polls": 0,
            "poll_429": 0,
        }
        final = a
        job = a.json() if a.status in (200, 202) else None
        job_id = job.get("jobId") if isinstance(job, dict) else None
        query_id = job.get("queryId") if isinstance(job, dict) else None
        if a.status == 202 and job_id:
            poll_deadline = X.mono() + float(self.p["poll_max_seconds"])
            while X.mono() < poll_deadline:
                time.sleep(float(self.p["poll_interval_seconds"]))
                r = self.api.call("GET", f"/v1/jobs/{job_id}/result")
                self.log_attempt(vu, req, "poll", r)
                rec["polls"] += 1
                if r.status == 429:
                    rec["poll_429"] += 1
                    continue
                final = r
                if r.status != 202:
                    break
            else:
                rec["poll_timed_out"] = True
        rec["t_final_rel_s"] = self.rel(final.t_recv)
        rec["e2e_ms_from_admit"] = round((final.t_recv - a.t_send) * 1000.0, 1)
        rec["e2e_ms_from_first"] = round((final.t_recv - t_first) * 1000.0, 1)
        rec["final_status"] = final.status
        rec["final_code"] = X.error_code(final) if final.status not in (200, 202) else None
        if final.status == 202:
            rec["final"] = "still_running_at_poll_deadline"
        elif final.status == 200:
            rec["final"] = "answered"
        elif final.status is None:
            rec["final"] = "transport_error"
        else:
            rec["final"] = "error"
        fj = final.json() if final.status == 200 else None
        if isinstance(fj, dict):
            res = fj.get("result") or {}
            rec["jobId"] = fj.get("jobId") or job_id
            rec["queryId"] = fj.get("queryId") or query_id
            rec["result_status"] = res.get("status")
            rec["abstained"] = res.get("abstention") is not None
            ab = res.get("abstention")
            rec["abstention_reason"] = ab.get("reason") if isinstance(ab, dict) else None
            rec["server_latency_ms"] = res.get("latencyMillis")
            usage = res.get("usage") or {}
            rec["input_tokens"] = usage.get("inputTokens")
            rec["output_tokens"] = usage.get("outputTokens")
            rec["n_claims"] = len(res.get("claims") or [])
            rec["n_evidence"] = len(fj.get("evidenceIds") or [])
            # G1: the body is unredacted here, so only its HMAC under the data-root key is recorded.
            rec["body_hmac_sha256"] = hmac.new(self.run.key, final.body, hashlib.sha256).hexdigest()
            self.run.append_jsonl("results.jsonl", {"req": req, "level": self.conc, "body": fj})
        else:
            rec["jobId"], rec["queryId"] = job_id, query_id
        if rec.get("jobId"):
            jr = self.get_with_429_retry(vu, req, "job", f"/v1/jobs/{rec['jobId']}", rng)
            jj = jr.json() if jr.status == 200 else None
            rec["job_status"] = jr.status
            if isinstance(jj, dict):
                rec["job_times"] = {k: jj.get(k) for k in ("createdAt", "startedAt", "finishedAt", "state")}
        if rec.get("queryId") and final.status == 200:
            er = self.get_with_429_retry(vu, req, "explain", f"/v1/explain/{rec['queryId']}", rng)
            ej = er.json() if er.status == 200 else None
            rec["explain_status"] = er.status
            wf = ej.get("workflow") if isinstance(ej, dict) else None
            if isinstance(wf, dict):
                rec["stages"] = wf.get("stagesExecuted")
                rec["explain_counters"] = wf.get("counters")
                rec["outcome"] = wf.get("outcome")
        failed = final.status is None or (final.status or 0) >= 500
        self.note_admitted(failed)
        self.run.append_jsonl("requests.jsonl", rec)

    def go(self) -> Dict[str, Any]:
        start_utc = X.utc_now()
        threads = [threading.Thread(target=self.vu, args=(i,), daemon=True) for i in range(self.conc)]
        for t in threads:
            t.start()
        join_by = self.deadline + float(self.p["poll_max_seconds"]) + 2 * float(self.p["http_timeout_seconds"]) + 30
        for t in threads:
            t.join(max(0.0, join_by - X.mono()))
        alive = sum(1 for t in threads if t.is_alive())
        return {
            "level": self.conc,
            "start_utc": start_utc,
            "end_utc": X.utc_now(),
            "start_rel_s": self.rel(self.start),
            "end_rel_s": self.rel(X.mono()),
            "attempts": self.attempts,
            "paid_upper_bound": self.gate.reserved,
            "threads_still_alive_at_join": alive,
            "aborted": self.abort_reason,
        }


def validate(m: Dict[str, Any]) -> None:
    p, lim = m["parameters"], m["resource_limits"]
    levels = p["concurrency_levels"]
    if not (isinstance(levels, list) and len(levels) >= 4 and all(isinstance(c, int) and c >= 1 for c in levels)):
        raise SystemExit("parameters.concurrency_levels must list at least 4 integers >= 1")
    if max(levels) > int(lim["max_concurrency"]):
        raise SystemExit("a concurrency level exceeds resource_limits.max_concurrency")
    if int(p["paid_cap_per_level"]) * len(levels) > int(lim["max_paid_queries"]):
        raise SystemExit("paid_cap_per_level * levels exceeds resource_limits.max_paid_queries")
    if not p.get("questions"):
        raise SystemExit("parameters.questions is empty")


def save_metrics(run: X.RawRun, api: X.Api, name: str) -> None:
    r = api.call("GET", "/metrics")
    run.write_text(name, r.body.decode("utf-8", "replace") if r.status == 200 else f"# status {r.status} error {r.error}\n")


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--manifest", required=True)
    a = ap.parse_args()
    m = X.load_manifest(a.manifest)
    validate(m)
    p, lim, seed = m["parameters"], m["resource_limits"], int(m["seed"])
    run = X.RawRun(m["id"])
    print(f"[query-load] raw results: {run.rel()}", flush=True)
    t0 = X.mono()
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
            "seed": seed,
            "parameters": p,
            "resource_limits": lim,
            "started_utc": X.utc_now(),
            "raw_dir": run.label(),  # relative (<id>/<run> under raw/); never an absolute path
        },
    )
    outcome: Dict[str, Any] = {"levels": [], "levels_not_run": []}
    try:
        ctx = X.preflight(m, run, need_neptune=bool(p["require_neptune"]))
    except X.PreconditionFailed as e:
        outcome.update(outcome="precondition_failed", reason=str(e), paid_upper_bound=0, ended_utc=X.utc_now())
        run.write_json("outcome.json", outcome)
        run.close()
        print(f"[query-load] PRECONDITION FAILED: {e}", flush=True)
        return 3
    api: X.Api = ctx["api"]
    th, stop, _ = X.observe(run, ctx["region"], ctx["cluster"], ctx["service"], float(p["ecs_poll_seconds"]), with_tasks=False)
    window_start = X.utc_now()
    save_metrics(run, api, "metrics-before.prom")
    paid = 0
    aborted: Optional[str] = None
    levels = p["concurrency_levels"]
    for i, c in enumerate(levels):
        print(f"[query-load] level concurrency={c} start", flush=True)
        res = Level(run, api, p, seed, c, t0).go()
        outcome["levels"].append(res)
        paid += res["paid_upper_bound"]
        print(f"[query-load] level {c}: attempts={res['attempts']} paid<= {res['paid_upper_bound']}", flush=True)
        if res["aborted"]:
            aborted = f"level {c}: {res['aborted']}"
            outcome["levels_not_run"] = levels[i + 1 :]
            break
        if i < len(levels) - 1:
            time.sleep(float(p["cooldown_seconds"]))
    save_metrics(run, api, "metrics-after.prom")
    window_end = X.utc_now()
    stop.set()
    th.join(60)
    print(f"[query-load] waiting {p['cloudwatch_settle_seconds']}s for CloudWatch", flush=True)
    time.sleep(float(p["cloudwatch_settle_seconds"]))
    X.collect_cloudwatch(run, ctx, window_start, X.utc_now(), int(p["cloudwatch_period_seconds"]))
    outcome.update(
        outcome="aborted" if aborted else "completed",
        reason=aborted,
        paid_upper_bound=paid,
        load_window_utc={"start": window_start, "end": window_end},
        ended_utc=X.utc_now(),
    )
    run.write_json("outcome.json", outcome)
    run.close()
    print(f"[query-load] {outcome['outcome']} paid<= {paid} raw={run.rel()}", flush=True)
    return 4 if aborted else 0


if __name__ == "__main__":
    X.install_signal_handlers()
    try:
        sys.exit(main())
    except KeyboardInterrupt as e:  # SIGINT or SIGTERM: record, do not lose the run
        sys.exit(X.record_interrupt(str(e)))
