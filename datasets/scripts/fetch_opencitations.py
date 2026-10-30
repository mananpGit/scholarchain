#!/usr/bin/env python3
"""Bounded, idempotent OpenCitations Index acquisition (REST API v2, CC0 1.0).

Owner: dataset-engineer. License: "The data held in any of the OpenCitations
datasets are available under a Creative Commons public domain dedication (CC0)."
(https://opencitations.net/governance). See datasets/licenses/opencitations.md.

Anonymous access only. The API documents an optional access token; this script
does not use one. Rate limit stated by the API: 180 requests/minute per IP; the
script sleeps 0.4 s between requests.

Default: one GET /index/v2/references/doi:<doi> per DOI in the committed dblp
sample (43 DOIs), or per DOI in --doi-file. Each response is the list of outgoing
citations (references) of that work. Hard cap: 100 DOIs per run; 4 MiB per
response. Only references (outgoing) are fetched: incoming /citations/ lists are
unbounded for highly cited works.

Full corpus: the OpenCitations Index CSV dump (figshare doi 10.6084/m9.figshare.24356626,
about 36 GB zipped / 250 GB uncompressed per download.opencitations.net) is NOT
automated. --full prints instructions and exits 3.

Idempotence: an existing raw response whose sha256 matches its sidecar is never
re-fetched or rewritten.

  python3 -I datasets/scripts/fetch_opencitations.py
  python3 -I datasets/scripts/fetch_opencitations.py --doi-file my-dois.txt --max-dois 20
"""

from __future__ import annotations

import argparse
import json
import sys
import time
import urllib.parse
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
import dslib  # noqa: E402

API = "https://api.opencitations.net/index/v2/references/doi:"
DEFAULT_LABEL = "api-2026-10-28"
HARD_CAP = 100
MAX_RESPONSE_BYTES = 4 * 2**20
SLEEP_SECONDS = 0.4


def raw_path(label: str, doi: str) -> Path:
    return dslib.RAW_DIR / "opencitations" / label / "references" / (doi.replace("/", "_") + ".json")


def dois_from_dblp_sample() -> list[str]:
    import dblp_xml
    path = dslib.SAMPLES_DIR / "dblp" / "dblp-sample.xml"
    recs = dblp_xml.iter_records(path.read_bytes().decode("latin-1"))
    return sorted({d for r in recs for d in r.dois})


def main(argv: list[str] | None = None) -> int:
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--label", default=DEFAULT_LABEL)
    ap.add_argument("--doi-file")
    ap.add_argument("--max-dois", type=int, default=60)
    ap.add_argument("--full", action="store_true")
    args = ap.parse_args(argv)
    if args.full:
        print("The OpenCitations Index full dump (CSV, figshare doi 10.6084/m9.figshare.24356626, "
              "94 zip files, about 36 GB zipped) is not automated here. A human must approve the "
              "size and fetch it into datasets/raw/opencitations/<release>/, then record it in the manifest.")
        return 3
    if not (0 < args.max_dois <= HARD_CAP):
        dslib.log(f"--max-dois must be in 1..{HARD_CAP}")
        return 2
    if args.doi_file:
        dois = sorted({d for d in (dslib.normalize_doi(x) for x in
                                   Path(args.doi_file).read_text(encoding="utf-8").split()) if d})
    else:
        dois = dois_from_dblp_sample()
    if len(dois) > args.max_dois:
        dslib.log(f"{len(dois)} DOIs exceeds --max-dois {args.max_dois}; refusing (raise the cap explicitly)")
        return 2
    for doi in dois:
        target = raw_path(args.label, doi)
        if dslib.raw_is_current(target):
            dslib.log(f"{target.name}: skipped")
            continue
        url = API + urllib.parse.quote(doi, safe="/()")
        status, _, body = dslib.http_get(url, max_bytes=MAX_RESPONSE_BYTES, expect="json")
        if status != 200:
            raise dslib.FetchError(f"OpenCitations status {status} for {doi}")
        rows = json.loads(body)
        if not isinstance(rows, list):
            raise dslib.FetchError(f"unexpected OpenCitations payload for {doi}: {body[:200]!r}")
        dslib.log(f"{target.name}: " + dslib.write_raw_once(target, body, {
            "dataset_id": "opencitations", "source_type": "opencitations", "license": "CC0-1.0",
            "source_url": url, "http_status": status, "doi": doi, "row_count": len(rows),
            "api": "OpenCitations Index API v2", "script": "datasets/scripts/fetch_opencitations.py"}))
        time.sleep(SLEEP_SECONDS)
    return 0


if __name__ == "__main__":
    sys.exit(main())
