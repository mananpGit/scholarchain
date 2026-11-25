"""Reviewed allowlist of hex values that may appear in a published raw run or derived folder.
Owner: experiment-engineer.

Human decisions (G1 rounds 2 and 3, Phase 15): publish_raw.py scans every published file for hex
strings (32 or more hex characters, either case, including the hmac-sha256: form), in file
contents and in file names, gzip decompressed. A hex string is allowed only when this module
allows it; anything else refuses the publish (exit 3) unless the human accepts that one value at
that one place in that one run (publish_raw.py --accept-hex; see there). This file is the ONE
reviewed place for the list; every entry is a row of the sweep table in the G1 report.

A hex string is allowed when one of these holds:
  1. GLOBAL_FORMS: it lies inside a token of a reviewed form anywhere in the text (our own HMAC
     forms; StableIds kinds whose inputs are dataset content only; random service IDs);
  2. KEY_FORMS: in a JSON document (a .json file, or one JSON line of any other file), the string
     value of a reviewed key matches that key's value pattern, the file is one of the files that
     produce that key (J3), and, where a value check exists, the value passes it (manifest_sha256
     equals the sha256 of the committed manifest the run names; questionSha256 equals the sha256
     of a question in the run's own parameters; a derived "sha256" equals the sha256 of a
     published raw or derived file);
  3. ROOT_LINE_FORMS: a line of SHA256SUMS, SHA256SUMS.late or PUBLISH-HEX-ACCEPTED.txt AT THE
     RUN ROOT (J4) has the hash (or the acceptance HMAC) in its own column; the rest of the line
     (the path, the position) is still checked like any other text;
  4. a 40-hex value is a commit object of this repository (`git cat-file --batch-check`,
     read-only): public source code identity;
  5. a 64-hex value (with or without "sha256:") is in public_values(): hashes already public in
     the committed experiment manifests (the Spark jar sha256, the Phase 6 Round 1 configHash) and
     in datasets/dataset-manifest.yaml (dataset file checksums), plus the sha256 of that file (the
     manifestChecksum Hadoop and Spark record).
Not covered (stated limitation): digests that are not hex (base64, base32) and hex runs shorter
than 32 characters are not scanned.

A Finding carries the raw value IN MEMORY only, so publish_raw.py can compute its HMAC under the
data-root key; nothing here prints or records a value.
"""

from __future__ import annotations

import gzip
import hashlib
import json
import re
import subprocess
from pathlib import Path
from typing import Any, Callable, Dict, Iterable, List, Optional, Set, Tuple

REPO = Path(__file__).resolve().parents[2]
HEX_RUN = re.compile(r"(?<![0-9A-Fa-f])[0-9A-Fa-f]{32,}(?![0-9A-Fa-f])")
H64 = r"[0-9a-f]{64}"
H32 = r"[0-9a-f]{32}"
SUMS_FILES = ("SHA256SUMS", "SHA256SUMS.late")
ACCEPT_FILE = "PUBLISH-HEX-ACCEPTED.txt"

# (name, pattern, reason). A hex run is allowed when it lies inside a match of one of these.
GLOBAL_FORMS: List[Tuple[str, "re.Pattern[str]", str]] = [
    ("hmac-sha256", re.compile(r"hmac-sha256:" + H64), "HMAC-SHA256 under the data-root key (our rewrite)"),
    ("hmac-id", re.compile(r"(?<![A-Za-z0-9_])(?:run|mdec)[:=]hmac-" + H32), "run or decision ID rewritten to a truncated HMAC (H1)"),
    ("hmac-chain-report", re.compile(r"_pipeline-run-hmac-" + H32), "Hadoop chain-report name rewritten to a truncated HMAC (J1)"),
    ("stable-id-dataset", re.compile(r"(?<![A-Za-z0-9_])(?:res|work|mnt|ven|inst|topic|edge|evd|bnd|chk|snap|clm|mcand|vec):" + H32 + r"(?![0-9a-f])"),
     "StableIds whose inputs are dataset content, normalised source keys, published question or claim text, or index names; never a run ID"),
    ("service-random-id", re.compile(r"(?<![A-Za-z0-9])(?:req|qry|job|trc)_" + H32 + r"(?![0-9a-f])"), "128 random bits from SecureRandom (services Ids.scala)"),
    ("ecs-task-in-message", re.compile(r"\(task " + H32 + r"\)"), "AWS-assigned random ECS task ID in a service event message"),
]


class Ctx:
    """What a value check may look at: the run (or derived folder) and the file being read."""

    def __init__(self, root: Path, rel: str, meta: Optional[Dict[str, Any]], public: Set[str], commits: Set[str],
                 byte_hashes: Set[str], repo: Path):
        self.root, self.rel, self.meta, self.public, self.commits, self.byte_hashes, self.repo = root, rel, meta, public, commits, byte_hashes, repo


def _name(rel: str) -> str:
    n = rel.rsplit("/", 1)[-1]
    return n[:-3] if n.endswith(".gz") else n


def _at_root(*names: str) -> Callable[[str], bool]:
    return lambda rel: rel in names


def _named(*names: str) -> Callable[[str], bool]:
    return lambda rel: _name(rel) in names


def _suffix(suf: str) -> Callable[[str], bool]:
    return lambda rel: _name(rel).endswith(suf)


def _any(*preds: Callable[[str], bool]) -> Callable[[str], bool]:
    return lambda rel: any(p(rel) for p in preds)


def _manifest_sha_ok(v: str, ctx: Ctx) -> bool:
    """manifest_sha256 must be the sha256 of the committed manifest file the run names."""
    m = (ctx.meta or {}).get("manifest")
    if not isinstance(m, str) or ".." in m or not m.startswith("experiments/manifests/"):
        return False
    p = ctx.repo / m
    return p.is_file() and hashlib.sha256(p.read_bytes()).hexdigest() == v.lower()


def _question_sha_ok(v: str, ctx: Ctx) -> bool:
    p = (ctx.meta or {}).get("parameters") or {}
    qs = [q for q in (p.get("questions") or []) if isinstance(q, str)] + ([p["question"]] if isinstance(p.get("question"), str) else [])
    want = v.lower().replace("sha256:", "")
    return any(hashlib.sha256(q.encode("utf-8")).hexdigest() == want for q in qs)


def _byte_hash_ok(v: str, ctx: Ctx) -> bool:
    return v.lower() in ctx.byte_hashes


_REDACTION_RECORDS = _any(_at_root("redaction-manifest.json"), _suffix(".redaction.json"))
_REREDACTION = _at_root("REREDACTION.json")
_TASK_FILES = _named("ecs.jsonl", "probes.jsonl", "steps.jsonl", "outcome.json")
_H64V = re.compile(r"^" + H64 + r"$")
_TASK = re.compile(r"^" + H32 + r"$")
_DEC = re.compile(r"^-?[0-9]+$")

# key -> (value pattern, files that produce it, optional value check, reason). The whole string
# value (or list item) must match, the file must be a producer, and the check must pass.
KEY_FORMS: Dict[str, Tuple["re.Pattern[str]", Callable[[str], bool], Optional[Callable[[str, Ctx], bool]], str]] = {
    "redacted_sha256": (_H64V, _REDACTION_RECORDS, None, "sha256 of the published (redacted) copy itself"),
    "hmac_sha256_original": (_H64V, _REDACTION_RECORDS, None, "HMAC of the original (G1)"),
    "hmac_sha256": (_H64V, _any(_REDACTION_RECORDS, _REREDACTION, _at_root("preflight.json")), None, "keyed rule HMAC (F2); preflight URL HMAC (G1)"),
    "literals_hmac_sha256": (_H64V, _any(_REDACTION_RECORDS, _REREDACTION), None, "literal HMACs (F2)"),
    "new_sha256": (_H64V, _REREDACTION, None, "sha256 of the published re-redacted copy itself"),
    "source_hmac_sha256": (_H64V, _REREDACTION, None, "HMAC of a re-redaction source file (G1)"),
    "source_sha256sums_hmac_sha256": (_H64V, _REREDACTION, None, "HMAC of the re-redaction source's SHA256SUMS (G1)"),
    "base_url_hmac_sha256": (_H64V, _at_root("preflight.json"), None, "HMAC of the service URL (G1)"),
    "body_hmac_sha256": (_H64V, _named("requests.jsonl"), None, "HMAC of the unredacted answer body (G1)"),
    "manifest_sha256": (_H64V, _at_root("run-meta.json"), _manifest_sha_ok, "sha256 of the committed experiment manifest, checked against it"),
    "task": (_TASK, _TASK_FILES, None, "AWS-assigned random ECS task ID"),
    "tasks": (_TASK, _TASK_FILES, None, "AWS-assigned random ECS task IDs"),
    "victim_task": (_TASK, _TASK_FILES, None, "AWS-assigned random ECS task ID"),
    "new_tasks": (_TASK, _TASK_FILES, None, "AWS-assigned random ECS task IDs"),
    "running_tasks": (_TASK, _TASK_FILES, None, "AWS-assigned random ECS task IDs"),
    "originalContentHash": (_DEC, _named("run-manifest.json"), None, "decimal sum of xxhash64 over table rows (dataset content only)"),
    "rerunContentHashOverOriginalColumns": (_DEC, _named("run-manifest.json"), None, "decimal sum of xxhash64 over table rows (dataset content only)"),
    "questionSha256": (re.compile(r"^(?:sha256:)?" + H64 + r"$"), _named("results.jsonl", "requests.jsonl"), _question_sha_ok,
                       "sha256 of a question in the run's own parameters (Audit.scala questionSha256)"),
}

# Derived folders: summary, provenance and reproduction files list the sha256 of published files.
DERIVED_KEY_FORMS: Dict[str, Tuple["re.Pattern[str]", Callable[[str], bool], Optional[Callable[[str, Ctx], bool]], str]] = {
    "sha256": (_H64V, _any(_named("summary.json", "provenance.json"), lambda rel: _name(rel).startswith("reproduction-") and rel.endswith(".json")),
               _byte_hash_ok, "sha256 of a published raw or derived file (checked against those files)"),
}

ROOT_SUMS_LINE = re.compile(r"^(" + H64 + r")  (\S.*)$")
ACCEPT_LINE = re.compile(r"^run=(\S+)\tpath=(\S+)\tpos=(\S+)\thmac=(" + H64 + r")\tcount=([0-9]+)$")


def _manifest_public(m: Dict[str, Any]) -> Set[str]:
    p = m.get("parameters") or {}
    out: Set[str] = set()
    jar = (p.get("spark_jar") or {}).get("sha256")
    if isinstance(jar, str):
        out.add(jar.lower())
    ref = (p.get("phase6_emr_reference") or {}).get("round1_config_hash")
    if isinstance(ref, str):
        out.add(ref.lower().replace("sha256:", ""))
    return out


def public_values_from_manifest(m: Dict[str, Any]) -> Set[str]:
    """Bare 64-hex values that the given committed manifest already publishes."""
    return _manifest_public(m)


def public_values(repo: Path = REPO) -> Set[str]:
    """Bare lowercase 64-hex values that are public: from every committed experiment manifest and
    from datasets/dataset-manifest.yaml (its sha256: values and the file's own sha256)."""
    out: Set[str] = set()
    for p in sorted((repo / "experiments" / "manifests").glob("*.json")):
        try:
            out |= _manifest_public(json.loads(p.read_text(encoding="utf-8")))
        except (OSError, ValueError):
            continue
    ds = repo / "datasets" / "dataset-manifest.yaml"
    if ds.is_file():
        data = ds.read_bytes()
        out.add(hashlib.sha256(data).hexdigest())
        out |= {h.lower() for h in re.findall(r"sha256:([0-9a-fA-F]{64})", data.decode("utf-8", "replace"))}
    return out


def known_commits(values: Iterable[str], repo: Path = REPO) -> Set[str]:
    """The 40-hex values that are commit objects of the repository (read-only git; on any git
    failure nothing is known, so nothing is allowed: fail closed)."""
    vals = sorted({v.lower() for v in values if len(v) == 40})
    if not vals:
        return set()
    try:
        p = subprocess.run(["git", "-C", str(repo), "cat-file", "--batch-check"], input="\n".join(vals) + "\n",
                           capture_output=True, text=True, timeout=60)
    except (OSError, subprocess.TimeoutExpired):
        return set()
    if p.returncode != 0:
        return set()
    out = set()
    for line in p.stdout.splitlines():
        parts = line.split()
        if len(parts) >= 2 and parts[1] == "commit":
            out.add(parts[0])
    return out


class Finding:
    """One hex string outside the allowlist: where it is (path relative to the root, position) and
    its value IN MEMORY only (for the HMAC). repr() never shows the value."""

    def __init__(self, rel: str, pos: str, value: str):
        self.rel, self.pos, self.value = rel, pos, value

    @property
    def length(self) -> int:
        return len(self.value)

    def __repr__(self) -> str:
        return f"<hex finding at {safe_text(self.rel)}:{safe_text(self.pos)} ({self.length} characters)>"


def safe_text(s: str) -> str:
    """s, with every 32+ hex run masked: for messages that must never show a value."""
    return HEX_RUN.sub(lambda m: f"<{len(m.group(0))} hex>", s)


def _jkey(k: str) -> str:
    return "." + k if re.fullmatch(r"[A-Za-z0-9_\-]+", k) else "[" + json.dumps(k) + "]"


def _covered(text: str, start: int, end: int) -> bool:
    for _, pat, _ in GLOBAL_FORMS:
        for m in pat.finditer(text):
            if m.start() <= start and end <= m.end():
                return True
    return False


def _value_ok(text: str, m: "re.Match[str]", ctx: Ctx) -> bool:
    h = m.group(0).lower()
    if _covered(text, m.start(), m.end()):
        return True
    if len(h) == 40 and h in ctx.commits:
        return True
    if len(h) == 64 and h in ctx.public:
        return True
    return False


def _check_string(s: str, key: Optional[str], pos: str, ctx: Ctx, forms: Dict[str, Any], out: List[Finding]) -> None:
    runs = list(HEX_RUN.finditer(s))
    if not runs:
        return
    if key is not None and key in forms:
        pat, produced_by, check, _ = forms[key]
        if pat.match(s) and produced_by(ctx.rel) and (check is None or check(s, ctx)):
            return
    for m in runs:
        if not _value_ok(s, m, ctx):
            out.append(Finding(ctx.rel, pos, m.group(0)))


def _walk(o: Any, key: Optional[str], path: str, prefix: str, ctx: Ctx, forms: Dict[str, Any], out: List[Finding]) -> None:
    if isinstance(o, str):
        _check_string(o, key, prefix + (path or "$"), ctx, forms, out)
    elif isinstance(o, list):
        for i, x in enumerate(o):
            _walk(x, key, f"{path or '$'}[{i}]", prefix, ctx, forms, out)
    elif isinstance(o, dict):
        for k, v in o.items():
            sk = str(k)
            child = (path or "$") + _jkey(sk)
            _check_string(sk, None, prefix + child + "{key}", ctx, forms, out)
            _walk(v, sk, child, prefix, ctx, forms, out)


def _read(p: Path) -> bytes:
    data = p.read_bytes()
    if data[:2] == b"\x1f\x8b":
        data = gzip.decompress(data)  # an unreadable gzip raises; the caller refuses
    return data


def collect_hex(root: Path) -> Set[str]:
    """Every 40-hex value under root (for one batched commit lookup)."""
    vals: Set[str] = set()
    for p in root.rglob("*"):
        if p.is_file():
            try:
                text = _read(p).decode("utf-8", "replace")
            except Exception:
                continue
            for src in (text, p.relative_to(root).as_posix()):
                vals |= {m.group(0).lower() for m in HEX_RUN.finditer(src) if len(m.group(0)) == 40}
    return vals


def file_hashes(*roots: Path) -> Set[str]:
    """sha256 of every file under the given roots (the published bytes a derived file may list)."""
    out: Set[str] = set()
    for r in roots:
        if r.is_dir():
            for p in r.rglob("*"):
                if p.is_file():
                    out.add(hashlib.sha256(p.read_bytes()).hexdigest())
    return out


def check_run(root: Path, public: Optional[Set[str]] = None, repo: Path = REPO, mode: str = "raw",
              byte_hashes: Optional[Set[str]] = None) -> List[Finding]:
    """Findings for every hex string in root's files and file names that the allowlist does not
    allow. mode "raw": a raw run (KEY_FORMS, root line forms); mode "derived": a derived folder
    (DERIVED_KEY_FORMS; no exemptions for checksum files). A file that cannot be read raises."""
    public = public_values(repo) if public is None else public
    commits = known_commits(collect_hex(root), repo)
    forms = KEY_FORMS if mode == "raw" else DERIVED_KEY_FORMS
    meta: Optional[Dict[str, Any]] = None
    if mode == "raw" and (root / "run-meta.json").is_file():
        try:
            meta = json.loads((root / "run-meta.json").read_text(encoding="utf-8"))
        except ValueError:
            meta = None
    out: List[Finding] = []
    for p in sorted(x for x in root.rglob("*") if x.is_file()):
        rel = p.relative_to(root).as_posix()
        ctx = Ctx(root, rel, meta, public, commits, byte_hashes or set(), repo)
        _check_string(rel, None, "name", ctx, forms, out)
        text = _read(p).decode("utf-8", "surrogateescape")
        if not HEX_RUN.search(text):
            continue
        if mode == "raw" and rel in SUMS_FILES:  # J4: only at the run root
            for n, line in enumerate(text.splitlines(), start=1):
                m = ROOT_SUMS_LINE.match(line)
                _check_string(m.group(2) if m else line, None, f"line:{n}", ctx, forms, out)
            continue
        if mode == "raw" and rel == ACCEPT_FILE:
            for n, line in enumerate(text.splitlines(), start=1):
                m = ACCEPT_LINE.match(line)
                if m:
                    for g in (1, 2, 3, 5):
                        _check_string(m.group(g), None, f"line:{n}", ctx, forms, out)
                else:
                    _check_string(line, None, f"line:{n}", ctx, forms, out)
            continue
        whole = None
        if rel.endswith((".json", ".json.gz")):
            try:
                whole = json.loads(text)
            except ValueError:
                whole = None
        if whole is not None:
            _walk(whole, None, "", "json:", ctx, forms, out)
            continue
        for n, line in enumerate(text.splitlines(), start=1):
            if not HEX_RUN.search(line):
                continue
            obj = None
            s = line.strip()
            if s.startswith(("{", "[")):
                try:
                    obj = json.loads(s)
                except ValueError:
                    obj = None
            if obj is not None:
                _walk(obj, None, "", f"line:{n}:", ctx, forms, out)
            else:
                _check_string(line, None, f"line:{n}", ctx, forms, out)
    return out
