#!/usr/bin/env python3
"""Experiment E: retrieval modes (graph-only, vector-only; fused is computed after the run).
Owner: experiment-engineer.

Run ONLY by a human, in the Neptune window, before any scaling apply.
  Full run, through the approved runner:
    scripts/run-experiment.sh --manifest experiments/manifests/e-retrieval-modes-dev.json --mode run
  Probe only (the window runbook's first live step), run directly because the runner runs the
  manifest's command verbatim and cannot add a flag:
    SCHOLARCHAIN_EXPERIMENT_OUTPUT=<data root>/experiments/e-retrieval-modes-dev/<UTC stamp>-probe/output experiments/retrieval-modes/run.py --manifest experiments/manifests/e-retrieval-modes-dev.json --probe-only
    It passes the same validation, refusal and approval gates as a full run. Then the same
    preflight (including the parameterised neighbors precheck, exit 3), the permission check
    (exit 5), the citable-ID probe (exit 4) and the mapping check (exit 6) as a full run. On
    success it exits 0 with outcome probe_only_ok and makes no per-question call; the raw run
    directory is written as for a full run and kept as evidence. The runner's wall-clock kill,
    run.json and stdout.log do not apply to a direct run.
Offline check (no network, no git, writes nothing, no approval gate): run.py --manifest <manifest> --validate-only

Approval gates (approval_gates), for every network run, full or probe-only, direct or under the
runner: run.py's own copy of the runner's checks (clean tree, manifest and run.py committed and
executable, git_commit_under_test an ancestor with production paths unchanged, dataset manifest
version, approval block, pinned experiment code and manifest body unchanged since approved_commit,
no placeholder, cost_approved). The runner sets environment markers (SCHOLARCHAIN_EXPERIMENT_OUTPUT,
_ID, _SEED), but anyone can export them, so run.py never trusts them to skip the gates. A refusal is
exit 3 before the raw run exists, with no call made. Under the runner the checks have already passed
on the same clean tree (__pycache__/ is git-ignored), so they pass again.

All collection code lives in this one file (the runner pins command[0] only; the question set is
pinned by parameters.question_set_sha256, which the manifest body carries). Stdlib only, Python 3.9+.

Per in-scope question of the benchmark (types collaborator, community, topic, institution; path,
metric and abstention items are out of E's retrieval scoring and are never sent), in file order:
  graph   GET /v1/graph/nodes/{seed}/neighbors?edgeType=COAUTHORED_WITH&depth=1&limit=<l>[&window=<w>]
          for a res: seed whose modes include graph or fused (never a cursor). A topic: or inst:
          seed is recorded as not_applicable without a request. A failure (transport error,
          non-200, malformed body) is a results row, never a crash.
  vector  one Voyage query embedding (the service's request shape) and one S3 Vectors QueryVectors
          through this file's own wrapper (QueryVectors only; it refuses every other operation).
          Index per type: collaborator, institution -> researcher-profile-v1; topic ->
          paper-abstract-v1; community -> collaboration-community-v1 only if the probe's hits carry
          researcher IDs (metadata.researcherId), else researcher-profile-v1, with the reason
          recorded in probe.json. top_k <= 30 everywhere; a larger value is refused.

Before the questions, the probe runs in three steps.
  1. Permissions, FIRST: per needed index, GetIndex and one QueryVectors with returnMetadata
     (top_k 1, a fixed unit vector, no paid call). The operator profile needs s3vectors:GetIndex,
     s3vectors:QueryVectors and s3vectors:GetVectors (GetVectors because returnMetadata is
     requested). A 403 / AccessDeniedException on any of them, for any index including
     collaboration-community-v1, STOPS the run (outcome stopped_permission_denied, exit 5), with a
     one-line message naming the failing operation and the three permissions. No retry, no
     request without returnMetadata, no community fallback. A non-403 GetIndex failure (or a wrong
     dimension or metric) is recorded and never skips that index's QueryVectors permission check;
     after all indexes are checked it is precondition_failed (exit 3) on a required index. Window
     rule (human): on any 403 the operator stops, keeps the run as evidence and goes to teardown;
     IAM is changed only after the window, never live during it.
  2. Citable IDs: one embedding of the first in-scope question and one query per needed index; if
     researcher-profile-v1 or paper-abstract-v1 (when needed) returns no hit with a citable
     res:/work: ID, the run STOPS (outcome stopped_probe_no_citable_id, exit 4).
  A 403 / AccessDenied from S3 Vectors ANYWHERE (step 1 GetIndex or QueryVectors on any index,
  step 2 on any index including the community probe, or a per-question QueryVectors) ends the run
  at once with stopped_permission_denied, exit 5: no further call, no retry, never a community
  fallback, never exit 4, never an error row. outcome.json records failing_operation, index,
  where (probe step 1, probe step 2, question <id>) and question_id; probe.json and SHA256SUMS
  are written.
  3. Mapping: for each distinct citable res: ID in the step-2 probe hits (no extra QueryVectors;
     at most probe_top_k per res:-bearing probe index, 10 for benchmark-v1), one
     GET /v1/graph/nodes/{id}, one attempt (sc_exp.Api has no retry and run.py adds none, the
     same policy as every other graph request here). 200 means mapped. Each result (id,
     http_status, mapped, kind) is written to probe.json mapping_check. Any unmapped ID (404, any
     other non-200, a 5xx or transport failure of the graph route, or a check the graph cap or the
     consecutive-failure rule left not run) STOPS the run (outcome stopped_probe_unmapped_ids,
     exit 6) before any per-question call, with a one-line message naming the IDs checked, the IDs
     mapped and the first unmapped ID. A 5xx or timeout is recorded with graph_route_failure true,
     so the result separates "not in the graph" from "the route failed"; the exit code is the same
     because either way the run cannot show that its hits resolve. work: IDs are NOT requested:
     the v1 node route reads researcher nodes only (modules/services/.../GraphService.scala
     parseResearcher answers a work: ID with 422 GRAPH_QUERY_UNSUPPORTED), so they are recorded
     as not_checkable with that reason and never stop the run.

Raw (create-only, in the runner's data root; published later by publish_raw.py): run-meta.json,
preflight.json, e-preflight.json, probe.json, graph.jsonl, embeddings.jsonl, vectors.jsonl,
cloudwatch.json, outcome.json, redaction-manifest.json, SHA256SUMS (a probe-only run or a probe
stop has no graph.jsonl, embeddings.jsonl or vectors.jsonl). Every hex-bearing field is one the
existing experiments/collectors/hex_allowlist.py allows: StableIds (res:, work:, topic:, inst:,
edge:, vec:), hmac-sha256:<64 hex> under the data-root key (embeddings, bucket), the
manifest_sha256 of run-meta.json, and commit SHAs. The mapping check adds only StableIds
(mapping_check.checks[].id, not_checkable[].id, first_unmapped in probe.json and outcome.json),
integers, booleans, short enum tokens (kind), the error code through clean_text and the node
schemaVersion through safe_id; the node body itself (displayName, communityId, sourceRunId, links)
is never written. The approval gates write nothing (they refuse before the raw run). Graph rows
keep joint_publication_count from items[].edge.jointPublicationCount, the field the service writes
(GraphService.Neighbor.toJson; examples/graph-neighbors.json); null only when it is absent. The
m3 outcome adds exception_type (a class-name token through safe_id), message (redact, then
safe_text) and stage (a fixed token).
Free text is masked with hex_allowlist.safe_text. No embedding vector, no plain hash of one, no
bucket name, no textUri, textSha256 or runId is written.

Exit codes:
  0  completed, or probe_only_ok in --probe-only (failures inside the run are results rows)
  2  usage error (argparse), for example --probe-only with --validate-only; no raw run
  3  refused (validation or approval gates; no raw run) or precondition_failed (no paid call)
  4  stopped_probe_no_citable_id or stopped_probe_failed (probe step 2), or interrupted
  5  stopped_permission_denied: a 403 from S3 Vectors anywhere in the probe or the run
  6  stopped_probe_unmapped_ids (probe step 3; no per-question call)
  7  failed_exception: any other exception after the raw run exists; outcome.json carries
     exception_type, message (redacted, hex-masked) and stage; SHA256SUMS is written; no
     cloudwatch.json. Distinct from 4 so that a code fault is never read as a probe stop or an
     interrupt.
  Order of the steps: gates (3), preflight (3), probe step 1 (5 or 3), step 2 (5 or 4), step 3
  (6), questions (5 on a 403, else 0); 7 can end any step after the raw run exists.

End of every run after the raw run exists (finish): outcome.json with the full stop details
(failing_operation, index, where, question_id, reason and the rest) is written FIRST, then the
one-line message is printed, then CloudWatch is collected (after cloudwatch_settle_seconds for a
completed run only), then the run is closed (redaction manifest, SHA256SUMS over every file). A
failing or malformed CloudWatch response (any exception, including a ValueError from json.loads
inside sc_exp.aws) is recorded as cloudwatch.json with error and exception_type (redact, then
safe_text) and changes neither the exit code nor outcome.json. The preflight precondition path
(exit 3) has no run window and collects no CloudWatch; failed_exception (exit 7) and the interrupt
path (exit 4) collect none either.

Interrupt: SIGINT or SIGTERM at any point after the raw run exists goes through
sc_exp.record_interrupt: child processes are stopped, outcome.json is written with outcome
"interrupted" (only if the run has no outcome yet; an existing outcome is kept), SHA256SUMS is
written, lines already in *.jsonl stay, and run.py exits 4. An interrupt before the raw run exists
(validation or the approval gates) also exits 4, with no raw run and no outcome.json.

Under scripts/run-experiment.sh any non-zero exit of this file is reported as the runner's own exit
4; run.py's code is in stdout.log and outcome.json names the outcome.
"""

from __future__ import annotations

import argparse
import hashlib
import json
import math
import os
import re
import subprocess
import sys
import time
import urllib.parse
from pathlib import Path
from typing import Any, Callable, Dict, List, Optional, Tuple

HERE = Path(__file__).resolve().parent
REPO = HERE.parents[1]
sys.path.insert(0, str(REPO / "experiments" / "collectors"))
import sc_exp as X  # noqa: E402
import hex_allowlist as HX  # noqa: E402  (safe_text only; the allowlist itself is unchanged)

BENCHMARK_SCHEMA = "scholarchain-retrieval-benchmark.v1"
IN_SCOPE_TYPES = ("collaborator", "community", "topic", "institution")
OUT_OF_SCOPE_TYPES = ("path", "metric", "abstention")
KNOWN_MODES = ("graph", "vector", "fused", "answer")
MAX_TOP_K = 30
RESEARCHER_INDEX = "researcher-profile-v1"
PAPER_INDEX = "paper-abstract-v1"
COMMUNITY_INDEX = "collaboration-community-v1"
STATIC_INDEX = {"collaborator": RESEARCHER_INDEX, "institution": RESEARCHER_INDEX, "topic": PAPER_INDEX}
SEED_KIND = {"collaborator": "res", "community": "res", "topic": "topic", "institution": "inst"}
NEIGHBORS_SCHEMA = "scholarchain-graph-neighbors.v1"
VOYAGE_KEY_ENV = "SCHOLARCHAIN_EXPERIMENT_VOYAGE_API_KEY"
VOYAGE_BASE = "https://api.voyageai.com"
VOYAGE_PATH = "/v1/embeddings"

STABLE = re.compile(r"^(res|work|topic|inst):[0-9a-f]{32}$")
RES = re.compile(r"^res:[0-9a-f]{32}$")
WORK = re.compile(r"^work:[0-9a-f]{32}$")
EDGE = re.compile(r"^edge:[0-9a-f]{32}$")
VEC_KEY = re.compile(r"^vec:[0-9a-f]{32}$")
WINDOW = re.compile(r"^([0-9]{4})-([0-9]{4})$")
SAFE_TOKEN = re.compile(r"^[A-Za-z0-9:._+-]{1,100}$")
DATE = re.compile(r"^[0-9]{4}-[0-9]{2}-[0-9]{2}$")
# Metadata kept from a vector hit. Everything else (textUri: holds the bucket; textSha256: a plain
# hash outside the allowlist; runId; sourceDataset) is dropped.
METADATA_ALLOWLIST = ("schemaVersion", "documentType", "entityId", "chunkOrdinal", "researcherId", "windowStart",
                      "windowEnd", "communityId", "embeddingModelVersion", "topicIds", "institutionIds")
# The only S3 Vectors CLI operation this file may run. get-index goes through sc_exp.aws (get-).
ALLOWED_S3VECTORS_OPS = ("query-vectors",)
# The operator profile needs all three; GetVectors because QueryVectors is sent with returnMetadata
# (human requirement, Phase 16 follow-up). A 403 on any of them stops the run (PERMISSION_EXIT).
REQUIRED_PERMISSIONS = ("s3vectors:GetIndex", "s3vectors:QueryVectors", "s3vectors:GetVectors")
PERMISSION_OUTCOME = "stopped_permission_denied"
PERMISSION_EXIT = 5
PERMISSION_STOP_RULE = ("probe step 1, before any embedding or per-question call: GetIndex and QueryVectors (returnMetadata) on every needed index; "
                        "a 403 on any of them stops the run (outcome stopped_permission_denied, exit 5), without retry or fallback")
_DENIED = re.compile(r"AccessDenied|Forbidden|\(403\)|\b403\b|not authorized to perform", re.IGNORECASE)
SUBPROCESS_RUN: Callable[..., Any] = subprocess.run  # self-tests replace this; nothing else does
GIT_RUN: Callable[..., Any] = subprocess.run  # read-only git for approval_gates; self-tests replace this
# Probe step 3: vector-hit IDs must resolve as graph nodes.
NODE_SCHEMA = "scholarchain-graph-node.v1"
RES_INDEXES = (RESEARCHER_INDEX, COMMUNITY_INDEX)  # indexes whose citable result ID is a res: ID
MAPPING_OUTCOME = "stopped_probe_unmapped_ids"
MAPPING_EXIT = 6
PROBE_ONLY_OUTCOME = "probe_only_ok"
FAILED_OUTCOME = "failed_exception"  # m3: any exception after the raw run exists
FAILED_EXIT = 7
WORK_NOT_CHECKABLE = ("not requested: the v1 node route reads researcher nodes only and answers a work: ID with 422 "
                      "GRAPH_QUERY_UNSUPPORTED (modules/services GraphService.parseResearcher); recorded, never a stop")
MAPPING_STOP_RULE = ("probe step 3, after the citable-ID rule: one GET /v1/graph/nodes/{id} per distinct citable res: ID in the probe hits "
                     "(one attempt, no retry); any ID that is not 200 (404, other non-200, 5xx or transport failure, or not run) stops the run "
                     "(outcome stopped_probe_unmapped_ids, exit 6); work: IDs are not checkable by the v1 node route and are recorded only")
# The pinned experiment code of scripts/run-experiment.sh check-approval, plus this file (command[0]).
PINNED_PATHS = ("experiments/collectors", "experiments/emr-spark", "experiments/hadoop-local", "experiments/failure-recovery", "load-tests")
PRODUCTION_PATHS = ("modules", "project", "build.sbt", "packaging")
PLACEHOLDER = re.compile(r"<[A-Z][A-Z0-9_]*>")


class Refused(Exception):
    """A manifest, benchmark or call argument this harness refuses."""


class PermissionStop(Exception):
    """A 403 / AccessDenied from S3 Vectors anywhere in the probe or the run (m2). Caught once in
    execute(), which ends the run with stopped_permission_denied and exit 5."""

    def __init__(self, operation: str, index: str, error: Any, where: str, question_id: Optional[str] = None):
        super().__init__(f"403 on {operation} for {index} at {where}")
        self.operation, self.index, self.error, self.where, self.question_id = operation, index, error, where, question_id


# ---------------------------------------------------------------- small helpers


def clean_text(s: Any, extra: Optional[List[str]] = None, limit: int = 300) -> str:
    """Free text for a raw record: sc_exp.redact (ARNs, hosts, IPs, account IDs, the extra
    literals such as the bucket name), then every 32+ hex run masked (hex_allowlist.safe_text)."""
    return HX.safe_text(X.redact(str(s), [e for e in (extra or []) if e]))[:limit]


def safe_id(v: Any) -> Optional[str]:
    """An ID kept in a raw record: a StableIds form the allowlist accepts, or a short token with
    no 32+ hex run (for example community-0007). Anything else is dropped (None)."""
    if not isinstance(v, str):
        return None
    if STABLE.match(v) or EDGE.match(v) or VEC_KEY.match(v):
        return v
    if SAFE_TOKEN.match(v) and not HX.HEX_RUN.search(v):
        return v
    return None


def check_top_k(k: Any) -> int:
    if isinstance(k, bool) or not isinstance(k, int) or k < 1 or k > MAX_TOP_K:
        raise Refused(f"top_k must be an integer in [1, {MAX_TOP_K}] (got {k!r})")
    return k


def index_for(qtype: str, community_index: Optional[str]) -> str:
    """The vector index for a question type. community_index is the probe's decision."""
    if qtype in STATIC_INDEX:
        return STATIC_INDEX[qtype]
    if qtype == "community":
        if community_index not in (COMMUNITY_INDEX, RESEARCHER_INDEX):
            raise Refused("community index not decided (the probe decides it)")
        return community_index
    raise Refused(f"question type {qtype!r} has no vector index in E (out of E's retrieval scoring)")


def result_id(index: str, md: Dict[str, Any]) -> Optional[str]:
    """The citable ID a hit is scored under: researcherId (res:) for the researcher-profile and
    community indexes, entityId (work:) for paper-abstract. None when absent: such a hit is kept
    in the raw record but can never be cited."""
    if index in (RESEARCHER_INDEX, COMMUNITY_INDEX):
        r = md.get("researcherId")
        return r if isinstance(r, str) and RES.match(r) else None
    if index == PAPER_INDEX:
        e = md.get("entityId")
        return e if isinstance(e, str) and WORK.match(e) else None
    return None


def decide_community_index(probe: Optional[Dict[str, Any]]) -> Tuple[str, str]:
    """collaboration-community-v1 only if its probe hits carry researcher IDs: at least one hit,
    and every hit has metadata.researcherId of the form res:<32 hex>. entityId and communityId are
    community IDs (VectorMetadata: entityId equals communityId for this document type), not member
    researcher IDs, so they never count, even when they look like res: IDs."""
    if not probe:
        return RESEARCHER_INDEX, f"{COMMUNITY_INDEX} was not probed; fallback {RESEARCHER_INDEX}"
    if probe.get("error"):
        return RESEARCHER_INDEX, f"{COMMUNITY_INDEX} probe failed ({probe['error']}); fallback {RESEARCHER_INDEX}"
    hits = probe.get("hits") or []
    if not hits:
        return RESEARCHER_INDEX, f"{COMMUNITY_INDEX} probe returned no hits; fallback {RESEARCHER_INDEX}"
    with_rid = sum(1 for h in hits if isinstance((h.get("metadata") or {}).get("researcherId"), str)
                   and RES.match(h["metadata"]["researcherId"]))
    res_like_entity = sum(1 for h in hits if isinstance((h.get("metadata") or {}).get("entityId"), str)
                          and RES.match(h["metadata"]["entityId"]))
    if with_rid == len(hits):
        return COMMUNITY_INDEX, f"all {len(hits)} {COMMUNITY_INDEX} probe hits carry metadata.researcherId (res:); used for community questions"
    return RESEARCHER_INDEX, (f"{with_rid} of {len(hits)} {COMMUNITY_INDEX} probe hits carry metadata.researcherId "
                              f"({res_like_entity} carry a res:-shaped entityId, which is a community ID, not a member); "
                              f"fallback {RESEARCHER_INDEX}")


def neighbors_path(seed: str, window: Optional[str], g: Dict[str, Any]) -> str:
    """The exact neighbors request: quoted path, edgeType, depth, limit, window only when given,
    never a cursor."""
    q = [("edgeType", str(g["edge_type"])), ("depth", str(int(g["depth"]))), ("limit", str(int(g["limit"])))]
    if window is not None:
        q.append(("window", window))
    return "/v1/graph/nodes/" + urllib.parse.quote(seed, safe=":") + "/neighbors?" + urllib.parse.urlencode(q)


def voyage_body(text: str, v: Dict[str, Any]) -> Dict[str, Any]:
    """The service's request shape (modules/rag/.../VoyageClient.scala requestBody)."""
    return {"input": [text], "model": v["embedding_model"], "input_type": v["input_type"],
            "output_dimension": int(v["output_dimension"]), "output_dtype": v["output_dtype"],
            "truncation": bool(v["truncation"])}


def embedding_hmac(key: bytes, vec: List[float]) -> str:
    """HMAC-SHA256 of the canonical JSON of the vector under the data-root key, in the
    hmac-sha256:<64 hex> form the hex allowlist accepts (no plain hash of a vector is written)."""
    import hmac as _h

    canon = json.dumps(vec, separators=(",", ":"))
    return "hmac-sha256:" + _h.new(key, canon.encode("utf-8"), hashlib.sha256).hexdigest()


# ---------------------------------------------------------------- S3 Vectors wrapper (QueryVectors only)


def s3vectors(region: str, op: str, args: List[str], timeout: int) -> Tuple[Optional[Dict[str, Any]], Optional[str], float]:
    """Runs `aws s3vectors <op>` for op in ALLOWED_S3VECTORS_OPS only; refuses everything else
    before any process starts. Returns (parsed output, error text, wall ms)."""
    if op not in ALLOWED_S3VECTORS_OPS:
        raise Refused(f"refusing s3vectors {op}: this wrapper runs {', '.join(ALLOWED_S3VECTORS_OPS)} only")
    env = dict(os.environ)
    env["AWS_PAGER"] = ""
    cmd = ["aws", "s3vectors", op, *args, "--region", region, "--output", "json"]
    t0 = time.monotonic()
    try:
        p = SUBPROCESS_RUN(cmd, capture_output=True, text=True, timeout=timeout, env=env)
    except subprocess.TimeoutExpired:
        return None, f"s3vectors {op} timed out after {timeout}s", round((time.monotonic() - t0) * 1000, 1)
    except OSError as e:
        return None, f"s3vectors {op} could not start: {type(e).__name__}", round((time.monotonic() - t0) * 1000, 1)
    ms = round((time.monotonic() - t0) * 1000, 1)
    if p.returncode != 0:
        return None, f"s3vectors {op} exit {p.returncode}: {(p.stderr or '').strip()}", ms
    try:
        out = json.loads(p.stdout or "{}")
    except ValueError:
        return None, f"s3vectors {op} printed no JSON", ms
    return (out if isinstance(out, dict) else None), (None if isinstance(out, dict) else "not a JSON object"), ms


def query_vectors(region: str, bucket: str, index: str, vector: List[float], top_k: int, timeout: int):
    check_top_k(top_k)
    if index not in (RESEARCHER_INDEX, PAPER_INDEX, COMMUNITY_INDEX):
        raise Refused(f"index {index!r} is not one of E's indexes")
    args = ["--vector-bucket-name", bucket, "--index-name", index,
            "--query-vector", json.dumps({"float32": vector}, separators=(",", ":")),
            "--top-k", str(top_k), "--return-metadata", "--return-distance"]
    return s3vectors(region, "query-vectors", args, timeout)


def parse_hits(index: str, resp: Optional[Dict[str, Any]]) -> List[Dict[str, Any]]:
    """Hits in the order returned, with allowlisted metadata only."""
    out: List[Dict[str, Any]] = []
    for i, h in enumerate((resp or {}).get("vectors") or [], start=1):
        if not isinstance(h, dict):
            continue
        md_in = h.get("metadata") if isinstance(h.get("metadata"), dict) else {}
        md: Dict[str, Any] = {}
        for k in METADATA_ALLOWLIST:
            if k not in md_in:
                continue
            v = md_in[k]
            if isinstance(v, bool) or v is None:
                md[k] = v
            elif isinstance(v, (int, float)):
                md[k] = v
            elif isinstance(v, str):
                s = safe_id(v)
                if s is not None:
                    md[k] = s
            elif isinstance(v, list):
                md[k] = [s for s in (safe_id(x) for x in v) if s is not None]
        d = h.get("distance")
        key = h.get("key")
        out.append({"rank": i, "key": key if isinstance(key, str) and VEC_KEY.match(key) else None,
                    "key_dropped": bool(key) and not (isinstance(key, str) and VEC_KEY.match(key)),
                    "distance": round(float(d), 6) if isinstance(d, (int, float)) and not isinstance(d, bool) and math.isfinite(d) else None,
                    "metadata": md, "result_id": result_id(index, md),
                    "metadata_keys_dropped": sorted(k for k in md_in if k not in md)})
    return out


# ---------------------------------------------------------------- graph response


def parse_neighbors(j: Any) -> Optional[Dict[str, Any]]:
    """The fields kept from a neighbors 200 body; None when it is malformed. Never the cursor."""
    if not isinstance(j, dict) or not isinstance(j.get("items"), list):
        return None
    items = []
    for i, it in enumerate(j["items"], start=1):
        if not isinstance(it, dict):
            items.append({"rank": i, "node_id": None})
            continue
        nid = it.get("nodeId")
        via = it.get("via") if isinstance(it.get("via"), dict) else {}
        # The service writes the edge numbers under items[].edge (GraphService.Neighbor.toJson:
        # "edge" -> numbers; example modules/services/src/test/resources/examples/graph-neighbors.json
        # items[].edge.jointPublicationCount). Null only when the key is absent or not a number.
        edge = it.get("edge") if isinstance(it.get("edge"), dict) else {}
        v_jpc = edge.get("jointPublicationCount")
        jpc = v_jpc if isinstance(v_jpc, (int, float)) and not isinstance(v_jpc, bool) and math.isfinite(v_jpc) else None
        items.append({"rank": i, "node_id": nid if isinstance(nid, str) and STABLE.match(nid) else None,
                      "node_id_dropped": isinstance(nid, str) and not STABLE.match(nid),
                      "kind": safe_id(it.get("kind")), "depth": it.get("depth") if isinstance(it.get("depth"), int) else None,
                      "edge_id": via.get("edgeId") if isinstance(via.get("edgeId"), str) and EDGE.match(via["edgeId"]) else None,
                      "joint_publication_count": jpc})
    return {"schema_version": safe_id(j.get("schemaVersion")),
            "echo": {k: (j.get(k) if isinstance(j.get(k), (int, str)) and safe_id(str(j.get(k))) else None)
                     for k in ("edgeType", "depth", "limit", "window")},
            "count": j.get("count") if isinstance(j.get("count"), int) else None,
            "exhaustive": j.get("exhaustive") if isinstance(j.get("exhaustive"), bool) else None,
            "has_next_cursor": j.get("nextCursor") is not None,
            "items": items}


# ---------------------------------------------------------------- validation (static, offline)


def _num(v: Any) -> bool:
    return isinstance(v, (int, float)) and not isinstance(v, bool) and math.isfinite(v)


def read_benchmark_bytes(m: Dict[str, Any]) -> bytes:
    rel = (m.get("parameters") or {}).get("question_set_path") or ""
    if not isinstance(rel, str) or ".." in rel or not rel.startswith("experiments/retrieval-modes/") or not rel.endswith(".json"):
        raise Refused("parameters.question_set_path must be experiments/retrieval-modes/<name>.json")
    return (REPO / rel).read_bytes()


def validate_manifest(m: Dict[str, Any]) -> List[str]:
    errs: List[str] = []
    p, lim = m.get("parameters") or {}, m.get("resource_limits") or {}
    if p.get("question_set_schema") != BENCHMARK_SCHEMA:
        errs.append(f"parameters.question_set_schema must be {BENCHMARK_SCHEMA}")
    for k, v in sorted(lim.items()):
        if k.startswith("est_") and k.endswith("_usd") and not (_num(v) and v >= 0):
            errs.append(f"resource_limits.{k} is null or not a number (the human fills it before the content commit)")
    for k in ("est_model_cost_cap_usd", "est_embedding_cost_cap_usd", "est_aws_cost_cap_usd"):
        if k not in lim:
            errs.append(f"resource_limits.{k} is missing")
    if lim.get("max_paid_queries") != 0 or lim.get("est_model_cost_cap_usd") not in (0, 0.0):
        errs.append("E makes no LLM call: resource_limits.max_paid_queries and est_model_cost_cap_usd must be 0")
    if lim.get("max_ecs_tasks") != 1 or (p.get("expect_autoscaling") or {}).get("max_capacity") != 1:
        errs.append("E runs at max capacity 1: expect_autoscaling.max_capacity and max_ecs_tasks must be 1")
    for k in ("max_questions", "max_graph_requests", "max_embedding_requests", "max_embedding_input_tokens", "max_vector_queries", "max_wall_seconds"):
        v = lim.get(k)
        if isinstance(v, bool) or not isinstance(v, int) or v < 1:
            errs.append(f"resource_limits.{k} must be a positive integer")
    if not (_num(lim.get("max_request_rate_rps")) and lim["max_request_rate_rps"] > 0):
        errs.append("resource_limits.max_request_rate_rps must be a positive number")
    v = p.get("vector") or {}
    for k in ("top_k", "probe_top_k"):
        try:
            check_top_k(v.get(k))
        except Refused as e:
            errs.append(f"parameters.vector.{k}: {e}")
    want = {"embedding_model": "voyage-4-lite", "input_type": "query", "output_dimension": 1024, "output_dtype": "float",
            "truncation": False, "api_key_env": VOYAGE_KEY_ENV}
    for k, w in want.items():
        if v.get(k) != w:
            errs.append(f"parameters.vector.{k} must be {w!r} (the service's embedding settings)")
    ibt = p.get("index_by_type") or {}
    if (ibt.get("collaborator"), ibt.get("institution"), ibt.get("topic")) != (RESEARCHER_INDEX, RESEARCHER_INDEX, PAPER_INDEX) \
            or (ibt.get("community") or {}).get("preferred") != COMMUNITY_INDEX \
            or (ibt.get("community") or {}).get("fallback") != RESEARCHER_INDEX:
        errs.append("parameters.index_by_type must be collaborator/institution -> researcher-profile-v1, topic -> paper-abstract-v1, "
                    "community -> collaboration-community-v1 (preferred) or researcher-profile-v1 (fallback)")
    g = p.get("graph") or {}
    if g.get("edge_type") != "COAUTHORED_WITH" or g.get("depth") != 1 or g.get("cursor") != "never":
        errs.append("parameters.graph must be edge_type COAUTHORED_WITH, depth 1, cursor never")
    if isinstance(g.get("limit"), bool) or not isinstance(g.get("limit"), int) or not 1 <= g["limit"] <= 100:
        errs.append("parameters.graph.limit must be an integer in [1, 100]")
    rate = g.get("request_rate_rps")
    if not (_num(rate) and rate > 0 and _num(lim.get("max_request_rate_rps")) and rate <= lim["max_request_rate_rps"]):
        errs.append("parameters.graph.request_rate_rps must be positive and at most resource_limits.max_request_rate_rps")
    pw = g.get("precheck_window")
    if pw is not None and not (isinstance(pw, str) and WINDOW.match(pw)):
        errs.append("parameters.graph.precheck_window must be YYYY-YYYY or null")
    ks = p.get("metric_k")
    tk = v.get("top_k") if isinstance(v.get("top_k"), int) else MAX_TOP_K
    if not (isinstance(ks, list) and ks and all(isinstance(k, int) and not isinstance(k, bool) and 1 <= k <= tk for k in ks)):
        errs.append("parameters.metric_k must be a non-empty list of integers in [1, top_k]")
    if not isinstance(p.get("precheck_node_id"), str) or not RES.match(p["precheck_node_id"]):
        errs.append("parameters.precheck_node_id must be res:<32 hex>")
    if not (isinstance(p.get("abort_after_consecutive_failures"), int) and p["abort_after_consecutive_failures"] >= 1):
        errs.append("parameters.abort_after_consecutive_failures must be a positive integer")
    return errs


def validate_benchmark(m: Dict[str, Any], data: bytes) -> Tuple[List[str], Optional[Dict[str, Any]]]:
    errs: List[str] = []
    p, lim = m.get("parameters") or {}, m.get("resource_limits") or {}
    qsha = p.get("question_set_sha256")
    if not (isinstance(qsha, str) and re.fullmatch(r"[0-9a-f]{64}", qsha)):
        errs.append("parameters.question_set_sha256 is null or not 64 lowercase hex (the human fills it with the sha256 of the committed benchmark file)")
    elif hashlib.sha256(data).hexdigest() != qsha:
        errs.append("the question set's sha256 does not match parameters.question_set_sha256")
    try:
        b = json.loads(data.decode("utf-8"))
    except (UnicodeDecodeError, ValueError):
        return errs + ["the question set is not one JSON value in UTF-8"], None
    if not isinstance(b, dict):
        return errs + ["the question set is not a JSON object"], None
    if b.get("schema") != BENCHMARK_SCHEMA:
        errs.append(f"question set schema is {b.get('schema')!r}, not {BENCHMARK_SCHEMA}")
    rv = b.get("review")
    if not isinstance(rv, dict):
        errs.append("question set has no review block")
    else:
        for k in ("reviewed_by", "reviewed_on", "method"):
            if not (isinstance(rv.get(k), str) and rv[k].strip()):
                errs.append(f"review.{k} is null or empty (the human reviews the labels and fills it before any run)")
        if isinstance(rv.get("reviewed_on"), str) and rv["reviewed_on"].strip() and not DATE.match(rv["reviewed_on"]):
            errs.append("review.reviewed_on must be YYYY-MM-DD")
    qs = b.get("questions")
    if not isinstance(qs, list) or not qs:
        return errs + ["question set has no questions"], b
    maxq = lim.get("max_questions")
    if isinstance(maxq, int) and len(qs) > maxq:
        errs.append(f"question set has {len(qs)} questions, more than resource_limits.max_questions {maxq}")
    maxc = p.get("max_question_chars", 500)
    seen = set()
    n_in = 0
    for i, q in enumerate(qs):
        where = f"questions[{i}]"
        if not isinstance(q, dict):
            errs.append(f"{where} is not an object")
            continue
        qid = q.get("id")
        where = f"question {qid!r}" if isinstance(qid, str) else where
        for k in ("id", "type", "question", "seed_node_id", "window", "modes", "label_provenance", "relevant", "labels_complete"):
            if k not in q:
                errs.append(f"{where}: {k} is missing")
        if not (isinstance(qid, str) and qid):
            errs.append(f"{where}: id must be a non-empty string")
        elif qid in seen:
            errs.append(f"{where}: duplicate id")
        else:
            seen.add(qid)
        t = q.get("type")
        if t not in IN_SCOPE_TYPES + OUT_OF_SCOPE_TYPES:
            errs.append(f"{where}: unknown type {t!r}")
        if not (isinstance(q.get("question"), str) and q["question"].strip()) or (isinstance(q.get("question"), str) and len(q["question"]) > maxc):
            errs.append(f"{where}: question must be non-empty text of at most {maxc} characters")
        w = q.get("window")
        if w is not None:
            mw = WINDOW.match(w) if isinstance(w, str) else None
            if not mw or int(mw.group(1)) > int(mw.group(2)):
                errs.append(f"{where}: window must be YYYY-YYYY (start <= end) or null")
        modes = q.get("modes")
        if not (isinstance(modes, list) and all(x in KNOWN_MODES for x in modes)):
            errs.append(f"{where}: modes must be a list drawn from {KNOWN_MODES}")
        if "label_provenance" in q and not (isinstance(q["label_provenance"], dict) and q["label_provenance"]):
            errs.append(f"{where}: label_provenance must be a non-empty object")
        rel = q.get("relevant")
        if not isinstance(rel, list):
            errs.append(f"{where}: relevant must be a flat list of IDs")
            rel = []
        es = q.get("e_scoring")
        if isinstance(es, dict) and es.get("in_scope") is not (t in IN_SCOPE_TYPES):
            errs.append(f"{where}: e_scoring.in_scope disagrees with its type")
        if t in IN_SCOPE_TYPES:
            n_in += 1
            seed = q.get("seed_node_id")
            if not (isinstance(seed, str) and STABLE.match(seed) and seed.split(":", 1)[0] == SEED_KIND[t]):
                errs.append(f"{where}: seed_node_id must be {SEED_KIND[t]}:<32 hex> for type {t}")
            if not rel:
                errs.append(f"{where}: relevant is empty")
            if not all(isinstance(x, str) and (RES.match(x) or WORK.match(x)) for x in rel):
                errs.append(f"{where}: every relevant ID must be res:<32 hex> or work:<32 hex>")
            if len(set(map(str, rel))) != len(rel):
                errs.append(f"{where}: relevant has duplicates")
            if not (isinstance(modes, list) and ("vector" in modes or "fused" in modes or "graph" in modes)):
                errs.append(f"{where}: an in-scope question needs graph, vector or fused in modes")
        gr = q.get("relevance_grades")
        if gr is not None:
            if not (isinstance(gr, dict) and set(gr) <= set(map(str, rel)) and all(isinstance(x, int) and not isinstance(x, bool) and x >= 0 for x in gr.values())):
                errs.append(f"{where}: relevance_grades must map relevant IDs to non-negative integers")
    if n_in == 0:
        errs.append("question set has no in-scope question")
    return errs, b


def in_scope(b: Dict[str, Any]) -> List[Dict[str, Any]]:
    return [q for q in b.get("questions") or [] if isinstance(q, dict) and q.get("type") in IN_SCOPE_TYPES]


def wants_graph(q: Dict[str, Any]) -> bool:
    modes = q.get("modes") or []
    return ("graph" in modes or "fused" in modes) and isinstance(q.get("seed_node_id"), str) and bool(RES.match(q["seed_node_id"]))


def wants_vector(q: Dict[str, Any]) -> bool:
    modes = q.get("modes") or []
    return "vector" in modes or "fused" in modes


def probe_indexes(b: Dict[str, Any]) -> List[str]:
    types = {q["type"] for q in in_scope(b) if wants_vector(q)}
    out = []
    if types & {"collaborator", "institution", "community"}:
        out.append(RESEARCHER_INDEX)
    if "topic" in types:
        out.append(PAPER_INDEX)
    if "community" in types:
        out.append(COMMUNITY_INDEX)
    return out


def build_plan(m: Dict[str, Any], b: Dict[str, Any]) -> Dict[str, Any]:
    g = m["parameters"]["graph"]
    rows = []
    for q in b.get("questions") or []:
        if not isinstance(q, dict):
            continue
        t = q.get("type")
        if t not in IN_SCOPE_TYPES:
            rows.append({"id": q.get("id"), "type": t, "in_scope": False})
            continue
        rows.append({"id": q.get("id"), "type": t, "in_scope": True,
                     "graph": neighbors_path(q["seed_node_id"], q.get("window"), g) if wants_graph(q) else "not_applicable",
                     "vector_index": (STATIC_INDEX.get(t) or "decided by the probe") if wants_vector(q) else None})
    n_graph = sum(1 for q in in_scope(b) if wants_graph(q))
    n_vec = sum(1 for q in in_scope(b) if wants_vector(q))
    pidx = probe_indexes(b)
    n_map = mapping_bound(m, pidx)
    n_probe_emb = 1 if any(wants_vector(q) for q in in_scope(b)) else 0
    # graph_requests, embedding_requests and vector_queries are the FULL run (the caps are checked
    # against it; a probe-only run is a prefix of it). The mapping GETs reuse the probe hits, so they
    # add graph requests and no QueryVectors.
    return {"questions": rows, "planned": {
        "graph_requests": 1 + n_map + n_graph, "embedding_requests": n_probe_emb + n_vec,
        "vector_queries": 2 * len(pidx) + n_vec, "probe_indexes": pidx, "mapping_checks_max": n_map,
        "probe_only": {"graph_requests": 1 + n_map, "embedding_requests": n_probe_emb, "vector_queries": 2 * len(pidx),
                       "mapping_checks_max": n_map},
        "note": ("graph_requests = 1 neighbors precheck + at most mapping_checks_max node GETs (probe_top_k per res:-bearing probe index) "
                 "+ one neighbors request per graph question; sc_exp.preflight's /readyz and single node read of precheck_node_id "
                 "are outside the budget; Voyage input tokens are bounded by max_embedding_input_tokens only")}}


def _int_in(v: Any, lo: int, hi: int, default: int) -> int:
    return v if isinstance(v, int) and not isinstance(v, bool) and lo <= v <= hi else default


def mapping_bound(m: Dict[str, Any], pidx: List[str]) -> int:
    """The most node GETs the mapping check can make: distinct citable res: IDs come only from the
    researcher-profile and community probe queries, each at most probe_top_k hits."""
    k = _int_in(((m.get("parameters") or {}).get("vector") or {}).get("probe_top_k"), 1, MAX_TOP_K, MAX_TOP_K)
    return k * sum(1 for i in pidx if i in RES_INDEXES)


def plan_fits_caps(m: Dict[str, Any], plan: Dict[str, Any]) -> List[str]:
    lim, pl = m["resource_limits"], plan["planned"]
    errs = []
    for k, cap in (("graph_requests", "max_graph_requests"), ("embedding_requests", "max_embedding_requests"), ("vector_queries", "max_vector_queries")):
        if isinstance(lim.get(cap), int) and pl[k] > lim[cap]:
            errs.append(f"the plan needs {pl[k]} {k}, more than resource_limits.{cap} {lim[cap]}")
    return errs


def validate(m: Dict[str, Any], data: bytes) -> Tuple[List[str], Optional[Dict[str, Any]]]:
    errs = validate_manifest(m)
    e2, b = validate_benchmark(m, data)
    errs += e2
    if b is not None and not e2 and not errs:
        errs += plan_fits_caps(m, build_plan(m, b))
    return errs, b


def meta_parameters(p: Dict[str, Any]) -> Dict[str, Any]:
    """parameters as recorded in run-meta.json. question_set_sha256 is a plain 64-hex value that
    the hex allowlist does not accept; the manifest that carries it is pinned by manifest_sha256."""
    out = json.loads(json.dumps(p))
    if "question_set_sha256" in out:
        out["question_set_sha256"] = "verified equal to the manifest value; not repeated here (see manifest_sha256)"
    return out


# ---------------------------------------------------------------- budget, pacing, failures


class Budget:
    """Count caps. take() returns False, without counting, once the cap is reached."""

    def __init__(self, lim: Dict[str, Any]):
        self.caps = {"graph": int(lim["max_graph_requests"]), "embedding": int(lim["max_embedding_requests"]),
                     "vector_query": int(lim["max_vector_queries"]), "tokens": int(lim["max_embedding_input_tokens"])}
        self.used = {k: 0 for k in self.caps}

    def take(self, kind: str) -> bool:
        if kind == "embedding" and self.used["tokens"] >= self.caps["tokens"]:
            return False
        if self.used[kind] >= self.caps[kind]:
            return False
        self.used[kind] += 1
        return True

    def add_tokens(self, n: Optional[int]) -> None:
        if isinstance(n, int) and n > 0:
            self.used["tokens"] += n

    def why(self, kind: str) -> str:
        if kind == "embedding" and self.used["tokens"] >= self.caps["tokens"]:
            return "cap max_embedding_input_tokens reached"
        return {"graph": "cap max_graph_requests reached", "embedding": "cap max_embedding_requests reached",
                "vector_query": "cap max_vector_queries reached"}[kind]


class Pacer:
    def __init__(self, rate: float):
        self.interval = 1.0 / float(rate)
        self.next = 0.0

    def wait(self) -> None:
        now = time.monotonic()
        if now < self.next:
            time.sleep(self.next - now)
        self.next = max(now, self.next) + self.interval


class ModeState:
    def __init__(self, limit: int):
        self.limit, self.consecutive, self.stopped_reason = limit, 0, None  # type: ignore[assignment]

    def result(self, ok: bool) -> None:
        self.consecutive = 0 if ok else self.consecutive + 1
        if self.consecutive >= self.limit and self.stopped_reason is None:
            self.stopped_reason = f"{self.limit} consecutive failures in this mode"


# ---------------------------------------------------------------- clients


def make_voyage_api(timeout: float) -> Any:
    return X.Api(VOYAGE_BASE, "", timeout)  # auth=False on every call: the service key is never sent to Voyage


class Clients:
    def __init__(self, m: Dict[str, Any], ctx: Dict[str, Any], bucket: str, key: bytes):
        p = m["parameters"]
        self.p, self.ctx, self.bucket, self.key = p, ctx, bucket, key
        self.api = ctx["api"]
        self.voyage = make_voyage_api(float(p.get("http_timeout_seconds", 15)))
        self.voyage_key = os.environ.get(VOYAGE_KEY_ENV, "")
        self.aws_timeout = int(p.get("aws_cli_timeout_seconds", 60))

    def graph(self, path: str) -> Dict[str, Any]:
        r = self.api.call("GET", path)
        rec: Dict[str, Any] = {"http_status": r.status, "ms": r.ms(), "t_send_utc": r.t_send_utc}
        if r.error:
            rec.update(ok=False, kind="transport", error=clean_text(r.error))
            return rec
        if r.status != 200:
            rec.update(ok=False, kind="http", code=clean_text(X.error_code(r) or "") or None)
            return rec
        parsed = parse_neighbors(r.json())
        if parsed is None:
            rec.update(ok=False, kind="malformed", error="200 body without an items list")
            return rec
        rec.update(ok=True, **parsed)
        return rec

    def embed(self, text: str) -> Dict[str, Any]:
        v = self.p["vector"]
        r = self.voyage.call("POST", VOYAGE_PATH, body=voyage_body(text, v),
                             headers={"Authorization": "Bearer " + self.voyage_key}, auth=False)
        rec: Dict[str, Any] = {"http_status": r.status, "ms": r.ms(), "t_send_utc": r.t_send_utc}
        lit = [self.voyage_key, self.bucket]
        if r.error:
            rec.update(ok=False, kind="transport", error=clean_text(r.error, lit))
            return rec
        j = r.json()
        if r.status != 200:
            msg = (j.get("detail") or j.get("message") or "") if isinstance(j, dict) else ""
            rec.update(ok=False, kind="http", error=clean_text(msg, lit) or None)
            return rec
        try:
            data = j["data"]
            assert isinstance(data, list) and len(data) == 1
            vec = data[0]["embedding"]
            assert isinstance(vec, list) and len(vec) == int(v["output_dimension"])
            assert all(isinstance(x, (int, float)) and not isinstance(x, bool) and math.isfinite(x) for x in vec)
            assert any(x != 0 for x in vec)
        except (KeyError, TypeError, AssertionError, IndexError):
            rec.update(ok=False, kind="malformed", error="embedding response does not have one finite non-zero vector of the requested dimension")
            return rec
        model = j.get("model")
        if model is not None and model != v["embedding_model"]:
            rec.update(ok=False, kind="model_mismatch", model=clean_text(model))
            return rec
        tokens = (j.get("usage") or {}).get("total_tokens") if isinstance(j.get("usage"), dict) else None
        rec.update(ok=True, dimension=len(vec), tokens=tokens if isinstance(tokens, int) else None,
                   l2_norm=round(math.sqrt(sum(float(x) * float(x) for x in vec)), 6),
                   embedding_hmac=embedding_hmac(self.key, [float(x) for x in vec]), _vector=[float(x) for x in vec])
        return rec

    def query(self, index: str, vector: List[float], top_k: int) -> Dict[str, Any]:
        out, err, ms = query_vectors(self.ctx["region"], self.bucket, index, vector, top_k, self.aws_timeout)
        rec: Dict[str, Any] = {"index": index, "top_k": top_k, "ms": ms}
        if err:
            rec.update(ok=False, kind="aws_cli", error=clean_text(err, [self.bucket, self.voyage_key]))
            return rec
        hits = parse_hits(index, out)
        rec.update(ok=True, n_hits=len(hits), n_citable=sum(1 for h in hits if h["result_id"]),
                   distance_metric=safe_id((out or {}).get("distanceMetric")), hits=hits)
        return rec


# ---------------------------------------------------------------- E preflight (free, read-only)


def e_preflight(m: Dict[str, Any], run: X.RawRun, ctx: Dict[str, Any], b: Dict[str, Any], budget: Budget, pacer: Pacer) -> str:
    """E's own checks after sc_exp.preflight; writes e-preflight.json; returns the vector bucket
    (never recorded: only its HMAC). Raises PreconditionFailed before any paid call."""
    p = m["parameters"]
    checks: List[Dict[str, Any]] = []
    bucket = ""

    def check(name: str, ok: bool, observed: Any, required: bool = True) -> bool:
        checks.append({"check": name, "ok": bool(ok), "observed": observed, "required": required})
        return ok

    try:
        check(f"{VOYAGE_KEY_ENV} is set (value never recorded)", bool(os.environ.get(VOYAGE_KEY_ENV)), bool(os.environ.get(VOYAGE_KEY_ENV)))
        g = p["graph"]
        path = neighbors_path(p["precheck_node_id"], g.get("precheck_window"), g)
        if budget.take("graph"):
            pacer.wait()
            r = ctx["api"].call("GET", path)
            parsed = parse_neighbors(r.json()) if r.status == 200 and not r.error else None
            echo = (parsed or {}).get("echo") or {}
            want = {"edgeType": g["edge_type"], "depth": g["depth"], "limit": g["limit"]}
            if g.get("precheck_window"):
                want["window"] = g["precheck_window"]
            ok = parsed is not None and parsed.get("schema_version") == NEIGHBORS_SCHEMA and all(echo.get(k) == w for k, w in want.items())
            check("neighbors precheck (exact benchmark parameters) is 200 with schema scholarchain-graph-neighbors.v1 and the parameters echoed", ok,
                  {"status": r.status, "code": clean_text(X.error_code(r) or "") or None, "error": clean_text(r.error) if r.error else None,
                   "schema_version": (parsed or {}).get("schema_version"), "echo": echo, "count": (parsed or {}).get("count"), "ms": r.ms()})
            check("neighbors precheck returned at least one item (recorded; 0 is a warning)", bool(parsed and parsed.get("count")),
                  (parsed or {}).get("count"), required=False)
        else:
            check("graph request budget allows the precheck", False, budget.used)
        svc = X.aws(ctx["region"], "ecs", "describe-services", "--cluster", ctx["cluster"], "--services", ctx["service"])
        s0 = (svc.get("services") or [{}])[0]
        td = X.aws(ctx["region"], "ecs", "describe-task-definition", "--task-definition", s0.get("taskDefinition", ""))
        envs = {e["name"]: e["value"] for c in td.get("taskDefinition", {}).get("containerDefinitions", []) for e in c.get("environment", [])}
        bucket = envs.get("SCHOLARCHAIN_S3_VECTORS_BUCKET", "") or ""
        check("task definition sets SCHOLARCHAIN_S3_VECTORS_BUCKET (not CHANGE_ME; recorded only as an HMAC)",
              bool(bucket) and bucket != "CHANGE_ME", {"bucket_hmac": ("hmac-sha256:" + run._R.hmac_hex(run.key, bucket)) if bucket else None})
        v = p["vector"]
        expect_env = {"SCHOLARCHAIN_S3_VECTORS_INDEX_RESEARCHER_PROFILE": RESEARCHER_INDEX,
                      "SCHOLARCHAIN_S3_VECTORS_INDEX_PAPER_ABSTRACT": PAPER_INDEX,
                      "SCHOLARCHAIN_S3_VECTORS_INDEX_COLLABORATION_COMMUNITY": COMMUNITY_INDEX,
                      "SCHOLARCHAIN_EMBEDDING_MODEL_ID": v["embedding_model"],
                      "SCHOLARCHAIN_EMBEDDING_DIMENSION": str(v["output_dimension"]),
                      "SCHOLARCHAIN_S3_VECTORS_DIMENSION": str(v["output_dimension"])}
        for name, want_v in expect_env.items():
            got = envs.get(name)
            check(f"task definition {name} is absent or {want_v}", got is None or got == want_v, {"set": got is not None, "equal": got == want_v if got is not None else None})
        # GetIndex is not called here: it is the first step of the probe's permission check.
    except X.AwsError as e:
        check("read-only AWS call", False, clean_text(str(e), [bucket]))
    failed = [c for c in checks if c["required"] and not c["ok"]]
    run.write_json("e-preflight.json", {"at_utc": X.utc_now(), "checks": checks, "passed": not failed})
    if failed:
        raise X.PreconditionFailed("; ".join(c["check"] for c in failed))
    return bucket


# ---------------------------------------------------------------- probe step 1: S3 Vectors permissions


def is_denied(text: Any) -> bool:
    """True for an AWS 403: AccessDeniedException / AccessDenied / Forbidden / HTTP 403 / 'not
    authorized to perform'. Throttling, validation, not-found and timeouts are not denials."""
    return bool(_DENIED.search(str(text or "")))


def permission_message(operation: str, index: str) -> str:
    return (f"permission denied (403) on {operation} for index {index}; the operator profile needs "
            f"{', '.join(REQUIRED_PERMISSIONS[:-1])} and {REQUIRED_PERMISSIONS[-1]} "
            f"({REQUIRED_PERMISSIONS[-1]} because run.py requests returnMetadata); "
            f"STOP: keep this run as evidence, go to teardown, and change IAM only after the window")


def permission_check(m: Dict[str, Any], ctx: Dict[str, Any], cl: "Clients", indexes: List[str], budget: "Budget", pacer: "Pacer") -> Dict[str, Any]:
    """The FIRST step of the probe, before any embedding, per-question call or citable-ID check.
    Per needed index: GetIndex (sc_exp.aws), then one QueryVectors with returnMetadata and
    returnDistance, top_k 1, on a fixed unit vector (no paid call). A 403 on any of them, for any
    index including collaboration-community-v1, sets `denied` (never a community fallback, never
    a retry, never a request without returnMetadata) and returns at once: no further call. A
    non-403 GetIndex failure or a wrong dimension or metric is recorded and, on a required index,
    sets `precondition_failed`, but never skips that index's QueryVectors permission check or the
    later indexes (m2): every permission is checked before a precondition failure is reported."""
    p, v = m["parameters"], m["parameters"]["vector"]
    res: Dict[str, Any] = {"required_permissions": list(REQUIRED_PERMISSIONS), "checks": [], "denied": None, "precondition_failed": None,
                           "note": "QueryVectors is sent with returnMetadata, which needs s3vectors:GetVectors as well; the query vector is a fixed unit vector"}
    unit = [1.0] + [0.0] * (int(v["output_dimension"]) - 1)
    for idx in indexes:
        required = idx != COMMUNITY_INDEX
        try:
            gi = X.aws(ctx["region"], "s3vectors", "get-index", "--vector-bucket-name", cl.bucket, "--index-name", idx,
                       timeout=int(p.get("aws_cli_timeout_seconds", 60)))
            ix = gi.get("index") if isinstance(gi.get("index"), dict) else gi
            dim, metric = ix.get("dimension"), str(ix.get("distanceMetric") or "").lower()
            ok = dim == v["output_dimension"] and metric == "cosine"
            res["checks"].append({"operation": "s3vectors:GetIndex", "index": idx, "ok": ok, "required": required,
                                  "observed": {"dimension": dim, "distance_metric": safe_id(metric), "data_type": safe_id(ix.get("dataType"))}})
            if not ok and required and res["precondition_failed"] is None:
                res["precondition_failed"] = f"get-index {idx}: dimension {v['output_dimension']} and cosine expected"
        except X.AwsError as e:
            err = clean_text(str(e), [cl.bucket, cl.voyage_key])
            res["checks"].append({"operation": "s3vectors:GetIndex", "index": idx, "ok": False, "required": required, "error": err, "denied": is_denied(str(e))})
            if is_denied(str(e)):
                res["denied"] = {"operation": "s3vectors:GetIndex", "index": idx, "error": err}
                return res
            if required and res["precondition_failed"] is None:
                res["precondition_failed"] = f"get-index {idx} failed (not a permission error)"
        if not budget.take("vector_query"):
            res["precondition_failed"] = budget.why("vector_query")
            return res
        pacer.wait()
        qr = cl.query(idx, unit, 1)
        denied = (not qr.get("ok")) and is_denied(qr.get("error"))
        res["checks"].append({"operation": "s3vectors:QueryVectors (returnMetadata, returnDistance)", "index": idx, "ok": bool(qr.get("ok")),
                              "required": required, "n_hits": qr.get("n_hits"), "error": qr.get("error"), "denied": denied, "ms": qr.get("ms")})
        if denied:
            res["denied"] = {"operation": "s3vectors:QueryVectors (returnMetadata)", "index": idx, "error": qr.get("error")}
            return res
    return res


# ---------------------------------------------------------------- probe step 3: hit IDs resolve in the graph


def node_path(node_id: str) -> str:
    return "/v1/graph/nodes/" + urllib.parse.quote(node_id, safe=":")


def mapping_candidates(indexes: Dict[str, Any], order: List[str]) -> Tuple[List[str], List[str]]:
    """Distinct citable result IDs of the step-2 probe hits, in probe-index then rank order:
    (res: IDs to check, work: IDs not checkable by the v1 node route). Only successful queries count."""
    res_ids: List[str] = []
    work_ids: List[str] = []
    for idx in order:
        r = indexes.get(idx) or {}
        for h in (r.get("hits") or []) if r.get("ok") else []:
            rid = h.get("result_id")
            if isinstance(rid, str) and RES.match(rid) and rid not in res_ids:
                res_ids.append(rid)
            elif isinstance(rid, str) and WORK.match(rid) and rid not in work_ids:
                work_ids.append(rid)
    return res_ids, work_ids


def mapping_check(cl: "Clients", res_ids: List[str], work_ids: List[str], budget: "Budget", pacer: "Pacer", limit: int) -> Dict[str, Any]:
    """One GET /v1/graph/nodes/{id} per res: ID, one attempt each. 200 = mapped. After `limit`
    consecutive graph-route failures (5xx or transport) the remaining IDs are recorded not_run
    (bounded wall time); a graph cap reached does the same. Every ID gets a row."""
    checks: List[Dict[str, Any]] = []
    consecutive, halted = 0, None  # type: int, Optional[str]
    for nid in res_ids:
        if halted is None and not budget.take("graph"):
            halted = budget.why("graph")
        if halted is not None:
            checks.append({"id": nid, "http_status": None, "mapped": False, "kind": "not_run", "reason": halted})
            continue
        pacer.wait()
        r = cl.api.call("GET", node_path(nid))
        rec: Dict[str, Any] = {"id": nid, "http_status": r.status, "ms": r.ms(), "t_send_utc": r.t_send_utc}
        if r.error or r.status is None:
            rec.update(mapped=False, kind="transport", graph_route_failure=True, error=clean_text(r.error or "no status"))
        elif r.status == 200:
            j = r.json() if isinstance(r.json(), dict) else {}
            rec.update(mapped=True, kind="ok", schema_version=safe_id(j.get("schemaVersion")), node_id_echoed=j.get("nodeId") == nid)
        else:
            code = clean_text(X.error_code(r) or "") or None
            kind = "not_found" if r.status == 404 else ("server_error" if r.status >= 500 else "http")
            rec.update(mapped=False, kind=kind, code=code, graph_route_failure=r.status >= 500)
        consecutive = consecutive + 1 if rec.get("graph_route_failure") else 0
        if consecutive >= limit:
            halted = f"{limit} consecutive graph-route failures (5xx or transport) in the mapping check"
        checks.append(rec)
    n_checked = sum(1 for c in checks if c["kind"] != "not_run")
    n_mapped = sum(1 for c in checks if c["mapped"])
    first = next((c for c in checks if not c["mapped"]), None)
    by_kind: Dict[str, int] = {}
    for c in checks:
        if not c["mapped"]:
            by_kind[c["kind"]] = by_kind.get(c["kind"], 0) + 1
    return {"route": "/v1/graph/nodes/{id}", "retry_policy": "one attempt per ID (no retry, as for every graph request in run.py)",
            "rule": MAPPING_STOP_RULE, "ids": len(res_ids), "checked": n_checked, "mapped": n_mapped,
            "first_unmapped": first["id"] if first else None, "unmapped_by_kind": by_kind,
            "graph_route_failures": sum(1 for c in checks if c.get("graph_route_failure")),
            "checks": checks, "not_checkable": [{"id": w, "reason": WORK_NOT_CHECKABLE} for w in work_ids]}


def mapping_message(mc: Dict[str, Any]) -> str:
    first = next((c for c in mc["checks"] if not c["mapped"]), None)
    if first is None:
        return f"probe mapping check: {mc['checked']} IDs checked, {mc['mapped']} mapped"
    if first["kind"] == "not_run":
        detail = "not run: " + str(first["reason"])
    elif first["kind"] == "transport":
        detail = "transport failure of the graph route"
    else:
        detail = f"HTTP {first['http_status']}" + (f" {first['code']}" if first.get("code") else "")
    return (f"probe mapping check: {mc['checked']} IDs checked, {mc['mapped']} mapped, first unmapped {first['id']} ({detail}); "
            f"{len(mc['not_checkable'])} work: IDs not checkable by the v1 node route")


# ---------------------------------------------------------------- probe-only approval gates (read-only git)


def _git(*args: str) -> Tuple[int, str]:
    try:
        p = GIT_RUN(["git", "-C", str(REPO), "--literal-pathspecs", *args], capture_output=True, text=True, timeout=60)
    except (OSError, subprocess.TimeoutExpired) as e:
        return 255, type(e).__name__
    return p.returncode, p.stdout or ""


def _body(text: str) -> Optional[Dict[str, Any]]:
    try:
        j = json.loads(text)
    except ValueError:
        return None
    if not isinstance(j, dict):
        return None
    j.pop("approval", None)
    return j


def approval_gates(m: Dict[str, Any], rel: str) -> List[str]:
    """run.py's copy of the gates scripts/run-experiment.sh applies before it runs the command
    (preflight, validate-manifest, check-approval). Applied to every network run, probe-only and
    full, whether or not the runner launched run.py (m6): the runner's markers are environment
    variables and can be set by hand, so they are not trusted. Under the runner the same checks have
    already passed on the same clean tree (__pycache__/ is git-ignored), so they pass again.
    Read-only git; writes nothing. Returns refusals (empty = pass)."""
    errs: List[str] = []
    cmd0 = "experiments/retrieval-modes/run.py"
    rc, out = _git("status", "--porcelain", "--untracked-files=normal")
    if rc != 0:
        errs.append("git status failed; cannot tell whether the tree is clean")
    elif out.strip():
        errs.append("the git tree is dirty; commit or remove the changes first (evidence must name a commit)")
    if _git("ls-files", "--error-unmatch", "--", rel)[0] != 0:
        errs.append(f"manifest {rel} is not committed")
    if _git("ls-files", "--error-unmatch", "--", cmd0)[0] != 0 or not os.access(str(REPO / cmd0), os.X_OK):
        errs.append(f"{cmd0} is not committed or not executable")
    if m.get("schema") != "scholarchain-experiment-manifest.v1" or not (isinstance(m.get("id"), str) and re.fullmatch(r"[a-z0-9][a-z0-9-]{2,63}", m["id"])):
        errs.append("schema must be scholarchain-experiment-manifest.v1 and id must match [a-z0-9][a-z0-9-]{2,63}")
    sha40 = re.compile(r"[0-9a-f]{40}")

    def commit_ok(c: Any, what: str) -> bool:
        if not (isinstance(c, str) and sha40.fullmatch(c)):
            errs.append(f"{what} must be a full 40-hex SHA")
            return False
        rc_, out_ = _git("rev-parse", "--verify", "-q", c + "^{commit}")
        if rc_ != 0 or out_.strip() != c:
            errs.append(f"{what} is not a commit")
            return False
        if _git("merge-base", "--is-ancestor", c, "HEAD")[0] != 0:
            errs.append(f"{what} is not an ancestor of HEAD")
            return False
        return True

    ut = m.get("git_commit_under_test")
    if commit_ok(ut, "git_commit_under_test"):
        rc = _git("diff", "--quiet", ut, "HEAD", "--", *PRODUCTION_PATHS)[0]
        if rc != 0:
            errs.append("production code (modules/, project/, build.sbt, packaging/) changed between git_commit_under_test and HEAD"
                        if rc == 1 else f"git diff of the production code failed (exit {rc})")
    try:
        ds = (REPO / "datasets" / "dataset-manifest.yaml").read_text(encoding="utf-8")
        mv = re.search(r'^manifest_version: *"?([^"\n]*)"? *$', ds, re.MULTILINE)
        if not mv or not mv.group(1) or m.get("dataset_manifest_version") != mv.group(1):
            errs.append("dataset_manifest_version does not equal datasets/dataset-manifest.yaml manifest_version")
    except OSError:
        errs.append("cannot read datasets/dataset-manifest.yaml")
    ap = m.get("approval") or {}
    if ap.get("approved") is not True:
        errs.append("approval.approved must be the boolean true")
    if not (isinstance(ap.get("approved_by"), str) and ap["approved_by"] and "\n" not in ap["approved_by"]):
        errs.append("approval.approved_by must be a non-empty string without a newline")
    ac = ap.get("approved_commit")
    if commit_ok(ac, "approval.approved_commit"):
        if _git("cat-file", "-e", f"{ac}:{rel}")[0] != 0:
            errs.append("the manifest does not exist in approval.approved_commit")
        else:
            rc = _git("diff", "--quiet", ac, "HEAD", "--", *PINNED_PATHS, cmd0)[0]
            if rc != 0:
                errs.append("pinned experiment code (experiments/collectors/, experiments/emr-spark/, experiments/hadoop-local/, "
                            f"experiments/failure-recovery/, load-tests/, {cmd0}) changed after approval.approved_commit; re-approve"
                            if rc == 1 else f"git diff of the pinned experiment code failed (exit {rc})")
            rc_a, a_txt = _git("cat-file", "blob", f"{ac}:{rel}")
            rc_h, h_txt = _git("cat-file", "blob", f"HEAD:{rel}")
            ba, bh = (_body(a_txt) if rc_a == 0 else None), (_body(h_txt) if rc_h == 0 else None)
            if ba is None or bh is None:
                errs.append("cannot read the manifest at approval.approved_commit or HEAD as one JSON object")
            elif ba != bh:
                errs.append("the manifest (outside its approval block) changed after approval.approved_commit; re-approve")
            elif _body(json.dumps(m)) != bh:
                errs.append("the manifest file differs from HEAD's committed manifest")

    def strings(o: Any):
        if isinstance(o, str):
            yield o
        elif isinstance(o, dict):
            for v in o.values():
                yield from strings(v)
        elif isinstance(o, list):
            for v in o:
                yield from strings(v)

    ph = sorted({x for s in strings([m.get("parameters"), m.get("resource_limits")]) for x in PLACEHOLDER.findall(s)})
    if ph:
        errs.append("unresolved placeholder(s) in parameters or resource_limits: " + " ".join(ph))
    if m.get("environment") == "cloud":
        if not m.get("region"):
            errs.append("region is required for a cloud experiment")
        if ap.get("cost_approved") is not True:
            errs.append("approval.cost_approved must be true (boolean) for a cloud experiment")
    return errs


# ---------------------------------------------------------------- the run


def vector_record(rec: Dict[str, Any]) -> Dict[str, Any]:
    return {k: v for k, v in rec.items() if k != "_vector"}


def main(argv: Optional[List[str]] = None) -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--manifest", required=True)
    mode = ap.add_mutually_exclusive_group()
    mode.add_argument("--validate-only", action="store_true", help="offline: validate the manifest and question set, print the plan; no network, no files")
    mode.add_argument("--probe-only", action="store_true",
                      help="run every gate, the preflight and the three probe steps (permissions, citable IDs, graph mapping), then stop: no per-question call")
    a = ap.parse_args(argv)
    m = X.load_manifest(a.manifest)
    try:
        data = read_benchmark_bytes(m)
    except (Refused, OSError) as e:
        print(f"[retrieval] REFUSED: {e}", flush=True)
        return 3
    errs, b = validate(m, data)
    if a.validate_only:
        if b is not None and isinstance(b.get("questions"), list):
            try:
                print(json.dumps(build_plan(m, b), indent=2, sort_keys=True), flush=True)
            except (KeyError, TypeError, ValueError) as e:
                print(f"[retrieval] no plan: {type(e).__name__}", flush=True)
        for e in errs:
            print(f"[retrieval] REFUSED: {e}", flush=True)
        print(f"[retrieval] validate-only: {'OK' if not errs else f'{len(errs)} refusal(s)'}; nothing was sent or written", flush=True)
        return 0 if not errs else 3
    if errs or b is None:
        for e in errs:
            print(f"[retrieval] REFUSED: {e}", flush=True)
        print("[retrieval] REFUSED before the run: no raw directory was created and no call was made", flush=True)
        return 3
    # Approval gates for every network mode, probe-only and full, inside or outside the runner: the
    # runner's environment markers (SCHOLARCHAIN_EXPERIMENT_OUTPUT, _ID, _SEED) are plain environment
    # variables anyone can set, so run.py does not trust them and repeats the checks itself.
    gerrs = approval_gates(m, a.manifest)
    if gerrs:
        for e in gerrs:
            print(f"[retrieval] REFUSED (approval gate): {e}", flush=True)
        print("[retrieval] REFUSED before the run: no raw directory was created and no call was made", flush=True)
        return 3
    run = X.RawRun(m["id"])
    st: Dict[str, Any] = {"stage": "run-meta", "probe": None, "probe_written": False, "bucket": "", "budget": None, "questions_run": 0}
    try:
        return execute(a, m, b, run, st)
    except Exception as e:  # noqa: BLE001  m3: any failure after the raw run exists still leaves outcome.json and SHA256SUMS
        return failed_exception(run, st, e)


def collect_cloudwatch_safely(run: X.RawRun, ctx: Dict[str, Any], st: Dict[str, Any], window_start: str, period: int) -> Optional[str]:
    """CloudWatch for the run window, AFTER outcome.json exists (r1). Any exception, including a
    ValueError from json.loads inside sc_exp.aws, is recorded as cloudwatch.json with an error
    field (redact, then safe_text) and never changes the exit code. Returns the error text or None."""
    st["stage"] = "cloudwatch"
    try:
        X.collect_cloudwatch(run, ctx, window_start, X.utc_now(), period)
        return None
    except Exception as e:  # noqa: BLE001
        msg = clean_text(f"{type(e).__name__}: {e}", [st.get("bucket") or "", os.environ.get(VOYAGE_KEY_ENV, "")])
        try:
            if not (run.dir / "cloudwatch.json").exists():
                run.write_json("cloudwatch.json", {"window": {"start_utc": window_start, "end_utc": X.utc_now()}, "metrics": [],
                                                   "error": msg, "exception_type": safe_id(type(e).__name__) or "Exception",
                                                   "note": "CloudWatch collection failed after outcome.json was written; the outcome and exit code are unchanged."})
        except Exception:  # noqa: BLE001
            pass
        print(f"[retrieval] CloudWatch collection failed (recorded in cloudwatch.json; outcome and exit code unchanged): {msg}", flush=True)
        return msg


def finish(run: X.RawRun, ctx: Optional[Dict[str, Any]], st: Dict[str, Any], outcome: Dict[str, Any], line: str, rc: int,
           window_start: Optional[str] = None, period: int = 60, settle: float = 0.0) -> int:
    """Every end of a run after the raw run exists, in this order (r1): outcome.json with the full
    stop details, the one-line message, then (if a window exists) the settle sleep and CloudWatch,
    then close (redaction manifest and SHA256SUMS over every file, cloudwatch.json included)."""
    st["stage"] = "outcome"
    run.write_json("outcome.json", outcome)
    print(line, flush=True)
    if ctx is not None and window_start is not None:
        if settle:
            time.sleep(settle)
        collect_cloudwatch_safely(run, ctx, st, window_start, period)
    st["stage"] = "close"
    run.close()
    return rc


def write_probe(run: X.RawRun, st: Dict[str, Any]) -> None:
    """probe.json, once (create-only), from the probe state kept in st."""
    if st["probe"] is not None and not st["probe_written"]:
        st["probe_written"] = True
        run.write_json("probe.json", st["probe"])


def failed_exception(run: X.RawRun, st: Dict[str, Any], e: BaseException) -> int:
    """An exception after the raw run exists: keep the partial probe, write outcome failed_exception
    (exception type, redacted and hex-masked message, the stage), close the run (redaction manifest
    and SHA256SUMS), exit FAILED_EXIT. An outcome already written is kept (create-only)."""
    msg = clean_text(f"{type(e).__name__}: {e}", [st.get("bucket") or "", os.environ.get(VOYAGE_KEY_ENV, "")])
    try:
        write_probe(run, st)
    except Exception:  # noqa: BLE001
        pass
    if not (run.dir / "outcome.json").exists():
        try:
            run.write_json("outcome.json", {"outcome": FAILED_OUTCOME, "exception_type": safe_id(type(e).__name__) or "Exception", "message": msg,
                                            "stage": st["stage"], "questions_run": st["questions_run"],
                                            "budget_used": st["budget"].used if st["budget"] is not None else None, "ended_utc": X.utc_now(),
                                            "note": ("run.py raised an exception after the raw run existed; lines already written are kept and the run "
                                                     "is reported as failed. cloudwatch.json is not collected on this path.")})
        except Exception:  # noqa: BLE001
            pass
    try:
        run.close()
    except Exception:  # noqa: BLE001
        for fn in (run.flush, run.write_redaction_manifest, run.write_sums):
            try:
                fn()
            except Exception:  # noqa: BLE001
                pass
    print(f"[retrieval] FAILED at stage {st['stage']}: {msg}; outcome {FAILED_OUTCOME} recorded; raw={run.rel()}", flush=True)
    return FAILED_EXIT


def execute(a: argparse.Namespace, m: Dict[str, Any], b: Dict[str, Any], run: X.RawRun, st: Dict[str, Any]) -> int:
    p, lim, seed = m["parameters"], m["resource_limits"], int(m["seed"])
    plan = build_plan(m, b)
    print(f"[retrieval] raw results: {run.rel()}", flush=True)
    run.write_json("run-meta.json", {
        "experiment_id": m["id"], "manifest": a.manifest, "manifest_sha256": X.sha256_file(X.REPO / a.manifest),
        "git_commit_under_test": m["git_commit_under_test"], "dataset_manifest_version": m["dataset_manifest_version"],
        "environment": m["environment"], "region": m["region"], "seed": seed, "parameters": meta_parameters(p),
        "resource_limits": lim, "question_set": {"path": p["question_set_path"], "schema": b.get("schema"), "version": b.get("version"),
                                                  "sha256_matches_manifest": True, "questions": len(b["questions"]),
                                                  "in_scope": [q["id"] for q in in_scope(b)],
                                                  "out_of_scope": [q.get("id") for q in b["questions"] if q.get("type") not in IN_SCOPE_TYPES]},
        "plan": plan["planned"], "mode": "probe_only" if a.probe_only else "full",
        "started_utc": X.utc_now(), "raw_dir": run.label()})
    outcome: Dict[str, Any] = {}
    budget = Budget(lim)
    st["budget"] = budget
    pacer = Pacer(float(p["graph"]["request_rate_rps"]))
    deadline = X.mono() + float(lim["max_wall_seconds"]) - float(p.get("wall_margin_seconds", 600))
    try:
        st["stage"] = "preflight"
        ctx = X.preflight(m, run, need_neptune=bool(p["require_neptune"]))
        bucket = e_preflight(m, run, ctx, b, budget, pacer)
        st["bucket"] = bucket
    except X.PreconditionFailed as e:
        outcome.update(outcome="precondition_failed", reason=clean_text(str(e)), paid_calls=0, ended_utc=X.utc_now())
        # no run window yet (preflight failed), so no CloudWatch collection on this path
        return finish(run, None, st, outcome, f"[retrieval] PRECONDITION FAILED: {clean_text(str(e))}", 3)
    window_start = X.utc_now()
    cl = Clients(m, ctx, bucket, run.key)
    v = p["vector"]
    top_k = check_top_k(v["top_k"])
    probe_k = check_top_k(v["probe_top_k"])

    # ---- probe step 1: permissions (GetIndex, QueryVectors with returnMetadata), before anything else
    qs = in_scope(b)
    first = next((q for q in qs if wants_vector(q)), None)
    probe: Dict[str, Any] = {"question_id": first["id"] if first else None, "top_k": probe_k, "indexes": {}}
    st["probe"] = probe
    try:
        return probe_and_questions(a, m, b, run, st, ctx, cl, plan, budget, pacer, deadline, window_start, outcome, first, qs, top_k, probe_k)
    except PermissionStop as ps:  # m2: a 403 from S3 Vectors anywhere in the probe or the run
        msg = permission_message(ps.operation, ps.index)
        if not st["probe_written"]:
            probe.update(stop=msg, stop_rule=PERMISSION_STOP_RULE, mode="probe_only" if a.probe_only else "full")
            probe.setdefault("community_index", None)
            if ps.where in ("probe step 1", "probe step 2"):
                probe["community_index"] = None
            write_probe(run, st)
        st["stage"] = "permission-stop"
        outcome.update(outcome=PERMISSION_OUTCOME, reason=msg, failing_operation=ps.operation, index=ps.index, error=ps.error, where=ps.where,
                       question_id=ps.question_id, required_permissions=list(REQUIRED_PERMISSIONS), questions_run=st["questions_run"],
                       budget_used=budget.used, ended_utc=X.utc_now(), mode="probe_only" if a.probe_only else "full",
                       note=("Permission stop: a 403 from S3 Vectors ended the run where recorded (where); no further call was made, no retry, "
                             "no request without returnMetadata, no community fallback, and no error row was written for it. "
                             "Window rule: stop, keep this run as evidence, go to teardown; IAM is changed only after the window."))
        if ps.where == "probe step 1":
            outcome["paid_calls"] = 0
        return finish(run, ctx, st, outcome, f"[retrieval] STOPPED: {msg}", PERMISSION_EXIT, window_start, int(p.get("cloudwatch_period_seconds", 60)))


def probe_and_questions(a: argparse.Namespace, m: Dict[str, Any], b: Dict[str, Any], run: X.RawRun, st: Dict[str, Any], ctx: Dict[str, Any],
                        cl: "Clients", plan: Dict[str, Any], budget: Budget, pacer: Pacer, deadline: float, window_start: str,
                        outcome: Dict[str, Any], first: Optional[Dict[str, Any]], qs: List[Dict[str, Any]], top_k: int, probe_k: int) -> int:
    p = m["parameters"]
    probe = st["probe"]
    st["stage"] = "probe-permissions"
    pc = permission_check(m, ctx, cl, plan["planned"]["probe_indexes"], budget, pacer)
    probe["permission_check"] = pc
    if pc["denied"]:
        d = pc["denied"]
        raise PermissionStop(d["operation"], d["index"], d["error"], "probe step 1")
    if pc["precondition_failed"]:
        msg = str(pc["precondition_failed"])
        probe.update(stop=msg, community_index=None, stop_rule=PERMISSION_STOP_RULE)
        write_probe(run, st)
        outcome.update(outcome="precondition_failed", reason=msg, questions_run=0, paid_calls=0, budget_used=budget.used, ended_utc=X.utc_now())
        return finish(run, ctx, st, outcome, f"[retrieval] PRECONDITION FAILED: {msg}", 3, window_start, int(p.get("cloudwatch_period_seconds", 60)))

    # ---- probe step 2: one embedding, one query per needed index; the citable-ID stop rule
    st["stage"] = "probe-citable"
    stop_reason = None
    community_index, community_reason = RESEARCHER_INDEX, "no community question"
    if first is not None:
        if not budget.take("embedding"):
            stop_reason = budget.why("embedding")
        else:
            pacer.wait()
            er = cl.embed(first["question"])
            budget.add_tokens(er.get("tokens"))
            probe["embedding"] = vector_record(er)
            if not er.get("ok"):
                stop_reason = "probe embedding failed"
            else:
                for idx in plan["planned"]["probe_indexes"]:
                    if not budget.take("vector_query"):
                        stop_reason = budget.why("vector_query")
                        break
                    pacer.wait()
                    qr = cl.query(idx, er["_vector"], probe_k)
                    probe["indexes"][idx] = qr
                    if not qr.get("ok") and is_denied(qr.get("error")):  # m2: never a citable-ID stop or a community fallback
                        raise PermissionStop("s3vectors:QueryVectors (returnMetadata)", idx, qr.get("error"), "probe step 2")
                need_citable = [i for i in (RESEARCHER_INDEX, PAPER_INDEX) if i in plan["planned"]["probe_indexes"]]
                for idx in need_citable:
                    r = probe["indexes"].get(idx) or {}
                    if stop_reason is None and not (r.get("ok") and r.get("n_citable")):
                        stop_reason = f"probe: no {idx} hit carries a citable {'res:' if idx == RESEARCHER_INDEX else 'work:'} ID"
                if COMMUNITY_INDEX in plan["planned"]["probe_indexes"]:
                    cr = probe["indexes"].get(COMMUNITY_INDEX)
                    community_index, community_reason = decide_community_index(
                        None if cr is None else {"error": None if cr.get("ok") else cr.get("kind", "error"), "hits": cr.get("hits") or []})
    probe["community_index"] = {"chosen": community_index, "reason": community_reason}
    # ---- probe step 3: every distinct citable res: ID of the probe hits must be a graph node
    st["stage"] = "probe-mapping"
    mapping_stop = None
    if stop_reason is None:
        res_ids, work_ids = mapping_candidates(probe["indexes"], plan["planned"]["probe_indexes"])
        mc = mapping_check(cl, res_ids, work_ids, budget, pacer, int(p["abort_after_consecutive_failures"]))
        probe["mapping_check"] = mc
        if mc["first_unmapped"] is not None:
            mapping_stop = mapping_message(mc)
    else:
        probe["mapping_check"] = {"route": "/v1/graph/nodes/{id}", "rule": MAPPING_STOP_RULE, "not_run": "the citable-ID step stopped the probe first"}
    probe["stop"] = stop_reason or mapping_stop
    probe["stop_rule"] = ("stop the run if researcher-profile-v1 or (when needed) paper-abstract-v1 returns no hit with a citable res:/work: ID, "
                          "or the probe embedding fails (exit 4); then " + MAPPING_STOP_RULE)
    probe["mode"] = "probe_only" if a.probe_only else "full"
    write_probe(run, st)
    period = int(p.get("cloudwatch_period_seconds", 60))
    if stop_reason is not None:
        outcome.update(outcome="stopped_probe_no_citable_id" if "citable" in stop_reason else "stopped_probe_failed",
                       reason=stop_reason, questions_run=0, budget_used=budget.used, ended_utc=X.utc_now(),
                       mode="probe_only" if a.probe_only else "full",
                       note="Stop rule of the manifest: no per-question call was made. Reported as a negative result.")
        return finish(run, ctx, st, outcome, f"[retrieval] STOPPED by the probe rule: {stop_reason}", 4, window_start, period)
    mc = probe["mapping_check"]
    if mapping_stop is not None:
        outcome.update(outcome=MAPPING_OUTCOME, reason=mapping_stop, ids_checked=mc["checked"], ids_mapped=mc["mapped"],
                       ids_total=mc["ids"], first_unmapped=mc["first_unmapped"], unmapped_by_kind=mc["unmapped_by_kind"],
                       graph_route_failures=mc["graph_route_failures"], work_ids_not_checkable=len(mc["not_checkable"]),
                       questions_run=0, budget_used=budget.used, ended_utc=X.utc_now(), mode="probe_only" if a.probe_only else "full",
                       note=("Mapping stop: a vector-hit res: ID did not resolve on GET /v1/graph/nodes/{id} (or the route failed: see "
                             "graph_route_failures); no per-question call was made. Reported as a negative result."))
        return finish(run, ctx, st, outcome, f"[retrieval] STOPPED by the probe mapping rule: {mapping_stop}", MAPPING_EXIT, window_start, period)
    if a.probe_only:
        msg = mapping_message(mc)
        outcome.update(outcome=PROBE_ONLY_OUTCOME, reason=msg, ids_checked=mc["checked"], ids_mapped=mc["mapped"], ids_total=mc["ids"],
                       work_ids_not_checkable=len(mc["not_checkable"]), community_index=probe["community_index"], questions_run=0,
                       budget_used=budget.used, budget_caps=budget.caps, paid_queries=0, ended_utc=X.utc_now(), mode="probe_only",
                       note="Probe only: preflight, permission check, citable-ID probe and mapping check passed; no per-question call was made.")
        return finish(run, ctx, st, outcome, f"[retrieval] probe-only OK: {msg}; raw={run.rel()}", 0, window_start, period)

    # ---- questions, in file order
    limit = int(p["abort_after_consecutive_failures"])
    modes = {"graph": ModeState(limit), "vector": ModeState(limit)}
    counts = {"graph": {}, "vector": {}}  # type: Dict[str, Dict[str, int]]

    def bump(mode: str, status: str) -> None:
        counts[mode][status] = counts[mode].get(status, 0) + 1

    st["stage"] = "questions"
    for q in qs:
        st["questions_run"] += 1
        base = {"question_id": q["id"], "type": q["type"], "seed_node_id": q["seed_node_id"], "window": q.get("window")}
        # graph
        if not wants_graph(q):
            row = dict(base, status="not_applicable",
                       reason="seed is not a res: researcher node; the neighbors route takes res: seeds only (no request made)"
                       if not RES.match(q["seed_node_id"]) else "modes include neither graph nor fused")
        elif modes["graph"].stopped_reason:
            row = dict(base, status="not_run", reason=modes["graph"].stopped_reason)
        elif X.mono() >= deadline:
            row = dict(base, status="not_run", reason="max_wall_seconds margin reached")
        elif not budget.take("graph"):
            row = dict(base, status="not_run", reason=budget.why("graph"))
        else:
            pacer.wait()
            path = neighbors_path(q["seed_node_id"], q.get("window"), p["graph"])
            gr = cl.graph(path)
            modes["graph"].result(bool(gr.get("ok")))
            row = dict(base, status="ok" if gr.get("ok") else "error", request={"edgeType": p["graph"]["edge_type"], "depth": p["graph"]["depth"],
                                                                                "limit": p["graph"]["limit"], "window": q.get("window")}, **{k: v2 for k, v2 in gr.items() if k != "ok"})
        bump("graph", row["status"])
        run.append_jsonl("graph.jsonl", row)
        # vector
        if not wants_vector(q):
            continue
        idx = index_for(q["type"], community_index)
        vbase = dict(base, index=idx, index_reason=(community_reason if q["type"] == "community" else "fixed by type"))
        if modes["vector"].stopped_reason:
            vrow = dict(vbase, status="not_run", reason=modes["vector"].stopped_reason)
        elif X.mono() >= deadline:
            vrow = dict(vbase, status="not_run", reason="max_wall_seconds margin reached")
        elif not budget.take("embedding"):
            vrow = dict(vbase, status="not_run", reason=budget.why("embedding"))
        else:
            pacer.wait()
            er = cl.embed(q["question"])
            budget.add_tokens(er.get("tokens"))
            run.append_jsonl("embeddings.jsonl", dict(base, **vector_record(er)))
            if not er.get("ok"):
                modes["vector"].result(False)
                vrow = dict(vbase, status="error", stage="embedding", kind=er.get("kind"))
            elif not budget.take("vector_query"):
                vrow = dict(vbase, status="not_run", reason=budget.why("vector_query"))
            else:
                pacer.wait()
                qr = cl.query(idx, er["_vector"], top_k)
                if not qr.get("ok") and is_denied(qr.get("error")):  # m2: stop the run, no error row, no further call
                    raise PermissionStop("s3vectors:QueryVectors (returnMetadata)", idx, qr.get("error"), f"question {q['id']}", question_id=q["id"])
                modes["vector"].result(bool(qr.get("ok")))
                vrow = dict(vbase, status="ok" if qr.get("ok") else "error", stage="query", embedding_hmac=er.get("embedding_hmac"),
                            **{k: v2 for k, v2 in qr.items() if k not in ("ok", "index")})
        bump("vector", vrow["status"])
        run.append_jsonl("vectors.jsonl", vrow)

    outcome.update(outcome="completed", questions_in_scope=len(qs), rows=counts, budget_used=budget.used, budget_caps=budget.caps,
                   modes_stopped={k: s.stopped_reason for k, s in modes.items()}, community_index=probe["community_index"],
                   mapping_check={"ids_checked": mc["checked"], "ids_mapped": mc["mapped"], "work_ids_not_checkable": len(mc["not_checkable"])},
                   paid_queries=0, ended_utc=X.utc_now(), mode="full",
                   note=("Failures inside the run are results rows (status error or not_run), never dropped. ended_utc is the end of the "
                         "questions; cloudwatch.json is collected after this file, following cloudwatch_settle_seconds."))
    return finish(run, ctx, st, outcome, f"[retrieval] completed: graph {counts['graph']} vector {counts['vector']} raw={run.rel()}", 0,
                  window_start, int(p.get("cloudwatch_period_seconds", 60)), float(p.get("cloudwatch_settle_seconds", 0)))


def entry(argv: Optional[List[str]] = None) -> int:
    X.install_signal_handlers()
    try:
        return main(argv)
    except KeyboardInterrupt as e:  # SIGINT or SIGTERM: record, do not lose the run
        return X.record_interrupt(str(e))


if __name__ == "__main__":
    sys.exit(entry())
