#!/usr/bin/env python3
"""Derive capacity, scaling and per-round tables for experiments A and B from one raw run of
experiments/collectors/emr_capacity.py. Owner: experiment-engineer.

Usage:
  python3 -I experiments/analysis/derive_emr_run.py --raw experiments/results/raw/<id>/<run> [--out DIR]
  python3 -I experiments/analysis/derive_emr_run.py --self-test

Reads only raw files. Writes (create-only) capacity.csv, scaling-events.json, rounds.csv,
summary.json, tables.md, and capacity.png when matplotlib is importable (else
capacity.png.skipped). Every input is listed with its sha256. Failed steps, failed rounds, extra
attempts and gaps are reported, never dropped.

Definitions:
  requested capacity   fleet TargetOnDemandCapacity + TargetSpotCapacity (per sample)
  provisioned capacity fleet ProvisionedOnDemandCapacity + ProvisionedSpotCapacity (per sample)
  running instances    instances in state RUNNING per fleet (per sample)
  released             a decrease of provisioned capacity, and each instance's end time
  pending signal       first CloudWatch ContainerPending (Maximum) > 0 inside a step (60 s or 5 min
                       resolution, whatever EMR published; stated in the output)
  scale_out_request_s  pending signal -> first sample with TASK requested > 0
  scale_out_ready_s    pending signal -> ReadyDateTime of the first TASK instance
  scale_in_request_s   end of the step that held the task node -> TASK requested back to 0
  scale_in_release_s   same start -> EndDateTime of that TASK instance
  TASK fleet starting at 1 (B version 2; detected when the first TASK sample has requested or
  provisioned > 0, or a TASK instance was created before round 1 was submitted): the first
  decrease is the INITIAL scale-in and the first task instance is the STARTING node. Then
  initial_scale_in = apply-complete proxy (first sample with the TASK fleet and the scaling
  compute limits) -> TASK provisioned 0 (also -> requested 0 and -> starting node end), censored
  at round-1 submit if not reached; an end point first seen after round-1 submit (even within the
  gate's sample tolerance) is null with the reason, so it never includes round-1 time; the four delays above come from the first cycle after round 1
  is submitted (cycles_after_round1_submit lists every cycle). Round-1 gate outcome: the
  'result:' line of gate-notes.txt (written by the gate in every case: 'passed' or 'bound hit:
  prepare+10 | ready+25 | lifetime') is authoritative when present; otherwise it is inferred from
  the samples, passed when TASK provisioned is 0 at or before round-1 submit + one sample
  interval (the human may submit after seeing provisioned 0 but before the collector's next
  sample). If the bound was hit, or the outcome cannot be determined, the four delays are null
  with the reason. A fleet starting at 0 (A, B version 1) or with no TASK fleet (A) keeps the
  definitions above unchanged.
  sample resolution    sample_interval_seconds (requested times are sample times, not API events)
Per round (from evidence/<attempt>/<round>/run-manifest.json and stage-metrics.tsv, written by the
Spark runners): status, runtime (startedAt -> finishedAt), step duration (EMR step timeline),
input records (provenance.inputRecordCountRecount; round 1 also the input.* decode counts),
output records (sum of table.*.rows; round 4 export.*.rows separately), stages, tasks, failed
stages, stage re-attempts, shuffle read and write, spill, longest stage. Task failures come from
event logs when they were fetched (SparkListenerTaskEnd with Failed=true; attempts > 0), else
from step logs (lines with "Lost task", "ExecutorLostFailure", "Container killed"), with the
source named.
Cost is an ESTIMATE: instance created -> ended (or end of observation) hours x the price table in
parameters.price_estimates_usd_per_hour (EC2 On-Demand + EMR uplift), plus EBS and NAT hours.
"""

from __future__ import annotations

import argparse
import csv
import datetime as dt
import gzip
import io
import json
import re
import sys
import tempfile
from pathlib import Path
from typing import Any, Dict, List, Optional

sys.path.insert(0, str(Path(__file__).resolve().parent))
import stats_common as S  # noqa: E402

ROUNDS = ["round-1", "round-2", "round-2-flagged", "round-3", "round-4"]
UNREADABLE: List[str] = []  # raw files that could not be parsed (listed in summary.json)


def _num(v: Any) -> Optional[float]:
    try:
        return float(v)
    except (TypeError, ValueError):
        return None


def _secs(a, b) -> Optional[float]:
    return round((b - a).total_seconds(), 1) if a and b else None


def capacity_rows(samples: List[Dict[str, Any]]) -> List[Dict[str, Any]]:
    rows = []
    for s in samples:
        if s.get("kind") != "sample":
            continue
        row: Dict[str, Any] = {"t_utc": s.get("t_utc"), "seq": s.get("seq"), "cluster_state": (s.get("cluster_view") or {}).get("state"),
                               "errors": ",".join(sorted((s.get("errors") or {}).keys())) or None}
        fleets = {f.get("id"): f for f in s.get("fleets") or []}
        for ftype in ("MASTER", "CORE", "TASK"):
            fs = [f for f in fleets.values() if f.get("type") == ftype]
            req = sum((f.get("target_on_demand") or 0) + (f.get("target_spot") or 0) for f in fs) if fs else None
            prov = sum((f.get("provisioned_on_demand") or 0) + (f.get("provisioned_spot") or 0) for f in fs) if fs else None
            ids = {f.get("id") for f in fs}
            run_n = sum(1 for i in s.get("instances") or [] if i.get("fleet") in ids and i.get("state") == "RUNNING") if s.get("instances") is not None else None
            row[f"{ftype.lower()}_requested"] = req
            row[f"{ftype.lower()}_provisioned"] = prov
            row[f"{ftype.lower()}_running"] = run_n
        rows.append(row)
    return rows


def step_table(steps: List[Dict[str, Any]]) -> List[Dict[str, Any]]:
    out = []
    for s in sorted(steps, key=lambda x: str(x.get("created"))):
        out.append({"id": s.get("id"), "name": s.get("name"), "state": s.get("state"), "started": s.get("started"), "ended": s.get("ended"),
                    "duration_s": _secs(S.parse_ts(s.get("started")), S.parse_ts(s.get("ended"))),
                    "failure": json.dumps(s.get("failure")) if s.get("failure") else None})
    return out


def _round1_submit(steps: List[Dict[str, Any]]):
    """Submission time of the round-1 step (EMR step CreationDateTime; StartDateTime if absent)."""
    r1 = [s for s in steps if str(s.get("name", "")).endswith("-round-1")]
    ts = [S.parse_ts(s.get("created")) or S.parse_ts(s.get("started")) for s in r1]
    ts = [t for t in ts if t]
    return min(ts) if ts else None


def task_starts_at_one(cap: List[Dict[str, Any]], tinst: List[Dict[str, Any]], steps: List[Dict[str, Any]]) -> Dict[str, Any]:
    """B version 2 detection: the TASK fleet started at 1 unit when its first sample shows
    requested or provisioned > 0, or when a TASK instance was created before round 1 was
    submitted (the starting node released before the collector first saw the fleet). A run
    whose TASK fleet starts at 0 (A has no TASK fleet; B version 1) is neither."""
    first = next((r for r in cap if r.get("task_requested") is not None or r.get("task_provisioned") is not None), None)
    by_sample = bool(first) and ((first.get("task_requested") or 0) > 0 or (first.get("task_provisioned") or 0) > 0)
    r1 = _round1_submit(steps)
    early = [i for i in tinst if S.parse_ts(i.get("created")) and r1 and S.parse_ts(i.get("created")) < r1]
    return {"starts_at_one": by_sample or bool(early), "by_first_sample": by_sample, "task_instance_before_round1": bool(early),
            "first_task_sample_utc": first.get("t_utc") if first else None}


def _holder(steps: List[Dict[str, Any]], ready):
    """The step that held the task node: the one running when the node became ready, else the
    first step that ended after that moment."""
    if not ready:
        return None
    timed = [(S.parse_ts(s.get("started")), S.parse_ts(s.get("ended")), s) for s in steps]
    timed = sorted([x for x in timed if x[0] and x[1]], key=lambda x: x[0])
    h = next((s for st, en, s in timed if st <= ready <= en), None)
    return h if h is not None else next((s for st, en, s in timed if en >= ready), None)


GATE_RESULT = re.compile(r"^\s*result\s*:\s*(.*?)\s*$", re.IGNORECASE)
GATE_BOUND = re.compile(r"^bound hit\s*:\s*(prepare\+10|ready\+25|lifetime)$")


def read_gate_notes(raw: Optional[Path]) -> Optional[Dict[str, Any]]:
    """The round-1 gate's gate-notes.txt (B version 2, operator_commands 6c), or None when absent.
    Only the 'result:' line is parsed: 'passed', or 'bound hit: prepare+10 | ready+25 | lifetime'.
    The note's free text is never copied into derived outputs."""
    p = raw / "gate-notes.txt" if raw else None
    if p is None or not p.is_file():
        return None
    try:
        lines = p.read_text(encoding="utf-8", errors="replace").splitlines()
    except OSError:
        return {"result": None, "bound": None, "parse": "unreadable"}
    found = [m.group(1).lower() for m in (GATE_RESULT.match(x) for x in lines) if m]
    if len(found) != 1:
        return {"result": None, "bound": None, "parse": "no result line" if not found else "more than one result line"}
    if found[0] == "passed":
        return {"result": "passed", "bound": None, "parse": "ok"}
    m = GATE_BOUND.match(found[0])
    if m:
        return {"result": "bound hit", "bound": m.group(1), "parse": "ok"}
    return {"result": None, "bound": None, "parse": "unrecognised result line"}


def scaling_events_start1(cap, tinst, steps, pending, ev, samples, raw: Optional[Path], start: Dict[str, Any], interval: float = 30.0) -> Dict[str, Any]:
    """Version 2 (TASK fleet starts at 1 unit). The first decrease is the INITIAL scale-in and the
    first task instance is the STARTING node, so neither is used for the scale-out and scale-in
    delays. Those come from the cycles that start after round 1 is submitted. If the round-1 gate
    bound was hit (gate-notes.txt in the raw run, or TASK provisioned never 0 before round-1
    submit), round 1's delays are null with the reason; later cycles are listed as usual.

    Invariant of initial_scale_in: observed is True only when provisioned_0_s is reported (a
    number). Every branch that leaves provisioned_0_s null sets observed False, including the
    left-censored branch (left_censored True: released before the collector first saw the fleet)."""
    ev["task_start_mode"] = "starts_at_1"
    ev["task_start_detection"] = start
    r1_submit = _round1_submit(steps)
    ev["round1_submit_utc"] = r1_submit.isoformat() if r1_submit else None
    # Apply-complete proxy: first sample with the TASK fleet AND the scaling compute limits present.
    proxy = None
    for s in samples:
        if s.get("kind") != "sample":
            continue
        has_task = any(f.get("type") == "TASK" for f in s.get("fleets") or [])
        if has_task and s.get("managed_scaling"):
            proxy = S.parse_ts(s.get("t_utc"))
            break
    ev["apply_complete_proxy_utc"] = proxy.isoformat() if proxy else None
    starting = tinst[0] if tinst and (not r1_submit or (S.parse_ts(tinst[0].get("created")) and S.parse_ts(tinst[0].get("created")) < r1_submit)) else None
    ev["starting_task_instance"] = {k: starting.get(k) for k in ("id", "created", "ready", "ended")} if starting else None
    s_end = S.parse_ts(starting.get("ended")) if starting else None
    s_created = S.parse_ts(starting.get("created")) if starting else None
    def first_at(col: str, lower) -> Any:
        return next((S.parse_ts(r["t_utc"]) for r in cap if S.parse_ts(r["t_utc"]) and (lower is None or S.parse_ts(r["t_utc"]) >= lower)
                     and r.get(col) == 0), None)

    # From the proxy on when there is one; without a proxy the TASK samples alone still show the
    # gate outcome (the initial scale-in delay then has no start and is not observed).
    prov0 = first_at("task_provisioned", proxy)
    req0 = first_at("task_requested", proxy)
    task_sampled = any(r.get("task_provisioned") is not None for r in cap)
    tol = dt.timedelta(seconds=float(interval))
    deadline = r1_submit + tol if r1_submit else None
    released_by_samples = bool(prov0) and (deadline is None or prov0 <= deadline)
    notes = read_gate_notes(raw)
    gate: Dict[str, Any] = {"gate_notes_present": notes is not None, "gate_notes_result": (notes or {}).get("result"),
                            "gate_notes_bound": (notes or {}).get("bound"), "gate_notes_parse": (notes or {}).get("parse"),
                            "sample_tolerance_s": float(interval),
                            "samples_task_provisioned_0_utc": prov0.isoformat() if prov0 else None,
                            "samples_released_by_round1_submit_plus_tolerance": released_by_samples if task_sampled and r1_submit else None}
    if notes is not None and notes.get("result") in ("passed", "bound hit"):
        bound_hit: Optional[bool] = notes["result"] == "bound hit"
        gate["source"] = "gate-notes.txt result line (authoritative)"
        gate["reason"] = "gate-notes.txt: " + ("passed" if not bound_hit else "bound hit: " + str(notes.get("bound")))
        gate["samples_agree"] = (released_by_samples == (not bound_hit)) if task_sampled and r1_submit else None
    elif r1_submit is None:
        bound_hit = False
        gate["source"] = "none"
        gate["reason"] = "no round-1 step found: no round-1 gate to evaluate"
    elif not task_sampled:
        bound_hit = None
        gate["source"] = "none"
        gate["reason"] = "gate outcome unknown: no TASK fleet sample and no gate-notes.txt result line"
    else:
        bound_hit = not released_by_samples
        gate["source"] = "samples (no gate-notes.txt result line; tolerance one sample interval)"
        why = (f"TASK provisioned 0 at {prov0.isoformat()}, at or before round-1 submit + {float(interval):g} s" if released_by_samples else
               f"TASK provisioned not 0 by round-1 submit + {float(interval):g} s")
        gate["reason"] = why + ("" if proxy else "; no apply-complete proxy sample (scaling compute limits never seen with the TASK fleet), TASK samples used without it")
    gate["bound_hit"] = bound_hit
    ev["round1_gate"] = gate
    isi: Dict[str, Any] = {"definition": "apply-complete proxy (first sample with the TASK fleet and the scaling compute limits) -> TASK provisioned 0",
                           "left_censored": False}
    if bound_hit is False and r1_submit is not None and proxy and prov0 and not start.get("by_first_sample"):
        # Detected only by a TASK instance created before round 1: the first TASK sample already
        # shows 0, so the release happened before the collector first saw the fleet. No delay is
        # reported, so observed is False (invariant: observed only with provisioned_0_s).
        isi.update(provisioned_0_s=None, requested_0_s=None, starting_instance_end_s=None, observed=False, censored_at_utc=None, left_censored=True,
                   reason="TASK provisioned already 0 at the first TASK sample: released before the collector first saw the fleet (left-censored; no delay)")
    elif bound_hit is False and proxy and prov0:
        # Review finding m-c (human decision): the initial scale-in never includes round-1 time.
        # Each end point counts only if it is at or before round-1 submit itself (not submit plus
        # the sample tolerance: a sample after submit would add up to one interval of round 1 to
        # the delay). A later end point is not observed (null) and the reason names it; the gate
        # outcome is unaffected (round1_gate keeps the tolerance and the samples' view).
        def before_r1(x):
            return bool(x) and (r1_submit is None or x <= r1_submit)
        late = [n for n, x in (("TASK provisioned 0", prov0), ("TASK requested 0", req0), ("starting node end", s_end)) if x and not before_r1(x)]
        isi.update(provisioned_0_s=_secs(proxy, prov0) if before_r1(prov0) else None,
                   requested_0_s=_secs(proxy, req0) if before_r1(req0) else None,
                   starting_instance_end_s=_secs(proxy, s_end) if before_r1(s_end) else None,
                   observed=before_r1(prov0), censored_at_utc=None)
        if late:
            isi["reason"] = ("not observed before round-1 submit (" + r1_submit.isoformat() + "): " + ", ".join(late) +
                             " first seen after it, so that delay would include round-1 time and is null; round-1 gate per " + gate["source"])
    elif bound_hit is False and not proxy:
        isi.update(provisioned_0_s=None, requested_0_s=None, starting_instance_end_s=None, observed=False, censored_at_utc=None,
                   reason="no apply-complete proxy sample (TASK fleet and scaling compute limits never both present): the initial scale-in has no start time")
    elif bound_hit is False:
        isi.update(provisioned_0_s=None, requested_0_s=None, starting_instance_end_s=None, observed=False, censored_at_utc=None,
                   reason="round-1 gate passed per gate-notes.txt, but no sample shows TASK provisioned 0")
    elif bound_hit is None:
        isi.update(provisioned_0_s=None, requested_0_s=None, starting_instance_end_s=None, observed=False, censored_at_utc=None,
                   reason=gate["reason"])
    else:
        isi.update(provisioned_0_s=None, requested_0_s=None, starting_instance_end_s=None, observed=False,
                   censored_at_utc=r1_submit.isoformat() if r1_submit else None,
                   reason="round-1 gate bound hit (" + gate["reason"] + "): starting unit not released before round-1 submit (censored at round-1 submit)")
    isi["starting_instance_lifetime_s"] = _secs(s_created, s_end) if s_created and s_end else None
    ev["initial_scale_in"] = isi
    # Cycles after round-1 submit: each rise of TASK requested, the next fall, the first new task
    # instance created in that window, the first ContainerPending > 0 since the previous boundary.
    cycles = []
    boundary = r1_submit
    others = [i for i in tinst if i is not starting]
    for t_ in ev["transitions"]:
        tt = S.parse_ts(t_["t_utc"])
        if not tt or (boundary and tt < boundary) or (t_["task_requested_to"] or 0) <= (t_["task_requested_from"] or 0):
            continue
        down = next((S.parse_ts(d["t_utc"]) for d in ev["transitions"] if S.parse_ts(d["t_utc"]) and S.parse_ts(d["t_utc"]) > tt
                     and (d["task_requested_to"] or 0) < (d["task_requested_from"] or 0)), None)
        inst = next((i for i in others if S.parse_ts(i.get("created")) and (boundary is None or S.parse_ts(i.get("created")) >= boundary)
                     and (down is None or S.parse_ts(i.get("created")) <= down)), None)
        # The pending signal must fall inside the step that was running when TASK requested rose
        # (the latest step started at or before the rise), and after the previous boundary.
        st_before = [S.parse_ts(s.get("started")) for s in steps if S.parse_ts(s.get("started")) and S.parse_ts(s.get("started")) <= tt]
        lower = max([x for x in (boundary, max(st_before) if st_before else None) if x], default=None)
        pend = next((pt for pt, v in sorted(pending, key=lambda x: x[0]) if v and v > 0 and (lower is None or pt >= lower) and pt <= tt), None)
        ready = S.parse_ts(inst.get("ready")) if inst else None
        ended = S.parse_ts(inst.get("ended")) if inst else None
        h = _holder(steps, ready)
        hold_end = S.parse_ts(h.get("ended")) if h else None
        cycles.append({"up_utc": tt.isoformat(), "down_utc": down.isoformat() if down else None, "task_instance": inst.get("id") if inst else None,
                       "pending_utc": pend.isoformat() if pend else None, "holding_step": h.get("name") if h else None,
                       "scale_out_request_s": _secs(pend, tt), "scale_out_ready_s": _secs(pend, ready),
                       "scale_in_request_s": _secs(hold_end, down) if down and hold_end and down >= hold_end else None,
                       "scale_in_release_s": _secs(hold_end, ended) if ended and hold_end and ended >= hold_end else None})
        boundary = down or tt
    ev["cycles_after_round1_submit"] = cycles
    first = cycles[0] if cycles and bound_hit is False else None
    for k in ("scale_out_request_s", "scale_out_ready_s", "scale_in_request_s", "scale_in_release_s"):
        ev[k] = first.get(k) if first else None
    ev["holding_step"] = first.get("holding_step") if first else None
    ev["scale_out_observed"] = bool(cycles)
    ev["round1_scale_out"] = ("null: round-1 gate bound hit, the starting task node was still present at round-1 submit, so round 1 is not a scale-out test"
                              if bound_hit else
                              ("null: round-1 gate outcome unknown (" + gate["reason"] + ")") if bound_hit is None else
                              ("first cycle after round-1 submit" if cycles else "null: no TASK requested rise after round-1 submit"))
    ev["first_container_pending_utc"] = first.get("pending_utc") if first else None
    ev["notes"] = []
    if not pending:
        ev["notes"].append("ContainerPending not available in cloudwatch-emr.json (metric absent or not collected)")
    ev["notes"].append("version 2: TASK fleet started at 1 unit; the first decrease is the initial scale-in and the first task instance is the starting node; "
                       "the scale-out and scale-in delays use the first cycle after round-1 submit (cycles_after_round1_submit lists every cycle)")
    if bound_hit:
        ev["notes"].append("round-1 gate bound hit: summary delays are null (round 1 is a null scale-out); later cycles are in cycles_after_round1_submit")
    if bound_hit is None:
        ev["notes"].append("round-1 gate outcome unknown: summary delays are null; cycles are in cycles_after_round1_submit")
    if gate.get("samples_agree") is False:
        ev["notes"].append("gate-notes.txt result and the samples disagree (the note is used; both are reported in round1_gate)")
    if notes is not None and notes.get("result") is None:
        ev["notes"].append(f"gate-notes.txt present but its result line could not be used ({notes.get('parse')}); outcome inferred from the samples")
    if not cycles:
        ev["notes"].append("TASK requested capacity never rose after round-1 submit: no scale-out observed")
    if r1_submit is None:
        ev["notes"].append("no round-1 step found: cycles counted from the start of the samples")
    return ev


def scaling_events(cap: List[Dict[str, Any]], instances: List[Dict[str, Any]], fleets: List[Dict[str, Any]], steps: List[Dict[str, Any]], cw: Any,
                   samples: Optional[List[Dict[str, Any]]] = None, raw: Optional[Path] = None, interval: float = 30.0) -> Dict[str, Any]:
    ev: Dict[str, Any] = {"transitions": []}
    prev = None
    for r in cap:
        cur = r.get("task_requested")
        if cur is not None and prev is not None and cur != prev:
            ev["transitions"].append({"t_utc": r["t_utc"], "task_requested_from": prev, "task_requested_to": cur})
        if cur is not None:
            prev = cur
    task_ids = {f.get("id") for f in fleets if f.get("type") == "TASK"}
    tinst = sorted([i for i in instances if i.get("fleet") in task_ids], key=lambda i: str(i.get("created")))
    ev["task_instances"] = [{k: i.get(k) for k in ("id", "type", "market", "state", "created", "ready", "ended")} for i in tinst]
    pending = []
    for res in (cw or {}).get("results", []):
        if res.get("label") == "ContainerPending.Maximum":
            pending = [(S.parse_ts(p["t"]), p["v"]) for p in res.get("points", [])]
    first_pending = next((t for t, v in sorted(pending, key=lambda x: x[0]) if v and v > 0), None)
    ev["first_container_pending_utc"] = first_pending.isoformat() if first_pending else None
    start = task_starts_at_one(cap, tinst, steps)
    if start["starts_at_one"]:
        return scaling_events_start1(cap, tinst, steps, pending, ev, samples or [], raw, start, interval)
    ev["task_start_mode"] = "starts_at_0"
    up = next((S.parse_ts(t["t_utc"]) for t in ev["transitions"] if (t["task_requested_to"] or 0) > (t["task_requested_from"] or 0)), None)
    down = next((S.parse_ts(t["t_utc"]) for t in ev["transitions"] if (t["task_requested_to"] or 0) < (t["task_requested_from"] or 0)), None)
    ready = S.parse_ts(tinst[0].get("ready")) if tinst else None
    ended = S.parse_ts(tinst[0].get("ended")) if tinst else None
    ev["scale_out_request_s"] = _secs(first_pending, up)
    ev["scale_out_ready_s"] = _secs(first_pending, ready)
    # The step that held the task node: the one running when the node became ready, else the
    # first step that ended after that moment.
    holder = None
    if ready:
        timed = [(S.parse_ts(s.get("started")), S.parse_ts(s.get("ended")), s) for s in steps]
        timed = sorted([x for x in timed if x[0] and x[1]], key=lambda x: x[0])
        holder = next((s for st, en, s in timed if st <= ready <= en), None)
        if holder is None:
            holder = next((s for st, en, s in timed if en >= ready), None)
    hold_end = S.parse_ts(holder.get("ended")) if holder else None
    ev["holding_step"] = holder.get("name") if holder else None
    ev["scale_in_request_s"] = _secs(hold_end, down) if down and hold_end and down >= hold_end else None
    ev["scale_in_release_s"] = _secs(hold_end, ended) if ended and hold_end and ended >= hold_end else None
    ev["scale_out_observed"] = bool(up)
    ev["notes"] = []
    if not pending:
        ev["notes"].append("ContainerPending not available in cloudwatch-emr.json (metric absent or not collected)")
    if not up:
        ev["notes"].append("TASK requested capacity never rose above 0: no scale-out observed")
    if len(ev["transitions"]) > 2:
        ev["notes"].append(f"{len(ev['transitions'])} TASK capacity transitions: more than one scale cycle (first cycle used for the delays)")
    return ev


def round_metrics(raw: Path, steps: List[Dict[str, Any]]) -> List[Dict[str, Any]]:
    rows = []
    ev_root = raw / "evidence"
    attempts = sorted(p.name for p in ev_root.iterdir() if p.is_dir()) if ev_root.exists() else []
    task_fail = eventlog_failures(raw, steps)
    log_fail = steplog_failures(raw, steps)
    for att in attempts:
        for rd in ROUNDS:
            d = ev_root / att / rd
            mf, smf = d / "run-manifest.json", d / "stage-metrics.tsv"
            step = next((s for s in steps if str(s.get("name", "")).endswith(f"-{att}-{rd}")), None)
            if not mf.exists() and step is None:
                continue
            row: Dict[str, Any] = {"attempt": att, "round": rd, "step_state": step.get("state") if step else None,
                                   "step_duration_s": _secs(S.parse_ts(step.get("started")), S.parse_ts(step.get("ended"))) if step else None}
            sargs = (step or {}).get("args") or []
            row["num_executors"] = int(sargs[sargs.index("--num-executors") + 1]) if "--num-executors" in sargs[:-1] else None
            j = None
            if mf.exists():
                try:
                    j = json.loads(mf.read_text(encoding="utf-8"))
                    if not isinstance(j, dict):
                        raise ValueError("not an object")
                except (ValueError, UnicodeDecodeError):
                    j = None
                    row["status"] = "UNREADABLE run-manifest.json"
                    UNREADABLE.append(str(mf.relative_to(raw)))
            if j is not None:
                c = j.get("counts") or {}
                row.update(status=j.get("status"), run_id=j.get("runId"), config_hash=j.get("configHash"),
                           runtime_s=_secs(S.parse_ts(j.get("startedAt")), S.parse_ts(j.get("finishedAt"))),
                           shuffle_read_bytes=_num(j.get("totalShuffleReadBytes")), shuffle_write_bytes=_num(j.get("totalShuffleWriteBytes")),
                           longest_stage_ms=_num(j.get("longestStageMs")),
                           input_records_recount=_num(c.get("provenance.inputRecordCountRecount")))
                dec = [_num(v) for k, v in c.items() if k.startswith("input.") and _num(v) is not None]
                row["input_records_decoded_sum"] = sum(dec) if dec else None
                trows = [_num((v or {}).get("rows")) for k, v in c.items() if k.startswith("table.") and isinstance(v, dict)]
                erows = [_num((v or {}).get("rows")) for k, v in c.items() if k.startswith("export.") and isinstance(v, dict)]
                row["output_records_tables"] = sum(x for x in trows if x is not None) if trows else None
                row["output_tables"] = len(trows)
                row["output_records_export"] = sum(x for x in erows if x is not None) if erows else None
            if smf.exists():
                try:
                    with open(smf, encoding="utf-8") as f:
                        rd_ = csv.DictReader(f, delimiter="\t")
                        st = list(rd_)
                        need = {"stageId", "attempt", "tasks", "succeeded", "shuffleReadBytes", "shuffleWriteBytes", "diskSpillBytes", "memorySpillBytes"}
                        if not need.issubset(set(rd_.fieldnames or [])):
                            raise ValueError("stage-metrics.tsv header lacks the expected columns")
                    row.update(stages=len(st), tasks=sum(int(r["tasks"]) for r in st),
                               failed_stages=sum(1 for r in st if r.get("succeeded") != "true"),
                               stage_reattempts=sum(1 for r in st if int(r.get("attempt") or 0) > 0),
                               stage_shuffle_read_bytes=sum(int(r["shuffleReadBytes"]) for r in st),
                               stage_shuffle_write_bytes=sum(int(r["shuffleWriteBytes"]) for r in st),
                               disk_spill_bytes=sum(int(r["diskSpillBytes"]) for r in st),
                               memory_spill_bytes=sum(int(r["memorySpillBytes"]) for r in st))
                except (KeyError, ValueError, TypeError, UnicodeDecodeError):
                    row["stage_metrics"] = "UNREADABLE stage-metrics.tsv"
                    UNREADABLE.append(str(smf.relative_to(raw)))
            key = step.get("id") if step else None
            if key and key in task_fail:
                row.update(task_failures=task_fail[key]["failed"], task_reattempts=task_fail[key]["reattempts"], task_failure_source="event log")
            elif key and key in log_fail:
                row.update(task_failures=log_fail[key], task_reattempts=None, task_failure_source="step log lines (Lost task / ExecutorLostFailure / Container killed)")
            else:
                row.update(task_failures=None, task_reattempts=None, task_failure_source="not available")
            rows.append(row)
    return rows


def eventlog_failures(raw: Path, steps: List[Dict[str, Any]]) -> Dict[str, Dict[str, int]]:
    out: Dict[str, Dict[str, int]] = {}
    for p in sorted((raw / "evidence").glob("*/eventlogs/**/*")) if (raw / "evidence").exists() else []:
        if not p.is_file():
            continue
        failed = reatt = 0
        app_start = None
        opener = gzip.open if p.suffix == ".gz" else open
        try:
            with opener(p, "rt", encoding="utf-8", errors="replace") as f:
                for line in f:
                    try:
                        e = json.loads(line)
                    except ValueError:
                        continue
                    if not isinstance(e, dict):
                        continue
                    if e.get("Event") == "SparkListenerApplicationStart":
                        app_start = e.get("Timestamp")
                    elif e.get("Event") == "SparkListenerTaskEnd":
                        ti = e.get("Task Info") or {}
                        failed += 1 if ti.get("Failed") else 0
                        reatt += 1 if (ti.get("Attempt") or 0) > 0 else 0
        except (OSError, EOFError):
            UNREADABLE.append(str(p.relative_to(raw)))
            continue
        if app_start is None:
            UNREADABLE.append(str(p.relative_to(raw)) + " (no SparkListenerApplicationStart)")
            continue
        t = dt.datetime.fromtimestamp(app_start / 1000.0, dt.timezone.utc)
        for s in steps:
            st, en = S.parse_ts(s.get("started")), S.parse_ts(s.get("ended"))
            if st and en and st <= t <= en:
                agg = out.setdefault(s["id"], {"failed": 0, "reattempts": 0})
                agg["failed"] += failed
                agg["reattempts"] += reatt
    return out


def steplog_failures(raw: Path, steps: List[Dict[str, Any]]) -> Dict[str, int]:
    out: Dict[str, int] = {}
    for s in steps:
        n, seen = 0, False
        for name in ("stderr.gz", "stdout.gz"):
            p = raw / "step-logs" / str(s.get("id")) / name
            if p.exists():
                try:
                    with gzip.open(p, "rt", encoding="utf-8", errors="replace") as f:
                        for line in f:
                            if "Lost task" in line or "ExecutorLostFailure" in line or "Container killed" in line:
                                n += 1
                    seen = True
                except (OSError, EOFError):
                    UNREADABLE.append(str(p.relative_to(raw)))  # reported in summary.json, never a silent zero
        if seen:
            out[s["id"]] = n
    return out


def cost_estimate(instances: List[Dict[str, Any]], prices: Dict[str, Any], obs_end, worker_fleets: set) -> Dict[str, Any]:
    per = []
    total = 0.0
    worker_h = 0.0
    unpriced = []
    first, last = None, None
    for i in instances:
        c = S.parse_ts(i.get("created"))
        e = S.parse_ts(i.get("ended")) or obs_end
        if not c or not e:
            continue
        h = (e - c).total_seconds() / 3600.0
        pr = prices.get("instance", {}).get(i.get("type") or "")
        usd = h * pr if pr is not None else None
        if pr is None:
            unpriced.append(i.get("type"))
        per.append({"id": i.get("id"), "type": i.get("type"), "hours": round(h, 3), "usd_estimate": round(usd, 3) if usd is not None else None})
        total += usd or 0.0
        if i.get("fleet") in worker_fleets:
            worker_h += h
        first = c if first is None or c < first else first
        last = e if last is None or e > last else last
    # EBS: every core and task node carries one ebs_worker_gb gp3 volume (emr_worker_ebs_size_gb).
    ebs = worker_h * float(prices.get("ebs_worker_gb", 0)) * float(prices.get("ebs_usd_per_gb_hour", 0))
    nat_h = (last - first).total_seconds() / 3600.0 if first and last else 0.0
    nat = nat_h * float(prices.get("nat_usd_per_hour", 0))
    # EMR-created service VPC endpoint: billed from cluster creation until the human deletes it; the
    # deletion time is not observed, so an assumed delay after the cluster ends is added (estimate).
    vpce_h = nat_h + float(prices.get("vpce_assumed_extra_hours_after_end", 0)) if first and last else 0.0
    vpce = vpce_h * float(prices.get("vpce_usd_per_hour", 0))
    return {
        "vpce_usd": round(vpce, 3),
        "vpce_hours_assumed": round(vpce_h, 3),
        "unpriced_instance_types": sorted(set(t for t in unpriced if t)),"label": "ESTIMATE from assumed list prices, not a bill", "instances": per, "instances_usd": round(total, 3),
            "ebs_usd": round(ebs, 3), "nat_usd": round(nat, 3), "total_usd": round(total + ebs + nat + vpce, 3), "prices_used": prices,
            "nat_note": "NAT keeps running for the dev service (human decision); counted here as the share during the cluster's life"}


def derive(raw: Path, out: Path) -> Dict[str, Any]:
    meta = S.read_json(raw / "run-meta.json") or {}
    outcome = S.read_json(raw / "outcome.json") or {}
    samples = S.read_jsonl(raw / "samples.jsonl")
    gaps = S.read_jsonl(raw / "gaps.jsonl")
    cw = S.read_json(raw / "cloudwatch-emr.json")
    avail = S.read_json(raw / "available-metrics.json")
    last = next((s for s in reversed(samples) if s.get("kind") == "sample"), {})
    instances = S.read_json(raw / "final-instances.json")
    if not isinstance(instances, list):
        instances = last.get("instances") or []
    fleets = S.read_json(raw / "final-fleets.json")
    if not isinstance(fleets, list):
        fleets = last.get("fleets") or []
    steps = S.read_json(raw / "final-steps.json")
    if not isinstance(steps, list):
        steps = last.get("steps") or []
    UNREADABLE.clear()
    cap = capacity_rows(samples)
    interval = _num((meta.get("parameters") or {}).get("sample_interval_seconds")) or 30.0  # gate tolerance: one sample interval
    ev = scaling_events(cap, instances, fleets, steps, cw, samples, raw, interval)
    rounds = round_metrics(raw, steps)
    ref = (meta.get("parameters") or {}).get("phase6_emr_reference") or {}
    for r in rounds:
        rr = (ref.get("rounds") or {}).get(r["round"])
        if not rr:
            continue
        for k_ref, k in (("runtime_s", "runtime_s"), ("shuffle_read_bytes", "shuffle_read_bytes"), ("shuffle_write_bytes", "shuffle_write_bytes")):
            if r.get(k) is not None and rr.get(k_ref):
                r[f"{k}_ratio_vs_phase6"] = round(r[k] / float(rr[k_ref]), 3)
        if r["round"] == "round-1" and ref.get("round1_config_hash") and r.get("config_hash"):
            r["config_hash_equals_phase6"] = r["config_hash"] == ref["round1_config_hash"]
    obs_end = S.parse_ts(outcome.get("ended_utc")) or (S.parse_ts(cap[-1]["t_utc"]) if cap else None)
    prices = (meta.get("parameters") or {}).get("price_estimates_usd_per_hour") or {}
    cost = cost_estimate(instances, prices, obs_end, {f.get("id") for f in fleets if f.get("type") in ("CORE", "TASK")})
    # Compare against the ceiling the run was approved with (run-meta.json copies the manifest's
    # resource_limits), so a later manifest change cannot move the goalposts of an old run.
    ceiling = (meta.get("resource_limits") or {}).get("cost_ceiling_usd")
    cost["ceiling_usd"] = ceiling
    cost["within_ceiling"] = (cost["total_usd"] <= float(ceiling)) if ceiling is not None else None
    complete = [r for r in rounds if r.get("status") == "COMPLETE"]
    attempts_seen = sorted({r["attempt"] for r in rounds}) or ["a01"]
    ne = sorted({r["num_executors"] for r in rounds if r.get("num_executors") is not None})
    totals = {
        "rounds_expected": ROUNDS,
        "rounds_missing_or_incomplete": {att: [rd for rd in ROUNDS if not any(r["attempt"] == att and r["round"] == rd and r.get("status") == "COMPLETE" for r in rounds)]
                                         for att in attempts_seen},
        "num_executors_by_round": ne,
        "num_executors_changed_mid_run": len(ne) > 1,
        "rounds_complete": len(complete),
        "rounds_seen": len(rounds),
        "attempts": sorted({r["attempt"] for r in rounds}),
        "runtime_s_sum": round(sum(r.get("runtime_s") or 0 for r in complete), 1),
        "step_duration_s_sum": round(sum(r.get("step_duration_s") or 0 for r in rounds), 1),
        "shuffle_read_bytes_sum": sum(r.get("shuffle_read_bytes") or 0 for r in complete),
        "shuffle_write_bytes_sum": sum(r.get("shuffle_write_bytes") or 0 for r in complete),
        "failed_steps": [s.get("name") for s in steps if s.get("state") in ("FAILED", "CANCELLED", "INTERRUPTED")],
        "cluster_wall_s": _secs(S.parse_ts((S.read_json(raw / "final-cluster.json") or {}).get("created")), S.parse_ts((S.read_json(raw / "final-cluster.json") or {}).get("ended"))),
    }
    S.make_out_dir(out)
    S.write_csv(out / "capacity.csv", cap, ["t_utc", "seq", "cluster_state", "master_requested", "master_provisioned", "master_running",
                                             "core_requested", "core_provisioned", "core_running", "task_requested", "task_provisioned", "task_running", "errors"])
    rcols = ["attempt", "round", "step_state", "status", "num_executors", "runtime_s", "step_duration_s", "input_records_recount", "input_records_decoded_sum",
             "output_tables", "output_records_tables", "output_records_export", "stages", "tasks", "failed_stages", "stage_reattempts",
             "task_failures", "task_reattempts", "task_failure_source", "shuffle_read_bytes", "shuffle_write_bytes", "disk_spill_bytes",
             "memory_spill_bytes", "longest_stage_ms", "runtime_s_ratio_vs_phase6", "shuffle_read_bytes_ratio_vs_phase6",
             "shuffle_write_bytes_ratio_vs_phase6", "config_hash_equals_phase6", "run_id", "config_hash"]
    S.write_csv(out / "rounds.csv", rounds, rcols)
    S.write_json(out / "scaling-events.json", ev)
    summary = {
        "schema": "scholarchain-derived-emr-run.v1",
        "experiment_id": meta.get("experiment_id"),
        "git_commit_under_test": meta.get("git_commit_under_test"),
        "raw_dir": S.raw_label(raw),
        "analysis_code": S.analysis_provenance(),
        "inputs": S.inputs_manifest(raw),
        "collector_outcome": outcome,
        "gaps": {"count": len(gaps), "by_kind": {k: sum(1 for g in gaps if g.get("kind") == k) for k in sorted({g.get("kind") for g in gaps})}},
        "available_metrics": (avail or {}).get("metric_names"),
        "requested_metrics_not_available": (cw or {}).get("requested_not_available"),
        "steps": step_table(steps),
        "rounds": rounds,
        "totals": totals,
        "scaling": ev,
        "cost_estimate": cost,
        "unreadable_raw_files": list(UNREADABLE),
    }
    S.write_json(out / "summary.json", summary)
    md = "Derived from " + S.raw_label(raw) + " by experiments/analysis/derive_emr_run.py; " + S.prov_line() + "\n\n"
    md += "Rounds\n\n" + S.md_table(rounds, ["attempt", "round", "status", "runtime_s", "step_duration_s", "input_records_recount", "output_records_tables",
                                               "stages", "tasks", "failed_stages", "task_failures", "shuffle_read_bytes", "shuffle_write_bytes"])
    md += "\nSteps\n\n" + S.md_table(step_table(steps), ["name", "state", "duration_s", "failure"])
    md += "\nScaling\n\n" + S.md_table([{"event": k, "value": v} for k, v in ev.items() if not isinstance(v, (list, dict))], ["event", "value"])
    md += "\nCost (ESTIMATE)\n\n" + S.md_table([{k: cost[k] for k in ("instances_usd", "ebs_usd", "nat_usd", "vpce_usd", "total_usd", "ceiling_usd", "within_ceiling")}],
                                               ["instances_usd", "ebs_usd", "nat_usd", "vpce_usd", "total_usd", "ceiling_usd", "within_ceiling"])
    md += f"\nGaps: {summary['gaps']}\n"
    S.write_text(out / "tables.md", md)
    try:
        import matplotlib  # type: ignore

        matplotlib.use("Agg")
        import matplotlib.pyplot as plt  # type: ignore

        ts = [S.parse_ts(r["t_utc"]) for r in cap]
        fig, ax = plt.subplots(figsize=(9, 4))
        for col in ("core_provisioned", "task_requested", "task_provisioned", "task_running"):
            ax.step(ts, [r.get(col) for r in cap], where="post", label=col)
        ax.set_ylabel("units / instances")
        ax2 = ax.twinx()
        for res in (cw or {}).get("results", []):
            if res.get("label") == "ContainerPending.Maximum":
                ax2.plot([S.parse_ts(p["t"]) for p in res["points"]], [p["v"] for p in res["points"]], color="grey", linestyle=":", label="ContainerPending")
        ax2.set_ylabel("pending containers")
        ax.legend(loc="upper left")
        fig.tight_layout()
        fig.savefig(out / "capacity.png")
    except ImportError:
        S.write_text(out / "capacity.png.skipped", "matplotlib is not installed; no plot was drawn.\n")
    S.finalize_derived(out, "experiments/analysis/derive_emr_run.py", raw)
    return summary


def self_test() -> int:
    """Arithmetic and parsing checks on a SYNTHETIC fixture (temporary directory, deleted)."""
    with tempfile.TemporaryDirectory() as td:
        raw = Path(td) / "raw"
        raw.mkdir()

        def t(m, s=0):
            return "2000-01-01T00:%02d:%02d.000Z" % (m, s)

        fleets_base = [{"id": "f-core", "type": "CORE", "target_on_demand": 2, "provisioned_on_demand": 2}]
        samples = []
        for minute in range(0, 40):
            task_req = 1 if 10 <= minute < 30 else 0
            task_prov = 1 if 13 <= minute < 31 else 0
            fl = fleets_base + [{"id": "f-task", "type": "TASK", "target_on_demand": task_req, "provisioned_on_demand": task_prov}]
            inst = [{"id": "ci-1", "fleet": "f-core", "state": "RUNNING"}, {"id": "ci-2", "fleet": "f-core", "state": "RUNNING"}]
            if 14 <= minute < 31:
                inst.append({"id": "ci-t", "fleet": "f-task", "state": "RUNNING"})
            samples.append({"kind": "sample", "seq": minute + 1, "t_utc": t(minute), "cluster_view": {"state": "RUNNING"}, "fleets": fl, "instances": inst})
        (raw / "samples.jsonl").write_text("".join(json.dumps(s) + "\n" for s in samples))
        (raw / "gaps.jsonl").write_text(json.dumps({"kind": "late_sample"}) + "\n")
        steps = [{"id": "s-1", "name": "exp-run-a01-round-1", "state": "COMPLETED", "created": t(5), "started": t(6), "ended": t(25),
                  "args": ["spark-submit", "--num-executors", "6", "--class", "x"]},
                 {"id": "s-2", "name": "exp-run-a01-round-2", "state": "FAILED", "created": t(26), "started": t(26), "ended": t(27), "failure": {"Reason": "x"},
                  "args": ["spark-submit", "--num-executors", "5", "--class", "x"]}]
        (raw / "final-steps.json").write_text(json.dumps(steps))
        (raw / "final-fleets.json").write_text(json.dumps(samples[-1]["fleets"]))
        inst = [{"id": "ci-p", "type": "m5.xlarge", "created": t(0), "ended": t(40)},
                {"id": "ci-1", "fleet": "f-core", "type": "m5.2xlarge", "created": t(0), "ended": t(40)},
                {"id": "ci-t", "fleet": "f-task", "type": "m5.2xlarge", "created": t(12), "ready": t(14), "ended": t(31)}]
        (raw / "final-instances.json").write_text(json.dumps(inst))
        (raw / "final-cluster.json").write_text(json.dumps({"created": t(0), "ended": t(40)}))
        (raw / "cloudwatch-emr.json").write_text(json.dumps({"results": [{"label": "ContainerPending.Maximum", "points": [{"t": t(8), "v": 0}, {"t": t(9), "v": 2}, {"t": t(15), "v": 0}]}]}))
        (raw / "run-meta.json").write_text(json.dumps({"experiment_id": "synthetic", "resource_limits": {"cost_ceiling_usd": 0.5}, "parameters": {"price_estimates_usd_per_hour": {
            "instance": {"m5.xlarge": 0.24, "m5.2xlarge": 0.48}, "primary_type": "m5.xlarge", "ebs_worker_gb": 0, "ebs_usd_per_gb_hour": 0, "nat_usd_per_hour": 0.0}}}))
        (raw / "outcome.json").write_text(json.dumps({"outcome": "collected", "ended_utc": t(40)}))
        d = raw / "evidence" / "a01" / "round-1"
        d.mkdir(parents=True)
        (d / "run-manifest.json").write_text(json.dumps({"status": "COMPLETE", "runId": "run:" + "0" * 32, "startedAt": t(6, 30), "finishedAt": t(24, 30),
            "totalShuffleReadBytes": "100", "totalShuffleWriteBytes": 90, "counts": {"provenance.inputRecordCountRecount": 12, "input.a.decoded": "5",
            "input.b.rows": 7, "table.x": {"rows": 3}, "table.y": {"rows": 4}}}))
        (d / "stage-metrics.tsv").write_text("stageId\tattempt\tstep\tname\ttasks\tdurationMs\tsucceeded\tinputBytes\tinputRecords\tshuffleReadBytes\tshuffleReadRecords\tshuffleWriteBytes\tshuffleWriteRecords\toutputBytes\tmemorySpillBytes\tdiskSpillBytes\n"
                                             "0\t0\ts\tn\t9\t10\ttrue\t0\t0\t50\t0\t40\t0\t0\t0\t0\n1\t1\ts\tn\t4\t10\tfalse\t0\t0\t50\t0\t50\t0\t0\t1\t2\n")
        sl = raw / "step-logs" / "s-1"
        sl.mkdir(parents=True)
        with gzip.open(sl / "stderr.gz", "wt") as f:
            f.write("WARN TaskSetManager: Lost task 1.0 in stage 3.0\nINFO ok\nERROR ExecutorLostFailure (executor 2 exited)\n")
        s = derive(raw, Path(td) / "derived")
        ev, r1 = s["scaling"], s["rounds"][0]
        cost = s["cost_estimate"]
        checks = [
            (ev["scale_out_request_s"] == 60.0, f"scale-out request: pending at 00:09, TASK requested at 00:10 -> 60 s (got {ev['scale_out_request_s']})"),
            (ev["scale_out_ready_s"] == 300.0, f"scale-out ready: 00:09 -> instance ready 00:14 = 300 s (got {ev['scale_out_ready_s']})"),
            (ev["holding_step"] == "exp-run-a01-round-1", "holding step is round-1"),
            (ev["scale_in_request_s"] == 300.0, f"scale-in request: step end 00:25 -> requested 0 at 00:30 = 300 s (got {ev['scale_in_request_s']})"),
            (ev["scale_in_release_s"] == 360.0, f"scale-in release: 00:25 -> instance ended 00:31 = 360 s (got {ev['scale_in_release_s']})"),
            (r1["runtime_s"] == 1080.0 and r1["input_records_recount"] == 12 and r1["input_records_decoded_sum"] == 12.0, "round runtime and input records"),
            (r1["output_records_tables"] == 7 and r1["output_tables"] == 2, "output records from table.* rows"),
            (r1["stages"] == 2 and r1["tasks"] == 13 and r1["failed_stages"] == 1 and r1["stage_reattempts"] == 1, "stage counts, failures, re-attempts"),
            (r1["task_failures"] == 2 and r1["task_failure_source"].startswith("step log"), "task failures from step log lines"),
            (s["rounds"][1]["round"] == "round-2" and s["rounds"][1]["step_state"] == "FAILED", "failed round-2 step reported (no manifest)"),
            (s["totals"]["failed_steps"] == ["exp-run-a01-round-2"], "failed steps listed"),
            (abs(cost["instances_usd"] - round((40 / 60) * 0.24 + (40 / 60) * 0.48 + (19 / 60) * 0.48, 3)) < 0.002, f"cost estimate arithmetic ({cost['instances_usd']})"),
            (cost["ceiling_usd"] == 0.5 and cost["within_ceiling"] is False, "cost compared with the run's own ceiling (0.632 > 0.5 -> not within)"),
            (s["gaps"]["count"] == 1, "gaps counted"),
            (s["totals"]["rounds_missing_or_incomplete"] == {"a01": ["round-2", "round-2-flagged", "round-3", "round-4"]}, "all five rounds expected, round-2-flagged included; missing ones listed"),
            (r1["num_executors"] == 6 and s["totals"]["num_executors_changed_mid_run"] is True, "executor count read per round; a mid-run change is flagged"),
        ]
        for ok, m in checks:
            print(("PASS " if ok else "FAIL ") + m)
        return 0 if all(ok for ok, _ in checks) else 1


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--raw")
    ap.add_argument("--out")
    ap.add_argument("--self-test", action="store_true")
    a = ap.parse_args()
    if a.self_test:
        return self_test()
    if not a.raw:
        ap.error("--raw is required")
    raw = (S.REPO / a.raw) if not Path(a.raw).is_absolute() else Path(a.raw)
    out = Path(a.out) if a.out else S.default_out(raw)  # data root before publish, repository after
    derive(raw, out)
    print(f"derived: {out}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
