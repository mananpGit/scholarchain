#!/usr/bin/env python3
"""Experiment D2: ECS target-tracking scaling observation on STATELESS endpoints only.
Owner: experiment-engineer.

Run ONLY by a human, through the approved runner, while the human has set (tfvars, normal
plan/apply) ecs_service_max_capacity = 2 and ecs_cpu_target_percent = the manifest's
parameters.expect_autoscaling.cpu_target_percent:
    scripts/run-experiment.sh --manifest experiments/manifests/<id>.json --mode run
Afterwards the human restores max capacity 1 and the default CPU target BEFORE any deploy,
rollback or deploy verify (see the manifest's operator_commands).

Load: only routes that create or read no job, evidence item, idempotency key or cursor:
  GET /healthz, GET /readyz                       (no auth, no network call in the service)
  GET /v1/graph/nodes/{id}                        (one Neptune read, no model call)
  GET /v1/graph/nodes/{id}/neighbors (no cursor)  (bounded Neptune read, no model call)
No POST /v1/query, no /v1/jobs, /v1/evidence, /v1/explain, no Idempotency-Key, no cursor: with
more than one task those paths would hit another task's in-memory state. No paid model call is
made by this command.

Each route is driven open-loop at parameters.route_rate_rps (scheduled sends, not paced by
responses). API Gateway route throttles (5 rps, burst 10 per route by default) answer the excess
with 429 at the gateway, which costs the service no CPU; 429s are recorded. In-flight requests
are bounded per route; a send that would exceed the bound is recorded as skipped, not queued.

Phases (phases.json): baseline (no load) -> load -> post_load observation. The post-load phase
ends early only after a scale-in back to desired = running = 1 has held for
post_load_settle_seconds, or when no scale-out happened at all and post_load_no_scaleout_seconds
passed. The ECS service is polled every ecs_poll_seconds (desired/running/pending and task
lifecycle); scaling activities and CloudWatch ECS CPU/memory are collected at the end.

Raw (create-only): experiments/results/raw/<id>/<stamp>-<hex>/ run-meta.json, preflight.json,
phases.json, ecs.jsonl, requests.jsonl, scaling-activities.json, cloudwatch.json, outcome.json.
Exit codes: 0 completed (whether or not scaling happened: both are results); 3 precondition
failed; 4 failed run.
"""

from __future__ import annotations

import argparse
import sys
import threading
import time
import urllib.parse
from pathlib import Path
from typing import Any, Dict, List, Tuple

sys.path.insert(0, str(Path(__file__).resolve().parents[2] / "experiments" / "collectors"))
import sc_exp as X  # noqa: E402

STATELESS_ROUTES = ("healthz", "readyz", "graph_node", "graph_neighbors")


def route_path(route: str, node: str) -> Tuple[str, bool]:
    n = urllib.parse.quote(node, safe=":")
    return {
        "healthz": ("/healthz", False),
        "readyz": ("/readyz", False),
        "graph_node": (f"/v1/graph/nodes/{n}", True),
        "graph_neighbors": (f"/v1/graph/nodes/{n}/neighbors", True),
    }[route]


class RouteDriver(threading.Thread):
    def __init__(self, run: X.RawRun, api: X.Api, route: str, node: str, rate: float, max_inflight: int, stop_at: float, t0: float):
        super().__init__(daemon=True)
        self.run_, self.api, self.route, self.rate, self.max_inflight = run, api, route, rate, max_inflight
        self.path, self.auth = route_path(route, node)
        self.stop_at, self.t0 = stop_at, t0
        self.inflight = 0
        self.lock = threading.Lock()
        self.sent = 0
        self.skipped = 0
        self.workers: List[threading.Thread] = []

    def one(self) -> None:
        r = self.api.call("GET", self.path, auth=self.auth)
        self.run_.append_jsonl(
            "requests.jsonl",
            {
                "route": self.route,
                "t_send_utc": r.t_send_utc,
                "t_send_rel_s": round(r.t_send - self.t0, 3),
                "ms": r.ms(),
                "status": r.status,
                "code": X.error_code(r) if r.status not in (200,) else None,
                "error": r.error,
            },
        )
        with self.lock:
            self.inflight -= 1

    def run(self) -> None:
        interval = 1.0 / self.rate
        nxt = X.mono()
        while True:
            now = X.mono()
            if now >= self.stop_at:
                break
            if now < nxt:
                time.sleep(min(nxt - now, 0.05))
                continue
            nxt += interval
            with self.lock:
                if self.inflight >= self.max_inflight:
                    self.skipped += 1
                    continue
                self.inflight += 1
            self.sent += 1
            t = threading.Thread(target=self.one, daemon=True)
            t.start()
            self.workers.append(t)
        for t in self.workers:
            t.join(timeout=max(0.0, self.api.timeout + 5))


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--manifest", required=True)
    a = ap.parse_args()
    m = X.load_manifest(a.manifest)
    p, lim, seed = m["parameters"], m["resource_limits"], int(m["seed"])
    routes = p["routes"]
    if not routes or any(r not in STATELESS_ROUTES for r in routes):
        raise SystemExit(f"parameters.routes must be a subset of {STATELESS_ROUTES}")
    if int(lim.get("max_paid_queries", 0)) != 0:
        raise SystemExit("D2 makes no paid query; resource_limits.max_paid_queries must be 0")
    exp = p.get("expect_autoscaling") or {}
    if exp.get("max_capacity") != 2 or int(lim["max_ecs_tasks"]) != 2:
        raise SystemExit("D2 expects max capacity 2 and resource_limits.max_ecs_tasks 2")
    if float(p["route_rate_rps"]) * len(routes) > float(lim["max_request_rate_rps"]):
        raise SystemExit("route_rate_rps * routes exceeds resource_limits.max_request_rate_rps")
    run = X.RawRun(m["id"])
    print(f"[scaling] raw results: {run.rel()}", flush=True)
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
    outcome: Dict[str, Any] = {}
    try:
        ctx = X.preflight(m, run, need_neptune=bool(p["require_neptune"]))
    except X.PreconditionFailed as e:
        outcome.update(outcome="precondition_failed", reason=str(e), ended_utc=X.utc_now())
        run.write_json("outcome.json", outcome)
        run.close()
        print(f"[scaling] PRECONDITION FAILED: {e}", flush=True)
        return 3
    api: X.Api = ctx["api"]
    th, stop, snap = X.observe(run, ctx["region"], ctx["cluster"], ctx["service"], float(p["ecs_poll_seconds"]), with_tasks=True)
    phases: Dict[str, Any] = {"cpu_target_percent": ctx.get("cpu_target_percent")}
    window_start = X.utc_now()

    phases["baseline"] = {"start_utc": X.utc_now()}
    print(f"[scaling] baseline {p['baseline_seconds']}s (no load)", flush=True)
    time.sleep(float(p["baseline_seconds"]))
    phases["baseline"]["end_utc"] = X.utc_now()
    phases["baseline"]["ecs_at_end"] = {k: snap().get(k) for k in ("desired", "running", "pending")}

    phases["load"] = {"start_utc": X.utc_now()}
    print(f"[scaling] load {p['load_seconds']}s on {routes} at {p['route_rate_rps']} rps each", flush=True)
    stop_at = X.mono() + float(p["load_seconds"])
    drivers = [RouteDriver(run, api, r, p["node_id"], float(p["route_rate_rps"]), int(p["max_inflight_per_route"]), stop_at, t0) for r in routes]
    for d in drivers:
        d.start()
    seen_scale_out = False
    while any(d.is_alive() for d in drivers):
        if (snap().get("desired") or 0) >= 2:
            seen_scale_out = True
        time.sleep(1.0)
    phases["load"]["end_utc"] = X.utc_now()
    phases["load"]["per_route"] = {d.route: {"sent": d.sent, "skipped_inflight_bound": d.skipped} for d in drivers}

    phases["post_load"] = {"start_utc": X.utc_now()}
    print(f"[scaling] post-load observation (max {p['post_load_max_seconds']}s)", flush=True)
    end = X.mono() + float(p["post_load_max_seconds"])
    post_start = X.mono()
    settled_since = None
    reason = "post_load_max_seconds reached"
    while X.mono() < end:
        s = snap()
        if (s.get("desired") or 0) >= 2:
            seen_scale_out = True
        single = s.get("desired") == 1 and s.get("running") == 1
        if seen_scale_out and single:
            settled_since = settled_since or X.mono()
            if X.mono() - settled_since >= float(p["post_load_settle_seconds"]):
                reason = "scaled in and settled"
                break
        else:
            settled_since = None
        if not seen_scale_out and X.mono() - post_start >= float(p["post_load_no_scaleout_seconds"]) and single:
            reason = "no scale-out observed"
            break
        time.sleep(float(p["ecs_poll_seconds"]))
    phases["post_load"].update(end_utc=X.utc_now(), end_reason=reason)
    final = snap()
    phases["ecs_at_end"] = {k: final.get(k) for k in ("desired", "running", "pending")}
    stop.set()
    th.join(60)
    run.write_json("phases.json", phases)
    X.collect_scaling_activities(run, ctx)
    print(f"[scaling] waiting {p['cloudwatch_settle_seconds']}s for CloudWatch", flush=True)
    time.sleep(float(p["cloudwatch_settle_seconds"]))
    X.collect_cloudwatch(run, ctx, window_start, X.utc_now(), int(p["cloudwatch_period_seconds"]))
    still_scaled = (final.get("desired") or 0) > 1 or (final.get("running") or 0) > 1
    outcome.update(
        outcome="completed",
        post_load_end_reason=reason,
        scale_out_observed=seen_scale_out,
        still_scaled_out_at_end=still_scaled,
        paid_queries=0,
        ended_utc=X.utc_now(),
    )
    run.write_json("outcome.json", outcome)
    run.close()
    print(f"[scaling] completed: scale_out_observed={seen_scale_out} end={reason} raw={run.rel()}", flush=True)
    print("[scaling] RESTORE NOW: ecs_service_max_capacity = 1 and the default CPU target (plan/apply), before any deploy, rollback or deploy verify.", flush=True)
    if still_scaled:
        print("[scaling] WARNING: the service still runs more than one task; stateful endpoints are unsafe until it is back to 1.", flush=True)
    return 0


if __name__ == "__main__":
    X.install_signal_handlers()
    try:
        sys.exit(main())
    except KeyboardInterrupt as e:  # SIGINT or SIGTERM: record, do not lose the run
        print("[scaling] RESTORE: ecs_service_max_capacity = 1 and the default CPU target before any deploy, rollback or deploy verify.", flush=True)
        sys.exit(X.record_interrupt(str(e)))
