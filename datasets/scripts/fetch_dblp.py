#!/usr/bin/env python3
"""Bounded, idempotent acquisition of the dblp monthly XML snapshot.

Owner: dataset-engineer. License: dblp data is CC0 1.0 (see datasets/licenses/dblp.md).

Source: the dblp monthly snapshot releases archived at Dagstuhl DROPS
(https://drops.dagstuhl.de/entities/collection/10.4230/dblp.xml). dblp.org itself
serves an anti-bot challenge to non-browser clients; this script never tries to
get past it and uses only the DROPS archive.

Default (bounded) mode: one HTTP Range request for the first --max-bytes of the
gzip file (default 32 MiB, at most 64 MiB) plus the published .md5 file. The prefix
decompresses to the first records of the dump. Records cut off at the boundary are
dropped later by the sampler. The 32 MiB default is pinned because a 4 MiB prefix
holds only `incollection`/`data` records, while 32 MiB (about 3% of the
compressed file and about 315k complete records in dblp-2026-10-03) reaches
`inproceedings` and `proceedings`, which the citation graph needs.

Full mode: --full --confirm-bytes N. N must be a positive integer equal to the
Content-Length that the server reports for the whole file (about 1 GB compressed).
The download streams to datasets/raw/, is cut off and discarded as soon as it
exceeds the byte cap, and is verified against the published MD5.

Byte cap (see full_download_cap): when the server reports a Content-Length, the cap
is that size, and it must equal --confirm-bytes. When the server reports no size,
the script refuses to start unless --max-full-bytes M (M > 0) is also given; the cap
is then M. A --confirm-bytes or --max-full-bytes value of 0 or less never starts a
download.

Idempotence: when the target file exists and matches its provenance sidecar,
the script exits 0 without touching the network or rewriting anything.

DTD mode: --dtd dblp-YYYY-MM-DD.dtd fetches exactly one file, the dated dblp DTD
named by the snapshot's DOCTYPE system id, from https://dblp.org/xml/release/ (one GET,
at most 1 MiB). Nothing else is requested: no snapshot, no .md5. The body must not be
HTML (a bot challenge is reported, never circumvented) and must declare <!ELEMENT dblp.
It is written once to datasets/raw/dblp/dtd/<name> with a .prov.json sidecar.

Examples:
  python3 -I datasets/scripts/fetch_dblp.py                     # 32 MiB prefix
  python3 -I datasets/scripts/fetch_dblp.py --max-bytes 8MiB
  python3 -I datasets/scripts/fetch_dblp.py --full --confirm-bytes 1105000000
  python3 -I datasets/scripts/fetch_dblp.py --dtd dblp-2023-06-28.dtd
"""

from __future__ import annotations

import argparse
import hashlib
import json
import re
import sys
import urllib.request
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
import dslib  # noqa: E402

DEFAULT_SNAPSHOT = "2026-10-03"
DEFAULT_MAX_BYTES = "32MiB"
BOUNDED_HARD_CAP = 64 * 2**20
URL_TEMPLATE = "https://drops.dagstuhl.de/storage/artifacts/dblp/xml/{year}/dblp-{snap}.xml.gz"
ARTIFACT_DOI = "10.4230/dblp.xml.{snap}"
STREAM_CHUNK = 1 << 20
DTD_URL_TEMPLATE = "https://dblp.org/xml/release/{name}"
DTD_NAME_RE = re.compile(r"^dblp-\d{4}-\d{2}-\d{2}\.dtd$")
DTD_MAX_BYTES = 1 << 20


def dtd_target(name: str) -> Path:
    """Raw path of a dated dblp DTD. Raises ValueError for a name that is not dblp-YYYY-MM-DD.dtd."""
    if not isinstance(name, str) or not DTD_NAME_RE.match(name):
        raise ValueError(f"--dtd must look like dblp-YYYY-MM-DD.dtd, got {name!r}")
    return dslib.RAW_DIR / "dblp" / "dtd" / name


def fetch_dtd(name: str, dry_run: bool = False) -> int:
    """Fetch one dated DTD from dblp.org into datasets/raw/dblp/dtd/ (write-once). Returns an exit code."""
    try:
        target = dtd_target(name)
    except ValueError as e:
        dslib.log(str(e))
        return 2
    url = DTD_URL_TEMPLATE.format(name=name)
    if dry_run:
        print(f"source:  {url}\ntarget:  {target}\nmode:    dtd (one GET, at most {DTD_MAX_BYTES} bytes)")
        return 0
    if dslib.raw_is_current(target):
        dslib.log(f"{target.name}: skipped (present, sha256 matches sidecar)")
        print(target)
        return 0
    try:
        status, hdrs, body = dslib.http_get(url, max_bytes=DTD_MAX_BYTES, expect="xml", timeout=60)
    except dslib.FetchError as e:
        dslib.log(f"{e}; nothing written")
        return 1
    if status != 200:
        dslib.log(f"DTD fetch status {status}; nothing written")
        return 1
    if b"<!ELEMENT dblp" not in body:
        dslib.log("body does not declare <!ELEMENT dblp; not a dblp DTD, nothing written")
        return 1
    prov = {"dataset_id": "dblp", "source_type": "dblp", "license": "CC0-1.0",
            "script": "datasets/scripts/fetch_dblp.py", "source_url": url, "http_status": status,
            "content_type": hdrs.get("content-type"), "last_modified": hdrs.get("last-modified"),
            "etag": hdrs.get("etag"), "artifact": "dblp XML DTD", "dtd_name": name}
    dslib.log(f"{target.name}: " + dslib.write_raw_once(target, body, prov))
    print(target)
    return 0


def parse_content_length(headers: dict[str, str]) -> int | None:
    """Server-reported size, or None when absent, unparseable, or negative."""
    raw = headers.get("content-length")
    if raw is None:
        return None
    try:
        value = int(raw.strip())
    except ValueError:
        return None
    return value if value >= 0 else None


def full_download_cap(confirm_bytes: int | None, server_size: int | None,
                      max_full_bytes: int | None = None) -> int:
    """Byte cap for a --full download. Pure; raises ValueError when the download must not start.

    * ``confirm_bytes`` must be a positive int.
    * ``max_full_bytes``, when given, must be a positive int.
    * Known server size: it must equal ``confirm_bytes`` and must not exceed ``max_full_bytes``.
      The cap is the server size.
    * Unknown server size (None or negative): refused unless ``max_full_bytes`` is given.
      The cap is ``max_full_bytes``.
    """
    if not isinstance(confirm_bytes, int) or isinstance(confirm_bytes, bool) or confirm_bytes <= 0:
        raise ValueError(f"--confirm-bytes must be a positive integer, got {confirm_bytes!r}")
    if max_full_bytes is not None and (not isinstance(max_full_bytes, int)
                                       or isinstance(max_full_bytes, bool) or max_full_bytes <= 0):
        raise ValueError(f"--max-full-bytes must be a positive integer, got {max_full_bytes!r}")
    if server_size is None or server_size < 0:
        if max_full_bytes is None:
            raise ValueError("server reported no Content-Length; refusing an unbounded download. "
                             "Pass --max-full-bytes M (M > 0) to set an explicit byte cap.")
        return max_full_bytes
    if server_size != confirm_bytes:
        raise ValueError(f"published size is {server_size} bytes; --confirm-bytes {confirm_bytes} "
                         "does not match")
    if max_full_bytes is not None and server_size > max_full_bytes:
        raise ValueError(f"published size {server_size} exceeds --max-full-bytes {max_full_bytes}")
    return server_size


def stream_capped(resp, fh, cap: int, hashers=()) -> int:
    """Copy ``resp`` to ``fh`` in chunks; raise FetchError once more than ``cap`` bytes arrive.

    Reads at most ``cap + 1`` bytes in total, so an oversized or endless body is detected
    after one extra byte. Returns the number of bytes written (always <= cap).
    """
    if cap <= 0:
        raise ValueError(f"cap must be positive, got {cap}")
    total = 0
    while True:
        chunk = resp.read(min(STREAM_CHUNK, cap + 1 - total))
        if not chunk:
            return total
        total += len(chunk)
        if total > cap:
            raise dslib.FetchError(f"download exceeded the byte cap of {cap} bytes; aborted")
        fh.write(chunk)
        for h in hashers:
            h.update(chunk)


def main(argv: list[str] | None = None) -> int:
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--snapshot", default=DEFAULT_SNAPSHOT, help="dblp release date, YYYY-MM-DD")
    ap.add_argument("--max-bytes", default=DEFAULT_MAX_BYTES,
                    help=f"bounded prefix size (default {DEFAULT_MAX_BYTES}, hard cap 64MiB)")
    ap.add_argument("--full", action="store_true", help="download the whole snapshot (about 1 GB)")
    ap.add_argument("--confirm-bytes", type=int,
                    help="required with --full: the exact Content-Length you accept (positive)")
    ap.add_argument("--max-full-bytes", type=int,
                    help="with --full: explicit positive byte cap; required when the server "
                         "reports no Content-Length")
    ap.add_argument("--dry-run", action="store_true", help="print the plan and exit, no network")
    ap.add_argument("--dtd", metavar="NAME",
                    help="fetch only the dated DTD NAME (dblp-YYYY-MM-DD.dtd) from dblp.org; one file")
    args = ap.parse_args(argv)

    if args.dtd is not None:
        if args.full or args.confirm_bytes is not None or args.max_full_bytes is not None:
            dslib.log("--dtd fetches one DTD only; it cannot be combined with --full/--confirm-bytes/"
                      "--max-full-bytes")
            return 2
        return fetch_dtd(args.dtd, dry_run=args.dry_run)

    # Argument validation happens before any network access.
    if args.full and args.confirm_bytes is None:
        dslib.log("refusing --full without --confirm-bytes N (N = exact size you accept; "
                  "run with --full --dry-run to see the published size first)")
        if not args.dry_run:
            return 2
    if args.confirm_bytes is not None and args.confirm_bytes <= 0:
        dslib.log(f"--confirm-bytes must be a positive integer, got {args.confirm_bytes}")
        return 2
    if args.max_full_bytes is not None and args.max_full_bytes <= 0:
        dslib.log(f"--max-full-bytes must be a positive integer, got {args.max_full_bytes}")
        return 2
    try:
        max_bytes = dslib.parse_size(args.max_bytes)
    except ValueError as e:
        dslib.log(str(e))
        return 2
    if not args.full and not (0 < max_bytes <= BOUNDED_HARD_CAP):
        dslib.log(f"--max-bytes {max_bytes} outside bounded range (1..{BOUNDED_HARD_CAP}); "
                  "use --full --confirm-bytes for a whole-corpus pull")
        return 2

    snap = args.snapshot
    url = URL_TEMPLATE.format(year=snap[:4], snap=snap)
    out_dir = dslib.RAW_DIR / "dblp" / f"dblp-{snap}"
    md5_path = out_dir / f"dblp-{snap}.xml.gz.md5"
    if args.full:
        target = out_dir / f"dblp-{snap}.xml.gz"
    else:
        target = out_dir / f"dblp-{snap}.xml.gz.bytes-0-{max_bytes - 1}"

    if args.dry_run:
        print(f"source:  {url}\nmd5:     {url}.md5\ntarget:  {target}\nmode:    "
              f"{'full' if args.full else f'bounded prefix {max_bytes} bytes'}")
        if args.full:
            try:
                size = dslib.http_head(url).get("content-length")
                print(f"published Content-Length: {size}")
            except Exception as e:  # dry-run only reports
                print(f"HEAD failed: {e}")
        return 0

    base_prov = {"dataset_id": "dblp", "source_type": "dblp", "snapshot": f"dblp-{snap}",
                 "artifact_doi": ARTIFACT_DOI.format(snap=snap), "license": "CC0-1.0",
                 "script": "datasets/scripts/fetch_dblp.py"}

    # Published checksum file (tiny). Write-once like every raw file.
    if not dslib.raw_is_current(md5_path):
        status, _, body = dslib.http_get(url + ".md5", max_bytes=4096, expect="text")
        if status != 200:
            raise dslib.FetchError(f"md5 fetch status {status}")
        dslib.log(f"{md5_path.name}: " + dslib.write_raw_once(
            md5_path, body, {**base_prov, "source_url": url + ".md5", "http_status": status}))
    published_md5 = md5_path.read_text(encoding="ascii").split()[0]

    if dslib.raw_is_current(target):
        dslib.log(f"{target.name}: skipped (present, sha256 matches sidecar)")
        print(target)
        return 0

    if args.full:
        server_size = parse_content_length(dslib.http_head(url))
        try:
            cap = full_download_cap(args.confirm_bytes, server_size, args.max_full_bytes)
        except ValueError as e:
            dslib.log(f"refusing --full: {e}")
            return 2
        target.parent.mkdir(parents=True, exist_ok=True)
        dslib.ensure_inside_datasets(target)
        tmp = target.with_name(target.name + ".partial")
        md5, sha = hashlib.md5(), hashlib.sha256()
        req = urllib.request.Request(url, headers={"User-Agent": dslib.USER_AGENT})
        try:
            with urllib.request.urlopen(req, timeout=120) as resp, open(tmp, "wb") as fh:
                size = stream_capped(resp, fh, cap, (md5, sha))
            if server_size is not None and size != server_size:
                raise dslib.FetchError(f"received {size} bytes, server reported {server_size}")
        except dslib.FetchError as e:
            tmp.unlink(missing_ok=True)
            dslib.log(f"{e}; partial download removed, nothing written")
            return 1
        except BaseException:
            tmp.unlink(missing_ok=True)
            raise
        if md5.hexdigest() != published_md5:
            dslib.log(f"MD5 mismatch: got {md5.hexdigest()}, published {published_md5}; leaving {tmp}")
            return 1
        if target.exists():
            tmp.unlink(missing_ok=True)
            raise dslib.RawImmutableError(f"{target} exists and does not match its sidecar; not overwriting")
        tmp.replace(target)
        dslib.write_sidecar(target, sha.hexdigest(), size, {
            **base_prov, "source_url": url, "md5": md5.hexdigest(), "md5_verified_against_published": True})
        print(target)
        return 0

    status, hdrs, body = dslib.http_get(url, max_bytes=max_bytes, byte_range=(0, max_bytes - 1),
                                        expect="gzip", timeout=120)
    if status != 206:
        raise dslib.FetchError(f"expected 206 Partial Content for bounded fetch, got {status}")
    prov = {**base_prov, "source_url": url, "http_status": status,
            "byte_range": [0, max_bytes - 1], "content_range": hdrs.get("content-range"),
            "upstream_md5_published": published_md5,
            "note": "Byte-range prefix of the published gzip. Not independently MD5-verifiable; "
                    "pinned by sha256 of the prefix bytes."}
    dslib.log(f"{target.name}: " + dslib.write_raw_once(target, body, prov))
    print(target)
    return 0


if __name__ == "__main__":
    sys.exit(main())
