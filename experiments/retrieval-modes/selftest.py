#!/usr/bin/env python3
"""Offline self-test of experiments/retrieval-modes/run.py. Owner: experiment-engineer.

  python3 -I experiments/retrieval-modes/selftest.py [--keep-dir DIR]
  python3 -I experiments/retrieval-modes/selftest.py --draft <rag-engineer draft JSON>
  python3 -I experiments/retrieval-modes/selftest.py --emit-from-draft <draft JSON> > experiments/retrieval-modes/benchmark-v1.json

Process starts are BLOCKED: a guard (ProcessGuard) replaces subprocess.run, Popen, call,
check_call, check_output, getoutput, getstatusoutput and os.system, popen, exec*, spawn* and
posix_spawn* for the whole run. Only in-process stubs answer (the git cat-file lookup of
hex_allowlist and the git calls of the derive provenance), and any other attempt fails the suite.
Network sockets are NOT blocked: there is no socket guard. They are avoided by stubbing, because
sc_exp.preflight, sc_exp.aws, the CloudWatch collector, the service API client, the Voyage client and
run.py's subprocess and git hooks are replaced by in-process fakes, so no AWS, Terraform, Voyage or
model call is made. A code path that opened a socket without going through one of those fakes would
not be stopped by this self-test.
Raw output goes to a temporary directory (or --keep-dir, which must be outside the repository);
nothing is written under experiments/results/. Everything produced is SYNTHETIC test input, never
a result.

  python3 -I experiments/retrieval-modes/selftest.py --write-filled-copy DIR
  python3 -I experiments/retrieval-modes/selftest.py --manifest-file DIR/e-retrieval-modes-dev.filled.json --benchmark-file DIR/benchmark-v1.filled.json
writes a FILLED copy outside the repository (review, sha256, estimates, approval filled) and runs the
suite with that copy as the fixture source; the real files are never written.

--emit-from-draft prints the restructuring of the rag-engineer draft (schema scholarchain-benchmark.v1)
into scholarchain-retrieval-benchmark.v1: field renames and a flat relevant list only, review fields
null. --draft checks that benchmark-v1.json is a lossless restructuring of the given draft: converting
the file back gives the draft exactly (deep equality), and converting the draft gives the file
exactly apart from the review block.
"""

from __future__ import annotations

import argparse
import hashlib
import importlib.util
import json
import os
import signal
import sys
import tempfile
import types
from pathlib import Path
from typing import Any, Dict, List, Optional, Tuple

HERE = Path(__file__).resolve().parent
REPO = HERE.parents[1]
sys.path.insert(0, str(REPO / "experiments" / "collectors"))
sys.path.insert(0, str(REPO / "experiments" / "analysis"))
import sc_exp as X  # noqa: E402
import hex_allowlist as HX  # noqa: E402

MANIFEST_REL = "experiments/manifests/e-retrieval-modes-dev.json"
BENCH = HERE / "benchmark-v1.json"
# The fixture sources. --manifest-file / --benchmark-file point them at a copy (for example a filled
# copy written by --write-filled-copy into the scratchpad); every test reads these in memory and no
# test depends on whether the on-disk files are filled or approved (B1).
SRC_MANIFEST = REPO / MANIFEST_REL
SRC_BENCH = BENCH
SKEY = "synthetic-service-key-Q7Z1x9"
VKEY = "synthetic-voyage-key-K3W8m2"
BUCKET = "synthetic-vector-bucket-p4r6"
FAKE_TEXT_SHA = "sha256:" + "c0ffee" * 10 + "abcd"
FAKE_RUN = "run:" + "5e" * 16


def load(path: Path, name: str):
    spec = importlib.util.spec_from_file_location(name, path)
    mod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mod)  # type: ignore
    return mod


# ---------------------------------------------------------------- draft restructuring (documented, lossless)

V1 = "scholarchain-retrieval-benchmark.v1"
DRAFT_SCHEMA = "scholarchain-benchmark.v1"
CORE = ("id", "type", "question", "seedId", "window", "modes", "labelsComplete", "relevant")
EXTRAS = ("seedSrc", "targetId", "note", "graphNote", "checkableFacts", "expected", "src")
METHOD_REF = {"collaborator": ["labelMethod.collaboratorRelevance", "labelMethod.collaboratorGrade"], "path": ["labelMethod.pathRelevance"],
              "community": ["labelMethod.communityRelevance"], "topic": ["labelMethod.topicRelevance"],
              "institution": ["labelMethod.institutionRelevance"], "metric": [], "abstention": []}
IN_SCOPE = ("collaborator", "community", "topic", "institution")
OUT_REASON = {"path": "out of E's retrieval scoring: the labels are paths, not a ranked ID list; kept with checkableFacts for answer evaluation",
              "metric": "out of E's retrieval scoring: numeric facts (checkableFacts), no relevant IDs",
              "abstention": "out of E's retrieval scoring: an expected abstention (expected), no relevant IDs"}


def q_to_v1(q: Dict[str, Any]) -> Dict[str, Any]:
    unknown = set(q) - set(CORE) - set(EXTRAS)
    assert not unknown, f"{q.get('id')}: unknown draft keys {sorted(unknown)}"
    assert "window" in q, f"{q.get('id')}: no window key"
    assert q.get("labelsComplete", True) is not None, f"{q.get('id')}: explicit null labelsComplete would not round-trip"
    t = q["type"]
    out: Dict[str, Any] = {"id": q["id"], "type": t, "question": q["question"], "seed_node_id": q["seedId"]}
    if "seedSrc" in q:
        out["seedSrc"] = q["seedSrc"]
    if "targetId" in q:
        out["targetId"] = q["targetId"]
    out["window"] = q["window"]
    out["modes"] = q["modes"]
    out["e_scoring"] = {"in_scope": t in IN_SCOPE, "reason": "scored by E (retrieval modes)" if t in IN_SCOPE else OUT_REASON[t]}
    out["labels_complete"] = q.get("labelsComplete")
    prov: Dict[str, Any] = {"method_ref": METHOD_REF[t]}
    rel = q.get("relevant")
    src_to_prov = False
    if rel is None:
        out["relevant"] = []
        prov["labels"] = "none in the draft (checkableFacts or expected only)"
    elif all(isinstance(x, str) for x in rel):
        out["relevant"] = list(rel)
        src_to_prov = True
    elif all(isinstance(x, dict) and set(x) == {"id", "grade", "src"} for x in rel):
        ids = [x["id"] for x in rel]
        assert len(set(ids)) == len(ids), f"{q['id']}: duplicate relevant IDs"
        out["relevant"] = ids
        out["relevance_grades"] = {x["id"]: x["grade"] for x in rel}
        prov["per_label_src"] = {x["id"]: x["src"] for x in rel}
    elif all(isinstance(x, dict) and "path" in x for x in rel):
        out["relevant"] = []
        out["relevant_paths"] = rel
        prov["labels"] = "paths (relevant_paths), not a flat ID list"
    else:
        raise AssertionError(f"{q['id']}: unrecognised relevant shape")
    if "src" in q and src_to_prov:
        prov["src"] = q["src"]
    out["label_provenance"] = prov
    for k in ("note", "graphNote", "checkableFacts", "expected"):
        if k in q:
            out[k] = q[k]
    if "src" in q and not src_to_prov:
        out["src"] = q["src"]
    return out


def q_from_v1(v: Dict[str, Any]) -> Dict[str, Any]:
    d: Dict[str, Any] = {"id": v["id"], "type": v["type"], "question": v["question"], "seedId": v["seed_node_id"], "window": v["window"], "modes": v["modes"]}
    for k in EXTRAS:
        if k in v:
            d[k] = v[k]
    if v["labels_complete"] is not None:
        d["labelsComplete"] = v["labels_complete"]
    prov = v["label_provenance"]
    if "relevant_paths" in v:
        d["relevant"] = v["relevant_paths"]
    elif "per_label_src" in prov:
        d["relevant"] = [{"id": i, "grade": v["relevance_grades"][i], "src": prov["per_label_src"][i]} for i in v["relevant"]]
    elif "labels" in prov:
        pass
    else:
        d["relevant"] = v["relevant"]
        if "src" in prov:
            d["src"] = prov["src"]
    return d


def to_v1(draft: Dict[str, Any]) -> Dict[str, Any]:
    assert draft.get("schema") == DRAFT_SCHEMA
    assert set(draft) == {"schema", "version", "status", "createdFrom", "labelMethod", "questions"}, sorted(draft)
    return {
        "schema": V1,
        "version": draft["version"],
        "status": draft["status"],
        "restructured_from": {"schema": draft["schema"], "by": "experiment-engineer",
                              "how": "experiments/retrieval-modes/selftest.py --emit-from-draft: field restructuring only, every question and label kept; lossless check: selftest.py --draft"},
        "review": {"reviewed_by": None, "reviewed_on": None, "method": None},
        "e_scoring_rule": {"in_scope_types": list(IN_SCOPE), "out_of_scope_types": ["path", "metric", "abstention"],
                           "note": "relevant is a flat ID list; relevance_grades (from the draft's grade, min(jointPublicationCount, 3)) give graded nDCG where present; out-of-scope items keep checkableFacts / expected and are never sent by E"},
        "createdFrom": draft["createdFrom"],
        "labelMethod": draft["labelMethod"],
        "questions": [q_to_v1(q) for q in draft["questions"]],
    }


def from_v1(v: Dict[str, Any]) -> Dict[str, Any]:
    return {"schema": v["restructured_from"]["schema"], "version": v["version"], "status": v["status"],
            "createdFrom": v["createdFrom"], "labelMethod": v["labelMethod"], "questions": [q_from_v1(q) for q in v["questions"]]}


def draft_check(draft_path: Path) -> int:
    draft = json.loads(draft_path.read_text(encoding="utf-8"))
    v1 = json.loads(BENCH.read_text(encoding="utf-8"))
    checks: List[Tuple[bool, str]] = []
    checks.append((from_v1(v1) == draft, "benchmark-v1.json converted back equals the draft exactly (every question, field and label)"))
    fwd = to_v1(draft)
    fwd["review"] = v1.get("review")
    checks.append((fwd == v1, "the draft converted forward equals benchmark-v1.json exactly (review block excepted)"))
    dq, vq = draft["questions"], v1["questions"]
    checks.append(([q["id"] for q in dq] == [q["id"] for q in vq] and len(vq) == 37, f"37 question IDs in the same order ({len(vq)} in the file)"))
    n_ids = sum(len(q["relevant"]) for q in vq)
    n_draft = sum(len(q.get("relevant") or []) for q in dq if all(isinstance(x, (str, dict)) and (isinstance(x, str) or "id" in x) for x in q.get("relevant") or []))
    checks.append((n_ids == n_draft, f"flat relevant IDs: {n_ids} in the file, {n_draft} ID labels in the draft"))
    for ok, msg in checks:
        print(("PASS " if ok else "FAIL ") + msg)
    by_type: Dict[str, int] = {}
    for q in vq:
        by_type[q["type"]] = by_type.get(q["type"], 0) + 1
    print("questions by type: " + ", ".join(f"{k} {v}" for k, v in sorted(by_type.items())))
    return 0 if all(ok for ok, _ in checks) else 1


# ---------------------------------------------------------------- fakes


def mk_resp(status: Optional[int], body: Any = None, error: Optional[str] = None, raw: Optional[bytes] = None) -> X.Resp:
    r = X.Resp()
    r.status = status
    r.body = raw if raw is not None else (b"" if body is None else json.dumps(body).encode("utf-8"))
    r.error = error
    r.t_send_utc = X.utc_now()
    r.t_send = X.mono()
    r.t_recv = r.t_send + 0.004
    return r


def h32(s: str) -> str:
    return hashlib.sha256(s.encode()).hexdigest()[:32]


class FakeService:
    """The ScholarChain API for the neighbors route only."""

    timeout = 1.0

    def __init__(self, bench: Dict[str, Any], fail: Optional[Dict[str, str]] = None, precheck_status: int = 200,
                 node_fail: Optional[Dict[int, str]] = None):
        self.neigh = {q["seed_node_id"]: q["relevant"] for q in bench["questions"] if q["type"] == "collaborator"}
        self.fail = fail or {}
        self.precheck_status = precheck_status
        self.node_fail = node_fail or {}  # 1-based ordinal of the node GET -> "404" | "500" | "transport" | "400"
        self.paths: List[str] = []  # neighbors requests
        self.node_paths: List[str] = []  # GET /v1/graph/nodes/{id} (the mapping check)

    def node(self, path: str):
        import urllib.parse as up

        self.node_paths.append(path)
        nid = up.unquote(path.split("/")[4])
        how = self.node_fail.get(len(self.node_paths))
        if nid.startswith("work:"):
            return mk_resp(422, {"error": {"code": "GRAPH_QUERY_UNSUPPORTED"}})
        if how == "404":
            return mk_resp(404, {"error": {"code": "NODE_NOT_FOUND", "message": "no researcher node " + "ab" * 20}})
        if how == "500":
            return mk_resp(502, {"error": {"code": "DOWNSTREAM_FAILURE", "message": "trace " + "cd" * 20 + " at 10.9.8.7"}})
        if how == "400":
            return mk_resp(400, {"error": {"code": "INVALID_ID"}})
        if how == "transport":
            return mk_resp(None, error="TimeoutError: timed out after 1s at 10.1.2.3 " + "ef" * 20)
        return mk_resp(200, {"schemaVersion": "scholarchain-graph-node.v1", "nodeId": nid, "kind": "RESEARCHER",
                             "properties": {"displayName": "Synthetic Person", "communityId": "community-0007", "sourceRunId": FAKE_RUN},
                             "links": {"neighbors": f"/v1/graph/nodes/{nid}/neighbors"}})

    def call(self, method, path, body=None, headers=None, auth=True):
        assert method == "GET" and auth is True
        import urllib.parse as up

        p, _, qs = path.partition("?")
        if not p.endswith("/neighbors"):
            return self.node(path)
        self.paths.append(path)
        seed = up.unquote(p.split("/")[4])
        args = dict(up.parse_qsl(qs))
        if seed == "res:fa538e035c343c75ca6998db03dd2589" and self.precheck_status != 200:
            return mk_resp(self.precheck_status, {"error": {"code": "GRAPH_QUERY_FAILED"}})
        how = self.fail.get(seed)
        if how == "http":
            return mk_resp(500, {"error": {"code": "GRAPH_UNAVAILABLE", "message": "trace " + "ab" * 20}})
        if how == "transport":
            return mk_resp(None, error="TimeoutError: timed out after 1s at 10.1.2.3")
        if how == "malformed":
            return mk_resp(200, raw=b"<html>not json</html>")
        ids = self.neigh.get(seed, ["res:" + h32(seed + "x")])
        items = [{"nodeId": i, "kind": "researcher", "depth": 1, "edgeType": "COAUTHORED_WITH",
                  "via": {"fromNodeId": seed, "edgeId": "edge:" + h32(seed + i)},
                  "edge": {"lastCollaborationYear": 2021, "firstCollaborationYear": 2017, "jointPublicationCount": 2 + len(i) % 3},
                  "title": None, "supportingWorksPath": "support/" + h32(seed + i + "w") + ".json"} for i in ids]  # the service's item shape
        items.append({"nodeId": "weird-" + "9f" * 20, "kind": "researcher", "depth": 1})  # dropped: not a StableId
        return mk_resp(200, {"schemaVersion": "scholarchain-graph-neighbors.v1", "nodeId": seed, "edgeType": args.get("edgeType"),
                             "depth": int(args.get("depth", 0)), "window": args.get("window", "1000-2027"), "limit": int(args.get("limit", 0)),
                             "items": items, "count": len(items), "exhaustive": True, "nextCursor": "c1." + "de" * 24,
                             "requestId": "req_" + "1a" * 16})


class FakeVoyage:
    timeout = 1.0

    def __init__(self, fail_after: Optional[int] = None):
        self.calls = 0
        self.bodies: List[Dict[str, Any]] = []
        self.fail_after = fail_after

    def call(self, method, path, body=None, headers=None, auth=True):
        assert method == "POST" and path == "/v1/embeddings" and auth is False
        assert (headers or {}).get("Authorization") == "Bearer " + VKEY
        self.calls += 1
        self.bodies.append(body)
        if self.fail_after is not None and self.calls > self.fail_after:
            return mk_resp(429, {"detail": f"rate limited for key {VKEY} bucket {BUCKET} id " + "77" * 20})
        seedb = hashlib.sha256(body["input"][0].encode()).digest()
        vec = [((seedb[i % 32] + i) % 97) / 97.0 - 0.5 or 0.01 for i in range(1024)]
        return mk_resp(200, {"data": [{"embedding": vec, "index": 0}], "model": "voyage-4-lite",
                             "usage": {"total_tokens": max(1, len(body["input"][0].split()))}})


class FakeAwsCli:
    """run.py's SUBPROCESS_RUN: the aws s3vectors query-vectors CLI."""

    def __init__(self, bench: Dict[str, Any], citable: bool = True, community_rid: bool = False, sigterm_at: Optional[int] = None,
                 deny: Optional[Dict[str, str]] = None, deny_from: Optional[Dict[str, int]] = None):
        self.calls: List[List[str]] = []
        self.citable, self.community_rid, self.sigterm_at = citable, community_rid, sigterm_at
        self.deny = deny or {}  # index -> "403" (AccessDeniedException) or "throttle" (a non-403 error)
        self.deny_from = deny_from or {}  # index -> the n-th call on that index (1-based) from which it answers 403
        self.per_index: Dict[str, int] = {}
        self.res_ids = sorted({i for q in bench["questions"] if q["type"] in ("collaborator", "community", "institution") for i in q["relevant"]})
        self.work_ids = sorted({i for q in bench["questions"] if q["type"] == "topic" for i in q["relevant"]})

    def __call__(self, cmd, capture_output=True, text=True, timeout=60, env=None):
        self.calls.append(list(cmd))
        if self.sigterm_at is not None and len(self.calls) == self.sigterm_at:
            os.kill(os.getpid(), signal.SIGTERM)
        assert cmd[:3] == ["aws", "s3vectors", "query-vectors"], cmd[:3]
        a = {cmd[i]: cmd[i + 1] for i in range(3, len(cmd) - 1) if cmd[i].startswith("--") and not cmd[i + 1].startswith("--")}
        assert a["--vector-bucket-name"] == BUCKET and "--return-metadata" in cmd and "--return-distance" in cmd
        qv = json.loads(a["--query-vector"])["float32"]
        assert len(qv) == 1024
        idx, k = a["--index-name"], int(a["--top-k"])
        assert 1 <= k <= 30
        self.per_index[idx] = self.per_index.get(idx, 0) + 1
        if self.deny.get(idx) == "403" or (idx in self.deny_from and self.per_index[idx] >= self.deny_from[idx]):
            return types.SimpleNamespace(returncode=254, stdout="", stderr=(
                "An error occurred (AccessDeniedException) when calling the QueryVectors operation: User: arn:aws:sts::123456789012:assumed-role/op/x "
                f"is not authorized to perform: s3vectors:GetVectors on resource: arn:aws:s3vectors:us-east-2:123456789012:bucket/{BUCKET}/index/{idx} "
                f"(bucket {BUCKET}, request " + "7e" * 20 + ")"))
        if self.deny.get(idx) == "throttle":
            return types.SimpleNamespace(returncode=254, stdout="", stderr=f"An error occurred (ThrottlingException) when calling the QueryVectors operation: Rate exceeded for {BUCKET}")
        off = int(abs(qv[0]) * 1000) % 7
        hits = []
        for n in range(k):
            common = {"textUri": f"s3://{BUCKET}/semantic-context/x/{n}.txt", "textSha256": FAKE_TEXT_SHA, "runId": FAKE_RUN,
                      "sourceDataset": "crossref+dblp+openalex", "embeddingModelVersion": "voyage-4-lite", "chunkOrdinal": n % 2,
                      "windowStart": 1000, "windowEnd": 2027, "schemaVersion": 1}
            if idx == "researcher-profile-v1":
                rid = self.res_ids[(off + n // 2) % len(self.res_ids)]
                md = dict(common, documentType="researcher-profile", entityId=rid,
                          communityId=("community-0007" if n % 3 else "f00d" * 10))
                if self.citable:
                    md["researcherId"] = rid
            elif idx == "paper-abstract-v1":
                md = dict(common, documentType="paper-abstract", entityId=self.work_ids[(off + n) % len(self.work_ids)])
            else:
                cid = self.res_ids[(off + n) % len(self.res_ids)]
                md = dict(common, documentType="collaboration-community", entityId=cid, communityId=cid)
                if self.community_rid:
                    md["researcherId"] = cid
            hits.append({"key": ("vec:" + h32(idx + str(n))) if n != 1 else "odd-key-" + "3c" * 20, "distance": 0.1 + n / 100.0, "metadata": md})
        return types.SimpleNamespace(returncode=0, stdout=json.dumps({"vectors": hits, "distanceMetric": "cosine"}), stderr="")


GETINDEX_DENY: set = set()  # indexes whose get-index answers AccessDeniedException (set per test)
GETINDEX_FAIL: set = set()  # indexes whose get-index fails with a non-403 error (set per test)


def fake_aws(region, service, op, *args, timeout=60):
    if not op.startswith(X.READ_ONLY_VERBS):
        raise X.AwsError(f"refusing non-read-only AWS operation {service} {op}")
    if (service, op) == ("s3vectors", "get-index") and args[args.index("--index-name") + 1] in GETINDEX_DENY:
        raise X.AwsError("s3vectors get-index exit 254: An error occurred (AccessDeniedException) when calling the GetIndex operation: "
                         f"User: arn:aws:sts::123456789012:assumed-role/op/x is not authorized to perform: s3vectors:GetIndex (bucket {BUCKET})")
    if (service, op) == ("s3vectors", "get-index") and args[args.index("--index-name") + 1] in GETINDEX_FAIL:
        raise X.AwsError(f"s3vectors get-index exit 254: An error occurred (ThrottlingException) when calling the GetIndex operation: Rate exceeded ({BUCKET})")
    if (service, op) == ("ecs", "describe-services"):
        return {"services": [{"taskDefinition": "synthetic-td:7", "status": "ACTIVE"}]}
    if (service, op) == ("ecs", "describe-task-definition"):
        return {"taskDefinition": {"containerDefinitions": [{"environment": [
            {"name": "SCHOLARCHAIN_S3_VECTORS_BUCKET", "value": BUCKET},
            {"name": "SCHOLARCHAIN_EMBEDDING_MODEL_ID", "value": "voyage-4-lite"}]}]}}
    if (service, op) == ("s3vectors", "get-index"):
        return {"index": {"dimension": 1024, "distanceMetric": "cosine", "dataType": "float32",
                          "indexArn": "arn:aws:s3vectors:us-east-2:123456789012:bucket/" + BUCKET + "/index/x"}}
    raise X.AwsError(f"unexpected {service} {op}")


# ---------------------------------------------------------------- fixtures


def good_fixture() -> Tuple[Dict[str, Any], bytes, Dict[str, Any]]:
    """The source manifest and benchmark (the real files, or the copies given by flag), with the
    human-filled fields filled in memory only (review, question_set_sha256, USD estimates)."""
    m = json.loads(SRC_MANIFEST.read_text(encoding="utf-8"))
    b = json.loads(SRC_BENCH.read_text(encoding="utf-8"))
    b["review"] = {"reviewed_by": "synthetic reviewer", "reviewed_on": "2026-11-28", "method": "synthetic self-test value"}
    data = json.dumps(b, indent=2, ensure_ascii=False).encode("utf-8")
    m["parameters"]["question_set_sha256"] = hashlib.sha256(data).hexdigest()
    m["resource_limits"]["est_embedding_cost_cap_usd"] = 0.05
    m["resource_limits"]["est_aws_cost_cap_usd"] = 0.5
    return m, data, b


def nulled_fixture() -> Tuple[Dict[str, Any], bytes]:
    """An in-memory copy of the sources with the 6 human-filled fields null, as committed before
    the content commit (replaces every check that used to read the on-disk state)."""
    m = json.loads(SRC_MANIFEST.read_text(encoding="utf-8"))
    b = json.loads(SRC_BENCH.read_text(encoding="utf-8"))
    b["review"] = {"reviewed_by": None, "reviewed_on": None, "method": None}
    m["parameters"]["question_set_sha256"] = None
    m["resource_limits"]["est_embedding_cost_cap_usd"] = None
    m["resource_limits"]["est_aws_cost_cap_usd"] = None
    m["approval"] = {"approved": False, "approved_by": None, "approved_commit": None, "cost_approved": False}
    return m, json.dumps(b, indent=2, ensure_ascii=False).encode("utf-8")


def unapproved(m: Dict[str, Any]) -> Dict[str, Any]:
    m = json.loads(json.dumps(m))
    m["approval"] = {"approved": False, "approved_by": None, "approved_commit": None, "cost_approved": False}
    return m


def approved(m: Dict[str, Any]) -> Dict[str, Any]:
    m = json.loads(json.dumps(m))
    m["approval"] = {"approved": True, "approved_by": "synthetic approver", "approved_commit": FAKE_APPROVED_COMMIT, "cost_approved": True}
    return m


FAKE_APPROVED_COMMIT = "1" * 40


def write_filled_copy(d: Path) -> Tuple[Path, Path]:
    """A FILLED copy of the real manifest and benchmark in d (outside the repository): review filled,
    question_set_sha256 = sha256 of the written benchmark, USD estimates filled, approved with a
    synthetic approved_commit. The real files are never written."""
    d = d.resolve()
    if REPO.resolve() == d or REPO.resolve() in d.parents:
        raise SystemExit("--write-filled-copy must be outside the repository")
    d.mkdir(parents=True, exist_ok=True)
    m = json.loads((REPO / MANIFEST_REL).read_text(encoding="utf-8"))
    b = json.loads(BENCH.read_text(encoding="utf-8"))
    b["review"] = {"reviewed_by": "synthetic reviewer (filled copy)", "reviewed_on": "2026-11-28", "method": "synthetic filled copy for selftest B1"}
    bp, mp = d / "benchmark-v1.filled.json", d / "e-retrieval-modes-dev.filled.json"
    data = (json.dumps(b, indent=2, ensure_ascii=False) + "\n").encode("utf-8")
    with open(bp, "xb") as fh:
        fh.write(data)
    m["parameters"]["question_set_sha256"] = hashlib.sha256(data).hexdigest()
    m["resource_limits"]["est_embedding_cost_cap_usd"] = 0.05
    m["resource_limits"]["est_aws_cost_cap_usd"] = 0.5
    m = approved(m)
    with open(mp, "x", encoding="utf-8") as fh:
        fh.write(json.dumps(m, indent=2) + "\n")
    return mp, bp


def fast(m: Dict[str, Any]) -> Dict[str, Any]:
    m = json.loads(json.dumps(m))
    m["parameters"]["graph"]["request_rate_rps"] = 1000
    m["resource_limits"]["max_request_rate_rps"] = 1000
    m["parameters"]["cloudwatch_settle_seconds"] = 0
    return m


def mutate_bench(b: Dict[str, Any], fn) -> bytes:
    b = json.loads(json.dumps(b))
    fn(b)
    return json.dumps(b).encode("utf-8")


def with_sha(m: Dict[str, Any], data: bytes) -> Dict[str, Any]:
    m = json.loads(json.dumps(m))
    m["parameters"]["question_set_sha256"] = hashlib.sha256(data).hexdigest()
    return m


# ---------------------------------------------------------------- tests


def test_validation(R) -> list:
    out = []
    m, data, b = good_fixture()
    errs, _ = R.validate(m, data)
    out.append((errs == [], f"the real manifest and benchmark validate once the human fields are filled ({errs})"))
    nm, nd = nulled_fixture()
    real_errs, _ = R.validate(nm, nd)
    want = {"question_set_sha256 is null", "est_aws_cost_cap_usd is null", "est_embedding_cost_cap_usd is null",
            "review.reviewed_by is null", "review.reviewed_on is null", "review.method is null"}
    out.append((len(real_errs) == 6 and all(any(w in e for e in real_errs) for w in want),
                f"an in-memory copy with the 6 human-filled fields null is refused for exactly those 6 ({len(real_errs)} refusals)"))
    if SRC_MANIFEST != REPO / MANIFEST_REL:
        se, _ = R.validate(json.loads(SRC_MANIFEST.read_text(encoding="utf-8")), SRC_BENCH.read_bytes())
        out.append((se == [], f"the given source copy is FILLED: it validates as-is, with no refusal ({se})"))

    def refused(name: str, mm: Dict[str, Any], dd: bytes, needle: str) -> None:
        e, _ = R.validate(mm, dd)
        out.append((any(needle in x for x in e), f"refused: {name}"))

    m0 = json.loads(json.dumps(m))
    m0["parameters"]["question_set_sha256"] = None
    refused("question_set_sha256 null", m0, data, "question_set_sha256 is null")
    m0 = json.loads(json.dumps(m))
    m0["parameters"]["question_set_sha256"] = "0" * 64
    refused("question set sha256 mismatch", m0, data, "does not match")
    m0 = json.loads(json.dumps(m))
    m0["resource_limits"]["max_questions"] = 2
    refused("more questions than max_questions", m0, data, "more than resource_limits.max_questions")
    d = mutate_bench(b, lambda x: x["questions"][0].__setitem__("seed_node_id", "res:XYZ"))
    refused("seed not res:<32 hex>", with_sha(m, d), d, "seed_node_id must be res:")
    d = mutate_bench(b, lambda x: x["questions"][1].__setitem__("window", "2021-20"))
    refused("window not YYYY-YYYY", with_sha(m, d), d, "window must be YYYY-YYYY")
    d = mutate_bench(b, lambda x: x["questions"][1].__setitem__("window", "2025-2021"))
    refused("window start after end", with_sha(m, d), d, "window must be YYYY-YYYY")
    d = mutate_bench(b, lambda x: x["questions"][1].__setitem__("id", "C01"))
    refused("duplicate question id", with_sha(m, d), d, "duplicate id")
    d = mutate_bench(b, lambda x: x["questions"][2].__setitem__("relevant", []))
    refused("relevant empty on an in-scope question", with_sha(m, d), d, "relevant is empty")
    d = mutate_bench(b, lambda x: x["questions"][3].pop("label_provenance"))
    refused("label_provenance missing", with_sha(m, d), d, "label_provenance is missing")
    d = mutate_bench(b, lambda x: x["questions"][3].pop("labels_complete"))
    refused("labels_complete missing", with_sha(m, d), d, "labels_complete is missing")
    for k in ("est_embedding_cost_cap_usd", "est_aws_cost_cap_usd"):
        m0 = json.loads(json.dumps(m))
        m0["resource_limits"][k] = None
        refused(f"{k} null", m0, data, f"{k} is null")
    d = mutate_bench(b, lambda x: x.__setitem__("schema", "scholarchain-benchmark.v1"))
    refused("question set schema mismatch", with_sha(m, d), d, "question set schema")
    m0 = json.loads(json.dumps(m))
    m0["parameters"]["question_set_schema"] = "other.v1"
    refused("manifest question_set_schema mismatch", m0, data, "question_set_schema must be")
    for k in ("reviewed_by", "reviewed_on", "method"):
        d = mutate_bench(b, lambda x, k=k: x["review"].__setitem__(k, None))
        refused(f"review.{k} null", with_sha(m, d), d, f"review.{k} is null")
    d = mutate_bench(b, lambda x: x.pop("review"))
    refused("review block missing", with_sha(m, d), d, "no review block")
    for k in ("top_k", "probe_top_k"):
        m0 = json.loads(json.dumps(m))
        m0["parameters"]["vector"][k] = 31
        refused(f"vector.{k} 31 (> 30)", m0, data, f"vector.{k}")
    m0 = json.loads(json.dumps(m))
    m0["parameters"]["index_by_type"]["community"]["preferred"] = "researcher-profile-v1"
    refused("index_by_type differs from the fixed mapping", m0, data, "index_by_type must be")
    m0 = json.loads(json.dumps(m))
    m0["resource_limits"]["max_graph_requests"] = 5
    refused("a plan that needs more than a count cap (27 graph requests with the mapping check)", m0, data, "the plan needs 27 graph_requests")
    m0 = json.loads(json.dumps(m))
    m0["resource_limits"]["max_graph_requests"] = 26
    refused("graph cap 26 is one below the full plan (1 precheck + 10 mapping + 16)", m0, data, "the plan needs 27 graph_requests, more than resource_limits.max_graph_requests 26")
    pp, ll = m["parameters"], m["resource_limits"]
    tail = pp["cloudwatch_settle_seconds"] + pp["http_timeout_seconds"] + pp["aws_cli_timeout_seconds"]
    out.append((ll["max_wall_seconds"] == 1800 and pp["wall_margin_seconds"] == 600 and pp["wall_margin_seconds"] > tail,
                f"wall margin 600 covers settle + one in-flight question ({tail} s) with room for CloudWatch; max_wall_seconds stays 1800 "
                f"(review m4: 120 < settle 180 would sleep past the runner's kill)"))
    pl = R.build_plan(m, b)["planned"]
    out.append((pl["graph_requests"] == 27 and pl["mapping_checks_max"] == 10 and pl["vector_queries"] == 29 and pl["embedding_requests"] == 24
                and pl["probe_only"] == {"graph_requests": 11, "embedding_requests": 1, "vector_queries": 6, "mapping_checks_max": 10}
                and m["resource_limits"]["max_graph_requests"] == 30 and m["resource_limits"]["max_vector_queries"] == 30,
                f"plan: full 27 graph / 24 embeddings / 29 QueryVectors, probe-only 11 / 1 / 6; caps 30 graph, 30 QueryVectors ({pl['graph_requests']}, {pl['probe_only']})"))
    m0 = json.loads(json.dumps(m))
    m0["parameters"]["graph"]["cursor"] = "follow"
    refused("graph cursor other than never", m0, data, "cursor never")
    return out


def test_mapping(R) -> list:
    out = []
    out.append(([R.index_for(t, None) for t in ("collaborator", "institution", "topic")] == ["researcher-profile-v1", "researcher-profile-v1", "paper-abstract-v1"],
                "index mapping: collaborator, institution -> researcher-profile-v1; topic -> paper-abstract-v1"))
    out.append((R.index_for("community", "collaboration-community-v1") == "collaboration-community-v1" and R.index_for("community", "researcher-profile-v1") == "researcher-profile-v1",
                "community uses the probe's decision"))
    for t in ("community", "path", "metric", "abstention", "other"):
        try:
            R.index_for(t, None)
            out.append((False, f"index_for refuses {t} without a decision or out of scope"))
        except R.Refused:
            out.append((True, f"index_for refuses {t} without a decision or out of scope"))
    rid = "res:" + "a1" * 16
    with_rid = [{"metadata": {"researcherId": rid, "entityId": "res:" + "b2" * 16}}] * 3
    no_rid = [{"metadata": {"entityId": "res:" + "b2" * 16, "communityId": "res:" + "b2" * 16}}] * 3
    c = R.decide_community_index
    out.append((c({"error": None, "hits": with_rid})[0] == "collaboration-community-v1", "community index kept when every probe hit carries researcherId"))
    ix, why = c({"error": None, "hits": no_rid})
    out.append((ix == "researcher-profile-v1" and "community ID, not a member" in why, "fallback when hits carry only res:-shaped entityId/communityId (reason recorded)"))
    out.append((c({"error": None, "hits": with_rid[:1] + no_rid[:1]})[0] == "researcher-profile-v1", "fallback when only some hits carry researcherId"))
    out.append((c({"error": "aws_cli", "hits": []})[0] == "researcher-profile-v1", "fallback when the community probe fails"))
    out.append((c({"error": None, "hits": []})[0] == "researcher-profile-v1" and c(None)[0] == "researcher-profile-v1", "fallback when no hits or not probed"))
    out.append((R.result_id("paper-abstract-v1", {"entityId": "work:" + "c3" * 16}) == "work:" + "c3" * 16
                and R.result_id("researcher-profile-v1", {"entityId": rid}) is None
                and R.result_id("collaboration-community-v1", {"communityId": rid}) is None, "result IDs: work: entityId for papers, researcherId only for researcher and community"))
    return out


def test_requests(R) -> list:
    out = []
    g = {"edge_type": "COAUTHORED_WITH", "depth": 1, "limit": 25}
    # m1: the service's real neighbors body (modules/services example), placeholders replaced by valid IDs.
    ex = json.loads((REPO / "modules" / "services" / "src" / "test" / "resources" / "examples" / "graph-neighbors.json").read_text(encoding="utf-8"))
    body_txt = json.dumps(ex["response"]["body"]).replace("<res-id>", "res:" + "a7" * 16).replace("<edge-id>", "edge:" + "b8" * 16).replace("<cursor>", "c1")
    real = json.loads(body_txt)
    pn = R.parse_neighbors(real)
    out.append((pn is not None and [it["joint_publication_count"] for it in pn["items"]] == [2, 2] and all(it["edge_id"] == "edge:" + "b8" * 16 for it in pn["items"])
                and real["items"][0]["edge"]["jointPublicationCount"] == 2,
                f"m1: the service's example body (items[].edge.jointPublicationCount) gives joint_publication_count 2, 2 ({[it['joint_publication_count'] for it in (pn or {}).get('items', [])]})"))
    real["items"][1].pop("edge")
    real["items"][0]["edge"].pop("jointPublicationCount")
    pn2 = R.parse_neighbors(real)
    out.append(([it["joint_publication_count"] for it in pn2["items"]] == [None, None], "m1: joint_publication_count is null only when edge or its key is absent"))
    out.append((R.parse_neighbors({"items": [{"nodeId": "res:" + "a7" * 16, "numbers": {"jointPublicationCount": 9}}]})["items"][0]["joint_publication_count"] is None,
                "m1: the old numbers field (never written by the service) is not read"))
    p1 = R.neighbors_path("res:2df02aa6706df6d6e840fe05dba9e7e3", "2021-2025", g)
    p2 = R.neighbors_path("res:2df02aa6706df6d6e840fe05dba9e7e3", None, g)
    out.append((p1 == "/v1/graph/nodes/res:2df02aa6706df6d6e840fe05dba9e7e3/neighbors?edgeType=COAUTHORED_WITH&depth=1&limit=25&window=2021-2025",
                "neighbors URL built exactly (quoted path, four parameters)"))
    out.append((p2 == "/v1/graph/nodes/res:2df02aa6706df6d6e840fe05dba9e7e3/neighbors?edgeType=COAUTHORED_WITH&depth=1&limit=25" and "cursor" not in p1 + p2,
                "window omitted when absent; never a cursor"))
    m, _, _ = good_fixture()
    body = R.voyage_body("who?", m["parameters"]["vector"])
    out.append((body == {"input": ["who?"], "model": "voyage-4-lite", "input_type": "query", "output_dimension": 1024, "output_dtype": "float", "truncation": False},
                "Voyage body equals the service shape (VoyageClient.requestBody)"))
    h = R.embedding_hmac(b"k" * 64, [0.1, 0.2])
    out.append((h == R.embedding_hmac(b"k" * 64, [0.1, 0.2]) and h != R.embedding_hmac(b"j" * 64, [0.1, 0.2]) and HX.GLOBAL_FORMS[0][1].fullmatch(h) is not None,
                "embedding HMAC is deterministic, keyed, and in the allowlisted hmac-sha256:<64 hex> form"))
    hits = R.parse_hits("researcher-profile-v1", {"vectors": [{"key": "vec:" + "d4" * 16, "distance": 0.25, "metadata": {
        "researcherId": "res:" + "e5" * 16, "textUri": f"s3://{BUCKET}/x", "textSha256": FAKE_TEXT_SHA, "runId": FAKE_RUN, "communityId": "ab" * 20}}]})
    out.append((hits[0]["metadata"] == {"researcherId": "res:" + "e5" * 16} and sorted(hits[0]["metadata_keys_dropped"]) == ["communityId", "runId", "textSha256", "textUri"],
                "metadata allowlist drops textUri, textSha256, runId and a hex-bearing non-StableId value"))
    return out


def test_wrapper(R) -> list:
    out = []
    calls = []
    orig = R.SUBPROCESS_RUN
    R.SUBPROCESS_RUN = lambda *a, **k: calls.append(a) or types.SimpleNamespace(returncode=0, stdout="{}", stderr="")
    try:
        for op in ("put-vectors", "delete-vectors", "get-vectors", "list-vectors", "create-index", "delete-index", "create-vector-bucket",
                   "delete-vector-bucket", "put-vector-bucket-policy", "delete-vector-bucket-policy", "get-index"):
            try:
                R.s3vectors("us-east-2", op, [], 5)
                out.append((False, f"wrapper refuses s3vectors {op}"))
            except R.Refused:
                out.append((True, f"wrapper refuses s3vectors {op}"))
        for k in (31, 0, -1, True, 2.5, None):
            try:
                R.query_vectors("us-east-2", BUCKET, "researcher-profile-v1", [0.1], k, 5)
                out.append((False, f"QueryVectors refuses top_k {k!r}"))
            except R.Refused:
                out.append((True, f"QueryVectors refuses top_k {k!r}"))
        try:
            R.query_vectors("us-east-2", BUCKET, "collaboration-path-v1", [0.1], 5, 5)
            out.append((False, "QueryVectors refuses an index outside E"))
        except R.Refused:
            out.append((True, "QueryVectors refuses an index outside E"))
        out.append((calls == [], "no process was started for any refused call"))
        R.query_vectors("us-east-2", BUCKET, "researcher-profile-v1", [0.1], 30, 5)
        out.append((len(calls) == 1 and calls[0][0][:3] == ["aws", "s3vectors", "query-vectors"] and "30" in calls[0][0], "top_k 30 is accepted and runs query-vectors"))
    finally:
        R.SUBPROCESS_RUN = orig
    import re

    src = (HERE / "run.py").read_text(encoding="utf-8")
    bad = re.findall(r"\"(?:put|delete|create|update)-[a-z-]+\"", src)
    out.append((bad == [], f"run.py names no put/delete/create/update operation ({bad})"))
    b = R.Budget({"max_graph_requests": 2, "max_embedding_requests": 3, "max_vector_queries": 1, "max_embedding_input_tokens": 10})
    out.append(([b.take("graph") for _ in range(3)] == [True, True, False] and b.used["graph"] == 2, "graph cap stops exactly at the cap"))
    out.append(([b.take("vector_query") for _ in range(2)] == [True, False], "vector-query cap stops exactly at the cap"))
    b.add_tokens(9)
    first = b.take("embedding")
    b.add_tokens(1)
    out.append((first is True and b.take("embedding") is False and "tokens" in b.why("embedding"), "token cap stops the next embedding once reached"))
    return out


class Env:
    """Installs the fakes for one end-to-end run and restores them afterwards."""

    def __init__(self, R, tmp: Path, name: str, m: Dict[str, Any], data: bytes, b: Dict[str, Any], service: FakeService,
                 voyage: FakeVoyage, cli: FakeAwsCli, fits: bool = True, git: Optional["FakeGit"] = None):
        self.R, self.tmp, self.name, self.m, self.data, self.b = R, tmp, name, m, data, b
        self.service, self.voyage, self.cli, self.fits, self.git = service, voyage, cli, fits, git

    def __enter__(self):
        R = self.R
        self.saved = (X.preflight, X.aws, X.collect_cloudwatch, X.load_manifest, R.read_benchmark_bytes, R.make_voyage_api, R.SUBPROCESS_RUN, R.plan_fits_caps,
                      R.approval_gates, R.GIT_RUN, X.need_tools)
        if self.git is None:
            R.approval_gates = lambda m, rel: []  # the gates themselves are tested in test_gates and test_m6 (fake git)
        else:
            R.GIT_RUN = self.git  # the real approval_gates over a fake git
        X.need_tools = lambda *t: (_ for _ in ()).throw(AssertionError("need_tools reached: preflight is not stubbed"))
        X.RAW_ROOT = self.tmp / self.name / "raw"
        X.preflight = lambda m, run, need_neptune: (run.write_json("preflight.json", {"passed": True, "synthetic": True}),
                                                     {"api": self.service, "region": "us-east-2", "cluster": "c", "service": "s", "cost_gates": {}})[1]
        X.aws = fake_aws
        X.collect_cloudwatch = lambda run, ctx, a, b, period=60: run.write_json("cloudwatch.json", {"metrics": [], "synthetic": True})
        X.load_manifest = lambda rel: self.m
        R.read_benchmark_bytes = lambda m: self.data
        R.make_voyage_api = lambda timeout: self.voyage
        R.SUBPROCESS_RUN = self.cli
        if not self.fits:
            R.plan_fits_caps = lambda m, plan: []
        self.n_runs = len(X.CURRENT_RUNS)
        return self

    def run(self, entry: bool = False, probe_only: bool = False) -> int:
        argv = ["--manifest", MANIFEST_REL] + (["--probe-only"] if probe_only else [])
        return self.R.entry(argv) if entry else self.R.main(argv)

    def raw(self) -> Optional[Path]:
        return X.CURRENT_RUNS[-1].dir if len(X.CURRENT_RUNS) > self.n_runs else None

    def __exit__(self, *exc):
        R = self.R
        (X.preflight, X.aws, X.collect_cloudwatch, X.load_manifest, R.read_benchmark_bytes, R.make_voyage_api, R.SUBPROCESS_RUN, R.plan_fits_caps,
         R.approval_gates, R.GIT_RUN, X.need_tools) = self.saved
        return False


def rows(raw: Path, name: str) -> List[Dict[str, Any]]:
    p = raw / name
    return [json.loads(x) for x in p.read_text(encoding="utf-8").splitlines() if x.strip()] if p.exists() else []


def all_bytes(*dirs: Path) -> bytes:
    acc = b""
    for d in dirs:
        if d.exists():
            for p in d.rglob("*"):
                if p.is_file():
                    acc += p.read_bytes()
    return acc


def test_e2e(R, tmp: Path) -> Tuple[list, Optional[Path]]:
    out = []
    m, data, b = good_fixture()
    m = fast(m)
    seeds = {q["id"]: q["seed_node_id"] for q in b["questions"]}
    svc = FakeService(b, fail={seeds["C03"]: "http", seeds["C05"]: "transport", seeds["C07"]: "malformed"})
    voy, cli = FakeVoyage(), FakeAwsCli(b)
    with Env(R, tmp, "good", m, data, b, svc, voy, cli) as env:
        rc = env.run()
        raw = env.raw()
    out.append((rc == 0 and raw is not None, f"synthetic full run completes with exit 0 (got {rc})"))
    if raw is None:
        return out, None
    names = sorted(p.name for p in raw.iterdir())
    want = ["SHA256SUMS", "cloudwatch.json", "e-preflight.json", "embeddings.jsonl", "graph.jsonl", "outcome.json", "preflight.json", "probe.json",
            "redaction-manifest.json", "run-meta.json", "vectors.jsonl"]
    out.append((names == want, f"raw files exactly {want}"))
    g, v = rows(raw, "graph.jsonl"), rows(raw, "vectors.jsonl")
    st = {r["question_id"]: r["status"] for r in g}
    out.append((len(g) == 23 and len(v) == 23, f"one graph row and one vector row per in-scope question (23 of 37): {len(g)} / {len(v)}"))
    out.append(([st[q] for q in ("C03", "C05", "C07")] == ["error"] * 3 and {r["kind"] for r in g if r["status"] == "error"} == {"http", "transport", "malformed"},
                "graph-route failures (500, transport, malformed) are results rows, not crashes"))
    out.append((all(st[q] == "not_applicable" for q in ("T01", "T02", "T03", "T04", "I01", "I02", "I03")) and st["M01"] == "ok" and st["M02"] == "ok",
                "topic/institution seeds: not_applicable without a request; community seeds: graph collected as the fused input"))
    out.append((len(svc.paths) == 1 + 16 and all("cursor" not in p for p in svc.paths), f"neighbors requests: 1 precheck + 16 (got {len(svc.paths)}); no cursor"))
    jp = [it["joint_publication_count"] for r in g if r["status"] == "ok" for it in r["items"] if it["node_id"]]
    out.append((jp and all(x == 2 for x in jp) and b"support/" not in all_bytes(raw),
                f"m1 end to end: every kept neighbor has joint_publication_count from items[].edge ({len(jp)} items); supportingWorksPath is not written"))
    mc = json.loads((raw / "probe.json").read_text(encoding="utf-8"))["mapping_check"]
    want_ids = sorted({h["result_id"] for h in json.loads((raw / "probe.json").read_text(encoding="utf-8"))["indexes"]["researcher-profile-v1"]["hits"]})
    out.append((len(svc.node_paths) == 3 and sorted(c["id"] for c in mc["checks"]) == want_ids and all(c["mapped"] and c["http_status"] == 200 for c in mc["checks"])
                and not any("work:" in p for p in svc.node_paths) and len(mc["not_checkable"]) == 5 and mc["first_unmapped"] is None,
                f"full run: mapping check made one node GET per distinct probe res: ID ({len(svc.node_paths)}), all mapped; 5 work: IDs recorded not_checkable, none requested"))
    oc0 = json.loads((raw / "outcome.json").read_text(encoding="utf-8"))
    out.append((oc0["budget_used"]["graph"] == 1 + 3 + 16 and oc0["mapping_check"] == {"ids_checked": 3, "ids_mapped": 3, "work_ids_not_checkable": 5},
                f"graph budget counts the mapping GETs (1 + 3 + 16 = {oc0['budget_used']['graph']}); outcome.json records the mapping counts"))
    allowed = {seeds[q] for q in seeds if q[0] in "CM"} | {m["parameters"]["precheck_node_id"]}
    out.append(({p.split("/")[4] for p in svc.paths} <= allowed, "only collaborator, community and precheck seeds were sent (no path, metric or abstention item)"))
    out.append((voy.calls == 24 and len(cli.calls) == 29, f"Voyage calls 1 probe + 23 = 24 (got {voy.calls}); QueryVectors 3 permission + 3 probe + 23 = 29 (got {len(cli.calls)})"))
    perm_calls = cli.calls[:3]
    out.append(([c[c.index("--index-name") + 1] for c in perm_calls] == ["researcher-profile-v1", "paper-abstract-v1", "collaboration-community-v1"]
                and all(c[c.index("--top-k") + 1] == "1" and "--return-metadata" in c for c in perm_calls),
                "the first three QueryVectors are the permission check (top_k 1, returnMetadata), one per needed index"))
    pc0 = json.loads((raw / "probe.json").read_text(encoding="utf-8"))["permission_check"]
    out.append((pc0["denied"] is None and len(pc0["checks"]) == 6, "probe.json records the passed permission check (3 GetIndex + 3 QueryVectors)"))
    probe = json.loads((raw / "probe.json").read_text(encoding="utf-8"))
    out.append((probe["community_index"]["chosen"] == "researcher-profile-v1" and "community ID, not a member" in probe["community_index"]["reason"],
                "community index: fallback to researcher-profile-v1 with its reason when probe hits carry no researcherId"))
    out.append((all(r["index"] == "researcher-profile-v1" and "fallback" in r["index_reason"] for r in v if r["type"] == "community"), "community rows record the index and why"))
    out.append(({r["index"] for r in v if r["type"] == "topic"} == {"paper-abstract-v1"} and {r["index"] for r in v if r["type"] in ("collaborator", "institution")} == {"researcher-profile-v1"},
                "topic rows used paper-abstract-v1; collaborator and institution rows researcher-profile-v1"))
    emb = rows(raw, "embeddings.jsonl")
    out.append((probe["embedding"]["embedding_hmac"] == emb[0]["embedding_hmac"] and all(HX.GLOBAL_FORMS[0][1].fullmatch(e["embedding_hmac"]) for e in emb),
                "embeddings: HMAC form only; the probe and the same question give the same HMAC"))
    blob = all_bytes(raw, raw.parents[2] / "originals")
    out.append((SKEY.encode() not in blob and VKEY.encode() not in blob, "neither API key appears in raw/ or originals/"))
    out.append((BUCKET.encode() not in blob and FAKE_TEXT_SHA.encode() not in blob and FAKE_RUN.encode() not in blob,
                "the bucket name, the textSha256 value and the runId appear nowhere, not even in originals/"))
    out.append((b"\"textUri\":" not in all_bytes(raw) and b"s3://" not in all_bytes(raw), "no textUri value or s3:// URI in raw"))
    meta = json.loads((raw / "run-meta.json").read_text(encoding="utf-8"))
    out.append((meta["manifest_sha256"] == hashlib.sha256((REPO / MANIFEST_REL).read_bytes()).hexdigest() and "verified" in meta["parameters"]["question_set_sha256"],
                "run-meta.json: manifest_sha256 of the committed manifest; question_set_sha256 not repeated"))
    fnd = HX.check_run(raw)
    out.append((not fnd, f"hex allowlist (raw mode, unchanged hex_allowlist.py) finds nothing in the raw run: {len(fnd)} findings {fnd}"))
    ctl = raw.parent / (raw.name + "-negative-control")
    ctl.mkdir()
    (ctl / "probe.json").write_text(json.dumps({"embedding_sha256": hashlib.sha256(b"x").hexdigest(), "id": "res:" + "ab" * 16}), encoding="utf-8")
    cf = HX.check_run(ctl)
    out.append((len(cf) == 1, f"negative control: a bare 64-hex embedding hash is flagged by the same check, a res: ID is not ({len(cf)} finding)"))
    D = load(REPO / "experiments" / "analysis" / "derive_retrieval_modes.py", "derive_e")
    dout = raw.parents[2] / "derived" / raw.parent.name / raw.name
    summ = D.derive_core(raw, dout, b, m["parameters"], int(m["seed"]), {"synthetic": True})
    out.append((summ["modes"]["graph_only"]["n_questions"] == 16 and summ["excluded"]["graph_only"].get("not_applicable") == 7,
                "derive: graph_only over 16 questions, 7 not_applicable excluded and counted"))
    out.append((summ["errors"]["graph_only"] == {"http": 1, "transport": 1, "malformed": 1}, "derive: graph error kinds counted"))
    dfnd = HX.check_run(dout, mode="derived", byte_hashes=HX.file_hashes(raw, dout))
    out.append((not dfnd, f"hex allowlist (derived mode) finds nothing in the derived outputs: {len(dfnd)} findings"))
    return out, raw


def test_aborts_and_caps(R, tmp: Path) -> list:
    out = []
    m, data, b = good_fixture()
    m = fast(m)
    seeds = {q["id"]: q["seed_node_id"] for q in b["questions"]}
    svc = FakeService(b, fail={seeds[q]: "http" for q in ("C01", "C02", "C03")})
    voy, cli = FakeVoyage(), FakeAwsCli(b)
    with Env(R, tmp, "abort", m, data, b, svc, voy, cli) as env:
        rc = env.run()
        raw = env.raw()
    g = rows(raw, "graph.jsonl")
    nr = [r["question_id"] for r in g if r["status"] == "not_run"]
    out.append((rc == 0 and nr == ["C04", "C05", "C06", "C07", "C08", "C09", "C10", "C11", "C12", "C13", "C14", "M01", "M02"]
                and all("3 consecutive failures" in r["reason"] for r in g if r["status"] == "not_run"),
                "3 consecutive graph failures stop the graph mode; the rest are not_run with the reason"))
    out.append((sum(1 for r in rows(raw, "vectors.jsonl") if r["status"] == "ok") == 23 and len(svc.paths) == 4, "the vector mode continues; no graph request after the stop"))

    voy2 = FakeVoyage(fail_after=4)  # probe + 3 questions ok, then 429s
    with Env(R, tmp, "vabort", m, data, b, FakeService(b), voy2, FakeAwsCli(b)) as env:
        env.run()
        raw = env.raw()
    v = rows(raw, "vectors.jsonl")
    out.append(([r["status"] for r in v[:6]] == ["ok", "ok", "ok", "error", "error", "error"] and all(r["status"] == "not_run" for r in v[6:]) and voy2.calls == 7,
                "3 consecutive vector failures stop the vector mode (7 Voyage calls)"))
    blob = all_bytes(raw, raw.parents[2] / "originals")
    out.append((VKEY.encode() not in blob and BUCKET.encode() not in blob, "a provider error echoing the key and bucket is scrubbed everywhere"))

    def cap_run(name: str, key: str, cap: int):
        mm = json.loads(json.dumps(m))
        mm["resource_limits"][key] = cap
        s, vv, c = FakeService(b), FakeVoyage(), FakeAwsCli(b)
        with Env(R, tmp, name, mm, data, b, s, vv, c, fits=False) as env:
            rc_ = env.run()
            return rc_, env.raw(), s, vv, c

    rc, raw, s, _, _ = cap_run("cap-graph", "max_graph_requests", 8)
    g = rows(raw, "graph.jsonl")
    out.append((rc == 0 and len(s.paths) == 5 and len(s.node_paths) == 3 and sum(1 for r in g if r["status"] == "ok") == 4
                and all(r["reason"] == "cap max_graph_requests reached" for r in g if r["status"] == "not_run"),
                "graph-request cap stops exactly at the cap (8 = 1 precheck + 3 mapping + 4 questions)"))
    rc, raw, s, vv, _ = cap_run("cap-graph-mapping", "max_graph_requests", 3)
    oc = json.loads((raw / "outcome.json").read_text(encoding="utf-8"))
    mc = json.loads((raw / "probe.json").read_text(encoding="utf-8"))["mapping_check"]
    out.append((rc == 6 and oc["outcome"] == "stopped_probe_unmapped_ids" and len(s.node_paths) == 2 and mc["checks"][2]["kind"] == "not_run"
                and "max_graph_requests" in mc["checks"][2]["reason"] and not (raw / "graph.jsonl").exists() and vv.calls == 1,
                "a graph cap reached inside the mapping check leaves the rest not_run and stops with exit 6 (an unverified ID is not mapped)"))
    rc, raw, _, vv, _ = cap_run("cap-emb", "max_embedding_requests", 4)
    v = rows(raw, "vectors.jsonl")
    out.append((vv.calls == 4 and sum(1 for r in v if r["status"] == "ok") == 3 and all("max_embedding_requests" in r["reason"] for r in v if r["status"] == "not_run"),
                "embedding-request cap stops exactly at the cap (4 = 1 probe + 3)"))
    rc, raw, _, _, c = cap_run("cap-vq", "max_vector_queries", 7)
    v = rows(raw, "vectors.jsonl")
    out.append((len(c.calls) == 7 and sum(1 for r in v if r["status"] == "ok") == 1 and all("max_vector_queries" in r["reason"] for r in v if r["status"] == "not_run"),
                "vector-query cap stops exactly at the cap (7 = 3 permission + 3 probe + 1)"))
    first_q = next(q for q in b["questions"] if q["type"] in ("collaborator", "community", "topic", "institution"))
    per = max(1, len(first_q["question"].split()))
    rc, raw, _, vv, _ = cap_run("cap-tok", "max_embedding_input_tokens", 2 * per)
    v = rows(raw, "vectors.jsonl")
    out.append((vv.calls == 2 and all("max_embedding_input_tokens" in r["reason"] for r in v[1:]), f"token cap stops the next embedding once reached ({vv.calls} Voyage calls)"))
    return out


def test_stops(R, tmp: Path) -> list:
    out = []
    m, data, b = good_fixture()
    m = fast(m)
    svc, voy, cli = FakeService(b, precheck_status=503), FakeVoyage(), FakeAwsCli(b)
    with Env(R, tmp, "precheck", m, data, b, svc, voy, cli) as env:
        rc = env.run()
        raw = env.raw()
    oc = json.loads((raw / "outcome.json").read_text(encoding="utf-8"))
    out.append((rc == 3 and voy.calls == 0 and cli.calls == [] and oc["outcome"] == "precondition_failed", "a non-200 neighbors precheck gives exit 3 with 0 Voyage calls and 0 queries"))

    voy, cli = FakeVoyage(), FakeAwsCli(b, citable=False)
    with Env(R, tmp, "probe", m, data, b, FakeService(b), voy, cli) as env:
        rc = env.run()
        raw = env.raw()
    oc = json.loads((raw / "outcome.json").read_text(encoding="utf-8"))
    out.append((rc == 4 and oc["outcome"] == "stopped_probe_no_citable_id" and voy.calls == 1 and not (raw / "graph.jsonl").exists() and not (raw / "vectors.jsonl").exists(),
                "probe stop rule: researcher hits without a citable res: ID stop the run (exit 4) before any question"))

    voy, cli = FakeVoyage(), FakeAwsCli(b, community_rid=True)
    with Env(R, tmp, "community", m, data, b, FakeService(b), voy, cli) as env:
        env.run()
        raw = env.raw()
    v = rows(raw, "vectors.jsonl")
    out.append(({r["index"] for r in v if r["type"] == "community"} == {"collaboration-community-v1"}, "community index used when its probe hits carry researcherId"))

    with Env(R, tmp, "refuse", m, data.replace(b'"synthetic reviewer"', b"null"), b, FakeService(b), FakeVoyage(), FakeAwsCli(b)) as env:
        rc = env.run()
        made = env.raw()
    out.append((rc == 3 and made is None and not (tmp / "refuse" / "raw").exists(), "null review (sha mismatch too): refused with exit 3, no raw directory created"))

    cli = FakeAwsCli(b, sigterm_at=8)
    with Env(R, tmp, "sigterm", m, data, b, FakeService(b), FakeVoyage(), cli) as env:
        try:
            rc = env.run(entry=True)
        finally:
            signal.signal(signal.SIGTERM, signal.SIG_DFL)
            signal.signal(signal.SIGINT, signal.default_int_handler)
        raw = env.raw()
    oc = json.loads((raw / "outcome.json").read_text(encoding="utf-8"))
    out.append((rc == 4 and oc["outcome"] == "interrupted" and (raw / "SHA256SUMS").exists() and len(rows(raw, "vectors.jsonl")) >= 1,
                "SIGTERM mid-run is recorded through sc_exp.record_interrupt (outcome interrupted, exit 4, lines kept)"))
    return out


def test_permissions(R, tmp: Path) -> list:
    """403 on GetIndex, on QueryVectors with returnMetadata, and on the community index: each stops
    before any embedding or per-question call with the permission outcome and exit code, and a
    one-line message naming all three permissions. A non-403 error never gives that message."""
    import contextlib
    import io

    out = []
    m, data, b = good_fixture()
    m = fast(m)
    perms = ("s3vectors:GetIndex", "s3vectors:QueryVectors", "s3vectors:GetVectors")

    def go(name: str, getindex_deny=(), deny=None):
        GETINDEX_DENY.clear()
        GETINDEX_DENY.update(getindex_deny)
        svc, voy, cli = FakeService(b), FakeVoyage(), FakeAwsCli(b, deny=deny)
        buf = io.StringIO()
        try:
            with Env(R, tmp, name, m, data, b, svc, voy, cli) as env, contextlib.redirect_stdout(buf):
                rc = env.run()
                raw = env.raw()
        finally:
            GETINDEX_DENY.clear()
        return rc, raw, svc, voy, cli, buf.getvalue()

    def stopped(label: str, rc, raw, svc, voy, cli, text, op: str, idx: str, n_cli: int) -> None:
        oc = json.loads((raw / "outcome.json").read_text(encoding="utf-8"))
        pr = json.loads((raw / "probe.json").read_text(encoding="utf-8"))
        lines = [ln for ln in text.splitlines() if ln.startswith("[retrieval] STOPPED: permission denied")]
        msg = lines[0] if len(lines) == 1 else ""
        out.append((rc == R.PERMISSION_EXIT == 5 and oc["outcome"] == R.PERMISSION_OUTCOME == "stopped_permission_denied",
                    f"{label}: outcome stopped_permission_denied, exit 5 (got {rc}, {oc.get('outcome')})"))
        out.append((voy.calls == 0 and len(svc.paths) == 1 and len(cli.calls) == n_cli and not (raw / "graph.jsonl").exists()
                    and not (raw / "vectors.jsonl").exists() and not (raw / "embeddings.jsonl").exists(),
                    f"{label}: stopped before any embedding or per-question call (only the precheck graph request; {len(cli.calls)} QueryVectors, no retry)"))
        out.append((bool(msg) and all(x in msg for x in perms) and op in msg and idx in msg and "returnMetadata" in msg,
                    f"{label}: one-line message names {op}, {idx} and all three permissions"))
        out.append((oc["required_permissions"] == list(perms) and oc["failing_operation"] == op and oc["index"] == idx and pr["permission_check"]["denied"]["index"] == idx
                    and pr["community_index"] is None and "AccessDeniedException" in oc["error"], f"{label}: recorded in probe.json and outcome.json (no community fallback)"))
        blob = all_bytes(raw, raw.parents[2] / "originals")
        out.append((BUCKET.encode() not in blob and b"123456789012" not in blob and b"7e7e7e7e7e7e7e7e7e7e7e7e7e7e7e7e" not in blob,
                    f"{label}: the error text is redacted (no bucket, ARN, account ID or 32+ hex run, also in originals/)"))
        fnd = HX.check_run(raw)
        out.append((not fnd, f"{label}: hex allowlist (raw mode) finds nothing ({len(fnd)} findings)"))

    r = go("perm-getindex", getindex_deny={"researcher-profile-v1"})
    stopped("403 on GetIndex", *r, op="s3vectors:GetIndex", idx="researcher-profile-v1", n_cli=0)
    r = go("perm-query", deny={"paper-abstract-v1": "403"})
    stopped("403 on QueryVectors (returnMetadata)", *r, op="s3vectors:QueryVectors (returnMetadata)", idx="paper-abstract-v1", n_cli=2)
    r = go("perm-community-query", deny={"collaboration-community-v1": "403"})
    stopped("403 on the community-index QueryVectors", *r, op="s3vectors:QueryVectors (returnMetadata)", idx="collaboration-community-v1", n_cli=3)
    r = go("perm-community-getindex", getindex_deny={"collaboration-community-v1"})
    stopped("403 on the community-index GetIndex", *r, op="s3vectors:GetIndex", idx="collaboration-community-v1", n_cli=2)

    rc, raw, svc, voy, cli, text = go("perm-neg-throttle", deny={"researcher-profile-v1": "throttle"})
    oc = json.loads((raw / "outcome.json").read_text(encoding="utf-8"))
    pr = json.loads((raw / "probe.json").read_text(encoding="utf-8"))
    out.append((rc == 4 and oc["outcome"] == "stopped_probe_no_citable_id" and "s3vectors:GetVectors" not in text and "permission denied" not in text
                and "required_permissions" not in oc and pr["permission_check"]["denied"] is None,
                "negative: a non-403 error (ThrottlingException) gives no permission message and no permission outcome (citable-ID stop, exit 4)"))
    out.append((not HX.check_run(raw), "negative (researcher throttle): hex allowlist finds nothing"))
    rc, raw, svc, voy, cli, text = go("perm-neg-community", deny={"collaboration-community-v1": "throttle"})
    pr = json.loads((raw / "probe.json").read_text(encoding="utf-8"))
    out.append((rc == 0 and "permission denied" not in text and pr["community_index"]["chosen"] == "researcher-profile-v1" and "probe failed" in pr["community_index"]["reason"],
                "negative: a non-403 community-index error is the existing fallback (run completes), not a permission stop"))
    out.append((not HX.check_run(raw), "negative (community throttle): hex allowlist finds nothing"))
    out.append((R.is_denied("An error occurred (AccessDeniedException) when calling") and R.is_denied("HTTP 403 Forbidden")
                and not R.is_denied("An error occurred (ThrottlingException): Rate exceeded") and not R.is_denied("s3vectors query-vectors timed out after 60s")
                and not R.is_denied("ResourceNotFoundException"), "403 detection: AccessDenied/403/Forbidden only"))
    return out


def test_probe_only(R, tmp: Path) -> list:
    """--probe-only success, the mapping stop (404, 5xx, transport, other 4xx) in probe-only and in a
    full run, 403 precedence, and the hex allowlist over every new output."""
    import contextlib
    import io

    out = []
    m, data, b = good_fixture()
    m = fast(m)

    def go(name: str, probe_only: bool, node_fail=None, deny=None, getindex_deny=()):
        GETINDEX_DENY.clear()
        GETINDEX_DENY.update(getindex_deny)
        svc, voy, cli = FakeService(b, node_fail=node_fail), FakeVoyage(), FakeAwsCli(b, deny=deny)
        buf = io.StringIO()
        try:
            with Env(R, tmp, name, m, data, b, svc, voy, cli) as env, contextlib.redirect_stdout(buf):
                rc = env.run(probe_only=probe_only)
                raw = env.raw()
        finally:
            GETINDEX_DENY.clear()
        oc = json.loads((raw / "outcome.json").read_text(encoding="utf-8"))
        pr = json.loads((raw / "probe.json").read_text(encoding="utf-8")) if (raw / "probe.json").exists() else {}
        return rc, raw, svc, voy, cli, buf.getvalue(), oc, pr

    def per_question_absent(raw: Path) -> bool:
        return not any((raw / n).exists() for n in ("graph.jsonl", "vectors.jsonl", "embeddings.jsonl"))

    def hexclean(label: str, raw: Path) -> None:
        blob = all_bytes(raw, raw.parents[2] / "originals")
        fnd = HX.check_run(raw)
        out.append((not fnd and BUCKET.encode() not in blob and FAKE_RUN.encode() not in blob and b"Synthetic Person" not in blob
                    and b"10.9.8.7" not in blob and b"10.1.2.3" not in blob,
                    f"{label}: hex allowlist (raw mode, unchanged) finds nothing ({len(fnd)}); no bucket, node body (displayName, sourceRunId) or IP written"))

    # 1. probe-only success
    rc, raw, svc, voy, cli, text, oc, pr = go("po-ok", True)
    meta = json.loads((raw / "run-meta.json").read_text(encoding="utf-8"))
    names = sorted(p.name for p in raw.iterdir())
    out.append((rc == 0 and oc["outcome"] == R.PROBE_ONLY_OUTCOME == "probe_only_ok" and oc["questions_run"] == 0 and meta["mode"] == "probe_only",
                f"probe-only success: exit 0, outcome probe_only_ok, run-meta mode probe_only (got {rc}, {oc.get('outcome')})"))
    out.append((svc.paths == [svc.paths[0]] and "res:fa538e035c343c75ca6998db03dd2589/neighbors?" in svc.paths[0] and "window=1000-2027" in svc.paths[0]
                and voy.calls == 1 and len(cli.calls) == 6 and per_question_absent(raw),
                f"probe-only: only the parameterised neighbors precheck, 1 Voyage call, 6 QueryVectors, no per-question call ({len(svc.paths)}, {voy.calls}, {len(cli.calls)})"))
    mc = pr["mapping_check"]
    out.append((len(svc.node_paths) == 3 == mc["checked"] == mc["mapped"] and oc["budget_used"]["graph"] == 4 and oc["budget_used"]["vector_query"] == 6
                and all(set(("id", "http_status", "mapped")) <= set(c) for c in mc["checks"]) and pr["permission_check"]["denied"] is None,
                "probe-only: permission check, citable-ID probe and 3 mapping GETs ran; each result has id, http_status, mapped; budget 4 graph, 6 QueryVectors"))
    out.append((names == ["SHA256SUMS", "cloudwatch.json", "e-preflight.json", "outcome.json", "preflight.json", "probe.json", "redaction-manifest.json", "run-meta.json"],
                f"probe-only writes a normal raw run directory kept as evidence: {names}"))
    out.append(("[retrieval] probe-only OK: probe mapping check: 3 IDs checked, 3 mapped" in text, "probe-only prints the one-line OK with the mapping counts"))
    hexclean("probe-only success", raw)
    D = load(REPO / "experiments" / "analysis" / "derive_retrieval_modes.py", "derive_e_po")
    summ = D.derive_core(raw, raw.parents[2] / "derived" / raw.parent.name / raw.name, b, m["parameters"], int(m["seed"]), {"synthetic": True})
    out.append((summ["outcome"] == "probe_only_ok" and summ["mode"] == "probe_only" and summ["probe_mapping"]["ids_mapped"] == 3 and summ["modes"]["graph_only"]["n_questions"] == 0,
                "derive on a probe-only raw run: outcome and mapping recorded, no question metrics"))

    # 2. unmapped ID (404) in probe-only
    rc, raw, svc, voy, cli, text, oc, pr = go("po-404", True, node_fail={2: "404"})
    mc = pr["mapping_check"]
    line = [x for x in text.splitlines() if x.startswith("[retrieval] STOPPED by the probe mapping rule:")]
    second = mc["checks"][1]["id"]
    out.append((rc == R.MAPPING_EXIT == 6 and oc["outcome"] == R.MAPPING_OUTCOME == "stopped_probe_unmapped_ids" and per_question_absent(raw)
                and oc["first_unmapped"] == second and oc["ids_checked"] == 3 and oc["ids_mapped"] == 2 and oc["unmapped_by_kind"] == {"not_found": 1},
                f"unmapped ID (404): exit 6, stopped_probe_unmapped_ids, all 3 checked, 2 mapped, first unmapped recorded (got {rc}, {oc.get('outcome')})"))
    out.append((len(line) == 1 and f"3 IDs checked, 2 mapped, first unmapped {second} (HTTP 404 NODE_NOT_FOUND)" in line[0],
                f"unmapped ID: one-line message names IDs checked, mapped and the first unmapped ID ({line[0] if line else None})"))
    out.append((mc["checks"][1] == {**mc["checks"][1], "id": second, "http_status": 404, "mapped": False, "kind": "not_found", "graph_route_failure": False},
                "unmapped ID: probe.json records id, http_status 404, mapped false, kind not_found"))
    hexclean("unmapped ID (404)", raw)

    # 3. 5xx on the mapping GET, and a transport failure: graph-route failures, recorded, same exit 6
    rc, raw, svc, voy, cli, text, oc, pr = go("po-5xx", True, node_fail={1: "500"})
    c0 = pr["mapping_check"]["checks"][0]
    out.append((rc == 6 and oc["outcome"] == "stopped_probe_unmapped_ids" and c0["http_status"] == 502 and c0["kind"] == "server_error"
                and c0["graph_route_failure"] is True and oc["graph_route_failures"] == 1 and "(HTTP 502 DOWNSTREAM_FAILURE)" in oc["reason"],
                "5xx on the mapping GET: recorded as a graph-route failure (kind server_error), exit 6, one attempt (no retry)"))
    out.append((len(svc.node_paths) == 3, f"5xx: one attempt per ID, the other IDs still checked ({len(svc.node_paths)} node GETs)"))
    hexclean("5xx on the mapping GET", raw)
    rc, raw, svc, voy, cli, text, oc, pr = go("po-transport", True, node_fail={1: "transport", 2: "transport", 3: "transport"})
    ks = [c["kind"] for c in pr["mapping_check"]["checks"]]
    out.append((rc == 6 and ks == ["transport", "transport", "transport"] and oc["graph_route_failures"] == 3 and "transport failure of the graph route" in oc["reason"],
                "transport failure (timeout) on the mapping GET: graph-route failure, exit 6"))
    hexclean("transport failure on the mapping GET", raw)
    rc, raw, svc, voy, cli, text, oc, pr = go("po-400", True, node_fail={3: "400"})
    out.append((rc == 6 and pr["mapping_check"]["checks"][2]["kind"] == "http" and pr["mapping_check"]["checks"][2]["graph_route_failure"] is False,
                "any other non-200 (400) on the mapping GET: unmapped, exit 6"))

    # 4. full run stops at exit 6 before any question
    rc, raw, svc, voy, cli, text, oc, pr = go("full-404", False, node_fail={1: "404"})
    meta = json.loads((raw / "run-meta.json").read_text(encoding="utf-8"))
    out.append((rc == 6 and oc["outcome"] == "stopped_probe_unmapped_ids" and meta["mode"] == "full" and per_question_absent(raw)
                and len(svc.paths) == 1 and voy.calls == 1 and len(cli.calls) == 6,
                "full run with an unmapped probe ID stops at exit 6: no per-question graph, embedding or QueryVectors call"))
    hexclean("full run mapping stop", raw)

    # 5. a 403 still takes precedence in probe-only (exit 5, no mapping GET)
    rc, raw, svc, voy, cli, text, oc, pr = go("po-403", True, node_fail={1: "404"}, deny={"researcher-profile-v1": "403"})
    out.append((rc == 5 and oc["outcome"] == "stopped_permission_denied" and svc.node_paths == [] and voy.calls == 0 and "mapping_check" not in pr
                and "STOP: keep this run as evidence, go to teardown, and change IAM only after the window" in text,
                "probe-only with a 403: exit 5 stopped_permission_denied takes precedence; no embedding and no mapping GET; message says stop, teardown, IAM after the window"))
    rc, raw, svc, voy, cli, text, oc, pr = go("po-403-getindex", True, getindex_deny={"paper-abstract-v1"})
    out.append((rc == 5 and svc.node_paths == [] and len(cli.calls) == 1, "probe-only with a 403 on GetIndex: exit 5, no mapping GET"))
    hexclean("probe-only 403", raw)

    # 6. the citable-ID stop (exit 4) precedes the mapping check
    voy, cli, svc = FakeVoyage(), FakeAwsCli(b, citable=False), FakeService(b)
    with Env(R, tmp, "po-citable", m, data, b, svc, voy, cli) as env:
        rc = env.run(probe_only=True)
        raw = env.raw()
    pr = json.loads((raw / "probe.json").read_text(encoding="utf-8"))
    out.append((rc == 4 and svc.node_paths == [] and "not_run" in pr["mapping_check"], "probe-only: the citable-ID stop (exit 4) comes before the mapping check (no node GET)"))

    # 7. the neighbors precheck failure stays exit 3 in probe-only
    svc = FakeService(b, precheck_status=503)
    with Env(R, tmp, "po-precheck", m, data, b, svc, FakeVoyage(), FakeAwsCli(b)) as env:
        rc = env.run(probe_only=True)
        raw = env.raw()
    ep = json.loads((raw / "e-preflight.json").read_text(encoding="utf-8"))
    out.append((rc == 3 and svc.node_paths == [] and any("neighbors precheck" in c["check"] and not c["ok"] and c["observed"]["status"] == 503 for c in ep["checks"]),
                "probe-only: a failed parameterised neighbors precheck is exit 3, recorded in e-preflight.json"))

    # 8. --probe-only and --validate-only are exclusive
    err = io.StringIO()
    try:
        with contextlib.redirect_stderr(err):
            R.main(["--manifest", MANIFEST_REL, "--probe-only", "--validate-only"])
        out.append((False, "--probe-only with --validate-only is a usage error"))
    except SystemExit as e:
        out.append((e.code == 2, f"--probe-only with --validate-only is a usage error (exit {e.code})"))
    return out


class FakeGit:
    """GIT_RUN for approval_gates: a clean state whose committed manifest is self.m (approved or not,
    as given), with one knob per refusal. Answers in-process; never starts git."""

    def __init__(self, m: Dict[str, Any], **over):
        self.m, self.over, self.calls = m, over, []

    def __call__(self, cmd, capture_output=True, text=True, timeout=60):
        assert cmd[:4] == ["git", "-C", str(REPO), "--literal-pathspecs"], cmd[:4]
        a = cmd[4:]
        self.calls.append(a)
        assert a[0] in ("status", "ls-files", "rev-parse", "merge-base", "diff", "cat-file"), a  # read-only verbs only
        ok = types.SimpleNamespace(returncode=0, stdout="", stderr="")
        if a[0] == "status":
            return types.SimpleNamespace(returncode=0, stdout=self.over.get("status", ""), stderr="")
        if a[0] == "rev-parse":
            return types.SimpleNamespace(returncode=0, stdout=a[3].split("^")[0] + "\n", stderr="")
        if a[0] == "diff" and "experiments/collectors" in a:
            return types.SimpleNamespace(returncode=self.over.get("pinned_rc", 0), stdout="", stderr="")
        if a[0] == "cat-file" and a[1] == "blob":
            body = json.loads(json.dumps(self.m))
            if a[2].startswith("HEAD:"):
                return types.SimpleNamespace(returncode=0, stdout=json.dumps(self.m), stderr="")
            body.pop("approval")
            if self.over.get("body_changed"):
                body["seed"] = 1
            return types.SimpleNamespace(returncode=0, stdout=json.dumps(body), stderr="")
        return ok


def test_gates(R, tmp: Path) -> list:
    out = []
    m, data, _ = good_fixture()
    um = unapproved(m)  # an in-memory unapproved copy: no dependence on the on-disk approval block (B1)
    orig = R.GIT_RUN
    try:
        R.GIT_RUN = FakeGit(um)
        errs = R.approval_gates(um, MANIFEST_REL)
    finally:
        R.GIT_RUN = orig
    out.append((any("approval.approved must be the boolean true" in e for e in errs) and any("approval.cost_approved" in e for e in errs),
                f"approval gate on an unapproved in-memory copy (fake git) refuses: not approved, not cost-approved ({len(errs)} refusals)"))
    saved = (X.aws, R.SUBPROCESS_RUN, X.Api, X.RAW_ROOT, X.load_manifest, R.read_benchmark_bytes, X.preflight, X.need_tools, R.GIT_RUN)

    def boom(*a, **k):
        raise AssertionError("network or process after a gate refusal")

    X.aws, R.SUBPROCESS_RUN, X.Api, X.RAW_ROOT, X.preflight, X.need_tools = boom, boom, boom, tmp / "gate" / "raw", boom, boom
    X.load_manifest, R.read_benchmark_bytes, R.GIT_RUN = (lambda rel: um), (lambda mm: data), FakeGit(um)
    try:
        rc = R.main(["--manifest", MANIFEST_REL, "--probe-only"])
    finally:
        X.aws, R.SUBPROCESS_RUN, X.Api, X.RAW_ROOT, X.load_manifest, R.read_benchmark_bytes, X.preflight, X.need_tools, R.GIT_RUN = saved
    out.append((rc == 3 and not (tmp / "gate").exists(), "probe-only on a valid but unapproved manifest: exit 3 at the approval gate, no raw directory, no call"))

    ap = approved(m)
    try:
        R.GIT_RUN = FakeGit(ap)
        e0 = R.approval_gates(ap, MANIFEST_REL)
        out.append((e0 == [] and all(c[0] in ("status", "ls-files", "rev-parse", "merge-base", "diff", "cat-file") for c in R.GIT_RUN.calls),
                    f"approval gate passes on an approved, clean state (fake git; read-only verbs only) ({e0})"))
        cases = [("dirty tree", {"status": " M experiments/retrieval-modes/run.py\n"}, ap, "the git tree is dirty"),
                 ("pinned code changed after approval", {"pinned_rc": 1}, ap, "pinned experiment code"),
                 ("manifest body changed after approval", {"body_changed": True}, ap, "changed after approval.approved_commit"),
                 ("approved false", {}, {**ap, "approval": {**ap["approval"], "approved": False}}, "approval.approved must be the boolean true"),
                 ("cost_approved false", {}, {**ap, "approval": {**ap["approval"], "cost_approved": False}}, "approval.cost_approved must be true"),
                 ("approved_commit not 40 hex", {}, {**ap, "approval": {**ap["approval"], "approved_commit": "abc"}}, "approval.approved_commit must be a full 40-hex SHA"),
                 ("dataset manifest version differs", {}, {**ap, "dataset_manifest_version": "1999-01-01.1"}, "dataset_manifest_version does not equal")]
        for label, over, mm, needle in cases:
            R.GIT_RUN = FakeGit(mm, **over)
            e1 = R.approval_gates(mm, MANIFEST_REL)
            out.append((any(needle in x for x in e1), f"approval gate refuses: {label}"))
    finally:
        R.GIT_RUN = orig
    return out


def _quiet_run(env: "Env", **kw) -> Tuple[int, str]:
    import contextlib
    import io

    buf = io.StringIO()
    with contextlib.redirect_stdout(buf):
        rc = env.run(**kw)
    return rc, buf.getvalue()


def test_m2(R, tmp: Path) -> list:
    """m2: a 403 from S3 Vectors anywhere ends the run with exit 5 (stopped_permission_denied)."""
    out = []
    m, data, b = good_fixture()
    m = fast(m)

    def go(name, getindex_fail=(), getindex_deny=(), deny=None, deny_from=None):
        GETINDEX_FAIL.clear()
        GETINDEX_FAIL.update(getindex_fail)
        GETINDEX_DENY.clear()
        GETINDEX_DENY.update(getindex_deny)
        svc, voy, cli = FakeService(b), FakeVoyage(), FakeAwsCli(b, deny=deny, deny_from=deny_from)
        try:
            with Env(R, tmp, name, m, data, b, svc, voy, cli) as env:
                rc, text = _quiet_run(env)
                raw = env.raw()
        finally:
            GETINDEX_FAIL.clear()
            GETINDEX_DENY.clear()
        oc = json.loads((raw / "outcome.json").read_text(encoding="utf-8"))
        pr = json.loads((raw / "probe.json").read_text(encoding="utf-8"))
        return rc, raw, svc, voy, cli, text, oc, pr

    def closed(label, raw):
        out.append(((raw / "SHA256SUMS").is_file() and (raw / "redaction-manifest.json").is_file() and not HX.check_run(raw)
                    and BUCKET.encode() not in all_bytes(raw, raw.parents[2] / "originals") and b"123456789012" not in all_bytes(raw),
                    f"{label}: outcome, redaction manifest and SHA256SUMS written; hex allowlist clean; no bucket or account ID"))

    def idx_of(c):
        return c[c.index("--index-name") + 1]

    rc, raw, svc, voy, cli, text, oc, pr = go("m2-gi-fail", getindex_fail={"researcher-profile-v1"})
    out.append((rc == 3 and oc["outcome"] == "precondition_failed" and [idx_of(c) for c in cli.calls] == ["researcher-profile-v1", "paper-abstract-v1", "collaboration-community-v1"]
                and voy.calls == 0, f"m2: a non-403 GetIndex failure no longer skips the QueryVectors permission check of that index or the later ones (3 checks, exit 3; got {rc}, {len(cli.calls)})"))
    rc, raw, svc, voy, cli, text, oc, pr = go("m2-gi-fail-then-403", getindex_fail={"researcher-profile-v1"}, deny={"researcher-profile-v1": "403"})
    out.append((rc == 5 and oc["outcome"] == "stopped_permission_denied" and oc["where"] == "probe step 1" and len(cli.calls) == 1 and voy.calls == 0,
                f"m2: GetIndex non-403 failure then a 403 on that index's QueryVectors: exit 5, nothing after (got {rc}, {oc.get('outcome')})"))
    closed("m2 step 1", raw)
    rc, raw, svc, voy, cli, text, oc, pr = go("m2-community-gi-fail-then-403", getindex_fail={"collaboration-community-v1"}, deny={"collaboration-community-v1": "403"})
    out.append((rc == 5 and oc["index"] == "collaboration-community-v1" and len(cli.calls) == 3 and voy.calls == 0 and pr["community_index"] is None,
                f"m2: community GetIndex non-403 failure no longer skips its QueryVectors check; the 403 there is exit 5, no fallback (got {rc})"))
    rc, raw, svc, voy, cli, text, oc, pr = go("m2-step2-researcher", deny_from={"researcher-profile-v1": 2})
    out.append((rc == 5 and oc["where"] == "probe step 2" and oc["outcome"] == "stopped_permission_denied" and voy.calls == 1 and len(cli.calls) == 4
                and svc.node_paths == [] and "citable" not in json.dumps(oc) and not (raw / "vectors.jsonl").exists(),
                f"m2: a 403 in probe step 2 (researcher-profile-v1) is exit 5, never the citable-ID stop (exit 4); no later call (got {rc}, {oc.get('outcome')})"))
    closed("m2 step 2", raw)
    rc, raw, svc, voy, cli, text, oc, pr = go("m2-step2-community", deny_from={"collaboration-community-v1": 2})
    out.append((rc == 5 and oc["index"] == "collaboration-community-v1" and oc["where"] == "probe step 2" and pr["community_index"] is None and len(cli.calls) == 6
                and svc.node_paths == [] and not (raw / "graph.jsonl").exists(),
                f"m2: a 403 on the community probe in step 2 is exit 5, never a community-index fallback (got {rc}, community_index {pr.get('community_index')})"))
    closed("m2 community probe", raw)
    rc, raw, svc, voy, cli, text, oc, pr = go("m2-loop", deny_from={"researcher-profile-v1": 3})
    g, v, e = rows(raw, "graph.jsonl"), rows(raw, "vectors.jsonl"), rows(raw, "embeddings.jsonl")
    out.append((rc == 5 and oc["where"] == "question C01" and oc["question_id"] == "C01" and oc["questions_run"] == 1 and v == [] and len(g) == 1 and len(e) == 1
                and len(cli.calls) == 7 and voy.calls == 2 and len(svc.paths) == 2 and "[retrieval] STOPPED: permission denied (403)" in text,
                f"m2: a 403 on a per-question QueryVectors ends the run at once (exit 5): no error row, no later call (got {rc}, {len(v)} vector rows, {len(cli.calls)} queries)"))
    closed("m2 per-question", raw)
    return out


REAL_AWS = X.aws  # sc_exp.aws as imported, before any test replaces it


class BoomVoyage(FakeVoyage):
    def call(self, method, path, body=None, headers=None, auth=True):
        if self.calls + 1 == 4:
            self.calls += 1
            raise RuntimeError(f"synthetic failure for key {VKEY} bucket {BUCKET} at 10.2.3.4 id " + "ab" * 20)
        return super().call(method, path, body=body, headers=headers, auth=auth)


def test_m3(R, tmp: Path) -> list:
    """m3: an exception after the raw run exists still leaves outcome.json (failed_exception) and SHA256SUMS."""
    out = []
    m, data, b = good_fixture()
    m = fast(m)

    def check(label, raw, oc, stage, etype, rc):
        blob = all_bytes(raw, raw.parents[2] / "originals")
        out.append((rc == R.FAILED_EXIT == 7 and oc["outcome"] == R.FAILED_OUTCOME == "failed_exception" and oc["stage"] == stage and oc["exception_type"] == etype,
                    f"m3 {label}: exit 7, outcome failed_exception, stage {stage}, exception_type {etype} (got {rc}, {oc.get('outcome')}, {oc.get('stage')}, {oc.get('exception_type')})"))
        out.append(((raw / "SHA256SUMS").is_file() and (raw / "redaction-manifest.json").is_file() and not HX.check_run(raw)
                     and BUCKET.encode() not in blob and VKEY.encode() not in blob and b"10.2.3.4" not in blob,
                     f"m3 {label}: SHA256SUMS and redaction manifest written; hex allowlist clean; message redacted (no key, bucket or IP, also in originals/)"))

    # a json.loads failure inside sc_exp.aws (the real function; only its subprocess call is a stub)
    import subprocess as SP

    stub_calls: List[List[str]] = []

    def aws_stub(cmd, capture_output=True, text=True, timeout=60, env=None):
        stub_calls.append(list(cmd))
        assert cmd[:3] == ["aws", "ecs", "describe-services"], cmd[:3]
        return types.SimpleNamespace(returncode=0, stdout="{not json " + "ab" * 20, stderr="")

    svc, voy, cli = FakeService(b), FakeVoyage(), FakeAwsCli(b)
    rc, raw = None, None
    with Env(R, tmp, "m3-json", m, data, b, svc, voy, cli) as env:
        guard_run, X.aws, SP.run = SP.run, REAL_AWS, aws_stub
        try:
            rc, _ = _quiet_run(env)
        except Exception as e:  # noqa: BLE001  without the fix the exception escapes main
            out.append((False, f"m3 json: the exception escaped run.py ({type(e).__name__})"))
        finally:
            SP.run = guard_run
        raw = env.raw()
    if rc is not None:
        oc = json.loads((raw / "outcome.json").read_text(encoding="utf-8"))
        check("json.loads failure inside sc_exp.aws", raw, oc, "preflight", "JSONDecodeError", rc)
        out.append((len(stub_calls) == 1 and voy.calls == 0 and cli.calls == [] and "Expecting" in oc["message"],
                    "m3 json: the real sc_exp.aws ran once against a stub; no paid call followed"))

    # a generic RuntimeError in the middle of the question loop
    svc, voy, cli = FakeService(b), BoomVoyage(), FakeAwsCli(b)
    rc = None
    with Env(R, tmp, "m3-runtime", m, data, b, svc, voy, cli) as env:
        try:
            rc, text = _quiet_run(env)
        except Exception as e:  # noqa: BLE001
            out.append((False, f"m3 RuntimeError: the exception escaped run.py ({type(e).__name__})"))
        raw = env.raw()
    if rc is not None:
        oc = json.loads((raw / "outcome.json").read_text(encoding="utf-8"))
        check("RuntimeError mid-loop", raw, oc, "questions", "RuntimeError", rc)
        out.append((oc["questions_run"] == 3 and len(rows(raw, "graph.jsonl")) == 3 and len(rows(raw, "embeddings.jsonl")) == 2 and (raw / "probe.json").is_file()
                    and "RuntimeError: synthetic failure" in oc["message"] and "[retrieval] FAILED at stage questions" in text,
                    "m3 RuntimeError: lines written before the failure are kept (3 graph rows, 2 embeddings, probe.json)"))
    return out


REAL_COLLECT_CLOUDWATCH = X.collect_cloudwatch  # sc_exp.collect_cloudwatch as imported, before any test replaces it


def test_r1(R, tmp: Path) -> list:
    """r1: on the stop paths (exit 5 in the per-question loop, 6, 4) outcome.json and the one-line
    message come BEFORE CloudWatch, and a failing CloudWatch (ValueError from json.loads inside the
    real sc_exp.aws, or a RuntimeError) changes neither the exit code nor the stop details."""
    import contextlib
    import io
    import subprocess as SP

    out = []
    m, data, b = good_fixture()
    m = fast(m)
    cases = [("exit 5 (403 in the per-question loop)", 5, "stopped_permission_denied", "[retrieval] STOPPED: permission denied (403)",
              dict(cli=dict(deny_from={"researcher-profile-v1": 3})),
              lambda oc: oc["failing_operation"] == "s3vectors:QueryVectors (returnMetadata)" and oc["index"] == "researcher-profile-v1"
              and oc["where"] == "question C01" and oc["question_id"] == "C01" and "permission denied" in oc["reason"]),
             ("exit 6 (unmapped probe ID)", 6, "stopped_probe_unmapped_ids", "[retrieval] STOPPED by the probe mapping rule:",
              dict(svc=dict(node_fail={1: "404"})),
              lambda oc: oc["ids_checked"] == 3 and oc["ids_mapped"] == 2 and STABLE_RES(oc["first_unmapped"]) and "first unmapped" in oc["reason"]),
             ("exit 4 (no citable ID)", 4, "stopped_probe_no_citable_id", "[retrieval] STOPPED by the probe rule:",
              dict(cli=dict(citable=False)),
              lambda oc: "citable res: ID" in oc["reason"] and oc["questions_run"] == 0)]
    for label, want_rc, want_outcome, want_line, kw, details in cases:
        for kind in ("ValueError", "RuntimeError"):
            buf = io.StringIO()
            seen: Dict[str, Any] = {}
            svc, voy, cli = FakeService(b, **kw.get("svc", {})), FakeVoyage(), FakeAwsCli(b, **kw.get("cli", {}))
            stub_calls: List[List[str]] = []

            def aws_stub(cmd, capture_output=True, text=True, timeout=60, env=None):
                stub_calls.append(list(cmd))
                assert cmd[:3] == ["aws", "cloudwatch", "get-metric-statistics"], cmd[:3]
                return types.SimpleNamespace(returncode=0, stdout="{malformed cloudwatch " + "cd" * 20, stderr="")

            def cw(run, ctx, a, b_, period=60, kind=kind):
                seen["outcome_before"] = (run.dir / "outcome.json").is_file()
                seen["line_before"] = want_line in buf.getvalue()
                if kind == "RuntimeError":
                    raise RuntimeError(f"synthetic CloudWatch failure for bucket {BUCKET} at 10.4.5.6 id " + "ef" * 20)
                return REAL_COLLECT_CLOUDWATCH(run, ctx, a, b_, period)  # the real collector: its first get-metric-statistics hits json.loads

            def aws_dispatch(region, service, op, *args, timeout=60):
                return REAL_AWS(region, service, op, *args, timeout=timeout) if service == "cloudwatch" else fake_aws(region, service, op, *args, timeout=timeout)

            name = f"r1-{want_rc}-{kind}"
            rc, raw = None, None
            with Env(R, tmp, name, m, data, b, svc, voy, cli) as env:
                X.collect_cloudwatch, X.aws = cw, aws_dispatch
                guard_run, SP.run = SP.run, aws_stub
                try:
                    with contextlib.redirect_stdout(buf):
                        rc = env.run()
                except Exception as e:  # noqa: BLE001  the old ordering lets the CloudWatch exception escape or become exit 7
                    out.append((False, f"r1 {label}, CloudWatch {kind}: an exception escaped run.py ({type(e).__name__})"))
                finally:
                    SP.run = guard_run
                raw = env.raw()
            if raw is None or not (raw / "outcome.json").is_file():
                out.append((False, f"r1 {label}, CloudWatch {kind}: no outcome.json"))
                continue
            oc = json.loads((raw / "outcome.json").read_text(encoding="utf-8"))
            cwj = json.loads((raw / "cloudwatch.json").read_text(encoding="utf-8")) if (raw / "cloudwatch.json").is_file() else {}
            sums = (raw / "SHA256SUMS").read_text(encoding="utf-8") if (raw / "SHA256SUMS").is_file() else ""
            blob = all_bytes(raw, raw.parents[2] / "originals")
            ok_details = False
            try:
                ok_details = bool(details(oc))
            except (KeyError, TypeError):
                ok_details = False
            out.append((rc == want_rc and oc.get("outcome") == want_outcome and ok_details and want_line in buf.getvalue(),
                        f"r1 {label}, CloudWatch {kind}: exit {want_rc}, outcome {want_outcome} and its stop details kept, message printed (got {rc}, {oc.get('outcome')})"))
            out.append((seen.get("outcome_before") is True and seen.get("line_before") is True,
                        f"r1 {label}, CloudWatch {kind}: outcome.json existed and the stop line was printed before CloudWatch ran ({seen})"))
            want_type = "JSONDecodeError" if kind == "ValueError" else "RuntimeError"  # json.loads raises JSONDecodeError, a ValueError subclass
            out.append((cwj.get("exception_type") == want_type and str(cwj.get("error", "")).startswith(want_type + ":") and " outcome.json\n" in sums and " cloudwatch.json\n" in sums and not HX.check_run(raw)
                        and BUCKET.encode() not in blob and b"10.4.5.6" not in blob and (kind != "ValueError" or len(stub_calls) == 1),
                        f"r1 {label}, CloudWatch {kind}: cloudwatch.json records the error (redacted, hex-masked); SHA256SUMS covers outcome.json and "
                        f"cloudwatch.json; hex allowlist clean"))
    return out


def STABLE_RES(v: Any) -> bool:
    import re

    return isinstance(v, str) and re.fullmatch(r"res:[0-9a-f]{32}", v) is not None


def test_m6(R, tmp: Path) -> list:
    """m6: a direct full run (no --probe-only, not launched by the runner) passes the approval gates first."""
    out = []
    m, data, b = good_fixture()
    m = fast(m)
    um, am = unapproved(m), approved(m)
    svc, voy, cli = FakeService(b), FakeVoyage(), FakeAwsCli(b)
    with Env(R, tmp, "m6-unapproved", um, data, b, svc, voy, cli, git=FakeGit(um)) as env:
        rc, text = _quiet_run(env)
        made = env.raw()
    out.append((rc == 3 and made is None and not (tmp / "m6-unapproved").exists() and svc.paths == [] and voy.calls == 0 and cli.calls == []
                and "REFUSED (approval gate): approval.approved must be the boolean true" in text,
                f"m6: a direct full run on an unapproved manifest is refused with exit 3, no raw directory and no call (got {rc})"))
    git = FakeGit(am)
    svc, voy, cli = FakeService(b), FakeVoyage(), FakeAwsCli(b)
    with Env(R, tmp, "m6-approved", am, data, b, svc, voy, cli, git=git) as env:
        rc, text = _quiet_run(env)
        raw = env.raw()
    oc = json.loads((raw / "outcome.json").read_text(encoding="utf-8")) if raw else {}
    out.append((rc == 0 and oc.get("outcome") == "completed" and any(c[0] == "status" for c in git.calls) and any(c[0] == "diff" for c in git.calls),
                f"m6: on an approved fake-git tree the direct full run passes the gate and completes (got {rc}, {len(git.calls)} fake git calls)"))
    return out


def test_validate_only(R, tmp: Path) -> list:
    """In-memory copies only (B1): a nulled copy is refused in run and --validate-only modes; a filled
    copy passes --validate-only offline and ungated (no git, no AWS, no preflight)."""
    saved = (X.aws, R.SUBPROCESS_RUN, X.Api, X.RAW_ROOT, X.preflight, X.need_tools, R.GIT_RUN, X.load_manifest, R.read_benchmark_bytes)
    calls: List[str] = []

    def boom(*a, **k):
        calls.append("boom")
        raise AssertionError("network, git or process in --validate-only")

    nm, nd = nulled_fixture()
    gm, gd, _ = good_fixture()
    X.aws, R.SUBPROCESS_RUN, X.Api, X.RAW_ROOT, X.preflight, X.need_tools, R.GIT_RUN = boom, boom, boom, tmp / "validate-only" / "raw", boom, boom, boom
    try:
        X.load_manifest, R.read_benchmark_bytes = (lambda rel: nm), (lambda m: nd)
        rc = R.main(["--manifest", MANIFEST_REL])
        rc2 = R.main(["--manifest", MANIFEST_REL, "--validate-only"])
        X.load_manifest, R.read_benchmark_bytes = (lambda rel: unapproved(gm)), (lambda m: gd)
        rc3 = R.main(["--manifest", MANIFEST_REL, "--validate-only"])
    finally:
        X.aws, R.SUBPROCESS_RUN, X.Api, X.RAW_ROOT, X.preflight, X.need_tools, R.GIT_RUN, X.load_manifest, R.read_benchmark_bytes = saved
    return [(rc == 3 and rc2 == 3 and not (tmp / "validate-only").exists() and calls == [],
             "an in-memory copy with the human fields null is refused (exit 3) in run and --validate-only modes, with no call and no file written"),
            (rc3 == 0 and calls == [], "--validate-only on a filled, unapproved copy exits 0: offline and not gated (no git, AWS or preflight call)")]


# ---------------------------------------------------------------- B1: no external process during the self-test


class ExternalProcessBlocked(Exception):
    pass


class ProcessGuard:
    """Replaces every way to start a process (subprocess.run, Popen, call, check_call, check_output,
    getoutput, getstatusoutput; os.system, popen, exec*, spawn*, posix_spawn*) for the whole self-test.
    Only two in-process stubs answer: `git -C <repo> cat-file --batch-check` (hex_allowlist.
    known_commits; answered from the fixture manifest's commit) and the read-only git calls of
    stats_common.analysis_provenance (answered as 'git unavailable'). Anything else is recorded as a
    violation and raises; the suite then fails."""

    SP_NAMES = ("run", "Popen", "call", "check_call", "check_output", "getoutput", "getstatusoutput")
    OS_NAMES = ("system", "popen", "execl", "execle", "execlp", "execlpe", "execv", "execve", "execvp", "execvpe",
                "spawnl", "spawnle", "spawnlp", "spawnlpe", "spawnv", "spawnve", "spawnvp", "spawnvpe", "posix_spawn", "posix_spawnp")

    def __init__(self):
        import subprocess as SP

        self.SP = SP
        self.violations: List[str] = []
        self.stubbed: List[str] = []
        self.known_commits: set = set()
        self.saved: Dict[Tuple[str, str], Any] = {}

    def _blocked(self, name: str):
        def f(*a, **k):
            self.violations.append(f"{name} {str(a[:1])[:160]}")
            raise ExternalProcessBlocked(name)
        return f

    def _run(self, cmd, *a, **k):
        c = [str(x) for x in (cmd if isinstance(cmd, (list, tuple)) else [cmd])]
        if len(c) >= 4 and c[0] == "git" and c[1] == "-C" and c[3] == "cat-file" and "--batch-check" in c:
            vals = [x.strip() for x in str(k.get("input") or "").splitlines() if x.strip()]
            self.stubbed.append("git cat-file --batch-check")
            lines = [f"{v} commit 0" if v in self.known_commits else f"{v} missing" for v in vals]
            return types.SimpleNamespace(returncode=0, stdout="\n".join(lines) + "\n", stderr="")
        if len(c) >= 4 and c[0] == "git" and c[1] == "-C" and c[3] in ("status", "rev-parse", "log"):
            self.stubbed.append("git " + c[3] + " (analysis provenance)")
            return types.SimpleNamespace(returncode=128, stdout="", stderr="stubbed in the self-test: git unavailable")
        self.violations.append(f"subprocess.run {c[:4]}")
        raise ExternalProcessBlocked("subprocess.run")

    def install(self) -> None:
        for n in self.SP_NAMES:
            if hasattr(self.SP, n):
                self.saved[("sp", n)] = getattr(self.SP, n)
                setattr(self.SP, n, self._run if n == "run" else self._blocked("subprocess." + n))
        for n in self.OS_NAMES:
            if hasattr(os, n):
                self.saved[("os", n)] = getattr(os, n)
                setattr(os, n, self._blocked("os." + n))

    def uninstall(self) -> None:
        for (where, n), f in self.saved.items():
            setattr(self.SP if where == "sp" else os, n, f)

    def control(self) -> list:
        """Negative controls: a real command is blocked and recorded (then removed from the violations)."""
        out = []
        before = len(self.violations)
        for label, fn in (("subprocess.run(['true'])", lambda: self.SP.run(["true"])), ("subprocess.Popen(['true'])", lambda: self.SP.Popen(["true"])),
                          ("os.system('true')", lambda: os.system("true")), ("os.execv", lambda: os.execv("/usr/bin/true", ["true"]))):
            try:
                fn()
                out.append((False, f"B1 guard blocks {label}"))
            except ExternalProcessBlocked:
                out.append((len(self.violations) > before, f"B1 guard blocks and records {label}"))
            before = len(self.violations)
        del self.violations[:]
        return out


def main() -> int:
    global SRC_MANIFEST, SRC_BENCH
    ap = argparse.ArgumentParser()
    ap.add_argument("--keep-dir", help="write the synthetic outputs here (outside the repository) and keep them")
    ap.add_argument("--draft", help="check benchmark-v1.json against this rag-engineer draft (lossless restructuring)")
    ap.add_argument("--emit-from-draft", help="print the restructuring of this draft as benchmark-v1.json content")
    ap.add_argument("--manifest-file", help="use this manifest copy (for example a filled copy) as the fixture source instead of the real file")
    ap.add_argument("--benchmark-file", help="use this benchmark copy as the fixture source instead of the real file")
    ap.add_argument("--write-filled-copy", metavar="DIR", help="write a FILLED manifest and benchmark copy into DIR (outside the repository) and exit")
    a = ap.parse_args()
    if a.emit_from_draft:
        v1 = to_v1(json.loads(Path(a.emit_from_draft).read_text(encoding="utf-8")))
        sys.stdout.buffer.write((json.dumps(v1, indent=2, ensure_ascii=False) + "\n").encode("utf-8"))
        return 0
    if a.draft:
        return draft_check(Path(a.draft))
    if a.write_filled_copy:
        mp, bp = write_filled_copy(Path(a.write_filled_copy))
        print(f"filled copy: manifest {mp} ; benchmark {bp}")
        return 0
    if bool(a.manifest_file) != bool(a.benchmark_file):
        raise SystemExit("--manifest-file and --benchmark-file go together")
    if a.manifest_file:
        SRC_MANIFEST, SRC_BENCH = Path(a.manifest_file).resolve(), Path(a.benchmark_file).resolve()
        print(f"fixture source: {SRC_MANIFEST.name} and {SRC_BENCH.name} (copies given by flag)")
    import redact as RD

    guard = ProcessGuard()
    guard.known_commits = {json.loads(SRC_MANIFEST.read_text(encoding="utf-8"))["git_commit_under_test"]}
    guard.install()
    checks: list = []
    try:
        checks += guard.control()
        R = load(HERE / "run.py", "retrieval_run")  # loaded under the guard: SUBPROCESS_RUN and GIT_RUN bind to it
        checks.append((R.SUBPROCESS_RUN == guard._run and R.GIT_RUN == guard._run, "B1: run.py's SUBPROCESS_RUN and GIT_RUN are bound to the guard"))
        saved_env = {k: os.environ.get(k) for k in (RD.KEY_ENV, X.API_KEY_ENV, R.VOYAGE_KEY_ENV)}
        ctx = tempfile.TemporaryDirectory() if not a.keep_dir else None
        tmp = Path(ctx.name) if ctx else Path(a.keep_dir).resolve()
        if REPO.resolve() == tmp or REPO.resolve() in tmp.parents:
            raise SystemExit("--keep-dir must be outside the repository")
        tmp.mkdir(parents=True, exist_ok=True)
        try:
            os.environ[RD.KEY_ENV] = str(tmp / "keyroot" / RD.KEY_NAME)
            os.environ[X.API_KEY_ENV] = SKEY
            os.environ[R.VOYAGE_KEY_ENV] = VKEY
            checks += test_validation(R) + test_mapping(R) + test_requests(R) + test_wrapper(R)
            e2e, raw = test_e2e(R, tmp)
            checks += e2e + test_aborts_and_caps(R, tmp) + test_stops(R, tmp) + test_permissions(R, tmp) + test_probe_only(R, tmp) + test_gates(R, tmp)
            checks += test_m2(R, tmp) + test_m3(R, tmp) + test_m6(R, tmp) + test_r1(R, tmp) + test_validate_only(R, tmp)
            if a.keep_dir and raw is not None:
                print(f"kept: raw run {raw} ; derived {raw.parents[2] / 'derived' / raw.parent.name / raw.name}")
        except Exception as e:  # noqa: BLE001  a crash is a FAIL, and the guard result below is still printed
            checks.append((False, f"the self-test crashed: {type(e).__name__}: {str(e)[:200]}"))
        finally:
            for k, v in saved_env.items():
                if v is None:
                    os.environ.pop(k, None)
                else:
                    os.environ[k] = v
            if ctx:
                ctx.cleanup()
    finally:
        guard.uninstall()
    checks.append((not guard.violations, f"B1: no external process was started during the whole self-test ({len(guard.violations)} attempts: {guard.violations[:5]}); "
                                         f"{len(guard.stubbed)} git calls answered by in-process stubs"))
    for ok, msg in checks:
        print(("PASS " if ok else "FAIL ") + msg)
    print(f"{sum(1 for ok, _ in checks if ok)} of {len(checks)} checks passed")
    return 0 if all(ok for ok, _ in checks) else 1


if __name__ == "__main__":
    sys.exit(main())
