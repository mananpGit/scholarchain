#!/usr/bin/env python3
"""Print exact statistics for a bounded dblp gzip prefix (read-only, no network).

Owner: dataset-engineer. The numbers it prints are recorded verbatim in
datasets/dataset-manifest.yaml (dblp.prefix_statistics). They describe only the
prefix, not the full dump.

Definitions (also in the manifest):
  complete record  an element whose tag is one of dblp_xml.RECORD_TAGS, with both its
                   opening and closing tag inside the decompressed prefix. The record cut
                   off at the byte boundary has no closing tag and is not counted.
  work             a complete record whose tag is in WORK_TAGS: a single authored
                   publication. Excluded: `proceedings` (a volume container whose people are
                   editors, not authors), `www` and `person` (author homepage/person records,
                   not publications), and `data` (research data and artefact records, which
                   are not bibliographic works in the core Work sense).
  author count     number of <author> children. <editor> is not counted.

  python3 -I datasets/scripts/inspect_dblp_prefix.py \
      datasets/raw/dblp/dblp-2026-10-03/dblp-2026-10-03.xml.gz.bytes-0-33554431
"""

from __future__ import annotations

import collections
import re
import sys
import zlib
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
import dblp_xml  # noqa: E402
import dslib  # noqa: E402

WORK_TAGS = ("article", "inproceedings", "incollection", "book", "phdthesis", "mastersthesis")


def decompress_prefix(data: bytes) -> bytes:
    d = zlib.decompressobj(16 + zlib.MAX_WBITS)
    return d.decompress(data)


def prefix_stats(text: str) -> dict:
    recs = list(dblp_xml.iter_records(text))
    by_tag = collections.Counter(r.tag for r in recs)
    works = [r for r in recs if r.tag in WORK_TAGS]
    multi = [r for r in works if len(r.authors) >= 2]
    doctype = re.search(r"<!DOCTYPE\s+dblp\s+SYSTEM\s+\"([^\"]+)\"", text[:4096])
    return {
        "doctype_system_id": doctype.group(1) if doctype else None,
        "decompressed_chars": len(text),
        "complete_records": len(recs),
        "records_by_tag": {t: by_tag.get(t, 0) for t in dblp_xml.RECORD_TAGS},
        "work_tags": list(WORK_TAGS),
        "complete_works": len(works),
        "works_with_ge2_authors": len(multi),
        "works_with_ge2_authors_by_tag": {t: sum(1 for r in multi if r.tag == t) for t in WORK_TAGS},
        "works_with_zero_authors": sum(1 for r in works if not r.authors),
        "records_with_doi": sum(1 for r in recs if r.dois),
        "records_with_orcid": sum(1 for r in recs if any(o for _, o in r.people)),
        "first_key": recs[0].key if recs else None,
        "last_complete_key": recs[-1].key if recs else None,
        "trailing_chars_after_last_complete_record":
            len(text) - (recs[-1].offset + len(recs[-1].raw)) if recs else len(text),
    }


def main() -> int:
    if len(sys.argv) != 2:
        print(__doc__, file=sys.stderr)
        return 2
    path = Path(sys.argv[1])
    data = path.read_bytes()
    print(f"file={path.name} bytes={len(data)} sha256={dslib.sha256_bytes(data)}")
    st = prefix_stats(decompress_prefix(data).decode("latin-1"))
    for k, v in st.items():
        print(f"{k}: {v}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
