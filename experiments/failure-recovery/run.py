#!/usr/bin/env python3
"""Experiment F: API task loss and recovery (observer). Owner: experiment-engineer.

Run ONLY by a human, through the approved runner:
    scripts/run-experiment.sh --manifest experiments/manifests/<id>.json --mode run

The injected failure is ONE ECS task stop of the single API service task, performed BY THE HUMAN
in a second terminal when this script prints "READY FOR INJECTION" (the exact command is in the
manifest's operator_commands). This script never stops, starts, scales or changes anything: it
only probes the API and makes read-only ECS calls. The ECS service scheduler (desired count 1)
is what restores the task; that restoration is the recovery being measured.

Per repetition (parameters.repetitions):
  1. Precondition: the service shows desired = running = 1 (a second task would hide the outage).
  2. Baseline: GET /healthz every probe_interval_seconds for baseline_seconds.
  3. Idempotency before the failure: POST /v1/query (mode async) with an Idempotency-Key, poll
     the result; replay the same key and body; record whether the replay is recognised
     (Idempotent-Replayed header and the same jobId).
  4. Prints READY FOR INJECTION and the task ID to stop, then probes /healthz until the observer
     sees that task STOPPED (or inject_wait_seconds pass: the repetition is recorded as
     injection_not_observed and the run ends with exit 4).
  5. Recovery: probes /healthz and /readyz until recovered_consecutive consecutive 200s on
     /readyz AND a different task is RUNNING, or recovery_max_seconds pass (recorded as
     not_recovered, exit 4).
  6. State after recovery: GET /v1/jobs/{jobId} and GET /v1/explain/{queryId} of the pre-failure
     query (the job registry and idempotency store are in memory; ecs.tf header), then the same
     Idempotency-Key and body again: recognised or a new job.

What this can and cannot show: task replacement, outage window, probe status codes during the
gap, and loss of in-memory job/idempotency state. There is no queue and no DLQ on the API path,
and no client or gateway retry: the "retry" is the ECS scheduler replacing the task. Retry/DLQ
behaviour of the Step Functions pipeline is NOT exercised (submit is refused in code).

Budget: at most 3 possibly-paid queries per repetition (first query, a replay that was not
recognised, the post-recovery replay); the total must not exceed resource_limits.max_paid_queries
or the run refuses to start. Raw results (create-only) in experiments/results/raw/<id>/<stamp>-<hex>/:
run-meta.json, preflight.json, ecs.jsonl, probes.jsonl, steps.jsonl, outcome.json.
Exit codes: 0 every repetition recovered; 3 precondition failed (no paid call); 4 failed run.
"""

from __future__ import annotations

import argparse
import random
import sys
import time
from pathlib import Path
from typing import Any, Callable, Dict, List, Optional

sys.path.insert(0, str(Path(__file__).resolve().parents[2] / "experiments" / "collectors"))
import sc_exp as X  # noqa: E402


class Budget:
    def __init__(self, cap: int):
        self.cap, self.used = cap, 0

    def take(self) -> bool:
        if self.used >= self.cap:
            return False
        self.used += 1
        return True


def running_tasks(latest: Dict[str, Any]) -> List[str]:
    return [t["task"] for t in latest.get("tasks", []) if t.get("lastStatus") == "RUNNING" and t.get("desiredStatus") == "RUNNING"]


def task_state(latest: Dict[str, Any], task: str) -> Optional[Dict[str, Any]]:
    for t in latest.get("tasks", []):
        if t.get("task") == task:
            return t
    return None


class Rep:
    def __init__(self, run: X.RawRun, api: X.Api, p: Dict[str, Any], rep: int, t0: float, snapshot: Callable[[], Dict[str, Any]], budget: Budget, rng: random.Random):
        self.run, self.api, self.p, self.rep, self.t0 = run, api, p, rep, t0
        self._snapshot, self.budget, self.rng = snapshot, budget, rng

    @property
    def latest(self) -> Dict[str, Any]:
        """The newest ECS poll (read-only observer)."""
        return self._snapshot()

    def rel(self, t: float) -> float:
        return round(t - self.t0, 3)

    def probe(self, phase: str, path: str) -> X.Resp:
        r = self.api.call("GET", path, auth=False)
        self.run.append_jsonl(
            "probes.jsonl",
            {
                "rep": self.rep,
                "phase": phase,
                "path": path,
                "t_send_utc": r.t_send_utc,
                "t_send_rel_s": self.rel(r.t_send),
                "ms": r.ms(),
                "status": r.status,
                "error": r.error,
                "running_tasks": running_tasks(self.latest),
            },
        )
        return r

    def step(self, name: str, **kv: Any) -> None:
        rec = {"rep": self.rep, "step": name, "t_utc": X.utc_now(), "t_rel_s": self.rel(X.mono())}
        rec.update(kv)
        self.run.append_jsonl("steps.jsonl", rec)

    def query(self, label: str, key: str, body: Dict[str, Any]) -> Dict[str, Any]:
        """One POST with an Idempotency-Key, then poll the result. Counts as paid unless the
        response says it was replayed."""
        if not self.budget.take():
            out = {"label": label, "skipped": "paid budget exhausted"}
            self.step("query", **out)
            return out
        r = self.api.call("POST", "/v1/query", body, headers={"Idempotency-Key": key})
        j = r.json() if r.status in (200, 202) else None
        out: Dict[str, Any] = {
            "label": label,
            "status": r.status,
            "code": X.error_code(r) if r.status not in (200, 202) else None,
            "error": r.error,
            "replayed": r.headers.get("idempotent-replayed") == "true",
            "jobId": j.get("jobId") if isinstance(j, dict) else None,
            "queryId": j.get("queryId") if isinstance(j, dict) else None,
            "ms": r.ms(),
        }
        if out["replayed"]:
            self.budget.used -= 1  # a recognised replay starts no workflow
        if r.status == 202 and out["jobId"]:
            deadline = X.mono() + float(self.p["poll_max_seconds"])
            polls = 0
            final = r
            while X.mono() < deadline:
                time.sleep(float(self.p["poll_interval_seconds"]))
                final = self.api.call("GET", f"/v1/jobs/{out['jobId']}/result")
                polls += 1
                if final.status not in (202, 429):
                    break
            fj = final.json() if final.status == 200 else None
            out.update(
                polls=polls,
                final_status=final.status,
                final_code=X.error_code(final) if final.status not in (200, 202) else None,
                result_status=((fj or {}).get("result") or {}).get("status") if isinstance(fj, dict) else None,
            )
        self.step("query", **out)
        return out

    def go(self) -> str:
        p = self.p
        iv = float(p["probe_interval_seconds"])
        s = self.latest
        if not (s.get("desired") == 1 and s.get("running") == 1 and len(running_tasks(s)) == 1):
            self.step("precondition", ok=False, desired=s.get("desired"), running=s.get("running"))
            return "precondition_failed_task_count"
        victim = running_tasks(s)[0]
        self.step("precondition", ok=True, victim_task=victim)

        end = X.mono() + float(p["baseline_seconds"])
        while X.mono() < end:
            self.probe("baseline", "/healthz")
            time.sleep(iv)

        key = "exp-f-%d-%s" % (self.rep, "%016x" % self.rng.getrandbits(64))
        body = {"question": p["question"], "mode": "async"}
        first = self.query("before_failure", key, body)
        replay = self.query("replay_before_failure", key, body)
        self.step(
            "idempotency_before",
            recognised=bool(replay.get("replayed")) and replay.get("jobId") == first.get("jobId"),
            same_job=replay.get("jobId") == first.get("jobId"),
        )

        print(
            f"[task-recovery] READY FOR INJECTION rep={self.rep}: stop task {victim} now "
            f"(manifest operator_commands, step 'inject'). Waiting up to {p['inject_wait_seconds']}s.",
            flush=True,
        )
        self.step("ready_for_injection", victim_task=victim)
        end = X.mono() + float(p["inject_wait_seconds"])
        observed = None
        while X.mono() < end:
            self.probe("awaiting_injection", "/healthz")
            st = task_state(self.latest, victim)
            if st and (st.get("desiredStatus") == "STOPPED" or st.get("lastStatus") in ("DEACTIVATING", "STOPPING", "DEPROVISIONING", "STOPPED")):
                observed = st
                break
            time.sleep(iv)
        if observed is None:
            self.step("injection_not_observed")
            return "injection_not_observed"
        self.step("injection_observed", task=observed)

        end = X.mono() + float(p["recovery_max_seconds"])
        consecutive = 0
        while X.mono() < end:
            self.probe("recovery", "/healthz")
            rr = self.probe("recovery", "/readyz")
            new_running = [t for t in running_tasks(self.latest) if t != victim]
            consecutive = consecutive + 1 if (rr.status == 200 and new_running) else 0
            if consecutive >= int(p["recovered_consecutive"]):
                self.step("recovered", new_tasks=new_running, victim_final=task_state(self.latest, victim))
                break
            time.sleep(iv)
        else:
            self.step("not_recovered", victim_final=task_state(self.latest, victim))
            return "not_recovered"

        if first.get("jobId"):
            jr = self.api.call("GET", f"/v1/jobs/{first['jobId']}")
            self.step("job_lookup_after_recovery", status=jr.status, code=X.error_code(jr) if jr.status != 200 else None)
        if first.get("queryId"):
            er = self.api.call("GET", f"/v1/explain/{first['queryId']}")
            ej = er.json() if er.status == 200 else None
            self.step(
                "explain_after_recovery",
                status=er.status,
                code=X.error_code(er) if er.status != 200 else None,
                auditAvailable=(ej or {}).get("auditAvailable") if isinstance(ej, dict) else None,
            )
        after = self.query("replay_after_recovery", key, body)
        self.step(
            "idempotency_after",
            recognised=bool(after.get("replayed")) and after.get("jobId") == first.get("jobId"),
            same_job=after.get("jobId") == first.get("jobId"),
        )
        return "recovered"


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--manifest", required=True)
    a = ap.parse_args()
    m = X.load_manifest(a.manifest)
    p, lim, seed = m["parameters"], m["resource_limits"], int(m["seed"])
    reps = int(p["repetitions"])
    if reps < 1 or 3 * reps > int(lim["max_paid_queries"]):
        raise SystemExit("3 * repetitions must not exceed resource_limits.max_paid_queries")
    if int(lim.get("max_task_stops", 0)) < reps:
        raise SystemExit("repetitions exceed resource_limits.max_task_stops")
    run = X.RawRun(m["id"])
    print(f"[task-recovery] raw results: {run.rel()}", flush=True)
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
    outcome: Dict[str, Any] = {"repetitions": []}
    try:
        ctx = X.preflight(m, run, need_neptune=bool(p["require_neptune"]))
    except X.PreconditionFailed as e:
        outcome.update(outcome="precondition_failed", reason=str(e), paid_upper_bound=0, ended_utc=X.utc_now())
        run.write_json("outcome.json", outcome)
        run.close()
        print(f"[task-recovery] PRECONDITION FAILED: {e}", flush=True)
        return 3
    th, stop, latest = X.observe(run, ctx["region"], ctx["cluster"], ctx["service"], float(p["ecs_poll_seconds"]), with_tasks=True)
    deadline = X.mono() + 30
    while not latest() and X.mono() < deadline:
        time.sleep(1)
    budget = Budget(int(lim["max_paid_queries"]))
    rng = random.Random(seed)
    failed = None
    for rep in range(1, reps + 1):
        res = Rep(run, ctx["api"], p, rep, t0, latest, budget, rng).go()
        outcome["repetitions"].append({"rep": rep, "result": res})
        print(f"[task-recovery] rep {rep}: {res}", flush=True)
        if res != "recovered":
            failed = f"rep {rep}: {res}"
            outcome["repetitions_not_run"] = list(range(rep + 1, reps + 1))
            break
        if rep < reps:
            time.sleep(float(p["cooldown_seconds"]))
    stop.set()
    th.join(60)
    outcome.update(outcome="failed" if failed else "completed", reason=failed, paid_upper_bound=budget.used, ended_utc=X.utc_now())
    run.write_json("outcome.json", outcome)
    run.close()
    print(f"[task-recovery] {outcome['outcome']} paid<= {budget.used} raw={run.rel()}", flush=True)
    return 4 if failed else 0


if __name__ == "__main__":
    X.install_signal_handlers()
    try:
        sys.exit(main())
    except KeyboardInterrupt as e:  # SIGINT or SIGTERM: record, do not lose the run
        sys.exit(X.record_interrupt(str(e)))
