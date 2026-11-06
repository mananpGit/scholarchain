"""Shared helpers for ScholarChain dataset acquisition and sampling scripts.

Owner: dataset-engineer. Standard library only (no third-party packages), so the
scripts run under ``python3 -I`` on a clean machine.

Invariants enforced here:

* Every write resolves inside ``datasets/``. Anything else raises.
* Raw downloads are write-once. If a raw file already exists and its provenance
  sidecar records the same SHA-256, the fetch is skipped without network
  access. If a different payload would be written to an existing raw path,
  ``RawImmutableError`` is raised; use a new snapshot label instead.
* Derived samples are rewritten only when their bytes change, so re-running a
  build leaves identical outputs (and their mtimes) untouched.
* No credentials are read from files. Optional contact or key values come only
  from the environment variables documented in ``OPTIONAL_ENV`` and are
  redacted from every recorded URL.
"""

from __future__ import annotations

import datetime as _dt
import hashlib
import json
import os
import re
import subprocess
import sys
import time
import urllib.error
import urllib.parse
import urllib.request
from pathlib import Path
from typing import Any

DATASETS_DIR = Path(__file__).resolve().parents[1]
RAW_DIR = DATASETS_DIR / "raw"
SAMPLES_DIR = DATASETS_DIR / "samples"

USER_AGENT = "ScholarChain-dataset-sampler/0.1 (CS441 course project)"

# Optional environment variables. None is required. None is ever written to disk.
OPTIONAL_ENV = {
    "SCHOLARCHAIN_CONTACT_EMAIL": "Optional contact address sent as the `mailto` "
    "parameter to Crossref and OpenAlex (polite-pool etiquette). Redacted from provenance.",
    "SCHOLARCHAIN_OPENALEX_API_KEY": "Optional free OpenAlex API key (raises the daily budget). "
    "Sent as `api_key`; redacted from provenance.",
}

_REDACT_PARAMS = {"mailto", "api_key", "email", "key", "token"}

SIZE_UNITS = {"": 1, "B": 1, "KB": 10**3, "MB": 10**6, "GB": 10**9,
              "KIB": 2**10, "MIB": 2**20, "GIB": 2**30}


class RawImmutableError(RuntimeError):
    """Raised when a write would change an existing raw download."""


class FetchError(RuntimeError):
    """Raised when an upstream response is unusable (status, bot wall, size)."""


def parse_size(text: str) -> int:
    m = re.fullmatch(r"\s*(\d+)\s*([A-Za-z]*)\s*", text)
    if not m or m.group(2).upper() not in SIZE_UNITS:
        raise ValueError(f"unparseable size: {text!r} (use e.g. 4MiB, 500KB, 1048576)")
    return int(m.group(1)) * SIZE_UNITS[m.group(2).upper()]


def utc_now_iso() -> str:
    return _dt.datetime.now(_dt.timezone.utc).replace(microsecond=0).isoformat().replace("+00:00", "Z")


def ensure_inside_datasets(path: Path) -> Path:
    resolved = path.resolve()
    if resolved != DATASETS_DIR and DATASETS_DIR not in resolved.parents:
        raise PermissionError(f"refusing to write outside {DATASETS_DIR}: {resolved}")
    return resolved


def sha256_bytes(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


def file_digest(path: Path, algorithm: str = "sha256") -> str:
    h = hashlib.new(algorithm)
    with open(path, "rb") as fh:
        for chunk in iter(lambda: fh.read(1 << 20), b""):
            h.update(chunk)
    return h.hexdigest()


def redact_url(url: str) -> str:
    parts = urllib.parse.urlsplit(url)
    q = [(k, "REDACTED" if k.lower() in _REDACT_PARAMS else v)
         for k, v in urllib.parse.parse_qsl(parts.query, keep_blank_values=True)]
    return urllib.parse.urlunsplit(parts._replace(query=urllib.parse.urlencode(q, safe=":|,/")))


def optional_params(service: str) -> dict[str, str]:
    """Optional polite-pool or key parameters taken only from the environment."""
    params: dict[str, str] = {}
    email = os.environ.get("SCHOLARCHAIN_CONTACT_EMAIL", "").strip()
    if email and service in {"crossref", "openalex"}:
        params["mailto"] = email
    key = os.environ.get("SCHOLARCHAIN_OPENALEX_API_KEY", "").strip()
    if key and service == "openalex":
        params["api_key"] = key
    return params


def http_get(url: str, *, max_bytes: int, byte_range: tuple[int, int] | None = None,
             expect: str = "any", timeout: int = 60, retries: int = 3) -> tuple[int, dict[str, str], bytes]:
    """GET ``url`` reading at most ``max_bytes`` bytes. Returns (status, headers, body).

    ``expect`` is "json", "xml", "gzip", "text" or "any". An HTML body when JSON,
    XML, or gzip was expected is treated as a bot wall or error page and raises.
    """
    headers = {"User-Agent": USER_AGENT, "Accept-Encoding": "identity"}
    if byte_range is not None:
        headers["Range"] = f"bytes={byte_range[0]}-{byte_range[1]}"
    last_err: Exception | None = None
    for attempt in range(retries):
        req = urllib.request.Request(url, headers=headers)
        try:
            with urllib.request.urlopen(req, timeout=timeout) as resp:
                status = resp.status
                hdrs = {k.lower(): v for k, v in resp.headers.items()}
                body = resp.read(max_bytes + 1)
        except urllib.error.HTTPError as e:
            status, hdrs = e.code, {k.lower(): v for k, v in e.headers.items()}
            body = e.read(max_bytes + 1)
            if status in (429, 500, 502, 503, 504) and attempt + 1 < retries:
                time.sleep(2 ** (attempt + 1))
                last_err = e
                continue
        except urllib.error.URLError as e:
            last_err = e
            time.sleep(2 ** (attempt + 1))
            continue
        if len(body) > max_bytes:
            raise FetchError(f"response from {redact_url(url)} exceeds cap of {max_bytes} bytes")
        ctype = hdrs.get("content-type", "")
        if expect in {"json", "xml", "gzip"} and "text/html" in ctype:
            raise FetchError(f"{redact_url(url)} returned HTML (status {status}); likely a bot "
                             "challenge or error page. Not retrying or circumventing it.")
        return status, hdrs, body
    raise FetchError(f"GET {redact_url(url)} failed after {retries} attempts: {last_err}")


def http_head(url: str, timeout: int = 60) -> dict[str, str]:
    req = urllib.request.Request(url, method="HEAD", headers={"User-Agent": USER_AGENT})
    with urllib.request.urlopen(req, timeout=timeout) as resp:
        return {k.lower(): v for k, v in resp.headers.items()}


def sidecar_path(path: Path) -> Path:
    return path.with_name(path.name + ".prov.json")


def raw_is_current(path: Path) -> bool:
    """True when a raw file and its sidecar exist and the file matches the recorded SHA-256."""
    side = sidecar_path(path)
    if not (path.exists() and side.exists()):
        return False
    recorded = json.loads(side.read_text(encoding="utf-8")).get("sha256")
    return recorded == file_digest(path)


def write_raw_once(path: Path, data: bytes, provenance: dict[str, Any]) -> str:
    """Write a raw download exactly once, with a provenance sidecar.

    Returns "written" or "skipped". Raises RawImmutableError on a conflicting rewrite.
    """
    path = ensure_inside_datasets(path)
    if RAW_DIR not in path.parents:
        raise PermissionError(f"raw files must live under {RAW_DIR}: {path}")
    digest = sha256_bytes(data)
    if path.exists():
        existing = file_digest(path)
        if existing == digest:
            if not sidecar_path(path).exists():
                _write_sidecar(path, data, digest, provenance)
            return "skipped"
        raise RawImmutableError(
            f"{path} exists with sha256 {existing}, new payload has {digest}. Raw downloads are "
            "never modified in place; use a new --label/--snapshot directory.")
    path.parent.mkdir(parents=True, exist_ok=True)
    tmp = path.with_name(path.name + ".partial")
    tmp.write_bytes(data)
    tmp.replace(path)
    _write_sidecar(path, data, digest, provenance)
    return "written"


def git_state() -> dict[str, Any]:
    """Best-effort git commit and dirty flag. Never raises, never invents a value.

    Returns ``{"git_commit": <40-hex>|None, "git_dirty": True|False|None}``. ``None`` means
    unavailable (git missing, not a repository, no commits, timeout).
    """
    def run(*args: str) -> str | None:
        try:
            r = subprocess.run(["git", *args], cwd=DATASETS_DIR, capture_output=True, text=True,
                               timeout=20, check=False)
        except (OSError, subprocess.SubprocessError):
            return None
        return r.stdout if r.returncode == 0 else None

    head = run("rev-parse", "HEAD")
    commit = head.strip() if head and re.fullmatch(r"[0-9a-f]{40}", head.strip()) else None
    status = run("status", "--porcelain") if commit else None
    return {"git_commit": commit, "git_dirty": None if status is None else bool(status.strip())}


def script_revision(script: str | Path | None) -> dict[str, Any]:
    """Provenance of the code that produced an artefact.

    ``script`` is a path relative to the repository root (or absolute). The result holds
    ``script_sha256`` (sha256 of that file, or None if unreadable), ``dslib_sha256`` (this library),
    and ``git_commit`` / ``git_dirty`` from :func:`git_state`. The sha256 values identify the exact
    code even when ``git_dirty`` is true (uncommitted or untracked changes).
    """
    out: dict[str, Any] = {"script_sha256": None, "dslib_sha256": file_digest(Path(__file__).resolve())}
    if script:
        sp = Path(script)
        sp = sp if sp.is_absolute() else DATASETS_DIR.parent / sp
        try:
            out["script_sha256"] = file_digest(sp)
        except OSError:
            pass
    out.update(git_state())
    return out


def write_sidecar(path: Path, digest: str, size: int, provenance: dict[str, Any]) -> None:
    """Write ``<path>.prov.json`` with sha256, size, UA, redacted URL, and script/git revision."""
    prov = dict(provenance)
    if "source_url" in prov:
        prov["source_url"] = redact_url(prov["source_url"])
    prov.update({"file": path.name, "sha256": digest, "bytes": size,
                 "retrieved_at": prov.get("retrieved_at", utc_now_iso()),
                 "user_agent": USER_AGENT})
    for k, v in script_revision(prov.get("script")).items():
        prov.setdefault(k, v)
    sidecar_path(path).write_text(json.dumps(prov, indent=2, sort_keys=True) + "\n", encoding="utf-8")


def _write_sidecar(path: Path, data: bytes, digest: str, provenance: dict[str, Any]) -> None:
    write_sidecar(path, digest, len(data), provenance)


def safe_raw_target(base: Path, relative: str) -> Path:
    """Resolve an upstream-supplied relative path strictly inside ``base`` (itself inside RAW_DIR).

    Rejects empty, absolute, drive-letter, backslash, NUL, and ``..`` paths, and anything that
    resolves outside ``base`` (including through symlinks). Raises ValueError.
    """
    if not isinstance(relative, str) or not relative or "\0" in relative or "\\" in relative:
        raise ValueError(f"unsafe upstream path: {relative!r}")
    if relative.startswith("/") or re.match(r"^[A-Za-z]:", relative) or ".." in relative.split("/"):
        raise ValueError(f"unsafe upstream path: {relative!r}")
    base_r = ensure_inside_datasets(base)
    raw_r = RAW_DIR.resolve()
    if base_r != raw_r and raw_r not in base_r.parents:
        raise ValueError(f"base {base_r} is not inside {raw_r}")
    target = (base_r / relative).resolve()
    if base_r not in target.parents:
        raise ValueError(f"upstream path escapes {base_r}: {relative!r}")
    return target


def write_if_changed(path: Path, data: bytes) -> str:
    """Write a derived artefact only when its bytes differ. Returns "written" or "unchanged"."""
    path = ensure_inside_datasets(path)
    if path.exists() and path.read_bytes() == data:
        return "unchanged"
    path.parent.mkdir(parents=True, exist_ok=True)
    tmp = path.with_name(path.name + ".partial")
    tmp.write_bytes(data)
    tmp.replace(path)
    return "written"


def dumps_canonical(obj: Any) -> str:
    """Deterministic single-line JSON (sorted keys, UTF-8, no extra whitespace)."""
    return json.dumps(obj, sort_keys=True, ensure_ascii=False, separators=(",", ":"))


def log(msg: str) -> None:
    print(msg, file=sys.stderr)


def normalize_doi(value: str | None) -> str | None:
    """Lower-case bare DOI ("10.xxxx/yyy"), or None. Strips resolver prefixes and 'doi:'."""
    if not value:
        return None
    v = value.strip()
    v = re.sub(r"^(https?://(dx\.)?doi\.org/|doi:)", "", v, flags=re.IGNORECASE)
    v = urllib.parse.unquote(v).strip().lower()
    return v if re.match(r"^10\.\d{4,9}/\S+$", v) else None


def read_doi_file(path: Path) -> list[str]:
    """Normalised DOIs from a whitespace-separated file, de-duplicated, in first-seen file order.

    Order is kept (not sorted) so that a seeded request list truncated by a per-run cap yields the
    seeded leading subsample. Values that are not DOIs are dropped.
    """
    seen: dict[str, None] = {}
    for tok in Path(path).read_text(encoding="utf-8").split():
        d = normalize_doi(tok)
        if d:
            seen.setdefault(d, None)
    return list(seen)


def normalize_orcid(value: str | None) -> str | None:
    if not value:
        return None
    m = re.search(r"(\d{4}-\d{4}-\d{4}-\d{3}[\dX])", value.upper())
    return m.group(1) if m else None


def normalize_ror(value: str | None) -> str | None:
    if not value:
        return None
    m = re.search(r"(?:ror\.org/)?(0[a-z0-9]{6}\d{2})$", value.strip().lower())
    return m.group(1) if m else None


def orcid_checksum_ok(orcid: str) -> bool:
    """ISO 7064 MOD 11-2 check digit, as specified by ORCID (and core's normalisation)."""
    if not re.fullmatch(r"\d{4}-\d{4}-\d{4}-\d{3}[\dX]", orcid):
        return False
    digits = orcid.replace("-", "")
    total = 0
    for ch in digits[:-1]:
        total = (total + int(ch)) * 2
    result = (12 - total % 11) % 11
    return digits[-1] == ("X" if result == 10 else str(result))


_CROCKFORD = "0123456789abcdefghjkmnpqrstvwxyz"


def ror_checksum_ok(ror_id: str) -> bool:
    """ROR id: '0' + 6 Crockford base32 chars + 2-digit ISO 7064 MOD 97-10 checksum."""
    if not re.fullmatch(r"0[0-9a-hjkmnp-tv-z]{6}\d{2}", ror_id):
        return False
    n = 0
    for ch in ror_id[1:7]:
        n = n * 32 + _CROCKFORD.index(ch)
    return int(ror_id[7:]) == 98 - (n * 100) % 97
