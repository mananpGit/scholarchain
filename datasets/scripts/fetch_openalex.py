#!/usr/bin/env python3
"""Bounded, idempotent OpenAlex acquisition (CC0 1.0).

Owner: dataset-engineer. Anonymous access only. Optional environment variables
(never required, never written to disk, redacted from provenance):
  SCHOLARCHAIN_CONTACT_EMAIL     sent as `mailto` (polite usage)
  SCHOLARCHAIN_OPENALEX_API_KEY  free OpenAlex key, sent as `api_key`

Modes
  works (default)  Look up works by DOI through the REST API. DOIs come from the
                   committed dblp sample (default) or from --doi-file. The run
                   stops at --max-dois DOIs (default 60, hard cap 200), sends 50
                   DOIs per request, and makes at most one page per batch.
                   Output: datasets/raw/openalex/<label>/works-doi-<hash>.json
  manifests        Fetch the snapshot's per-entity manifest.json files (each under
                   1 MB) over anonymous HTTPS from the public `openalex` S3 bucket.
                   They record object sizes and record counts for size estimates.
  snapshot         FULL pull of one entity from the public snapshot. Requires
                   --full and --confirm-bytes N, where N equals the manifest's
                   meta.content_length. Files land in
                   datasets/raw/openalex/snapshot-<release>/<entity>/...
                   Write-once: an existing file is skipped only if its size equals the
                   manifest content_length, otherwise the run fails (never overwrites).
                   Each download's size is checked against the manifest; on a mismatch
                   the partial file is removed and the run exits 1. Manifest paths that
                   are absolute, contain `..`, or resolve outside the raw directory are
                   rejected before anything is downloaded.

Idempotence: an existing raw file whose sha256 matches its sidecar is never
re-fetched or rewritten. A conflicting payload is an error (choose a new --label).

  python3 -I datasets/scripts/fetch_openalex.py works
  python3 -I datasets/scripts/fetch_openalex.py manifests --entities works,authors
  python3 -I datasets/scripts/fetch_openalex.py snapshot --entity institutions --full --confirm-bytes N
"""

from __future__ import annotations

import argparse
import hashlib
import json
import sys
import time
import urllib.parse
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
import dslib  # noqa: E402

API = "https://api.openalex.org/works"
S3_HTTPS = "https://openalex.s3.amazonaws.com/"
DEFAULT_LABEL = "api-2026-10-27"
SNAPSHOT_RELEASE = "2026-10-14"
BATCH = 50
HARD_CAP_DOIS = 200
MAX_RESPONSE_BYTES = 16 * 2**20


def dois_from_dblp_sample() -> list[str]:
    import dblp_xml
    path = dslib.SAMPLES_DIR / "dblp" / "dblp-sample.xml"
    recs = dblp_xml.iter_records(path.read_bytes().decode("latin-1"))
    return sorted({d for r in recs for d in r.dois})


def cmd_works(args) -> int:
    if not (0 < args.max_dois <= HARD_CAP_DOIS):
        dslib.log(f"--max-dois must be in 1..{HARD_CAP_DOIS}")
        return 2
    if args.doi_file:
        dois = sorted({d for d in (dslib.normalize_doi(x) for x in
                                   Path(args.doi_file).read_text(encoding="utf-8").split()) if d})
    else:
        dois = dois_from_dblp_sample()
    dois = dois[: args.max_dois]
    out_dir = dslib.RAW_DIR / "openalex" / args.label
    for i in range(0, len(dois), BATCH):
        batch = dois[i:i + BATCH]
        h = hashlib.sha256("\n".join(batch).encode()).hexdigest()[:12]
        target = out_dir / f"works-doi-{h}.json"
        if dslib.raw_is_current(target):
            dslib.log(f"{target.name}: skipped (present, sha256 matches sidecar)")
            continue
        params = {"filter": "doi:" + "|".join(batch), "per-page": str(BATCH), "page": "1",
                  **dslib.optional_params("openalex")}
        url = API + "?" + urllib.parse.urlencode(params, safe=":|/")
        status, _, body = dslib.http_get(url, max_bytes=MAX_RESPONSE_BYTES, expect="json")
        if status != 200:
            raise dslib.FetchError(f"OpenAlex status {status}: {body[:200]!r}")
        meta = json.loads(body).get("meta", {})
        dslib.log(f"{target.name}: " + dslib.write_raw_once(target, body, {
            "dataset_id": "openalex", "source_type": "openalex", "license": "CC0-1.0",
            "source_url": url, "http_status": status, "request_dois": batch,
            "result_count": meta.get("count"), "script": "datasets/scripts/fetch_openalex.py"}))
        time.sleep(0.2)
    return 0


def cmd_manifests(args) -> int:
    out_dir = dslib.RAW_DIR / "openalex" / f"snapshot-{args.release}" / "manifests"
    for entity in [e.strip() for e in args.entities.split(",") if e.strip()]:
        target = out_dir / f"{entity}.manifest.json"
        if dslib.raw_is_current(target):
            dslib.log(f"{target.name}: skipped")
            continue
        url = f"{S3_HTTPS}data/jsonl/{entity}/manifest.json"
        status, _, body = dslib.http_get(url, max_bytes=8 * 2**20, expect="json")
        if status != 200:
            raise dslib.FetchError(f"{url}: status {status}")
        doc = json.loads(body)
        meta = {k: doc.get(k) for k in ("date", "entity", "format", "record_count", "content_length")}
        meta["file_count"] = len(doc.get("files", []))
        dslib.log(f"{target.name}: " + dslib.write_raw_once(target, body, {
            "dataset_id": "openalex", "source_type": "openalex", "license": "CC0-1.0",
            "source_url": url, "http_status": status, "snapshot_release": args.release,
            "meta": meta, "script": "datasets/scripts/fetch_openalex.py"}))
    for entity in [e.strip() for e in args.entities.split(",") if e.strip()]:
        doc = json.loads((out_dir / f"{entity}.manifest.json").read_text(encoding="utf-8"))
        print(f"{entity}: date={doc.get('date')} content_length={doc.get('content_length')} "
              f"record_count={doc.get('record_count')} files={len(doc.get('files', []))}")
    return 0


def cmd_snapshot(args) -> int:
    if not args.full or args.confirm_bytes is None:
        dslib.log("snapshot mode is a full pull: pass --full --confirm-bytes N "
                  "(N = meta.content_length from `manifests` mode)")
        return 2
    man = dslib.RAW_DIR / "openalex" / f"snapshot-{args.release}" / "manifests" / f"{args.entity}.manifest.json"
    if not dslib.raw_is_current(man):
        dslib.log(f"run `manifests --entities {args.entity}` first ({man} missing)")
        return 2
    manifest = json.loads(man.read_text(encoding="utf-8"))
    total = manifest["content_length"]
    if total != args.confirm_bytes:
        dslib.log(f"manifest total is {total} bytes; --confirm-bytes {args.confirm_bytes} does not match")
        return 2
    base = dslib.RAW_DIR / "openalex" / f"snapshot-{args.release}"
    try:
        # Validate every upstream-derived path and size before any byte is downloaded.
        plan = [plan_snapshot_file(base, entry) for entry in manifest["files"]]
        for key, expected, record_count in plan:
            dslib.log(f"{key}: " + fetch_snapshot_file(base, key, expected, record_count, args.release))
    except (ValueError, KeyError, TypeError, dslib.FetchError, dslib.RawImmutableError, OSError) as e:
        dslib.log(f"snapshot FAILED: {type(e).__name__}: {e}")
        return 1
    return 0


S3_URL_PREFIX = "s3://openalex/"


def plan_snapshot_file(base: Path, entry: dict) -> tuple[str, int, int | None]:
    """Validate one upstream manifest entry. Returns (key, expected_size, record_count).

    Raises ValueError for a URL outside the public bucket, or a key that is absolute, has ``..``
    segments, or resolves outside ``base``; and for a missing or non-integer content_length.
    """
    url = entry["url"]
    if not isinstance(url, str) or not url.startswith(S3_URL_PREFIX):
        raise ValueError(f"manifest url is not under {S3_URL_PREFIX}: {url!r}")
    key = url[len(S3_URL_PREFIX):]
    dslib.safe_raw_target(base, key)
    meta = entry.get("meta") or {}
    expected = meta.get("content_length")
    if isinstance(expected, bool) or not isinstance(expected, int) or expected < 0:
        raise ValueError(f"{key}: manifest content_length missing or invalid: {expected!r}")
    return key, expected, meta.get("record_count")


def _default_opener(url: str):
    import urllib.request
    return urllib.request.urlopen(urllib.request.Request(url, headers={"User-Agent": dslib.USER_AGENT}),
                                  timeout=300)


def fetch_snapshot_file(base: Path, key: str, expected: int, record_count: int | None,
                        release: str, opener=None) -> str:
    """Download one snapshot file write-once and verify its size against the manifest.

    Returns "skipped" (existing file with matching size, nothing fetched) or "written".
    An existing file at the target is never modified: a size mismatch raises RawImmutableError.
    After a download the size must equal ``expected``; otherwise the partial file this call
    created is removed and FetchError is raised. ``opener(url)`` returns a readable context manager.
    """
    opener = opener or _default_opener
    target = dslib.safe_raw_target(base, key)
    if target.exists():
        size = target.stat().st_size
        if size == expected:
            return "skipped"
        raise dslib.RawImmutableError(
            f"{target} exists with {size} bytes but the manifest says {expected}. Raw files are "
            "write-once and are not overwritten; investigate and use a new --release directory.")
    target.parent.mkdir(parents=True, exist_ok=True)
    tmp = target.with_name(target.name + ".partial")
    tmp.unlink(missing_ok=True)  # stale partial from an earlier failed run; never a finished raw file
    sha, size = hashlib.sha256(), 0
    try:
        with opener(S3_HTTPS + urllib.parse.quote(key)) as resp, open(tmp, "wb") as fh:
            for chunk in iter(lambda: resp.read(1 << 20), b""):
                fh.write(chunk)
                sha.update(chunk)
                size += len(chunk)
        if size != expected:
            raise dslib.FetchError(f"{key}: downloaded {size} bytes but manifest content_length is "
                                   f"{expected}; partial file removed")
        if target.exists():  # appeared during the download; do not clobber it
            raise dslib.RawImmutableError(f"{target} appeared during download; not overwriting")
        tmp.replace(target)
    except BaseException:
        tmp.unlink(missing_ok=True)
        raise
    dslib.write_sidecar(target, sha.hexdigest(), size, {
        "dataset_id": "openalex", "source_type": "openalex", "license": "CC0-1.0",
        "source_url": S3_HTTPS + urllib.parse.quote(key), "record_count": record_count,
        "snapshot_release": release, "expected_bytes": expected, "size_verified_against_manifest": True,
        "script": "datasets/scripts/fetch_openalex.py"})
    return "written"


def main(argv: list[str] | None = None) -> int:
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    sub = ap.add_subparsers(dest="mode")
    w = sub.add_parser("works")
    w.add_argument("--label", default=DEFAULT_LABEL)
    w.add_argument("--max-dois", type=int, default=60)
    w.add_argument("--doi-file")
    m = sub.add_parser("manifests")
    m.add_argument("--release", default=SNAPSHOT_RELEASE)
    m.add_argument("--entities", default="works,authors,institutions,sources,topics")
    s = sub.add_parser("snapshot")
    s.add_argument("--release", default=SNAPSHOT_RELEASE)
    s.add_argument("--entity", required=True)
    s.add_argument("--full", action="store_true")
    s.add_argument("--confirm-bytes", type=int)
    args = ap.parse_args(argv)
    if args.mode in (None, "works"):
        if args.mode is None:
            args = ap.parse_args(["works", *(argv or sys.argv[1:])])
        return cmd_works(args)
    return {"manifests": cmd_manifests, "snapshot": cmd_snapshot}[args.mode](args)


if __name__ == "__main__":
    sys.exit(main())
