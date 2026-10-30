#!/usr/bin/env python3
"""Bounded, idempotent ROR registry acquisition (CC0 1.0).

Owner: dataset-engineer. Anonymous ROR REST API v2. No registration was needed
when this was written (rate limit 2000 requests per 5 minutes per IP).

Default: fetch the seeded subset of ROR ids that build_samples.py selects from
institutions in the committed OpenAlex sample (15 ids), or the ids in --ids.
Hard cap: 100 ids per run.

Full: --full --dump-url URL --confirm-bytes N downloads one ROR data dump zip
(published on Zenodo, community "ror-data"). N must equal the server-reported
Content-Length (capped at 64 MiB). The URL is supplied by a human so that the release
is chosen deliberately. --expect-md5 checks the published Zenodo md5 before writing.
The dump is saved as datasets/raw/ror/dumps/<zip name taken from the URL> (a trailing
/content segment is skipped; see dump_filename), write-once.
Release v2.15 (2026-10-20, Zenodo record 23500708) is 39,263,398 bytes, md5
5522990688eb1b94811a8145e131b41e per the Zenodo API. It has not been downloaded.

  python3 -I datasets/scripts/fetch_ror.py
  python3 -I datasets/scripts/fetch_ror.py --ids 03v76x132,00f54p054
  python3 -I datasets/scripts/fetch_ror.py --full \\
      --dump-url https://zenodo.org/api/records/23500708/files/v2.15-2026-10-20-ror-data.zip/content \\
      --confirm-bytes 39263398 --expect-md5 5522990688eb1b94811a8145e131b41e
"""

from __future__ import annotations

import argparse
import hashlib
import re
import sys
import time
import urllib.parse
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
import dslib  # noqa: E402

API = "https://api.ror.org/v2/organizations/"
DEFAULT_LABEL = "api-2026-10-27"
HARD_CAP = 100
# Trailing URL segments that name a download action rather than the file (Zenodo: .../<file>/content).
_ACTION_SEGMENTS = {"content", "download"}
_SAFE_NAME = re.compile(r"[A-Za-z0-9][A-Za-z0-9._-]*\.zip")


def dump_filename(url: str) -> str:
    """Local filename for a dump URL. Pure; raises ValueError when no safe .zip name exists.

    Uses the last URL path segment that is not a download action, so the documented Zenodo URL
    .../files/v2.15-2026-10-20-ror-data.zip/content gives v2.15-2026-10-20-ror-data.zip.
    The name is chosen from the human-supplied URL only, never from server headers.
    """
    segments = [urllib.parse.unquote(s) for s in urllib.parse.urlsplit(url).path.split("/") if s]
    while segments and segments[-1].lower() in _ACTION_SEGMENTS:
        segments.pop()
    name = segments[-1] if segments else ""
    if not _SAFE_NAME.fullmatch(name):
        raise ValueError(f"cannot derive a safe .zip filename from {url!r} (got {name!r})")
    return name


def server_content_length(headers: dict[str, str]) -> int:
    """Server-reported dump size from HEAD headers. Pure.

    Raises dslib.FetchError when Content-Length is missing, is not a plain ASCII decimal
    integer (signs, decimals, hex, units, and empty values are rejected), or is zero, so
    --full refuses before any GET instead of guessing a size or raising a bare ValueError.
    """
    raw = headers.get("content-length")
    if raw is None:
        raise dslib.FetchError("server sent no Content-Length; the dump size cannot be confirmed")
    text = raw.strip()
    if not text.isascii() or not text.isdigit():
        raise dslib.FetchError(f"server sent a non-numeric Content-Length {raw!r}; "
                               "the dump size cannot be confirmed")
    value = int(text)
    if value <= 0:
        raise dslib.FetchError(f"server reported Content-Length {value}; the dump size cannot be confirmed")
    return value


def main(argv: list[str] | None = None) -> int:
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--label", default=DEFAULT_LABEL)
    ap.add_argument("--ids", help="comma-separated ROR ids (bare or https://ror.org/ form)")
    ap.add_argument("--full", action="store_true")
    ap.add_argument("--dump-url")
    ap.add_argument("--confirm-bytes", type=int)
    ap.add_argument("--expect-md5", help="with --full: the md5 published on the Zenodo record; the "
                    "download is rejected (nothing written) if it differs")
    args = ap.parse_args(argv)

    if args.full:
        if not args.dump_url or args.confirm_bytes is None:
            dslib.log("--full requires --dump-url URL and --confirm-bytes N")
            return 2
        if args.confirm_bytes <= 0:
            dslib.log(f"--confirm-bytes must be a positive integer, got {args.confirm_bytes}")
            return 2
        if args.confirm_bytes > 64 * 2**20:
            dslib.log("--confirm-bytes above 64 MiB: a single acquisition that large needs human approval "
                      "and a raised cap in this script")
            return 2
        try:
            name = dump_filename(args.dump_url)
        except ValueError as e:
            dslib.log(str(e))
            return 2
        try:
            size = server_content_length(dslib.http_head(args.dump_url))
        except dslib.FetchError as e:
            dslib.log(f"refusing --full: {e}")
            return 2
        if size != args.confirm_bytes:
            dslib.log(f"server reports {size} bytes; --confirm-bytes {args.confirm_bytes} does not match")
            return 2
        target = dslib.RAW_DIR / "ror" / "dumps" / name
        if dslib.raw_is_current(target):
            dslib.log(f"{name}: skipped")
            return 0
        status, _, body = dslib.http_get(args.dump_url, max_bytes=size, expect="any", timeout=600)
        md5 = hashlib.md5(body).hexdigest()
        if args.expect_md5 and md5 != args.expect_md5.removeprefix("md5:").lower():
            dslib.log(f"md5 mismatch: got {md5}, expected {args.expect_md5}; nothing written")
            return 1
        dslib.log(f"{name}: " + dslib.write_raw_once(target, body, {
            "dataset_id": "ror", "source_type": "ror", "license": "CC0-1.0",
            "source_url": args.dump_url, "http_status": status, "md5": md5,
            "md5_verified_against_published": bool(args.expect_md5),
            "script": "datasets/scripts/fetch_ror.py"}))
        return 0

    if args.ids:
        ids = sorted({i for i in (dslib.normalize_ror(x) for x in args.ids.split(",")) if i})
    else:
        import build_samples
        ids = build_samples.ror_sample_ids()
    if len(ids) > HARD_CAP:
        dslib.log(f"{len(ids)} ids exceeds hard cap {HARD_CAP}")
        return 2
    out_dir = dslib.RAW_DIR / "ror" / args.label
    for rid in ids:
        target = out_dir / f"{rid}.json"
        if dslib.raw_is_current(target):
            dslib.log(f"{target.name}: skipped")
            continue
        url = API + rid
        status, _, body = dslib.http_get(url, max_bytes=2 * 2**20, expect="json")
        if status != 200:
            raise dslib.FetchError(f"ROR status {status} for {rid}")
        dslib.log(f"{target.name}: " + dslib.write_raw_once(target, body, {
            "dataset_id": "ror", "source_type": "ror", "license": "CC0-1.0", "source_url": url,
            "http_status": status, "ror_id": rid, "script": "datasets/scripts/fetch_ror.py"}))
        time.sleep(0.2)
    return 0


if __name__ == "__main__":
    sys.exit(main())
