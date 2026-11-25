"""Deterministic redaction of files copied into raw runs. Owner: experiment-engineer.

Policy (human decision BX1, option b): the ORIGINAL of every downloaded, copied or
collector-written file stays unchanged in the runner's data root, outside the repository (the
run's $SCHOLARCHAIN_EXPERIMENT_OUTPUT/originals/). Only a REDACTED copy is written into the raw
run, and redaction-manifest.json there records, per file, HMAC-SHA256 of the original's bytes
under the data-root key (hmac_sha256_original), the plain sha256 of the redacted copy
(redacted_sha256), and how many replacements each rule kind made.

No plain hash of an unredacted original is ever written into a raw run (human decision G1,
option a): a plain sha256 of the original next to its redacted copy is a brute-force oracle for
whatever was redacted (an account ID is 10^12 guesses, a private IP about 2^24). The same holds
for hashes that OTHER programs wrote about originals: the Phase 6 Spark manifests record the
sha256 of their upstream run-manifest.json (manifestSha256) and the rounds take it as
--*-manifest-sha256 arguments, so the original-hash-ref rule replaces those values with their
HMAC as well.

Keyed records (human decision F2): the low-entropy items that a plain sha256 would expose to a
brute-force search (the account ID, the user name, the repository path, every extra literal such
as the round-4 export bucket) are recorded ONLY as HMAC-SHA256(key, item). The key:
  - lives in the runner's data root: <data root>/.scholarchain-redaction.key, where <data root> is
    the parent of experiments/ in $SCHOLARCHAIN_EXPERIMENT_OUTPUT (override with
    $SCHOLARCHAIN_REDACTION_KEY_FILE); never inside the repository (refused);
  - is created once (32 random bytes, hex), with mode 600; a key file with looser permissions is
    refused; it is never published, committed, printed or written into any record;
  - is needed again at publish time (publish_raw.py recomputes the HMACs of the supplied literals);
  - LOSING IT makes the keyed records of every run made with it unverifiable: the HMACs can no
    longer be checked against a supplied literal, so publish_raw.py refuses those runs. No
    recovery is provided. Back the key up with the data root.
Plain sha256 values stay only for files that are published as they are (the redacted copies in
SHA256SUMS and redacted_sha256): they hash bytes anyone can already read.

Rules (RULES_VERSION; applied in this order, every replacement a fixed token, so the same input
always gives the same output):
  extra-literal     each literal supplied at run time with --redact-literal (repeatable) or
                    $SCHOLARCHAIN_REDACT_LITERALS (comma-separated), for example the round-4
                    --export-bucket value; at least 6 characters (shorter or empty refused)
                                                                       -> <literal-redacted>
  arn               arn:aws...:<...>                                   -> <arn-redacted>
  account-literal   the AWS account ID(s) the caller passes (whole token) -> <account-redacted>
  account-in-name   12 digits forming a name segment: after "<alnum>-", "<alnum>:" or "<alnum>_",
                    or after "<letter>." or "<letter>/", or before "-x", ":x", "/x", ".x", "_x"
                    (x a letter) when not after "." or "<digit>/". A float such as
                    0.123456789012, a DOI suffix such as 10.1234/123456789012 (also with a
                    path after it) and bare 12-digit counts stay intact; a bucket name such
                    as <project>-<env>-emr-<account> is still redacted.
                                                                       -> <account-redacted>
  aws-host          *.amazonaws.com, *.on.aws, *.aws.dev               -> <aws-host-redacted>
  private-host      ip-a-b-c-d[.<domain>], *.compute.internal, *.ec2.internal
                                                                       -> <private-host-redacted>
  ipv4              dotted quads with octets 0-255, not part of a longer dotted number
                                                                       -> <ip-redacted>
  repo-path         the absolute repository path (resolved and as given) -> <repo>
  home-path         /Users/<name> and /home/<name> (any user)          -> /Users/<user>, /home/<user>
  user-literal      the local OS user name (exact word, 3+ characters) -> <user>
  original-hash-ref the 64-hex value after "manifestSha256" (any case of the first letter, JSON
                    or key=value) or after a "--...-manifest-sha256" argument: a sha256 of an
                    unredacted original              -> hmac-sha256:<HMAC(key, value)> (with no
                    key: <original-hash-redacted>)
Not covered (stated as a limitation): IPv6 addresses, a bare ".internal" suffix, and names that
are not one of the above unless supplied as extra literals.

Gzip files are decompressed, redacted and re-compressed with mtime 0 (deterministic bytes).
Text is processed line by line with surrogateescape, so non-UTF-8 bytes pass through unchanged.
"""

from __future__ import annotations

import getpass
import gzip
import hashlib
import hmac
import io
import os
import re
import secrets
import stat
from pathlib import Path
from typing import Any, Dict, Iterable, List, Optional, Tuple

RULES_VERSION = "scholarchain-redaction.v3"
# Record fields that would carry a plain hash of an unredacted original. publish_raw.py refuses a
# run whose redaction records still hold any of them (G1).
FORBIDDEN_PLAIN_FIELDS = ("original_sha256", "source_sha256", "source_sha256sums_sha256")
REPO = Path(__file__).resolve().parents[2]

Rule = Tuple[str, "re.Pattern[str]", str]

LITERALS_ENV = "SCHOLARCHAIN_REDACT_LITERALS"  # comma-separated extra literals, supplied at run time
KEY_ENV = "SCHOLARCHAIN_REDACTION_KEY_FILE"
KEY_NAME = ".scholarchain-redaction.key"
MIN_LITERAL_LEN = 6
LITERAL_TOKEN = "<literal-redacted>"
KEYED_KINDS = ("extra-literal", "account-literal", "repo-path", "user-literal")


class LiteralError(ValueError):
    pass


class KeyProblem(Exception):
    pass


# ---------------------------------------------------------------- key


def key_path_for(output_dir: Optional[str] = None) -> Path:
    """$SCHOLARCHAIN_REDACTION_KEY_FILE, else <data root>/.scholarchain-redaction.key where the
    output dir is <data root>/experiments/<id>/<stamp>/output ($SCHOLARCHAIN_EXPERIMENT_OUTPUT)."""
    if os.environ.get(KEY_ENV):
        return Path(os.environ[KEY_ENV])
    out = output_dir or os.environ.get("SCHOLARCHAIN_EXPERIMENT_OUTPUT")
    if not out:
        raise KeyProblem(f"no redaction key location: set {KEY_ENV} or run through scripts/run-experiment.sh")
    o = Path(out).resolve()
    if o.name != "output" or len(o.parents) < 5 or o.parents[2].name != "experiments":
        raise KeyProblem(f"the output directory does not have the runner's shape <data root>/experiments/<id>/<stamp>/output; set {KEY_ENV}")
    return o.parents[3] / KEY_NAME


def load_key(path: Path, create: bool = False) -> bytes:
    """The data-root HMAC key. Created once (create=True) with mode 600; refused when missing
    (create=False), inside the repository, or readable or writable by group or others."""
    p = Path(path)
    r = REPO.resolve()
    rp = p.resolve()
    if rp == r or r in rp.parents:
        raise KeyProblem("the redaction key must not be inside the repository")
    if not p.exists():
        if not create:
            raise KeyProblem("redaction key missing (it lives in the runner's data root; without it keyed records cannot be verified)")
        p.parent.mkdir(parents=True, exist_ok=True)
        fd = os.open(str(p), os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
        with os.fdopen(fd, "w") as f:
            f.write(secrets.token_hex(32))
    mode = stat.S_IMODE(os.stat(p).st_mode)
    if mode & 0o077:
        raise KeyProblem(f"redaction key permissions are {oct(mode)}; they must be 0o600 (chmod 600 it)")
    data = p.read_bytes().strip()
    if len(data) < 32:
        raise KeyProblem("redaction key is empty or too short")
    return data


def hmac_hex(key: bytes, item: str) -> str:
    return hmac.new(key, item.encode("utf-8"), hashlib.sha256).hexdigest()


# ---------------------------------------------------------------- literals


def check_literals(values: Iterable[str]) -> List[str]:
    """Extra literals to redact (for example the round-4 --export-bucket value). Each is stripped;
    an empty value or one shorter than MIN_LITERAL_LEN characters is refused (over-redaction)."""
    out = []
    for v in values:
        s = (v or "").strip()
        if len(s) < MIN_LITERAL_LEN:
            raise LiteralError(f"a redact literal must be at least {MIN_LITERAL_LEN} characters (got {len(s)})")
        out.append(s)
    return sorted(set(out), key=lambda s: (-len(s), s))


def env_literals() -> List[str]:
    raw = os.environ.get(LITERALS_ENV, "")
    return [x for x in raw.split(",") if x.strip()] if raw.strip() else []


# ---------------------------------------------------------------- rules


def _keyed(kind: str, item: str, key: Optional[bytes]) -> str:
    """Rule name for a keyed kind: '<kind>:<HMAC>' (or '<kind>:-' without a key: nothing recorded)."""
    return f"{kind}:{hmac_hex(key, item) if key else '-'}"


ACCOUNT_IN_NAME = re.compile(
    r"(?<=[A-Za-z0-9][-:_])\d{12}(?![0-9A-Za-z])"     # bucket-123456789012, x:123456789012, x_123456789012
    r"|(?<=[A-Za-z][./])\d{12}(?![0-9A-Za-z])"         # name.123456789012, s3/123456789012 (a letter before . or /)
    r"|(?<![0-9A-Za-z.])(?<![0-9]/)\d{12}(?=[-:/._][A-Za-z])"  # 123456789012-name, ::123456789012:role, s3://123456789012-x
)
# Kept on purpose: 0.123456789012 (a float), 10.1234/123456789012 and 10.1234/123456789012/x (a
# DOI-like number after a digit and a slash), and every bare 12-digit count.


def build_rules(account_ids: Iterable[str] = (), repo: Optional[Path] = None, user: Optional[str] = None,
                literals: Iterable[str] = (), key: Optional[bytes] = None, public_hex: Iterable[str] = ()) -> List[Rule]:
    rules: List[Rule] = []
    # Extra literals first (longest first), so a bucket name inside a URI or an ARN is caught whole.
    for lit in check_literals(literals):
        rules.append((_keyed("extra-literal", lit, key), re.compile(re.escape(lit)), LITERAL_TOKEN))
    rules.append(("arn", re.compile(r"arn:aws[a-zA-Z-]*:[^\s\"',)<>]+"), "<arn-redacted>"))
    for acct in sorted({a for a in account_ids if a and re.fullmatch(r"\d{12}", a)}):
        # Whole-token only, so the same digits inside a hex run ID or a longer number stay intact.
        rules.append((_keyed("account-literal", acct, key), re.compile(r"(?<![0-9A-Za-z])" + re.escape(acct) + r"(?![0-9A-Za-z])"), "<account-redacted>"))
    rules += [
        ("account-in-name", ACCOUNT_IN_NAME, "<account-redacted>"),
        ("aws-host", re.compile(r"\b[A-Za-z0-9.-]+\.(?:amazonaws\.com|on\.aws|aws\.dev)\b"), "<aws-host-redacted>"),
        # EC2 private DNS forms only; a bare ".internal" is not matched, so Java package names such
        # as org.apache.spark.internal.Logging stay intact.
        ("private-host", re.compile(r"\bip-\d{1,3}-\d{1,3}-\d{1,3}-\d{1,3}(?:\.[A-Za-z0-9-]+)*\b|\b[A-Za-z0-9-]+(?:\.[A-Za-z0-9-]+)*\.(?:compute|ec2)\.internal\b"),
         "<private-host-redacted>"),
        ("ipv4", re.compile(r"(?<![\d.])(?:(?:25[0-5]|2[0-4]\d|1?\d?\d)\.){3}(?:25[0-5]|2[0-4]\d|1?\d?\d)(?![\d.])"), "<ip-redacted>"),
    ]
    if repo is not None:
        # Both spellings: the resolved path and the path as given (they differ under a symlink,
        # for example /var -> /private/var on macOS). Longest first.
        forms = sorted({str(Path(repo).resolve()), str(Path(repo).absolute())}, key=len, reverse=True)
        rules.append((_keyed("repo-path", forms[0], key), re.compile("|".join(re.escape(f) for f in forms)), "<repo>"))
    # A user name starts with a letter, digit, "_" or "."; so the token <user> and this rule's own
    # pattern text (recorded in redaction-manifest.json) are not matched.
    rules.append(("home-path", re.compile(r"(?<=/Users/)[A-Za-z0-9_.][^/\s\"'<>]*|(?<=/home/)[A-Za-z0-9_.][^/\s\"'<>]*"), "<user>"))
    if user and len(user) >= 3:
        rules.append((_keyed("user-literal", user, key), re.compile(r"(?<![A-Za-z0-9_])" + re.escape(user) + r"(?![A-Za-z0-9_])"), "<user>"))
    # Hash rules run FIRST, on the untouched text, so no other rule can change a digest before it
    # is rewritten; their output (hmac-sha256:..., run:hmac-...) is not matched by any later rule.
    return hash_rules(key, public_hex) + rules


ORIGINAL_HASH_TOKEN = "<original-hash-redacted>"
ID_HASH_TOKEN = "redacted"
_HX = r"[0-9A-Fa-f]"


def _not_public(public: Iterable[str]) -> str:
    """A negative lookahead that skips the public 64-hex values (with or without sha256:)."""
    vals = sorted({p.lower() for p in public if re.fullmatch(r"[0-9a-fA-F]{64}", p or "")})
    if not vals:
        return ""
    alts = "|".join(v + "|" + v.upper() for v in vals)
    return r"(?!(?:sha256:)?(?:" + alts + r")(?![0-9A-Fa-f]))"


def hash_rules(key: Optional[bytes], public_hex: Iterable[str] = ()) -> List[Rule]:
    """G1 (rounds 1 and 2): digests that another program computed over inputs that may hold a
    redacted value (account ID or bucket, export literal, home path). Each value is replaced by a
    keyed, deterministic form, so equal inputs stay equal (joins and run1-versus-run2 checks
    still match), and a value in public_hex (already published in a committed manifest) is kept.
      original-hash-ref   manifestSha256 / --*-manifest-sha256 / *.manifest-sha256 values
                          -> <prefix>hmac-sha256:<HMAC(key, lowercase hex)>
      run-id-ref          run:<32 hex> and run=<32 hex> (runId, inputRunId, --roundN-run-id,
                          s3 and sidecar paths)   -> run:hmac-<first 32 hex of HMAC(key, "run:"+hex)>
                          and run=hmac-<same 32 hex>: a fixed 32-hex body, safe in file names
      decision-id-ref     mdec:<32 hex> (its inputs include a run ID) -> mdec:hmac-<32 hex>
      chain-report        _pipeline-run-<64 hex> (Hadoop chain report name, sha256 of the run IDs;
                          in checksum listings, logs and file names) -> _pipeline-run-hmac-<32 hex>
      config-hash         configHash / config-hash / config_hash values (sha256:<64 hex>)
                          -> <prefix>hmac-sha256:<HMAC(key, "sha256:"+hex)>
      checksum-listing    a line starting "<64 hex>  " (sha256sum format: H's
                          checksums-run*.txt, check-jar output) -> hmac-sha256:<HMAC(key, hex)>
      answer-hash         answerSha256 values (hash of the unredacted answer text)
    Without a key (scanning only) every value becomes a fixed token instead."""
    np = _not_public(public_hex)
    k = key

    def h64(prefix: str, value: str) -> str:
        return prefix + ("hmac-sha256:" + hmac_hex(k, value) if k else ORIGINAL_HASH_TOKEN)

    def id32(kind_: str, sep: str, hexv: str) -> str:
        return f"{kind_}{sep}hmac-" + (hmac_hex(k, f"{kind_}:{hexv.lower()}")[:32] if k else ID_HASH_TOKEN)

    return [
        ("original-hash-ref",
         re.compile(r"((?:[Mm]anifestSha256|[-.]manifest-sha256)[\"']?\s*[:=,]?\s*[\"']?\s*(?:sha256:)?)" + np + r"(" + _HX + r"{64})(?!" + _HX + ")"),
         lambda m: h64(m.group(1), m.group(2).lower())),
        ("run-id-ref", re.compile(r"(?<![A-Za-z0-9_])(run)([:=])(" + _HX + r"{32})(?!" + _HX + ")"),
         lambda m: id32("run", m.group(2), m.group(3))),
        ("decision-id-ref", re.compile(r"(?<![A-Za-z0-9_])(mdec)(:)(" + _HX + r"{32})(?!" + _HX + ")"),
         lambda m: id32("mdec", m.group(2), m.group(3))),
        # J1: PipelineDriver.scala:325 names its chain report _pipeline-run-<sha256 of the run IDs>
        # (:376); the run IDs hash input URIs with the home path, so the name is an oracle too.
        ("chain-report", re.compile(r"(_pipeline-run-)(" + _HX + r"{64})(?!" + _HX + ")"),
         lambda m: m.group(1) + "hmac-" + (hmac_hex(k, "pipeline-run:" + m.group(2).lower())[:32] if k else ID_HASH_TOKEN)),
        ("config-hash",
         re.compile(r"([Cc]onfig[-_]?[Hh]ash[\"']?\s*[:=,]?\s*[\"']?\s*)" + np + r"(?:sha256:)?(" + _HX + r"{64})(?!" + _HX + ")"),
         lambda m: h64(m.group(1), "sha256:" + m.group(2).lower())),
        ("checksum-listing", re.compile(r"(?m)^" + np + r"(" + _HX + r"{64})(?=  | \*|\t)"),
         lambda m: h64("", m.group(1).lower())),
        ("answer-hash",
         re.compile(r"(answerSha256[\"']?\s*[:=,]?\s*[\"']?\s*)(?:sha256:)?(" + _HX + r"{64})(?!" + _HX + ")"),
         lambda m: h64(m.group(1), m.group(2).lower())),
    ]


def default_rules(account_ids: Iterable[str] = (), repo: Optional[Path] = None, literals: Iterable[str] = (),
                  key: Optional[bytes] = None, public_hex: Optional[Iterable[str]] = None) -> List[Rule]:
    """Generic rules + the local user name + explicit literals + $SCHOLARCHAIN_REDACT_LITERALS.
    public_hex defaults to hex_allowlist.public_values() (committed manifests and the dataset
    manifest), so the hash rules keep values that are already public."""
    try:
        user = getpass.getuser()
    except Exception:
        user = os.environ.get("USER") or None
    if public_hex is None:
        import sys as _sys

        here = str(Path(__file__).resolve().parent)
        if here not in _sys.path:
            _sys.path.insert(0, here)
        import hex_allowlist  # experiments/collectors/hex_allowlist.py

        public_hex = hex_allowlist.public_values()
    return build_rules(account_ids, repo, user, list(literals) + env_literals(), key, public_hex)


def kind(rule_name: str) -> str:
    return rule_name.split(":", 1)[0]


def literal_hashes(rules: List[Rule]) -> List[str]:
    """HMACs of the extra literals (empty when built without a key)."""
    return sorted(n.split(":", 1)[1] for n, _, _ in rules if kind(n) == "extra-literal" and not n.endswith(":-"))


def describe_rules(rules: List[Rule]) -> List[Dict[str, Any]]:
    """The rules as recorded: generic patterns in full; keyed kinds only as HMAC-SHA256 under the
    data-root key (never the value, never a plain sha256 of it, never the pattern that embeds it)."""
    out: List[Dict[str, Any]] = []
    for name, pat, repl in rules:
        k = kind(name)
        shown = repl if isinstance(repl, str) else "<prefix kept>hmac-sha256:<HMAC(key, value)>"
        if k in KEYED_KINDS:
            h = name.split(":", 1)[1]
            out.append({"rule": k, "replacement": shown, "hmac_sha256": None if h == "-" else h})
        else:
            out.append({"rule": k, "replacement": shown, "pattern": pat.pattern})
    return out


def redact_text(text: str, rules: List[Rule], counts: Optional[Dict[str, int]] = None) -> str:
    for name, pat, repl in rules:
        text, n = pat.subn(repl, text)
        if counts is not None and n:
            k = kind(name)
            counts[k] = counts.get(k, 0) + n
    return text


def scrub_obj(obj: Any, rules: List[Rule], counts: Optional[Dict[str, int]] = None) -> Any:
    """Every string of a JSON-like object, redacted: values AND dict keys (G5; a key can be a host
    name or a bucket name). Two keys that redact to the same text are kept apart with a suffix
    "#2", "#3", ... so no value is lost."""
    if isinstance(obj, str):
        return redact_text(obj, rules, counts)
    if isinstance(obj, list):
        return [scrub_obj(x, rules, counts) for x in obj]
    if isinstance(obj, dict):
        out: Dict[Any, Any] = {}
        for k, v in obj.items():
            nk = redact_text(k, rules, counts) if isinstance(k, str) else k
            base, n = nk, 1
            while nk in out:
                n += 1
                nk = f"{base}#{n}"
            out[nk] = scrub_obj(v, rules, counts)
        return out
    return obj


def _lines(raw: io.BufferedIOBase) -> Iterable[str]:
    for b in raw:
        yield b.decode("utf-8", "surrogateescape")


def hmac_file(key: bytes, p: Path) -> str:
    """HMAC-SHA256 of a file's bytes under the data-root key (never a plain hash of an original)."""
    h = hmac.new(key, digestmod=hashlib.sha256)
    with open(p, "rb") as f:
        for chunk in iter(lambda: f.read(1 << 20), b""):
            h.update(chunk)
    return h.hexdigest()


def redact_file(src: Path, dst: Path, rules: List[Rule], key: Optional[bytes]) -> Dict[str, object]:
    """Writes the redacted copy of src to dst (create-only). Returns the manifest entry: the HMAC
    of the original under the data-root key and the plain sha256 of the redacted copy (G1). A
    missing key is refused before anything is written."""
    if not key:
        raise KeyProblem("redaction key missing: the original's record needs the data-root HMAC key")
    dst.parent.mkdir(parents=True, exist_ok=True)
    counts: Dict[str, int] = {}
    gz = src.suffix == ".gz"
    with open(src, "rb") as f:
        magic = f.read(2)
    is_gzip = gz and magic == b"\x1f\x8b"
    if is_gzip:
        with gzip.open(src, "rb") as fin, open(dst, "xb") as fraw:
            with gzip.GzipFile(filename="", mode="wb", fileobj=fraw, mtime=0) as fout:
                for line in _lines(fin):
                    fout.write(redact_text(line, rules, counts).encode("utf-8", "surrogateescape"))
    else:
        with open(src, "rb") as fin, open(dst, "xb") as fout:
            for line in _lines(fin):
                fout.write(redact_text(line, rules, counts).encode("utf-8", "surrogateescape"))
    return {"hmac_sha256_original": hmac_file(key, src), "redacted_sha256": sha256_file(dst), "replacements": counts,
            "gzip": is_gzip, "note": None if (is_gzip or not gz) else "named .gz but not gzip data: redacted as text"}


def sha256_file(p: Path) -> str:
    h = hashlib.sha256()
    with open(p, "rb") as f:
        for chunk in iter(lambda: f.read(1 << 20), b""):
            h.update(chunk)
    return h.hexdigest()


def originals_root(explicit: Optional[str], repo: Path) -> Path:
    """Where originals go: --originals-dir, else $SCHOLARCHAIN_EXPERIMENT_OUTPUT/originals (set by
    scripts/run-experiment.sh to <data root>/experiments/<id>/<stamp>/output). Refuses a place
    inside the repository, so an original can never be committed by accident."""
    base = explicit or (os.path.join(os.environ["SCHOLARCHAIN_EXPERIMENT_OUTPUT"], "originals") if os.environ.get("SCHOLARCHAIN_EXPERIMENT_OUTPUT") else None)
    if not base:
        raise SystemExit("originals need a place outside the repository: run through scripts/run-experiment.sh "
                         "(SCHOLARCHAIN_EXPERIMENT_OUTPUT) or pass --originals-dir")
    p = Path(base).resolve()
    r = Path(repo).resolve()
    if p == r or r in p.parents:
        raise SystemExit("the originals directory is inside the repository; refusing")
    p.mkdir(parents=True, exist_ok=True)
    return p


class Redactor:
    """Keeps originals outside the repository and writes redacted copies into a raw run."""

    def __init__(self, raw_dir: Path, originals: Path, rules: List[Rule], key: bytes):
        if not key:
            raise KeyProblem("redaction key missing")
        self.raw_dir, self.originals, self.rules, self.key = raw_dir, originals, rules, key
        self.entries: List[Dict[str, object]] = []

    def safe_dest(self, base: Path, rel: str) -> Path:
        """base / rel, resolved; refuses anything that would leave base (`..`, absolute keys)."""
        b = base.resolve()
        d = (b / rel).resolve()
        if d == b or b not in d.parents:
            # The message names only the relative key, never the absolute base (it holds the home path).
            raise ValueError(f"unsafe destination {rel!r}: it would leave the run directory")
        return d

    def original_path(self, rel: str) -> Path:
        return self.safe_dest(self.originals, rel)

    def dest_rel(self, rel: str) -> str:
        """The published relative path: rel with the run's rules applied, so a run ID in a path
        segment (run=<hex>) or any other redacted item never appears in a published file name."""
        return redact_text(rel, self.rules)

    def publish(self, rel: str) -> Path:
        """Redacts originals/<rel> into raw/<dest_rel(rel)> and records the entry (under the
        published path only)."""
        src = self.original_path(rel)
        drel = self.dest_rel(rel)
        dst = self.safe_dest(self.raw_dir, drel)
        entry = redact_file(src, dst, self.rules, self.key)
        entry["path"] = drel
        self.entries.append(entry)
        return dst

    def record_written(self, rel: str, counts: Dict[str, int]) -> None:
        """For files the collector wrote itself (original and redacted copy written side by side)."""
        self.entries.append({"path": rel, "hmac_sha256_original": hmac_file(self.key, self.original_path(rel)),
                             "redacted_sha256": sha256_file(self.safe_dest(self.raw_dir, rel)), "replacements": dict(counts),
                             "kind": "collector-written"})

    def manifest(self) -> Dict[str, object]:
        return {"rules_version": RULES_VERSION, "rules": describe_rules(self.rules),
                "literals_hmac_sha256": literal_hashes(self.rules),
                "keyed_records": "HMAC-SHA256 under the data-root key (.scholarchain-redaction.key); the key is never published",
                "original_hashes": "originals are recorded only as hmac_sha256_original (G1); no plain hash of an unredacted original is written",
                "originals_location": "runner data root (outside the repository); not committed",
                "files": sorted(self.entries, key=lambda e: str(e["path"]))}


def main(argv: Optional[List[str]] = None) -> int:
    """For files the HUMAN saves (for example a failed apply's output): keep the original outside
    the repository and write only a redacted copy into the raw run (in the runner's data root
    during the window), plus <out>.redaction.json.

      python3 experiments/collectors/redact.py --in "$TMPDIR/apply-error.txt" \\
          --out <raw run dir printed by the collector>/apply-error.txt [--account-id <12 digits>] [--redact-literal <value>]

    The raw run dir is <output>/raw/<id>/<run>; the key is found from that output dir (or
    $SCHOLARCHAIN_REDACTION_KEY_FILE) and must already exist. Refuses an --in or an --out inside
    the repository. Never put host names, IP addresses, account IDs or other identifiers in notes
    written during a run."""
    import argparse
    import json
    import sys

    ap = argparse.ArgumentParser()
    ap.add_argument("--in", dest="src", required=True)
    ap.add_argument("--out", dest="dst", required=True)
    ap.add_argument("--account-id", action="append", default=[], help="literal account ID to redact (recorded only as an HMAC)")
    ap.add_argument("--redact-literal", action="append", default=[],
                    help=f"extra literal to redact (repeatable; at least {MIN_LITERAL_LEN} characters; recorded only as an HMAC). "
                         f"${LITERALS_ENV} (comma-separated) is added too")
    a = ap.parse_args(argv)
    src = Path(a.src).resolve()
    dst = Path(a.dst).resolve()
    repo = REPO.resolve()
    if src == repo or repo in src.parents:
        print("redact: REFUSED: --in must be outside the repository (the original is never committed)", file=sys.stderr)
        return 3
    if dst == repo or repo in dst.parents:
        print("redact: REFUSED: --out must be in the raw run in the data root, outside the repository "
              "(publish_raw.py copies it into experiments/results/raw/ after the window)", file=sys.stderr)
        return 3
    if not dst.parent.is_dir():
        print("redact: REFUSED: --out's directory does not exist (use the raw run directory the collector printed)", file=sys.stderr)
        return 3
    try:
        # --out is <output>/raw/<id>/<run>/<file>: parents[3] is the runner's output directory.
        key = load_key(key_path_for(str(dst.parents[3]) if len(dst.parents) > 3 else None), create=False)
        rules = default_rules(a.account_id, repo, a.redact_literal, key)
    except (LiteralError, KeyProblem) as e:
        print(f"redact: REFUSED: {e}", file=sys.stderr)
        return 3
    entry = redact_file(src, dst, rules, key)  # create-only; the original only as an HMAC
    entry["path"] = dst.name
    side = dst.with_name(dst.name + ".redaction.json")
    with open(side, "x", encoding="utf-8") as f:
        json.dump({"rules_version": RULES_VERSION, "rules": describe_rules(rules), "literals_hmac_sha256": literal_hashes(rules), "file": entry},
                  f, indent=2, sort_keys=True)
        f.write("\n")
    print(f"redact: wrote {entry['path']} ({sum(entry['replacements'].values())} replacements)")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
