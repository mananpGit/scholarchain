#!/usr/bin/env python3
"""Bounded, idempotent Crossref REST API acquisition (per-DOI lookups).

Owner: dataset-engineer. Terms: Crossref states that almost none of its
metadata is subject to copyright and that it may be used for any purpose;
abstracts can be publisher-copyrighted. Raw responses are kept locally (not
committed); the committed sample drops abstracts. See datasets/licenses/crossref.md.

Anonymous access only. Optional env var SCHOLARCHAIN_CONTACT_EMAIL is sent as
`mailto` (Crossref polite pool) and is redacted from provenance.

Default: look up the seeded DOI subset that build_samples.py selects from the
DOIs shared by the committed dblp and OpenAlex samples (10 DOIs), or the DOIs in
--doi-file. Hard cap: 100 DOIs per run.

Full corpus: the Crossref annual Public Data File (about 200 GB, distributed by
torrent) is NOT automated. --full prints instructions and exits 3.

  python3 -I datasets/scripts/fetch_crossref.py
  python3 -I datasets/scripts/fetch_crossref.py --doi-file my-dois.txt --max-dois 20
"""

from __future__ import annotations

import argparse
import sys
import time
import urllib.parse
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
import dslib  # noqa: E402

API = "https://api.crossref.org/works/"
DEFAULT_LABEL = "api-2026-10-27"
HARD_CAP = 100


def main(argv: list[str] | None = None) -> int:
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--label", default=DEFAULT_LABEL)
    ap.add_argument("--doi-file")
    ap.add_argument("--max-dois", type=int, default=10)
    ap.add_argument("--full", action="store_true")
    args = ap.parse_args(argv)
    if args.full:
        print("Crossref full metadata is distributed as the annual Public Data File "
              "(https://www.crossref.org/learning/public-data-file/), about 200 GB by torrent. "
              "It is not automated here; a human must approve the size and fetch it into "
              "datasets/raw/crossref/<release>/ and then record it in the manifest.")
        return 3
    if not (0 < args.max_dois <= HARD_CAP):
        dslib.log(f"--max-dois must be in 1..{HARD_CAP}")
        return 2
    if args.doi_file:
        dois = sorted({d for d in (dslib.normalize_doi(x) for x in
                                   Path(args.doi_file).read_text(encoding="utf-8").split()) if d})
    else:
        import build_samples
        dois = build_samples.crossref_sample_dois()
    dois = dois[: args.max_dois]
    out_dir = dslib.RAW_DIR / "crossref" / args.label / "works"
    for doi in dois:
        target = out_dir / (doi.replace("/", "_") + ".json")
        if dslib.raw_is_current(target):
            dslib.log(f"{target.name}: skipped")
            continue
        q = urllib.parse.urlencode(dslib.optional_params("crossref"))
        url = API + urllib.parse.quote(doi, safe="/") + (f"?{q}" if q else "")
        status, _, body = dslib.http_get(url, max_bytes=8 * 2**20, expect="json")
        if status == 404:
            dslib.log(f"{doi}: not registered with Crossref (404); not stored")
            continue
        if status != 200:
            raise dslib.FetchError(f"Crossref status {status} for {doi}")
        dslib.log(f"{target.name}: " + dslib.write_raw_once(target, body, {
            "dataset_id": "crossref", "source_type": "crossref",
            "license": "LicenseRef-Crossref-Metadata-Terms", "source_url": url,
            "http_status": status, "doi": doi, "script": "datasets/scripts/fetch_crossref.py"}))
        time.sleep(0.2)
    return 0


if __name__ == "__main__":
    sys.exit(main())
