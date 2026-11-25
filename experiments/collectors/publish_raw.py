#!/usr/bin/env python3
"""Publish raw runs from the runner's data root into the repository, AFTER the run window.
Owner: experiment-engineer.

Human decision (no-commit window, option i): no commit between the image build and the end of the
whole run window (A, B, D1, D2, F, H, the teardown and the drift check). During the window every
raw run lives in the data root:
    <data root>/experiments/<id>/<stamp>/output/raw/<id>/<run>/
After the drift check, the HUMAN runs, once:
    python3 -I experiments/collectors/publish_raw.py --output <data root>/experiments/<id>/<stamp>/output [--output ...]
and then commits experiments/results/raw/ in ONE commit.

Per raw run it:
  1. reads SHA256SUMS (written by the collector when the run ended) strictly: every line must be
     "<64 hex>  <relative path>"; a malformed line, an absolute path, a `..` segment or a path
     that resolves outside the run refuses the publish (F5); then every listed file must exist
     and match;
  2. lists files added after SHA256SUMS (hand-written notes, a redacted apply-error.txt) as late
     files, hashes them now, and records them in SHA256SUMS.late;
  3. scans every file, line by line (gzip decompressed), INCLUDING SHA256SUMS itself, and every
     relative file name, with the redaction rules of experiments/collectors/redact.py (extra
     literals, ARN, account literal, account-in-name, AWS host, private host, IPv4, repository
     path, home-directory user name, local user name); any hit refuses the WHOLE publish and is
     reported as <file>:<line>: rule <name> (or <file>: name: rule <name>), never the matched
     text; a file that cannot be read also refuses (no file is skipped);
  4. checks the literals with the data-root HMAC key (F2): the key is
     <data root>/.scholarchain-redaction.key (or $SCHOLARCHAIN_REDACTION_KEY_FILE), mode 600; a
     missing key, or one with looser permissions, refuses with exit 3. A run whose redaction
     records list literal HMACs is refused unless the same literals are supplied
     (--redact-literal or $SCHOLARCHAIN_REDACT_LITERALS), compared as HMAC-SHA256 under that key;
     a run whose run-meta.json sets parameters.require_redact_literal (A and B) is refused when
     its records list zero literals;
  5. refuses any destination path that `git check-ignore` matches (F3: an ignored file would be
     left out of the one commit without anyone noticing), naming the path and the ignore rule's
     source; read-only git, run from the repository top level; any git failure refuses
     (fail closed). A path whose last matching pattern is a negation ("!x") is not ignored and is
     not counted (G3);
  6. handles re-redacted runs (F4, experiments/collectors/reredact.py): a run holding
     REREDACTION.json is published only with --accept-reredacted; then its chain is verified
     (HMAC-SHA256 of the source run's SHA256SUMS under the data-root key equals the value in
     REREDACTION.json; a missing key refuses) and the source run it supersedes is not copied
     (listed as superseded). Without the flag both are refused;
  7. refuses a run whose redaction records (redaction-manifest.json, REREDACTION.json,
     *.redaction.json) still carry a plain hash of an unredacted original (original_sha256,
     source_sha256, source_sha256sums_sha256; G1). The leak scan's original-hash-ref rule also
     refuses a plain manifestSha256 / --*-manifest-sha256 value that was not replaced by its HMAC,
     and the run-id-ref, decision-id-ref, chain-report, config-hash, checksum-listing and
     answer-hash rules refuse any such digest left unkeyed (G1 rounds 2 and 3). Then the HEX
     CHECK: every hex string of 32 or more characters (either case, file contents and file names,
     gzip decompressed) must be allowed by experiments/collectors/hex_allowlist.py (the one
     reviewed allowlist). Anything else refuses. ACCEPTING ONE VALUE (J2): an acceptance covers
     one value at one place in one run, identified by the run (<id>/<run>), the path relative to
     the run root, the position (line:<n>, line:<n>:<JSON path>, json:<JSON path>, or name), and
     HMAC-SHA256 of the value under the data-root key; the count is required and must equal the
     number of matches. A path or position that itself holds a hex run is given as its HMAC. The
     refusal prints the exact object to copy (never the value), for example
        --accept-hex '{"count": 1, "hmac": "<64 hex>", "path": "notes.json", "pos": "json:$.mystery", "run": "<id>/<run>"}'
     or one such object per line in a file passed with --accept-hex-file (outside the repository).
     An acceptance that matches no finding, or a different number of findings, refuses. Accepted
     values are recorded in the published run as PUBLISH-HEX-ACCEPTED.txt (run, path, position,
     value HMAC, count; never the value);
  8. copies each run into a temporary sibling directory next to its destination
     (experiments/results/raw/<id>/.publish-tmp-<run>-<hex>/), create-only, re-verifies every
     copied file against the hashes, and only then renames it atomically to
     experiments/results/raw/<id>/<run>/ (refused if that exists; never overwritten). If the
     verification fails, or any exception (OSError, KeyboardInterrupt, ...) interrupts the copy,
     the temporary directory (never a published result) is removed, the runs already published
     in this call are listed, and it exits 3 (a KeyboardInterrupt is re-raised after the cleanup).
     A leftover .publish-tmp-* directory from an earlier, killed publish refuses the next publish
     until a human has inspected and removed it (G2). Just before the rename the hex check runs
     again on the COMPLETE temporary copy, including SHA256SUMS.late and PUBLISH-HEX-ACCEPTED.txt
     that this program wrote (J5); a failure removes the temporary copy and exits 3.
Check mode for derived folders, before the publish commit (G1 round 3):
    python3 -I experiments/collectors/publish_raw.py --check-derived experiments/results/derived [--raw-root experiments/results/raw]
runs the same hex check on every derived file; a "sha256" in summary.json, provenance.json or a
reproduction-*.json must equal the sha256 of a published raw or derived file. Exit 3 on any
finding (printed without the value); it copies nothing.
Published files never hold a plain hash of an unredacted original: SHA256SUMS, SHA256SUMS.late
and redacted_sha256 hash the published (redacted) bytes themselves.
Unredacted originals (.../output/originals/) are never read or copied. Nothing is committed: the
human reviews `git status` and commits.

Exit codes: 0 published; 2 usage; 3 refused (hash mismatch, malformed or escaping SHA256SUMS,
leak found, plain original hash in a record, ignored destination, key missing, target exists,
leftover temporary copy, bad path, copy interrupted).
"""

from __future__ import annotations

import argparse
import gzip
import hashlib
import json
import os
import re
import secrets
import shutil
import subprocess
import sys
from pathlib import Path
from typing import Any, Dict, List, Optional, Tuple

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))
import hex_allowlist as HA  # noqa: E402
import redact as R  # noqa: E402

REPO = HERE.parents[1]
PUBLISHED = REPO / "experiments" / "results" / "raw"
SUMS_LINE = re.compile(r"^([0-9a-f]{64})  (.+)$")
REREDACTION = "REREDACTION.json"
HEX_ACCEPTED = "PUBLISH-HEX-ACCEPTED.txt"
OWN = ("SHA256SUMS", "SHA256SUMS.late", HEX_ACCEPTED)


class SumsError(ValueError):
    pass


def sha(p: Path) -> str:
    h = hashlib.sha256()
    with open(p, "rb") as f:
        for chunk in iter(lambda: f.read(1 << 20), b""):
            h.update(chunk)
    return h.hexdigest()


def confined(run: Path, rel: str) -> bool:
    """rel is a plain relative path that stays inside run (no absolute path, no `..`, no
    backslash, no empty or `.` segment), also after resolving symlinks."""
    if not rel or rel.startswith("/") or "\\" in rel or "\x00" in rel:
        return False
    parts = rel.split("/")
    if any(x in ("", ".", "..") for x in parts):
        return False
    base = run.resolve()
    d = (base / rel).resolve()
    return d != base and base in d.parents


def read_sums(p: Path) -> Dict[str, str]:
    """Strict SHA256SUMS reader: '<64 hex>  <relative path>' per line, every path confined to the
    run, no duplicates. Anything else raises SumsError (the caller refuses with exit 3)."""
    out: Dict[str, str] = {}
    run = p.parent
    for n, line in enumerate(p.read_text(encoding="utf-8").split("\n"), start=1):
        if line == "":
            continue
        m = SUMS_LINE.match(line)
        if not m:
            raise SumsError(f"SHA256SUMS line {n} is malformed")
        h, rel = m.group(1), m.group(2)
        if not confined(run, rel):
            raise SumsError(f"SHA256SUMS line {n} names a path outside the run (absolute, `..`, or escaping)")
        if rel in out or rel in OWN:
            raise SumsError(f"SHA256SUMS line {n} repeats a path or lists a checksum file")
        out[rel] = h
    return out


def _lines(p: Path):
    with open(p, "rb") as f:
        is_gz = f.read(2) == b"\x1f\x8b"
    opener = gzip.open if is_gz else open
    with opener(p, "rb") as f:
        for n, b in enumerate(f, start=1):
            yield n, b.decode("utf-8", "surrogateescape")


def scan_text(text: str, rules: List[R.Rule]) -> List[str]:
    return [R.kind(name) for name, pat, _ in rules if pat.search(text)]


def scan(p: Path, rules: List[R.Rule]) -> List[Tuple[int, str]]:
    """(line number, rule kind) for every rule that matches a line. The matched text is never
    returned or printed. A file that cannot be read raises, and the caller refuses the publish:
    no file is ever skipped silently."""
    hits: List[Tuple[int, str]] = []
    for n, line in _lines(p):
        for k in scan_text(line, rules):
            hits.append((n, k))
    return hits


def requires_literal(run: Path) -> bool:
    """True when the run's own run-meta.json (a copy of the approved manifest's parameters) sets
    require_redact_literal (A and B). An unreadable run-meta.json is treated as requiring it."""
    p = run / "run-meta.json"
    if not p.is_file():
        return False
    try:
        return (json.loads(p.read_text(encoding="utf-8")).get("parameters") or {}).get("require_redact_literal") is True
    except ValueError:
        return True


def recorded_literals(run: Path) -> List[str]:
    """HMACs of every extra literal the run says it redacted (redaction-manifest.json, any
    <file>.redaction.json written by the redact CLI, and REREDACTION.json)."""
    out = set()
    for p in [run / "redaction-manifest.json", run / REREDACTION, *run.rglob("*.redaction.json")]:
        if p.is_file():
            try:
                out.update(json.loads(p.read_text(encoding="utf-8")).get("literals_hmac_sha256") or [])
            except ValueError:
                pass  # an unreadable record is caught by the hash and leak checks
    return sorted(out)


def runs_under(output: Path) -> List[Path]:
    raw = output / "raw"
    return sorted(d for d in raw.glob("*/*") if d.is_dir())


def key_for(run: Path) -> Path:
    """The key of the data root the run lives in: run = <output>/raw/<id>/<run>."""
    return R.key_path_for(str(run.parents[2]) if len(run.parents) > 2 else None)


def git_ignored(dest_paths: List[Path]) -> Tuple[Optional[str], List[Tuple[str, str]]]:
    """(error, [(path relative to the top level, ignore source:line:pattern)]). Read-only git, run
    from the top level of the repository that holds the destination. An error is fail-closed."""
    if not dest_paths:
        return None, []
    probe = dest_paths[0].parent
    while not probe.exists():
        probe = probe.parent
    try:
        top = subprocess.run(["git", "-C", str(probe), "rev-parse", "--show-toplevel"], capture_output=True, text=True, timeout=30)
        if top.returncode != 0 or not top.stdout.strip():
            return "the destination is not inside a git work tree (git rev-parse failed)", []
        root = Path(top.stdout.strip()).resolve()
        rels = []
        for d in dest_paths:
            try:
                rels.append(d.resolve().relative_to(root).as_posix())
            except ValueError:
                return "a destination path is outside the repository work tree", []
        p = subprocess.run(["git", "-C", str(root), "check-ignore", "-v", "-z", "--no-index", "--stdin"],
                           input="\0".join(rels) + "\0", capture_output=True, text=True, timeout=120)
    except (OSError, subprocess.TimeoutExpired) as e:
        return f"git check-ignore failed ({type(e).__name__})", []
    if p.returncode == 1:
        return None, []
    if p.returncode != 0:
        return f"git check-ignore exited {p.returncode}", []
    f = p.stdout.split("\0")
    rules = R.default_rules([], REPO)
    hits = []
    for i in range(0, len(f) - 3, 4):  # source, line, pattern, path
        src, ln, pat, path = f[i], f[i + 1], f[i + 2], f[i + 3]
        # G3: with -v, git also prints paths whose LAST matching pattern is a negation ("!x"):
        # those are NOT ignored. Every other printed path is ignored.
        if pat and not pat.startswith("!"):
            hits.append((path, f"{R.redact_text(src, rules)}:{ln}:{pat}"))
    return None, hits


def plain_hash_fields(run: Path) -> List[str]:
    """G1: redaction records that still carry a plain hash of an unredacted original
    (original_sha256, source_sha256, source_sha256sums_sha256), as '<file>: <field>'."""
    found: List[str] = []

    def walk(o, rel):
        if isinstance(o, dict):
            for k, v in o.items():
                if k in R.FORBIDDEN_PLAIN_FIELDS:
                    found.append(f"{rel}: {k}")
                walk(v, rel)
        elif isinstance(o, list):
            for x in o:
                walk(x, rel)

    for p in sorted([run / "redaction-manifest.json", run / REREDACTION, *run.rglob("*.redaction.json")]):
        if p.is_file():
            try:
                walk(json.loads(p.read_text(encoding="utf-8")), p.relative_to(run).as_posix())
            except ValueError:
                found.append(f"{p.relative_to(run).as_posix()}: unreadable redaction record")
    return found


def main(argv=None) -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--output", action="append", default=[], help="a runner output dir: <data root>/experiments/<id>/<stamp>/output")
    ap.add_argument("--run-dir", action="append", default=[], help="a single raw run dir: .../output/raw/<id>/<run>")
    ap.add_argument("--account-id", action="append", default=[], help="literal account ID to scan for (never printed)")
    ap.add_argument("--redact-literal", action="append", default=[],
                    help="extra literal the runs redacted (repeatable; also $SCHOLARCHAIN_REDACT_LITERALS); the leak scan checks for it, "
                         "and a run that recorded literals is refused unless the same literals are supplied")
    ap.add_argument("--accept-reredacted", action="store_true",
                    help="publish runs that hold REREDACTION.json (supervised re-redaction, reredact.py) in place of the runs they supersede")
    ap.add_argument("--accept-hex", action="append", default=[], metavar="JSON",
                    help="accept ONE reviewed hex value at ONE place in ONE run: the JSON object a refusal prints, "
                         "'{\"count\": N, \"hmac\": \"<HMAC of the value>\", \"path\": \"<path in the run>\", \"pos\": \"<line or JSON path>\", "
                         "\"run\": \"<id>/<run>\"}'; count is required and must equal the number of matches; recorded in "
                         "PUBLISH-HEX-ACCEPTED.txt (no raw value)")
    ap.add_argument("--accept-hex-file", action="append", default=[], metavar="FILE",
                    help="a file with one --accept-hex JSON object per line (outside the repository)")
    ap.add_argument("--check-derived", action="append", default=[], metavar="DIR",
                    help="check mode: run the hex check on a derived folder (for example experiments/results/derived) "
                         "before the publish commit; exit 3 on any finding; nothing is copied")
    ap.add_argument("--raw-root", help="with --check-derived: the published raw root whose file hashes a derived "
                                       "file may list (default experiments/results/raw)")
    ap.add_argument("--dest-root", help=argparse.SUPPRESS)  # self-test only
    a = ap.parse_args(argv)
    if a.check_derived:
        return check_derived([Path(d).resolve() for d in a.check_derived], Path(a.raw_root).resolve() if a.raw_root else PUBLISHED)
    try:
        supplied = R.check_literals(list(a.redact_literal) + R.env_literals())
        accepts = parse_accepts(a.accept_hex, a.accept_hex_file)
    except (R.LiteralError, ValueError) as e:
        print(f"publish_raw: REFUSED: {e}", file=sys.stderr)
        return 3
    dest_root = Path(a.dest_root).resolve() if a.dest_root else PUBLISHED
    # G2: a leftover temporary copy means an earlier publish was interrupted; a human inspects it.
    leftovers = sorted(p for p in dest_root.glob("*/.publish-tmp-*")) if dest_root.is_dir() else []
    if leftovers:
        for p in leftovers:
            print(f"publish_raw: REFUSED: leftover temporary copy {p.parent.name}/{p.name} from an interrupted publish; "
                  f"inspect and remove it by hand (it was never a published result), then publish again", file=sys.stderr)
        return 3
    runs: List[Path] = [Path(r).resolve() for r in a.run_dir]
    for o in a.output:
        runs += runs_under(Path(o).resolve())
    if not runs:
        print("publish_raw: REFUSED: no raw run found (pass --output or --run-dir)", file=sys.stderr)
        return 2
    repo = REPO.resolve()
    public = HA.public_values(repo)
    rules = R.default_rules(a.account_id, repo, a.redact_literal, public_hex=public)  # same literal sources as `supplied`; no key needed to scan
    sums_rules = [r for r in rules if R.kind(r[0]) != "checksum-listing"]
    accepted_found: Dict[Path, List[Dict[str, Any]]] = {}  # run -> accepted records (no raw value)
    problems: List[str] = []
    keys: Dict[Path, bytes] = {}
    # Re-redacted runs and the runs they supersede (F4).
    superseded: Dict[Path, Path] = {}
    for run in runs:
        rr = run / REREDACTION
        if rr.is_file():
            label = f"{run.parent.name}/{run.name}"
            if not a.accept_reredacted:
                problems.append(f"{label}: a re-redacted run (REREDACTION.json); publish it only with --accept-reredacted")
                continue
            try:
                doc = json.loads(rr.read_text(encoding="utf-8"))
                src = run.parent / str(doc["source_run"])
                if not confined(run.parent, str(doc["source_run"])) or "/" in str(doc["source_run"]):
                    raise ValueError("source_run")
                kp = key_for(run)
                if kp not in keys:
                    keys[kp] = R.load_key(kp, create=False)
                # G1: the chain is an HMAC of the source's SHA256SUMS under the data-root key.
                if not (src / "SHA256SUMS").is_file() or R.hmac_file(keys[kp], src / "SHA256SUMS") != doc["source_sha256sums_hmac_sha256"]:
                    problems.append(f"{label}: its source run's SHA256SUMS does not match REREDACTION.json (chain broken)")
                    continue
                superseded[src.resolve()] = run
            except R.KeyProblem as e:
                problems.append(f"{label}: {e}; the re-redaction chain cannot be verified (exit 3)")
            except (ValueError, KeyError, TypeError):
                problems.append(f"{label}: REREDACTION.json is unreadable or names no valid source run")
    plan: List[Tuple[Path, Path, Dict[str, str], Dict[str, str]]] = []
    for run in runs:
        if run.resolve() in superseded:
            continue  # its re-redacted copy is published instead (listed below)
        if run == repo or repo in run.parents:
            problems.append(f"{run.name}: source is inside the repository; publish reads only the data root")
            continue
        exp_id, name = run.parent.name, run.name
        label = f"{exp_id}/{name}"
        if "originals" in run.parts:
            problems.append(f"{label}: refusing a path under originals/")
            continue
        if (run / REREDACTION).is_file() and not a.accept_reredacted:
            continue  # already refused above
        sums_p = run / "SHA256SUMS"
        if not sums_p.is_file():
            problems.append(f"{label}: SHA256SUMS missing (the run did not finish its record)")
            continue
        try:
            sums = read_sums(sums_p)
        except (SumsError, UnicodeDecodeError) as e:
            problems.append(f"{label}: {e}")
            continue
        for rel, h in sums.items():
            f = run / rel
            if not f.is_file():
                problems.append(f"{label}: listed file missing: {rel}")
            elif sha(f) != h:
                problems.append(f"{label}: sha256 mismatch: {rel}")
        files = sorted(p for p in run.rglob("*") if p.is_file())
        late = {p.relative_to(run).as_posix(): sha(p) for p in files
                if p.relative_to(run).as_posix() not in OWN and p.relative_to(run).as_posix() not in sums}
        for rel in late:
            if not confined(run, rel):
                problems.append(f"{label}: a late file resolves outside the run (symlink?)")
        # G1: no plain hash of an unredacted original may be published.
        for item in plain_hash_fields(run):
            problems.append(f"{label}: redaction record carries a plain hash of an original ({item}); "
                            f"records must use hmac_sha256_original / source_hmac_sha256 (re-create the run's records with the current tools)")
        # Literals, checked as HMAC under the data-root key (F2).
        recorded = recorded_literals(run)
        if requires_literal(run) and not recorded:
            problems.append(f"{label}: this experiment requires a redaction literal (run-meta.json parameters.require_redact_literal) "
                            f"but its redaction records list zero literals; the round-4 export bucket may be unredacted")
        if recorded or supplied:
            try:
                kp = key_for(run)
                if kp not in keys:
                    keys[kp] = R.load_key(kp, create=False)
                supplied_hmac = {R.hmac_hex(keys[kp], s) for s in supplied}
                missing = [h for h in recorded if h not in supplied_hmac]
                if missing:
                    problems.append(f"{label}: the run redacted {len(missing)} extra literal(s) that were not supplied "
                                    f"(HMAC prefixes {', '.join(h[:12] for h in missing)}); pass the same --redact-literal values")
            except R.KeyProblem as e:
                problems.append(f"{label}: {e}; the literal records cannot be verified (exit 3). The key is "
                                f"<data root>/{R.KEY_NAME} or ${R.KEY_ENV}; there is no recovery if it is lost")
        # Leak scan: every file (SHA256SUMS included) and every file name. SHA256SUMS is our own
        # sha256sum-format list of the published bytes, so the checksum-listing rule (which finds
        # unkeyed digests such as H's checksums-run*.txt) does not apply to it.
        for p in files:
            rel = p.relative_to(run).as_posix()
            frules = sums_rules if rel in OWN else rules  # J4: only the run-root checksum files
            name_hits = scan_text(rel, rules)
            for k in name_hits:
                problems.append(f"{label}: possible leak in a file name (name withheld): rule {k}")
            shown = rel if not name_hits else "<name withheld>"
            try:
                hits = scan(p, frules)
            except Exception as e:  # corrupt gzip, zlib error, permission: refuse, never skip
                problems.append(f"{label}: cannot scan {shown} ({type(e).__name__}); refusing rather than skipping it")
                continue
            for line_no, rule in hits[:50]:
                problems.append(f"{label}: possible leak: {shown}:{line_no}: rule {rule}")  # never the matched text
            if len(hits) > 50:
                problems.append(f"{label}: possible leak: {shown}: {len(hits) - 50} more line/rule matches not listed")
        # Hex check (G1 rounds 2 and 3): every hex string of 32+ characters must be on the reviewed
        # allowlist (experiments/collectors/hex_allowlist.py) or accepted one value at a time.
        hp, recs = hex_problems(run, label, public, accepts, keys)
        problems += hp
        if recs:
            accepted_found[run] = recs
        dest = dest_root / exp_id / name
        if dest.exists():
            problems.append(f"{label}: target already exists in the repository; never overwritten")
        plan.append((run, dest, sums, late))
    # Ignored destinations (F3): an ignored file would silently miss the commit.
    dest_paths: List[Path] = []
    for run, dest, sums, late in plan:
        dest_paths.append(dest)
        dest_paths += [dest / rel for rel in list(sums) + list(late) + ["SHA256SUMS"]]
        if late:
            dest_paths.append(dest / "SHA256SUMS.late")
        if accepted_found.get(run):
            dest_paths.append(dest / HEX_ACCEPTED)
    if plan:
        err, ignored = git_ignored(dest_paths)
        if err:
            problems.append(f"cannot check .gitignore for the destinations: {err}; refusing (fail closed)")
        for path, source in ignored[:50]:
            problems.append(f"destination {path} is ignored by git ({source}); rename the file in a re-redacted copy or ask build-engineer about .gitignore")
        if len(ignored) > 50:
            problems.append(f"{len(ignored) - 50} more ignored destinations not listed")
    if problems:
        for pr in problems:
            print("publish_raw: REFUSED: " + pr, file=sys.stderr)
        print("publish_raw: nothing was copied", file=sys.stderr)
        return 3
    for src, rr in sorted(superseded.items()):
        print(f"publish_raw: superseded {src.parent.name}/{src.name} by its re-redacted copy {rr.name} (both stay in the data root)")
    published: List[str] = []

    def fail(msg: str) -> int:
        done = ", ".join(published) if published else "none"
        print(f"publish_raw: ERROR: {msg}; nothing published for it. Already published in this call (kept, verified): {done}. "
              f"Review `git status` before committing", file=sys.stderr)
        return 3

    for run, dest, sums, late in plan:
        dest.parent.mkdir(parents=True, exist_ok=True)
        tmp = dest.parent / f".publish-tmp-{dest.name}-{secrets.token_hex(3)}"
        tmp.mkdir()
        try:
            for rel in list(sums) + list(late) + ["SHA256SUMS"]:
                s, d = run / rel, tmp / rel
                d.parent.mkdir(parents=True, exist_ok=True)
                with open(s, "rb") as fs, open(d, "xb") as fd:
                    shutil.copyfileobj(fs, fd)
            if late:
                with open(tmp / "SHA256SUMS.late", "x", encoding="utf-8") as f:
                    f.write("".join(f"{h}  {rel}\n" for rel, h in sorted(late.items())))
            if accepted_found.get(run):
                with open(tmp / HEX_ACCEPTED, "x", encoding="utf-8") as f:
                    f.write("# hex values outside experiments/collectors/hex_allowlist.py, each accepted by a human with --accept-hex "
                            "(run, path in the run, position, HMAC of the value under the data-root key, count; never the value)\n")
                    f.write("".join(f"run={r_['run']}\tpath={r_['path']}\tpos={r_['pos']}\thmac={r_['hmac']}\tcount={r_['count']}\n"
                                    for r_ in sorted(accepted_found[run], key=lambda x: (x["path"], x["pos"], x["hmac"]))))
            bad = [rel for rel, h in {**sums, **late}.items() if sha(tmp / rel) != h]
            if bad or sha(tmp / "SHA256SUMS") != sha(run / "SHA256SUMS"):
                shutil.rmtree(tmp)  # our own temporary copy, never a published result
                return fail(f"copy verification failed for {exp_label(run)}")
            # J5: the hex check again, on the COMPLETE temporary copy (including SHA256SUMS.late and
            # PUBLISH-HEX-ACCEPTED.txt, which this program wrote), just before the rename.
            hp2, recs2 = hex_problems(tmp, exp_label(run), public, accepts, keys, key_run=run)
            if hp2 or sorted(map(_rec_key, recs2)) != sorted(map(_rec_key, accepted_found.get(run, []))):
                shutil.rmtree(tmp)
                for pr in hp2[:20]:
                    print("publish_raw: REFUSED: " + pr, file=sys.stderr)
                return fail(f"the hex check of the complete copy of {exp_label(run)} failed")
            if dest.exists():
                shutil.rmtree(tmp)
                return fail(f"{exp_label(run)} appeared at the destination during the copy; not overwritten")
            os.rename(tmp, dest)  # atomic on one filesystem: the run appears whole or not at all
        except BaseException as e:  # G2: OSError, KeyboardInterrupt, ...: never leave a partial copy
            if tmp.exists():
                shutil.rmtree(tmp, ignore_errors=True)
            code = fail(f"{type(e).__name__} while copying {exp_label(run)}; its temporary copy was removed")
            if isinstance(e, (KeyboardInterrupt, SystemExit)):
                raise
            return code
        shown = dest.relative_to(repo) if repo in dest.parents else Path(exp_label(run))
        published.append(exp_label(run))
        print(f"publish_raw: published {shown} ({len(sums)} files verified, {len(late)} late)")
    print("publish_raw: done; review `git status`, then commit experiments/results/raw/ in one commit")
    return 0


ACCEPT_KEYS = ("count", "hmac", "path", "pos", "run")


def parse_accepts(values: List[str], files: List[str]) -> Dict[Tuple[str, str, str, str], int]:
    """--accept-hex JSON objects (and --accept-hex-file lines) -> {(run, path, pos, hmac): count}.
    Each must have exactly the keys run, path, pos, hmac, count; count is an integer >= 1."""
    items: List[str] = list(values)
    for fp in files:
        p = Path(fp).resolve()
        if p == REPO.resolve() or REPO.resolve() in p.parents:
            raise ValueError("--accept-hex-file must be outside the repository")
        items += [ln for ln in p.read_text(encoding="utf-8").splitlines() if ln.strip() and not ln.lstrip().startswith("#")]
    out: Dict[Tuple[str, str, str, str], int] = {}
    for it in items:
        try:
            d = json.loads(it)
        except ValueError:
            raise ValueError("an --accept-hex value is not a JSON object (copy the one the refusal printed)")
        if not isinstance(d, dict) or sorted(d) != sorted(ACCEPT_KEYS):
            raise ValueError("an --accept-hex object needs exactly run, path, pos, hmac and count")
        if not isinstance(d["count"], int) or isinstance(d["count"], bool) or d["count"] < 1:
            raise ValueError("an --accept-hex count must be an integer of at least 1 (the number of matches the refusal stated)")
        if not re.fullmatch(r"[0-9a-f]{64}", str(d["hmac"])):
            raise ValueError("an --accept-hex hmac must be 64 lowercase hex (the value's HMAC, never the value)")
        k = (str(d["run"]), str(d["path"]), str(d["pos"]), str(d["hmac"]))
        if k in out:
            raise ValueError("the same --accept-hex place is given twice")
        out[k] = d["count"]
    return out


def safe_id(s: str, key: bytes) -> str:
    """A path or position as recorded: itself, or its HMAC when it holds a hex run or whitespace
    (so no raw hex from a file name or JSON key is ever printed or recorded)."""
    if HA.HEX_RUN.search(s) or re.search(r"\s", s):
        return "hmac-sha256:" + R.hmac_hex(key, "hex-accept-place:" + s)
    return s


def _rec_key(r: Dict[str, Any]) -> Tuple[str, str, str, str, int]:
    return (r["run"], r["path"], r["pos"], r["hmac"], r["count"])


def hex_problems(root: Path, label: str, public, accepts: Dict[Tuple[str, str, str, str], int], keys: Dict[Path, bytes],
                 key_run: Optional[Path] = None) -> Tuple[List[str], List[Dict[str, Any]]]:
    """(problems, accepted records) for one run directory (the source, or its complete temporary
    copy). Findings are grouped by (run, path, position, HMAC of the value); a group is accepted
    only by an acceptance with exactly that identity and exactly its count (J2)."""
    try:
        findings = HA.check_run(root, public)
    except Exception as e:  # unreadable file: refuse, never skip
        return [f"{label}: cannot run the hex check ({type(e).__name__}); refusing"], []
    mine = {k: c for k, c in accepts.items() if k[0] == label}
    if not findings and not mine:
        return [], []
    try:
        kp = key_for(key_run or root)
        if kp not in keys:
            keys[kp] = R.load_key(kp, create=False)
        key = keys[kp]
    except R.KeyProblem as e:
        return [f"{label}: {e}; hex findings cannot be identified (exit 3)"], []
    groups: Dict[Tuple[str, str, str, str], int] = {}
    lengths: Dict[Tuple[str, str, str, str], int] = {}
    for f_ in findings:
        ident = (label, safe_id(f_.rel, key), safe_id(f_.pos, key), R.hmac_hex(key, "hex-accept-value:" + f_.value.lower()))
        groups[ident] = groups.get(ident, 0) + 1
        lengths[ident] = f_.length
    problems: List[str] = []
    records: List[Dict[str, Any]] = []
    for ident, n in sorted(groups.items()):
        rec = {"count": n, "hmac": ident[3], "path": ident[1], "pos": ident[2], "run": ident[0]}
        if ident in mine:
            if mine[ident] == n:
                records.append(rec)
            else:
                problems.append(f"{label}: an --accept-hex for {ident[1]}:{ident[2]} states count {mine[ident]} but {n} value(s) match; refused")
        else:
            problems.append(f"{label}: hex string outside the allowlist at {ident[1]}:{ident[2]} ({lengths[ident]} characters, {n} match(es); "
                            f"the value is never printed). After review, accept exactly this one with: --accept-hex '{json.dumps(rec, sort_keys=True)}'")
    for ident in mine:
        if ident not in groups:
            problems.append(f"{label}: an --accept-hex for {ident[1]}:{ident[2]} matches no finding in this run; refused (stale or wrong run)")
    return problems, records


def check_derived(dirs: List[Path], raw_root: Path) -> int:
    """--check-derived: the hex check on derived folders before the publish commit. A derived
    summary, provenance or reproduction file may list the sha256 of published raw or derived files
    (checked against those files); everything else follows the raw-run allowlist forms."""
    hashes = HA.file_hashes(raw_root, *dirs)
    public = HA.public_values(REPO.resolve())
    bad = 0
    for d in dirs:
        if not d.is_dir():
            print(f"publish_raw: REFUSED (derived): {HA.safe_text(str(d.name))} is not a directory", file=sys.stderr)
            return 3
        try:
            findings = HA.check_run(d, public, mode="derived", byte_hashes=hashes)
        except Exception as e:
            print(f"publish_raw: REFUSED (derived): cannot run the hex check ({type(e).__name__})", file=sys.stderr)
            return 3
        for f_ in findings:
            bad += 1
            print(f"publish_raw: REFUSED (derived): {HA.safe_text(f_.rel)}:{HA.safe_text(f_.pos)}: {f_.length}-character hex outside "
                  f"the allowlist (never the value); fix the derivation, do not commit", file=sys.stderr)
    if bad:
        return 3
    print(f"publish_raw: derived hex check passed ({len(dirs)} folder(s))")
    return 0


def exp_label(run: Path) -> str:
    return f"{run.parent.name}/{run.name}"


if __name__ == "__main__":
    sys.exit(main())
