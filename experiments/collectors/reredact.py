#!/usr/bin/env python3
"""Supervised re-redaction of a raw run (human decision F4). Owner: experiment-engineer.

When publish_raw.py refuses a raw run because a leak survived (for example a host name typed into
a hand-written note, or an identifier no rule knew), the run is NOT edited. A HUMAN runs:

    python3 -I experiments/collectors/reredact.py --run-dir <output>/raw/<id>/<run> \\
        --reason "<why, without the leaked value>" [--redact-literal <value> ...] [--account-id <12 digits>]

It first verifies the source (G4): every file listed in the source's SHA256SUMS must exist and
match its sha256; a missing or changed file refuses with exit 3 before anything is written.
Then it writes a NEW raw run next to the source, <output>/raw/<id>/<run>-rr<N>/ (N = the next
free number; create-only), holding:
  - a redacted copy of every file of the source run (SHA256SUMS listed files and late files),
    produced with the current rules plus the supplied literals (the source's own copies are
    already redacted; this pass removes what survived), gzip-aware, under the same relative path;
  - the source's checksum files are not copied; the new run gets its own SHA256SUMS;
  - REREDACTION.json, the re-redaction note: the source run label; HMAC-SHA256 of the source's
    SHA256SUMS under the data-root key (source_sha256sums_hmac_sha256, so the chain can be
    verified with the key); the reason; the rules (keyed items only as HMAC); the literal HMACs
    (the source's recorded ones plus the new ones); the source's late files (present but not in
    its SHA256SUMS); and per file the HMAC of the source copy (source_hmac_sha256), the sha256 of
    the new copy and the replacement counts.
No plain hash of a source file or of the source's SHA256SUMS is written (G1): the source still
holds the leak, so a plain hash of it would be a brute-force oracle for the leaked value.
Nothing else is touched: not the originals, not the source run's copies, not its SHA256SUMS.
publish_raw.py publishes the new run only with --accept-reredacted, verifies the chain, and
lists the source as superseded (the source stays in the data root).

Never put host names, IP addresses, account IDs or other identifiers in notes written during a
run, or in --reason.

Exit codes: 0 written; 3 refused (source inside the repository, no or malformed SHA256SUMS, a
listed source file missing or changed, key missing, bad literal).
"""

from __future__ import annotations

import argparse
import json
import sys
from pathlib import Path
from typing import Any, Dict, List

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))
import publish_raw as P  # noqa: E402
import redact as R  # noqa: E402

REPO = HERE.parents[1]


def main(argv=None) -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--run-dir", required=True, help="the source raw run in the data root: <output>/raw/<id>/<run>")
    ap.add_argument("--reason", required=True, help="why (never the leaked value)")
    ap.add_argument("--redact-literal", action="append", default=[], help="extra literal (also $SCHOLARCHAIN_REDACT_LITERALS); recorded only as an HMAC")
    ap.add_argument("--account-id", action="append", default=[], help="account ID to redact; recorded only as an HMAC")
    a = ap.parse_args(argv)
    src = Path(a.run_dir).resolve()
    repo = REPO.resolve()
    if src == repo or repo in src.parents or "originals" in src.parts:
        print("reredact: REFUSED: the source must be a raw run in the data root (not the repository, not originals/)", file=sys.stderr)
        return 3
    if not (src / "SHA256SUMS").is_file():
        print("reredact: REFUSED: the source run has no SHA256SUMS", file=sys.stderr)
        return 3
    if (src / P.REREDACTION).is_file():
        print("reredact: REFUSED: the source is itself a re-redacted run; re-redact its source with all literals instead", file=sys.stderr)
        return 3
    try:
        sums = P.read_sums(src / "SHA256SUMS")
        key = R.load_key(P.key_for(src), create=False)
        rules = R.default_rules(a.account_id, repo, a.redact_literal, key)
    except (P.SumsError, R.KeyProblem, R.LiteralError) as e:
        print(f"reredact: REFUSED: {e}", file=sys.stderr)
        return 3
    # G4: the source must still be what its SHA256SUMS says, before anything is written.
    bad = [rel for rel, h in sorted(sums.items()) if not (src / rel).is_file() or P.sha(src / rel) != h]
    if bad:
        print(f"reredact: REFUSED: {len(bad)} file(s) listed in the source's SHA256SUMS are missing or changed "
              f"({', '.join(bad[:10])}{' ...' if len(bad) > 10 else ''}); nothing was written", file=sys.stderr)
        return 3
    sources = sorted(x for x in src.rglob("*") if x.is_file())
    for p in sources:
        if not P.confined(src, p.relative_to(src).as_posix()):
            print("reredact: REFUSED: a file of the source resolves outside it (symlink?); nothing was written", file=sys.stderr)
            return 3
    late = sorted(p.relative_to(src).as_posix() for p in sources if p.relative_to(src).as_posix() not in sums
                  and p.relative_to(src).as_posix() not in P.OWN)
    # G1: the source's own records (redaction-manifest.json: redacted_sha256) hold plain sha256
    # values of the source copies, which still contain the leak. Any 64-hex value equal to the
    # sha256 of a source file is replaced by its HMAC in every new copy.
    source_hashes = {P.sha(p) for p in sources if p.relative_to(src).as_posix() not in P.OWN}
    # H4: either case (a record may print the digest in upper case).
    hex64 = R.re.compile(r"(?<![0-9A-Fa-f])([0-9A-Fa-f]{64})(?![0-9A-Fa-f])")

    def _ref(m: "R.re.Match[str]") -> str:
        v = m.group(1).lower()
        return "hmac-sha256:" + R.hmac_hex(key, v) if v in source_hashes else m.group(1)

    rules = rules + [("source-hash-ref", hex64, _ref)]
    n = 1
    while (src.parent / f"{src.name}-rr{n}").exists():
        n += 1
    dst = src.parent / f"{src.name}-rr{n}"
    dst.mkdir()
    files: List[Dict[str, Any]] = []
    for p in sources:
        rel = p.relative_to(src).as_posix()
        if rel in P.OWN:
            continue
        drel = R.redact_text(rel, rules)  # a run ID or other redacted item in a path segment, too
        if not P.confined(dst, drel):
            print("reredact: REFUSED: a redacted path would leave the new run", file=sys.stderr)
            return 3
        entry = R.redact_file(p, dst / drel, rules, key)
        files.append({"path": drel, "source_hmac_sha256": entry["hmac_sha256_original"], "new_sha256": entry["redacted_sha256"],
                      "replacements": entry["replacements"], "gzip": entry["gzip"], "late_in_source": rel in late})
    literals = sorted(set(P.recorded_literals(src)) | set(R.literal_hashes(rules)))
    note = {
        "kind": "supervised re-redaction (F4)",
        "source_run": src.name,
        "source_label": f"{src.parent.name}/{src.name}",
        "source_sha256sums_hmac_sha256": R.hmac_file(key, src / "SHA256SUMS"),
        "source_verified": f"all {len(sums)} files listed in the source's SHA256SUMS matched before re-redaction",
        "source_late_files": sorted(R.redact_text(x, rules) for x in late),
        "reason": R.redact_text(a.reason, rules),
        "rules_version": R.RULES_VERSION,
        "rules": R.describe_rules(rules),
        "literals_hmac_sha256": literals,
        "files": files,
        "hashes": "source files and the source SHA256SUMS only as HMAC-SHA256 under the data-root key (G1)",
        "untouched": "the originals, the source run's copies and its SHA256SUMS were not changed",
    }
    with open(dst / P.REREDACTION, "x", encoding="utf-8") as f:
        json.dump(note, f, indent=2, sort_keys=True)
        f.write("\n")
    lines = [f"{P.sha(x)}  {x.relative_to(dst).as_posix()}" for x in sorted(y for y in dst.rglob("*") if y.is_file())]
    with open(dst / "SHA256SUMS", "x", encoding="utf-8") as f:
        f.write("\n".join(lines) + "\n")
    total = sum(sum(e["replacements"].values()) for e in files)
    print(f"reredact: wrote {src.parent.name}/{dst.name} ({len(files)} files, {total} replacements, {len(late)} late in source); "
          f"publish it with publish_raw.py --accept-reredacted")
    return 0


if __name__ == "__main__":
    sys.exit(main())
