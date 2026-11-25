"""Shared helpers for ScholarChain experiment commands. Owner: experiment-engineer.

Stdlib only (Python 3.9+). Imported by the experiment entry points under experiments/ and
load-tests/. Nothing here starts, stops, scales or writes any AWS resource: AWS access is limited
to the read-only calls the callers make (describe/list/get), and the Terraform access is
`terraform output` (a state read the HUMAN performs by running the experiment).

Raw results (human decision, no-commit window, option i):
  - DURING the run window every raw file is written into the runner's data root, OUTSIDE the
    repository: $SCHOLARCHAIN_EXPERIMENT_OUTPUT/raw/<experiment id>/<UTC stamp>-<6 hex>/
    (scripts/run-experiment.sh sets SCHOLARCHAIN_EXPERIMENT_OUTPUT to
    <data root>/experiments/<id>/<stamp>/output). Nothing is written under experiments/results/,
    so the runner's clean-tree check holds between runs and no commit is needed in the window;
  - unredacted originals of downloaded or copied files, AND of every record the collector writes
    itself (samples, final snapshots, gaps, outcome, results, metrics), sit next to it in
    .../output/originals/ and are never published; the raw run holds only the copies redacted with
    the run's rules, including the run-time literals (experiments/collectors/redact.py, F1);
  - the HMAC key for keyed redaction records lives at <data root>/.scholarchain-redaction.key
    (mode 600, created once, never published; see redact.py);
  - when the run ends, SHA256SUMS lists every file of the raw run;
  - AFTER the window, experiments/collectors/publish_raw.py copies the raw runs into
    experiments/results/raw/<id>/<run>/ (create-only), verifies every sha256 and scans for
    leaks, and the human commits them in one commit;
  - the run directory is created with mkdir (never exist_ok) and every file is opened with
    mode "x", so nothing is ever overwritten;
  - text that came from AWS is redacted before it is stored: ARNs, account IDs, AWS and private
    host names, IP addresses and home-directory user names are replaced, and the service base
    URL is never written (only its HMAC under the data-root key);
  - no plain hash of an unredacted original is written into a raw run (G1): originals appear only
    as hmac_sha256_original in redaction-manifest.json, and hashes other programs wrote about
    originals (manifestSha256, --*-manifest-sha256) are replaced by their HMAC.

The API key is read only from the environment variable SCHOLARCHAIN_EXPERIMENT_API_KEY. It is
never printed, logged or written.
"""

from __future__ import annotations

import datetime as _dt
import hashlib
import json
import os
import re
import secrets
import shutil
import ssl
import subprocess
import threading
import time
import urllib.error
import urllib.parse
import urllib.request
from pathlib import Path
from typing import Any, Dict, List, Optional

REPO = Path(__file__).resolve().parents[2]
PUBLISHED_RAW_ROOT = REPO / "experiments" / "results" / "raw"  # written only by publish_raw.py, after the window
RAW_ROOT: Optional[Path] = None  # tests set this; otherwise raw_root() resolves the data root


def raw_root() -> Path:
    """$SCHOLARCHAIN_EXPERIMENT_OUTPUT/raw (the runner's data root). Refuses when unset or when it
    resolves inside the repository: during the run window nothing may be written into the tree."""
    if RAW_ROOT is not None:
        return RAW_ROOT
    out = os.environ.get("SCHOLARCHAIN_EXPERIMENT_OUTPUT")
    if not out:
        raise SystemExit("raw results go to the runner's data root: run through scripts/run-experiment.sh "
                         "(it sets SCHOLARCHAIN_EXPERIMENT_OUTPUT), or set it to a directory outside the repository")
    p = Path(out).resolve() / "raw"
    if p == REPO.resolve() or REPO.resolve() in p.parents:
        raise SystemExit(f"SCHOLARCHAIN_EXPERIMENT_OUTPUT resolves inside the repository ({p}); refusing")
    return p

API_KEY_ENV = "SCHOLARCHAIN_EXPERIMENT_API_KEY"

# Terraform outputs the experiments may read. Anything else (secret ARNs, role ARNs, endpoints) is
# never requested or stored.
TF_OUTPUT_ALLOWLIST = (
    "region",
    "environment",
    "image_tag",
    "service_url",
    "ecs_cluster_name",
    "ecs_service_name",
    "cost_gates",
    "cpu_architecture",
    "ecs_autoscaling_min_capacity",
    "ecs_autoscaling_max_capacity",
    "ecs_autoscaling_cpu_target_percent",
)


class PreconditionFailed(Exception):
    """A precondition of the manifest does not hold; no paid call has been made."""


class AwsError(Exception):
    pass


# ---------------------------------------------------------------- time


def utc_now() -> str:
    return _dt.datetime.now(_dt.timezone.utc).strftime("%Y-%m-%dT%H:%M:%S.%f")[:-3] + "Z"


def utc_stamp() -> str:
    return _dt.datetime.now(_dt.timezone.utc).strftime("%Y%m%dT%H%M%SZ")


def mono() -> float:
    return time.monotonic()


# ---------------------------------------------------------------- redaction

_ARN = re.compile(r"arn:aws[a-zA-Z-]*:[^\s\"',)]+")
# Not inside a hex run: a digest that happens to hold 12 digits must reach the keyed hash rules
# whole (a partly replaced digest would still be a partial oracle, G1 round 2).
_ACCOUNT = re.compile(r"(?<![0-9A-Fa-f])\d{12}(?![0-9A-Fa-f])")
_AWS_HOST = re.compile(r"[A-Za-z0-9.-]+\.(amazonaws\.com|on\.aws|aws\.dev)\b")
_PRIVATE_HOST = re.compile(r"\bip-\d{1,3}-\d{1,3}-\d{1,3}-\d{1,3}(?:\.[A-Za-z0-9-]+)*\b|\b[A-Za-z0-9-]+(?:\.[A-Za-z0-9-]+)*\.(?:compute|ec2)\.internal\b")
_IPV4 = re.compile(r"(?<![\d.])(?:(?:25[0-5]|2[0-4]\d|1?\d?\d)\.){3}(?:25[0-5]|2[0-4]\d|1?\d?\d)(?![\d.])")
_HOME = re.compile(r"(?<=/Users/)[^/\s\"'<>]+|(?<=/home/)[^/\s\"'<>]+")


def redact(text: str, extra: Optional[List[str]] = None) -> str:
    """For short API texts (messages, reasons, step arguments): ARNs, AWS and EC2 private host
    names, IPv4 addresses, home-directory user names and every 12-digit number (account IDs).
    Downloaded files use experiments/collectors/redact.py, which keeps 12-digit metric values."""
    out = _ARN.sub("<arn-redacted>", text)
    out = _AWS_HOST.sub("<aws-host-redacted>", out)
    out = _PRIVATE_HOST.sub("<private-host-redacted>", out)
    out = _IPV4.sub("<ip-redacted>", out)
    out = _HOME.sub("<user>", out)
    out = _ACCOUNT.sub("<account-redacted>", out)
    for s in extra or []:
        if s:
            out = out.replace(s, "<redacted>")
    return out


def last_segment(arn_or_id: Optional[str]) -> Optional[str]:
    """`.../task/<cluster>/<id>` -> `<id>`; plain IDs unchanged. Keeps no ARN or account."""
    if not arn_or_id:
        return arn_or_id
    return arn_or_id.rsplit("/", 1)[-1].rsplit(":", 1)[-1]


def sha256_text(s: str) -> str:
    return hashlib.sha256(s.encode("utf-8")).hexdigest()


def sha256_file(p: Path) -> str:
    h = hashlib.sha256()
    with open(p, "rb") as f:
        for chunk in iter(lambda: f.read(1 << 20), b""):
            h.update(chunk)
    return h.hexdigest()


# ---------------------------------------------------------------- manifest and raw directory


def load_manifest(rel_path: str) -> Dict[str, Any]:
    if ".." in rel_path or not rel_path.startswith("experiments/manifests/"):
        raise SystemExit("manifest must be experiments/manifests/<id>.json")
    m = json.loads((REPO / rel_path).read_text(encoding="utf-8"))
    env_id = os.environ.get("SCHOLARCHAIN_EXPERIMENT_ID")
    if env_id and env_id != m.get("id"):
        raise SystemExit(f"SCHOLARCHAIN_EXPERIMENT_ID {env_id!r} != manifest id {m.get('id')!r}")
    env_seed = os.environ.get("SCHOLARCHAIN_EXPERIMENT_SEED")
    if env_seed is not None and str(m.get("seed")) != env_seed:
        raise SystemExit("SCHOLARCHAIN_EXPERIMENT_SEED differs from the manifest seed")
    return m


CURRENT_RUNS: List["RawRun"] = []
CHILD_PROCESSES: List[Any] = []
FINALIZERS: List[Any] = []  # callables run by record_interrupt after children stop (e.g. redacted publish)


def install_signal_handlers() -> None:
    """SIGINT and SIGTERM both raise KeyboardInterrupt in the main thread, so the entry point can
    record an `interrupted` outcome instead of dying without one (used by D1, D2, F and H; the
    EMR collector has its own clean-stop handling)."""
    import signal as _signal

    def _raise(signum, _frame):
        raise KeyboardInterrupt(_signal.Signals(signum).name)

    _signal.signal(_signal.SIGINT, _raise)
    _signal.signal(_signal.SIGTERM, _raise)


def record_interrupt(reason: str) -> int:
    """Stops registered child processes (TERM, then KILL after 30 s), writes outcome.json =
    interrupted into every raw run that has no outcome yet (create-only: an existing outcome is
    kept), and returns exit code 4. Lines already written to *.jsonl stay: they are flushed per
    line."""
    for p in CHILD_PROCESSES:
        try:
            if p.poll() is None:
                p.terminate()
                try:
                    p.wait(timeout=30)
                except Exception:
                    p.kill()
        except Exception:
            pass
    for fn in FINALIZERS:
        try:
            fn()
        except Exception as e:  # recorded below via the outcome note; never hides the outcome
            print(f"[experiment] finalizer failed: {redact(str(e))[:200]}", flush=True)
    for run in CURRENT_RUNS:
        if not (run.dir / "outcome.json").exists():
            try:
                run.write_json("outcome.json", {"outcome": "interrupted", "signal": reason or "SIGINT", "partial": True,
                                                "ended_utc": utc_now(),
                                                "note": "Stopped by a signal before completion. Raw lines written so far are kept; the run is reported as interrupted."})
            except Exception:
                pass
        try:
            run.flush()
            run.write_redaction_manifest()
            run.write_sums()
        except Exception:
            pass
    print(f"[experiment] INTERRUPTED ({reason or 'SIGINT'}): outcome recorded as interrupted", flush=True)
    return 4


class RawRun:
    """A create-only raw-result directory for one run.

    Every record the collector writes itself (write_json, write_text, append_jsonl) goes through
    the run's redaction rules (human decision F1): the unredacted text is written to
    <output>/originals/<id>/<run>/<name> (never published) and the redacted text to the raw run.
    The rules are experiments/collectors/redact.py's: generic patterns, the local user name, the
    repository path, the account IDs and every extra literal ($SCHOLARCHAIN_REDACT_LITERALS and
    the caller's literals), keyed by the data-root HMAC key. redaction-manifest.json lists every
    file with the HMAC of its original (hmac_sha256_original, never a plain hash of it), the sha256
    of its redacted copy and the replacement counts, and is written before SHA256SUMS."""

    MANIFEST = "redaction-manifest.json"

    def __init__(self, exp_id: str, account_ids: Optional[List[str]] = None, literals: Optional[List[str]] = None,
                 originals_dir: Optional[str] = None):
        import redact as _R  # same directory; imported here so sc_exp stays importable on its own

        self._R = _R
        root = raw_root()
        # Refuse before anything is created: the originals place, the key and the literals.
        orig_base = Path(originals_dir).resolve() if originals_dir else root.parent / "originals"
        if orig_base == REPO.resolve() or REPO.resolve() in orig_base.parents:
            raise SystemExit("the originals directory is inside the repository; refusing")
        try:
            key = _R.load_key(_R.key_path_for(), create=True)  # data root; created once with mode 600
            rules = _R.default_rules(account_ids or [], REPO, literals or [], key)
        except (_R.KeyProblem, _R.LiteralError) as e:
            print(f"[experiment] REFUSED: {e}; nothing was created", flush=True)
            raise SystemExit(3)
        base = root / exp_id
        base.mkdir(parents=True, exist_ok=True)
        self.exp_id = exp_id
        self.name = f"{utc_stamp()}-{secrets.token_hex(3)}"
        self.dir = base / self.name
        self.dir.mkdir()  # FileExistsError if it exists: never reuse a run directory
        self.key = key  # data-root HMAC key; never written anywhere
        self.redactor = _R.Redactor(self.dir, orig_base / exp_id / self.name, rules, key)
        CURRENT_RUNS.append(self)
        self._meta = threading.Lock()
        self._locks: Dict[str, threading.Lock] = {}
        self._files: Dict[str, Any] = {}
        self._written: Dict[str, Dict[str, int]] = {}  # collector-written name -> replacement counts

    def rel(self) -> str:
        """Where the run is, for CONSOLE LOGS ONLY: the absolute data-root path. It contains the home
        directory, so it is never written into a file that is published (use label())."""
        return str(self.dir)

    def label(self) -> str:
        """The run as written into files: <experiment id>/<run name>, relative to raw/ under the
        runner's output folder (the same in the data root and after publish)."""
        return f"{self.exp_id}/{self.name}"

    def write_sums(self) -> None:
        """SHA256SUMS of every file in the run (create-only; written once, at the end). Files added
        later by hand are reported by publish_raw.py as late files."""
        target = self.dir / "SHA256SUMS"
        if target.exists():
            return
        lines = []
        for p in sorted(x for x in self.dir.rglob("*") if x.is_file() and x.name != "SHA256SUMS"):
            lines.append(f"{self._R.sha256_file(p)}  {p.relative_to(self.dir).as_posix()}")
        with open(target, "x", encoding="utf-8") as f:
            f.write("\n".join(lines) + ("\n" if lines else ""))

    @property
    def rules(self) -> List[Any]:
        return self.redactor.rules

    def scrub(self, text: str, counts: Optional[Dict[str, int]] = None) -> str:
        """The run's redaction rules applied to a string (for console lines and summaries)."""
        return self._R.redact_text(text, self.redactor.rules, counts)

    def _pair(self, name: str, mode: str) -> "tuple[Any, Any]":
        """Opens originals/<name> and raw/<name> (both create-only, both confined to their base)."""
        orig = self.redactor.original_path(name)
        dst = self.redactor.safe_dest(self.dir, name)
        orig.parent.mkdir(parents=True, exist_ok=True)
        dst.parent.mkdir(parents=True, exist_ok=True)
        fo = open(orig, mode, encoding="utf-8")
        try:
            fr = open(dst, mode, encoding="utf-8")
        except Exception:
            fo.close()
            raise
        return fo, fr

    def _write_pair(self, name: str, text: str) -> None:
        counts = self._written.setdefault(name, {})
        fo, fr = self._pair(name, "x")
        with fo, fr:
            fo.write(text)
            fr.write(self.scrub(text, counts))

    def write_json(self, name: str, obj: Any) -> None:
        self._write_pair(name, json.dumps(obj, indent=2, sort_keys=True) + "\n")

    def write_text(self, name: str, text: str) -> None:
        self._write_pair(name, text)

    def append_jsonl(self, name: str, obj: Any) -> None:
        with self._meta:
            lock = self._locks.setdefault(name, threading.Lock())
        with lock:
            pair = self._files.get(name)
            if pair is None:
                pair = self._pair(name, "x")
                self._files[name] = pair
                self._written.setdefault(name, {})
            line = json.dumps(obj, sort_keys=True) + "\n"
            pair[0].write(line)
            pair[0].flush()
            pair[1].write(self.scrub(line, self._written[name]))
            pair[1].flush()

    def flush(self) -> None:
        for fo, fr in list(self._files.values()):
            fo.flush()
            fr.flush()

    def write_redaction_manifest(self) -> None:
        """redaction-manifest.json (create-only): every downloaded and every collector-written file
        with the HMAC of its original (never a plain hash) and the sha256 of its redacted copy, the rules (keyed items only as
        HMAC) and the literal HMACs. Written from the rules alone, so it holds no collected text."""
        target = self.dir / self.MANIFEST
        if target.exists():
            return
        self.flush()
        done = {str(e["path"]) for e in self.redactor.entries}
        for name, counts in sorted(self._written.items()):
            if name not in done and (self.dir / name).is_file():
                self.redactor.record_written(name, counts)
        with open(target, "x", encoding="utf-8") as f:
            json.dump(self.redactor.manifest(), f, indent=2, sort_keys=True)
            f.write("\n")

    def close(self) -> None:
        for fo, fr in self._files.values():
            fo.close()
            fr.close()
        self._files.clear()
        self.write_redaction_manifest()
        self.write_sums()


# ---------------------------------------------------------------- AWS (read-only calls only)

READ_ONLY_VERBS = ("describe-", "list-", "get-")


def aws(region: str, service: str, op: str, *args: str, timeout: int = 60) -> Dict[str, Any]:
    if not op.startswith(READ_ONLY_VERBS):
        raise AwsError(f"refusing non-read-only AWS operation {service} {op}")
    env = dict(os.environ)
    env["AWS_PAGER"] = ""
    cmd = ["aws", service, op, *args, "--region", region, "--output", "json"]
    try:
        p = subprocess.run(cmd, capture_output=True, text=True, timeout=timeout, env=env)
    except subprocess.TimeoutExpired as e:
        raise AwsError(f"{service} {op} timed out after {timeout}s") from e
    if p.returncode != 0:
        raise AwsError(f"{service} {op} exit {p.returncode}: {redact(p.stderr.strip())[:500]}")
    return json.loads(p.stdout or "{}")


def terraform_outputs(env_name: str) -> Dict[str, Any]:
    """`terraform output -json` of the runtime stack for the workspace `env_name` (human-run),
    reduced to TF_OUTPUT_ALLOWLIST. The same mechanism scripts/smoke-test.sh uses."""
    env = dict(os.environ)
    env["TF_WORKSPACE"] = env_name
    cmd = ["terraform", f"-chdir={REPO / 'infra' / 'terraform' / 'runtime'}", "output", "-json"]
    try:
        p = subprocess.run(cmd, capture_output=True, text=True, timeout=120, env=env)
    except subprocess.TimeoutExpired as e:
        raise PreconditionFailed("terraform output timed out") from e
    if p.returncode != 0:
        raise PreconditionFailed("terraform output failed (exit %d)" % p.returncode)
    raw = json.loads(p.stdout or "{}")
    return {k: raw[k]["value"] for k in TF_OUTPUT_ALLOWLIST if k in raw}


# The paths that make up the deployed image (F8: packaging/ holds the Dockerfile and assembly config).
PRODUCTION_PATHS = ("modules", "project", "build.sbt", "packaging")
PRODUCTION_PATHS_TEXT = "modules/, project/, build.sbt and packaging/"


def same_production_code(under_test: str, image_tag: str) -> "tuple[bool, str]":
    """True when image_tag is a full commit SHA known to the local repository and
    `git diff --quiet <under_test> <image_tag> -- modules project build.sbt packaging` reports no change
    (human decision B2: the image is built at the approval commit, which cannot be named inside
    the manifest it approves; equal production paths make it the same code). Read-only git."""
    if not re.fullmatch(r"[0-9a-f]{40}", image_tag or ""):
        return False, "image_tag is not a full 40-hex commit SHA"
    if image_tag == under_test:
        return True, "identical commit"
    try:
        known = subprocess.run(["git", "-C", str(REPO), "cat-file", "-e", f"{image_tag}^{{commit}}"], capture_output=True, timeout=30)
        if known.returncode != 0:
            return False, "image_tag commit is not in the local repository (fetch it first)"
        d = subprocess.run(["git", "-C", str(REPO), "diff", "--quiet", under_test, image_tag, "--", *PRODUCTION_PATHS], capture_output=True, timeout=60)
    except (OSError, subprocess.TimeoutExpired) as e:
        return False, f"git failed: {type(e).__name__}"
    if d.returncode == 0:
        return True, PRODUCTION_PATHS_TEXT + " identical"
    return (False, PRODUCTION_PATHS_TEXT + ": at least one differs") if d.returncode == 1 else (False, f"git diff exit {d.returncode}")


def need_tools(*tools: str) -> None:
    missing = [t for t in tools if shutil.which(t) is None]
    if missing:
        raise PreconditionFailed("missing tools: " + ", ".join(missing))


# ---------------------------------------------------------------- HTTP


class Resp:
    __slots__ = ("status", "headers", "body", "t_send_utc", "t_send", "t_recv", "error")

    def __init__(self):
        self.status: Optional[int] = None
        self.headers: Dict[str, str] = {}
        self.body: bytes = b""
        self.t_send_utc = ""
        self.t_send = 0.0
        self.t_recv = 0.0
        self.error: Optional[str] = None

    def json(self) -> Any:
        try:
            return json.loads(self.body.decode("utf-8"))
        except Exception:
            return None

    def ms(self) -> float:
        return round((self.t_recv - self.t_send) * 1000.0, 1)


class Api:
    """A minimal HTTPS client for the ScholarChain API. One connection per request."""

    def __init__(self, base_url: str, api_key: str, timeout_s: float):
        if not base_url.startswith("https://"):
            raise PreconditionFailed("service URL is not https")
        self.base = base_url.rstrip("/")
        self._key = api_key
        self.timeout = timeout_s
        self._ctx = ssl.create_default_context()

    def call(
        self,
        method: str,
        path: str,
        body: Optional[Dict[str, Any]] = None,
        headers: Optional[Dict[str, str]] = None,
        auth: bool = True,
    ) -> Resp:
        r = Resp()
        data = None if body is None else json.dumps(body).encode("utf-8")
        req = urllib.request.Request(self.base + path, data=data, method=method)
        if data is not None:
            req.add_header("Content-Type", "application/json")
        if auth:
            req.add_header("X-API-Key", self._key)
        for k, v in (headers or {}).items():
            req.add_header(k, v)
        r.t_send_utc = utc_now()
        r.t_send = mono()
        try:
            with urllib.request.urlopen(req, timeout=self.timeout, context=self._ctx) as resp:
                r.status = resp.status
                r.headers = {k.lower(): v for k, v in resp.headers.items()}
                r.body = resp.read()
        except urllib.error.HTTPError as e:
            r.status = e.code
            r.headers = {k.lower(): v for k, v in (e.headers or {}).items()}
            try:
                r.body = e.read()
            except Exception:
                r.body = b""
        except Exception as e:  # timeout, connection reset, DNS, TLS
            r.error = redact(f"{type(e).__name__}: {e}", [self.base])[:300]
        r.t_recv = mono()
        return r


def error_code(resp: Resp) -> Optional[str]:
    j = resp.json()
    if isinstance(j, dict) and isinstance(j.get("error"), dict):
        c = j["error"].get("code")
        return c if isinstance(c, str) else None
    if resp.status == 429:
        return "GATEWAY_THROTTLED"  # the service never returns 429 (services ApiError)
    return None


# ---------------------------------------------------------------- shared preflight


def preflight(manifest: Dict[str, Any], run: RawRun, need_neptune: bool) -> Dict[str, Any]:
    """Checks every precondition with free, read-only calls. Returns the context the experiment
    needs (API client, names). Writes preflight.json in every case, then raises
    PreconditionFailed if a required check failed. No paid query is made here."""
    p = manifest["parameters"]
    env_name = p["env"]
    region = manifest["region"]
    checks: List[Dict[str, Any]] = []

    def check(name: str, ok: bool, observed: Any, required: bool = True) -> bool:
        checks.append({"check": name, "ok": bool(ok), "observed": observed, "required": required})
        return ok

    ctx: Dict[str, Any] = {"region": region, "env": env_name}
    try:
        check("env is dev or staging", env_name in ("dev", "staging"), env_name)
        need_tools("aws", "terraform")
        key = os.environ.get(API_KEY_ENV, "")
        check(f"{API_KEY_ENV} is set (value never recorded)", bool(key), bool(key))
        outs = terraform_outputs(env_name)
        gates = outs.get("cost_gates") or {}
        check("terraform environment matches", outs.get("environment") == env_name, outs.get("environment"))
        check("terraform region matches manifest region", outs.get("region") == region, outs.get("region"))
        same, why = same_production_code(manifest["git_commit_under_test"], outs.get("image_tag") or "")
        check(
            f"terraform image_tag is a commit whose {PRODUCTION_PATHS_TEXT} equal git_commit_under_test's",
            same,
            {"image_tag": outs.get("image_tag"), "detail": why},
        )
        ctx["deployed_image_tag_terraform"] = outs.get("image_tag")
        check("cost gate service on", gates.get("service") is True, gates.get("service"))
        check("cost gate ingress on", gates.get("ingress") is True, gates.get("ingress"))
        check(
            "cost gate neptune on",
            gates.get("neptune") is True,
            gates.get("neptune"),
            required=need_neptune,
        )
        ctx["cost_gates"] = gates
        base = outs.get("service_url") or ""
        # G1: the URL holds an AWS host name, so it is recorded only as an HMAC under the data-root key.
        base_hmac = run._R.hmac_hex(run.key, base)
        check("service_url is https", base.startswith("https://"), {"hmac_sha256": base_hmac})
        ctx["base_url_hmac_sha256"] = base_hmac
        ctx["api_id"] = api_id_from_base(base) if base else ""  # used for CloudWatch; never stored
        cluster = outs.get("ecs_cluster_name") or ""
        service = outs.get("ecs_service_name") or ""
        ctx["cluster"], ctx["service"] = cluster, service
        ctx["autoscaling_outputs"] = {
            k: outs.get(k)
            for k in (
                "ecs_autoscaling_min_capacity",
                "ecs_autoscaling_max_capacity",
                "ecs_autoscaling_cpu_target_percent",
            )
        }

        svc = aws(region, "ecs", "describe-services", "--cluster", cluster, "--services", service)
        s0 = (svc.get("services") or [{}])[0]
        check(
            "ECS service ACTIVE",
            s0.get("status") == "ACTIVE",
            {"status": s0.get("status"), "desired": s0.get("desiredCount"), "running": s0.get("runningCount")},
        )
        td = aws(region, "ecs", "describe-task-definition", "--task-definition", s0.get("taskDefinition", ""))
        cdefs = td.get("taskDefinition", {}).get("containerDefinitions", [])
        image = cdefs[0].get("image", "") if cdefs else ""
        tag = image.rsplit(":", 1)[-1] if ":" in image else ""
        same, why = same_production_code(manifest["git_commit_under_test"], tag)
        check(f"running task definition image tag is a commit with the same {PRODUCTION_PATHS_TEXT} as git_commit_under_test",
              same, {"image_tag": tag, "detail": why, "paths_compared": list(PRODUCTION_PATHS)})
        ctx["deployed_image_tag"] = tag  # recorded in preflight.json: the run's record of the deployed image
        ctx["production_paths_compared"] = list(PRODUCTION_PATHS)
        check("terraform image_tag equals the running task definition's image tag", tag == (outs.get("image_tag") or ""),
              {"terraform": outs.get("image_tag"), "running": tag})
        ctx["task_definition_revision"] = td.get("taskDefinition", {}).get("revision")
        envs = {e["name"]: e["value"] for c in cdefs for e in c.get("environment", [])}
        ctx["dynamodb_tables"] = sorted(
            v for k, v in envs.items() if k.startswith("SCHOLARCHAIN_DYNAMODB_TABLE_") and v and v != "CHANGE_ME"
        )
        ctx["neptune_cluster_identifier"] = f"scholarchain-{env_name}-rt-neptune"

        sts = aws(
            region,
            "application-autoscaling",
            "describe-scalable-targets",
            "--service-namespace",
            "ecs",
            "--resource-ids",
            f"service/{cluster}/{service}",
        )
        targets = [
            {"min": t.get("MinCapacity"), "max": t.get("MaxCapacity")} for t in sts.get("ScalableTargets", [])
        ]
        pols = aws(
            region,
            "application-autoscaling",
            "describe-scaling-policies",
            "--service-namespace",
            "ecs",
            "--resource-id",
            f"service/{cluster}/{service}",
        )
        policies = [
            {
                "type": x.get("PolicyType"),
                "target": (x.get("TargetTrackingScalingPolicyConfiguration") or {}).get("TargetValue"),
                "metric": ((x.get("TargetTrackingScalingPolicyConfiguration") or {}).get("PredefinedMetricSpecification") or {}).get(
                    "PredefinedMetricType"
                ),
            }
            for x in pols.get("ScalingPolicies", [])
        ]
        ctx["ecs_autoscaling_deployed"] = {"scalable_targets": targets, "policies": policies}
        check("ECS autoscaling as deployed (recorded)", True, ctx["ecs_autoscaling_deployed"], required=False)
        exp = p.get("expect_autoscaling")
        if isinstance(exp, dict):
            want_max = exp.get("max_capacity")
            got_max = targets[0]["max"] if targets else None
            # No scalable target at all is the single-task model, equivalent to max 1.
            ok_max = (got_max == want_max) or (not targets and want_max == 1)
            check("deployed autoscaling max capacity equals expect_autoscaling.max_capacity", ok_max, {"want": want_max, "got": got_max})
            want_t = exp.get("cpu_target_percent")
            if want_t is not None:
                got_t = [x["target"] for x in policies if x.get("metric") == "ECSServiceAverageCPUUtilization"]
                check(
                    "deployed CPU target equals expect_autoscaling.cpu_target_percent",
                    bool(got_t) and all(float(t) == float(want_t) for t in got_t),
                    {"want": want_t, "got": got_t},
                )
            ctx["cpu_target_percent"] = want_t
        if p.get("require_single_task_at_start"):
            check(
                "service runs exactly one task at start (desired = running = 1)",
                s0.get("desiredCount") == 1 and s0.get("runningCount") == 1,
                {"desired": s0.get("desiredCount"), "running": s0.get("runningCount")},
            )

        api = Api(base, key, float(p.get("http_timeout_seconds", 35)))
        ctx["api"] = api
        ready = api.call("GET", "/readyz", auth=False)
        rj = ready.json() or {}
        check("GET /readyz is 200", ready.status == 200, {"status": ready.status, "state": rj.get("status")})

        node = p.get("precheck_node_id")
        if need_neptune:
            if node:
                g = api.call("GET", "/v1/graph/nodes/" + urllib.parse.quote(node, safe=":"))
                check(
                    "graph read of precheck_node_id is 200 (Neptune reachable and loaded)",
                    g.status == 200,
                    {"status": g.status, "code": error_code(g)},
                )
            else:
                check("precheck_node_id given", False, None)
    except PreconditionFailed as e:
        check("preflight step", False, str(e))
    except AwsError as e:
        check("read-only AWS call", False, str(e))

    failed = [c for c in checks if c["required"] and not c["ok"]]
    run.write_json(
        "preflight.json",
        {
            "at_utc": utc_now(),
            "checks": checks,
            "passed": not failed,
            "context": {k: v for k, v in ctx.items() if k not in ("api", "api_id")},
        },
    )
    if failed:
        raise PreconditionFailed("; ".join(c["check"] for c in failed))
    return ctx


# ---------------------------------------------------------------- ECS observer


class EcsPoller:
    """One read-only poll of the ECS service: desired, running, pending counts, the last service
    events (redacted), and with `with_tasks` per task (ID = last segment only) lastStatus,
    health, startedAt, stoppedAt and stoppedReason (redacted)."""

    def __init__(self, region: str, cluster: str, service: str, with_tasks: bool):
        self.region, self.cluster, self.service, self.with_tasks = region, cluster, service, with_tasks

    def poll_once(self) -> Dict[str, Any]:
        rec: Dict[str, Any] = {"t_utc": utc_now(), "t_mono": mono()}
        try:
            s = aws(self.region, "ecs", "describe-services", "--cluster", self.cluster, "--services", self.service)
            s0 = (s.get("services") or [{}])[0]
            rec.update(
                desired=s0.get("desiredCount"),
                running=s0.get("runningCount"),
                pending=s0.get("pendingCount"),
                deployments=len(s0.get("deployments") or []),
                events=[
                    {"at": str(e.get("createdAt")), "message": redact(e.get("message", ""))[:300]}
                    for e in (s0.get("events") or [])[:5]
                ],
            )
            if self.with_tasks:
                tasks: List[Dict[str, Any]] = []
                for status in ("RUNNING", "STOPPED"):
                    lt = aws(
                        self.region,
                        "ecs",
                        "list-tasks",
                        "--cluster",
                        self.cluster,
                        "--service-name",
                        self.service,
                        "--desired-status",
                        status,
                    )
                    arns = lt.get("taskArns") or []
                    if arns:
                        dt = aws(self.region, "ecs", "describe-tasks", "--cluster", self.cluster, "--tasks", *arns[:20])
                        for t in dt.get("tasks", []):
                            tasks.append(
                                {
                                    "task": last_segment(t.get("taskArn")),
                                    "desiredStatus": t.get("desiredStatus"),
                                    "lastStatus": t.get("lastStatus"),
                                    "health": t.get("healthStatus"),
                                    "createdAt": str(t.get("createdAt")) if t.get("createdAt") else None,
                                    "startedAt": str(t.get("startedAt")) if t.get("startedAt") else None,
                                    "stoppingAt": str(t.get("stoppingAt")) if t.get("stoppingAt") else None,
                                    "stoppedAt": str(t.get("stoppedAt")) if t.get("stoppedAt") else None,
                                    "stopCode": t.get("stopCode"),
                                    "stoppedReason": redact(t.get("stoppedReason") or "")[:200] or None,
                                }
                            )
                rec["tasks"] = tasks
        except AwsError as e:
            rec["error"] = str(e)
        return rec


def observe(run: RawRun, region: str, cluster: str, service: str, interval: float, with_tasks: bool):
    """Starts a background ECS poller writing ecs.jsonl; returns (thread, stop_event, snapshot)
    where snapshot() returns the newest poll (an empty dict before the first one)."""
    stop = threading.Event()
    holder: Dict[str, Dict[str, Any]] = {"rec": {}}
    poller = EcsPoller(region, cluster, service, with_tasks)

    def loop() -> None:
        while not stop.is_set():
            rec = poller.poll_once()
            holder["rec"] = rec  # one reference assignment: readers never see a partial poll
            run.append_jsonl("ecs.jsonl", rec)
            stop.wait(interval)

    def snapshot() -> Dict[str, Any]:
        return holder["rec"]

    th = threading.Thread(target=loop, daemon=True)
    th.start()
    return th, stop, snapshot


# ---------------------------------------------------------------- CloudWatch (read-only)


def metric_specs(ctx: Dict[str, Any]) -> List[Dict[str, Any]]:
    """The CloudWatch metrics the experiments collect. API Gateway dimensions use the API ID,
    which is not stored; the record names the metric by a fixed label instead."""
    specs: List[Dict[str, Any]] = []
    c, s = ctx["cluster"], ctx["service"]
    for m in ("CPUUtilization", "MemoryUtilization"):
        specs.append(
            {"label": f"ecs.{m}", "ns": "AWS/ECS", "metric": m, "dims": {"ClusterName": c, "ServiceName": s}, "stats": ["Average", "Maximum"]}
        )
    for t in ctx.get("dynamodb_tables", []):
        for m in ("ConsumedReadCapacityUnits", "ConsumedWriteCapacityUnits", "ReadThrottleEvents", "WriteThrottleEvents"):
            specs.append({"label": f"dynamodb.{t}.{m}", "ns": "AWS/DynamoDB", "metric": m, "dims": {"TableName": t}, "stats": ["Sum"]})
    if (ctx.get("cost_gates") or {}).get("neptune"):
        n = ctx["neptune_cluster_identifier"]
        for m, st in (
            ("CPUUtilization", ["Average", "Maximum"]),
            ("TotalRequestsPerSec", ["Average", "Maximum"]),
            ("MainRequestQueuePendingRequests", ["Maximum"]),
            ("TotalClientErrorsPerSec", ["Maximum"]),
            ("TotalServerErrorsPerSec", ["Maximum"]),
        ):
            specs.append({"label": f"neptune.{m}", "ns": "AWS/Neptune", "metric": m, "dims": {"DBClusterIdentifier": n}, "stats": st})
    if ctx.get("api_id"):
        for m, st in (("Count", ["Sum"]), ("4xx", ["Sum"]), ("5xx", ["Sum"]), ("Latency", ["Average", "Maximum"]), ("IntegrationLatency", ["Average", "Maximum"])):
            specs.append({"label": f"apigateway.{m}", "ns": "AWS/ApiGateway", "metric": m, "dims": {"ApiId": ctx["api_id"], "Stage": "$default"}, "stats": st})
    return specs


def collect_scaling_activities(run: RawRun, ctx: Dict[str, Any], name: str = "scaling-activities.json") -> None:
    """Application Auto Scaling activities for the ECS service (read-only), redacted."""
    rec: Dict[str, Any] = {"at_utc": utc_now()}
    try:
        r = aws(
            ctx["region"],
            "application-autoscaling",
            "describe-scaling-activities",
            "--service-namespace",
            "ecs",
            "--resource-id",
            f"service/{ctx['cluster']}/{ctx['service']}",
        )
        rec["activities"] = [
            {
                "start": str(a.get("StartTime")),
                "end": str(a.get("EndTime")) if a.get("EndTime") else None,
                "status": a.get("StatusCode"),
                "description": redact(a.get("Description") or "")[:300],
                "cause": redact(a.get("Cause") or "")[:500],
            }
            for a in r.get("ScalingActivities", [])
        ]
    except AwsError as e:
        rec["error"] = str(e)
    run.write_json(name, rec)


def api_id_from_base(base_url: str) -> str:
    host = base_url.split("://", 1)[-1].split("/", 1)[0]
    return host.split(".", 1)[0]


def collect_cloudwatch(run: RawRun, ctx: Dict[str, Any], start_utc: str, end_utc: str, period: int = 60) -> None:
    out: List[Dict[str, Any]] = []
    for spec in metric_specs(ctx):
        args = ["--namespace", spec["ns"], "--metric-name", spec["metric"], "--start-time", start_utc, "--end-time", end_utc, "--period", str(period), "--statistics", *spec["stats"], "--dimensions"]
        args += [f"Name={k},Value={v}" for k, v in spec["dims"].items()]
        rec: Dict[str, Any] = {"label": spec["label"], "namespace": spec["ns"], "metric": spec["metric"], "stats": spec["stats"], "period": period}
        try:
            r = aws(ctx["region"], "cloudwatch", "get-metric-statistics", *args)
            rec["datapoints"] = sorted(
                [{k: (str(v) if k == "Timestamp" else v) for k, v in d.items()} for d in r.get("Datapoints", [])],
                key=lambda d: d["Timestamp"],
            )
        except AwsError as e:
            rec["error"] = str(e)
        out.append(rec)
    run.write_json("cloudwatch.json", {"window": {"start_utc": start_utc, "end_utc": end_utc}, "metrics": out})
