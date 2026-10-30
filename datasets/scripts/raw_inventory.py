#!/usr/bin/env python3
"""List raw downloads under datasets/raw/<subdir>/ with verified checksums (read-only).

Owner: dataset-engineer. For every raw file that has a .prov.json sidecar, re-hash
the file, check it against the sidecar, and print a manifest `acquisitions` entry
(YAML subset accepted by minyaml.py). Exit 1 if any file does not match its sidecar.

--summary prints the directory-level integrity value used in the manifest for
multi-file acquisitions: file count, total bytes, and `inventory_sha256`, the
SHA-256 of the UTF-8 text made of one line "<sha256 hex>  <repo-relative path>\\n"
per file, sorted by path.

  python3 -I datasets/scripts/raw_inventory.py crossref/api-2026-10-27/works
  python3 -I datasets/scripts/raw_inventory.py opencitations/api-2026-10-28/references --summary
"""

from __future__ import annotations

import argparse
import hashlib
import json
import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
import dslib  # noqa: E402


def inventory(subdir: str) -> list[dict]:
    base = (dslib.RAW_DIR / subdir).resolve()
    if dslib.RAW_DIR.resolve() not in base.parents:
        raise ValueError(f"{subdir} is not below {dslib.RAW_DIR}")
    out = []
    for side in sorted(base.rglob("*.prov.json")):
        target = side.with_name(side.name.removesuffix(".prov.json"))
        if not target.is_file():
            continue
        prov = json.loads(side.read_text(encoding="utf-8"))
        digest = dslib.file_digest(target)
        out.append({"path": target.relative_to(dslib.DATASETS_DIR.parent).as_posix(),
                    "sha256": digest, "bytes": target.stat().st_size,
                    "retrieved_at": prov.get("retrieved_at"), "source_url": prov.get("source_url"),
                    "matches_sidecar": prov.get("sha256") == digest})
    return out


def summary(inv: list[dict]) -> dict:
    lines = "".join(f"{e['sha256']}  {e['path']}\n" for e in sorted(inv, key=lambda e: e["path"]))
    return {"files": len(inv), "bytes": sum(e["bytes"] for e in inv),
            "inventory_sha256": hashlib.sha256(lines.encode("utf-8")).hexdigest()}


def main(argv: list[str] | None = None) -> int:
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("subdir", help="directory below datasets/raw/, e.g. crossref/api-2026-10-27/works")
    ap.add_argument("--summary", action="store_true",
                    help="print file count, total bytes, and inventory_sha256")
    args = ap.parse_args(argv)
    inv = inventory(args.subdir)
    if args.summary:
        s = summary(inv)
        print(f"files={s['files']} bytes={s['bytes']} inventory_sha256={s['inventory_sha256']}")
    else:
        for e in inv:
            print(f"        - path: {e['path']}\n          committed: false\n"
                  f"          sha256: \"sha256:{e['sha256']}\"\n          bytes: {e['bytes']}\n"
                  f"          retrieved_at: \"{e['retrieved_at']}\"")
    bad = [e["path"] for e in inv if not e["matches_sidecar"]]
    for b in bad:
        dslib.log(f"MISMATCH: {b}")
    return 1 if bad else 0


if __name__ == "__main__":
    sys.exit(main())
