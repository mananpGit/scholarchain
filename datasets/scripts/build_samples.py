#!/usr/bin/env python3
"""Deterministic derivation of committed samples from raw downloads.

Owner: dataset-engineer.

Each stage reads only files under datasets/raw/ (never changing them) and writes
derived samples under datasets/samples/. A file is rewritten only when its bytes
change. Every random choice uses random.Random(SEED) over key-sorted candidates,
so the same raw input always gives byte-identical samples.

Stages, run in this order (each later stage reads the committed output of earlier ones):
  dblp      raw dblp prefix  -> samples/dblp/dblp-sample.xml
  openalex  raw API batches  -> samples/openalex/openalex-works-sample.jsonl
  crossref  raw API records  -> samples/crossref/crossref-works-sample.jsonl
  ror       raw API records  -> samples/ror/ror-organizations-sample.jsonl
  opencitations raw API references -> samples/opencitations/opencitations-references-sample.jsonl
  sums     all samples      -> samples/SHA256SUMS

Phase 4b stages (not part of `all`; they need the full dump or new raw labels):
  dblp-spread       full dblp dump (MD5 + SHA-256 verified while read)
                    -> samples/dblp/dblp-2026-10-03-spread-441.xml (+ .prov.json sidecar,
                       build-records/phase-04b/dblp-spread-counts.tsv). Bernoulli selection,
                       random.Random(441) draw per complete record in dump order, --rate (default 0.0015).
  enrichment-dois   prefix + spread DOIs -> build-records/phase-04b/{openalex,crossref}-request-dois.txt
                    (exit 3 and no lists when fewer than 20,000 distinct DOIs)
  enrichment-stats  raw OpenAlex/Crossref api-2026-11-05 -> build-records/phase-04b/enrichment-counts.tsv

  python3 -I datasets/scripts/build_samples.py all
  python3 -I datasets/scripts/build_samples.py dblp --stats
"""

from __future__ import annotations

import argparse
import collections
import json
import random
import re
import sys
import zlib
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
import dblp_xml  # noqa: E402
import dslib  # noqa: E402

SEED = 441
DBLP_SNAPSHOT = "dblp-2026-10-03"
DBLP_PREFIX_FILE = f"{DBLP_SNAPSHOT}.xml.gz.bytes-0-33554431"
OPENALEX_LABEL = "api-2026-10-27"
CROSSREF_LABEL = "api-2026-10-27"
ROR_LABEL = "api-2026-10-27"
OPENCITATIONS_LABEL = "api-2026-10-28"
OPENCITATIONS_FIELDS = ("oci", "citing", "cited", "creation", "timespan", "journal_sc", "author_sc")

# Stratum sizes for the dblp subset rule (documented in the manifest).
DBLP_STRATA = {"linkage": 14, "homonym_groups": 2, "homonym_variants_per_group": 3,
               "unicode": 3, "no_doi": 3, "no_people": 1, "prolific_author_records": 3}
CROSSREF_SAMPLE_SIZE = 10
ROR_SAMPLE_SIZE = 15

S = dslib.SAMPLES_DIR
DBLP_SAMPLE = S / "dblp" / "dblp-sample.xml"
OPENALEX_SAMPLE = S / "openalex" / "openalex-works-sample.jsonl"
CROSSREF_SAMPLE = S / "crossref" / "crossref-works-sample.jsonl"
ROR_SAMPLE = S / "ror" / "ror-organizations-sample.jsonl"
OPENCITATIONS_SAMPLE = S / "opencitations" / "opencitations-references-sample.jsonl"
SUMS = S / "SHA256SUMS"


# --------------------------------------------------------------------------- dblp

def load_dblp_pool() -> list[dblp_xml.DblpRecord]:
    path = dslib.RAW_DIR / "dblp" / DBLP_SNAPSHOT / DBLP_PREFIX_FILE
    if not dslib.raw_is_current(path):
        raise SystemExit(f"missing or unverified raw input {path}; run fetch_dblp.py first")
    text = zlib.decompressobj(16 + zlib.MAX_WBITS).decompress(path.read_bytes()).decode("latin-1")
    return list(dblp_xml.iter_records(text))


def _pick(rng: random.Random, cands: list[dblp_xml.DblpRecord], k: int,
          taken: set[str]) -> list[dblp_xml.DblpRecord]:
    cands = sorted((c for c in cands if c.key not in taken), key=lambda r: r.key)
    chosen = rng.sample(cands, min(k, len(cands)))
    taken.update(c.key for c in chosen)
    return chosen


def select_dblp(pool: list[dblp_xml.DblpRecord]) -> tuple[list[dblp_xml.DblpRecord], dict[str, list[str]]]:
    rng = random.Random(SEED)
    taken: set[str] = set()
    strata: dict[str, list[str]] = {}

    def has_orcid(r): return any(o for _, o in r.people)
    def non_ascii(r): return any(any(ord(c) > 127 for c in n) for n, _ in r.people)

    inproc = [r for r in pool if r.tag == "inproceedings"]

    # S1 linkage: DOI + >=2 authors + >=1 ORCID.
    s = _pick(rng, [r for r in inproc if r.dois and len(r.authors) >= 2 and has_orcid(r)],
              DBLP_STRATA["linkage"], taken)
    strata["linkage"] = [r.key for r in s]

    # S2 homonyms: base names that occur with >=2 distinct dblp disambiguation forms.
    forms: dict[str, dict[str, list[dblp_xml.DblpRecord]]] = collections.defaultdict(
        lambda: collections.defaultdict(list))
    for r in inproc:
        if not r.dois:
            continue
        for name, _ in r.authors:
            base, suffix = dblp_xml.split_homonym(name)
            forms[base][suffix or ""].append(r)
    groups = sorted(b for b, v in forms.items() if len(v) >= 2 and any(k for k in v))
    strata["homonym"] = []
    for base in rng.sample(groups, min(DBLP_STRATA["homonym_groups"], len(groups))):
        variants = sorted(forms[base])[: DBLP_STRATA["homonym_variants_per_group"]]
        for v in variants:
            got = _pick(rng, forms[base][v], 1, taken)
            strata["homonym"] += [r.key for r in got]

    # S3 unicode names, S4 no DOI, S5 no authors/editors.
    strata["unicode"] = [r.key for r in _pick(rng, [r for r in inproc if non_ascii(r)],
                                              DBLP_STRATA["unicode"], taken)]
    strata["no_doi"] = [r.key for r in _pick(
        rng, [r for r in pool if r.tag in ("inproceedings", "incollection") and not r.dois and r.authors],
        DBLP_STRATA["no_doi"], taken)]
    strata["no_people"] = [r.key for r in _pick(rng, [r for r in pool if not r.people and r.tag != "proceedings"],
                                                DBLP_STRATA["no_people"], taken)]

    # S6 prolific ORCID author: one author with >=3 DOI-bearing inproceedings in the pool.
    by_orcid: dict[str, list[dblp_xml.DblpRecord]] = collections.defaultdict(list)
    for r in inproc:
        if r.dois:
            for _, o in r.authors:
                if o:
                    by_orcid[o].append(r)
    prolific = sorted(o for o, rs in by_orcid.items() if len(rs) >= 3)
    strata["prolific_author"] = []
    if prolific:
        o = rng.choice(prolific)
        strata["prolific_author"] = [r.key for r in _pick(rng, by_orcid[o],
                                                          DBLP_STRATA["prolific_author_records"], taken)]

    # S7 one record of every other tag present in the pool.
    strata["type_coverage"] = []
    present = {r.tag for r in pool}
    chosen_tags = {r.tag for r in pool if r.key in taken}
    for tag in sorted(present - chosen_tags - {"proceedings"}):
        strata["type_coverage"] += [r.key for r in _pick(rng, [r for r in pool if r.tag == tag], 1, taken)]

    # S8 venue closure: proceedings records referenced via <crossref> by chosen records.
    by_key = {r.key: r for r in pool}
    strata["venue_closure"] = []
    for key in sorted(taken):
        ref = by_key[key].crossref
        if ref and ref in by_key and ref not in taken:
            taken.add(ref)
            strata["venue_closure"].append(ref)

    chosen = sorted((by_key[k] for k in taken), key=lambda r: r.offset)
    return chosen, strata


def build_dblp(stats: bool = False) -> None:
    pool = load_dblp_pool()
    chosen, strata = select_dblp(pool)
    header = ('<?xml version="1.0" encoding="ISO-8859-1"?>\n'
              '<!DOCTYPE dblp SYSTEM "dblp-2023-06-28.dtd">\n'
              f'<!-- ScholarChain derived sample of {DBLP_SNAPSHOT} (CC0 1.0, dblp team). '
              'Records are verbatim byte copies from the snapshot; see datasets/dataset-manifest.yaml. -->\n'
              '<dblp>\n')
    body = "\n".join(r.raw for r in chosen)
    data = (header + body + "\n</dblp>\n").encode("latin-1")
    dslib.log(f"{DBLP_SAMPLE.relative_to(dslib.DATASETS_DIR)}: {dslib.write_if_changed(DBLP_SAMPLE, data)} "
              f"({len(chosen)} records from pool of {len(pool)})")
    if stats:
        for name, keys in strata.items():
            print(f"{name}: {len(keys)} {keys}")


# --------------------------------------------------------------------------- dblp spread slice

DBLP_FULL_FILE = f"{DBLP_SNAPSHOT}.xml.gz"
DBLP_FULL = dslib.RAW_DIR / "dblp" / DBLP_SNAPSHOT / DBLP_FULL_FILE
# Bernoulli inclusion probability per complete record, drawn with random.Random(SEED) in dump order.
SPREAD_RATE = 0.0015
SPREAD_MIN_BYTES = 5 * 2**20
SPREAD_MAX_BYTES = 10 * 2**20
DBLP_SPREAD_SAMPLE = S / "dblp" / f"{DBLP_SNAPSHOT}-spread-{SEED}.xml"
PHASE04B = dslib.DATASETS_DIR / "build-records" / "phase-04b"
GZIP_READ_CHUNK = 8 << 20


def gzip_chunks(path: Path, hashers=()):
    """Yield decompressed bytes of a (possibly multi-member) gzip file; feed raw bytes to ``hashers``.

    Raises ValueError if the stream ends inside a gzip member (truncated file). zlib checks each
    member's CRC-32 and length trailer.
    """
    d = zlib.decompressobj(16 + zlib.MAX_WBITS)
    with open(path, "rb") as fh:
        for raw in iter(lambda: fh.read(GZIP_READ_CHUNK), b""):
            for h in hashers:
                h.update(raw)
            data = raw
            while data:
                out = d.decompress(data)
                if out:
                    yield out
                if d.eof and d.unused_data:
                    data = d.unused_data
                    d = zlib.decompressobj(16 + zlib.MAX_WBITS)
                else:
                    data = b""
    tail = d.flush()
    if tail:
        yield tail
    if not d.eof:
        raise ValueError(f"{path}: gzip stream ends inside a member (truncated)")


def select_spread(records, rate: float, seed: int = SEED):
    """Bernoulli selection over a record stream, spread over the whole dump.

    ``records`` yields ``(tag, raw, offset)`` in dump order. One ``random.Random(seed).random()``
    draw is made per record, in order; a record is kept when the draw is below ``rate``. The same
    input therefore always gives the same selection. Returns ``(chosen, stats)`` where ``chosen`` is
    a list of ``(tag, raw, offset)`` and ``stats`` counts every scanned record by tag, plus
    ``article`` records whose key starts with ``journals/``.
    """
    if not (0.0 < rate < 1.0):
        raise ValueError(f"rate must be in (0, 1), got {rate}")
    rng = random.Random(seed)
    by_tag: collections.Counter = collections.Counter()
    journals = 0
    chosen = []
    for tag, raw, offset in records:
        by_tag[tag] += 1
        if tag == "article" and dblp_xml.record_key(raw).startswith("journals/"):
            journals += 1
        if rng.random() < rate:
            chosen.append((tag, raw, offset))
    return chosen, {"records_by_tag": {t: by_tag.get(t, 0) for t in dblp_xml.RECORD_TAGS},
                    "complete_records": sum(by_tag.values()), "journal_articles": journals}


def published_md5(path: Path) -> str:
    md5_file = path.with_name(path.name + ".md5")
    return md5_file.read_text(encoding="ascii").split()[0].lower()


def slice_record_stats(recs: list[dblp_xml.DblpRecord]) -> dict:
    """Counts over parsed slice records; ORCID counts use <author> elements only, as requested."""
    by_tag = collections.Counter(r.tag for r in recs)
    return {
        "records_by_tag": {t: by_tag.get(t, 0) for t in dblp_xml.RECORD_TAGS},
        "journal_articles": sum(1 for r in recs if r.tag == "article" and r.key.startswith("journals/")),
        "records_with_doi": sum(1 for r in recs if r.dois),
        "distinct_dois": len({d for r in recs for d in r.dois}),
        "records_with_author_orcid": sum(1 for r in recs if any(o for _, o in r.authors)),
        "author_elements": sum(len(r.authors) for r in recs),
        "author_elements_with_orcid": sum(1 for r in recs for _, o in r.authors if o),
        "distinct_author_orcids": len({o for r in recs for _, o in r.authors if o}),
        "distinct_dois_failing_core_pattern": len({d for r in recs for d in r.dois if dslib.normalize_doi(d) != d}),
        "distinct_author_orcids_failing_check_digit": len({o for r in recs for _, o in r.authors
                                                           if o and not dslib.orcid_checksum_ok(o)}),
    }


def build_dblp_spread(rate: float = SPREAD_RATE) -> int:
    """Cut the seeded spread slice from the full, checksum-verified dblp dump.

    Reads the full gzip once: the raw bytes are hashed (MD5 against the published .md5 file and
    SHA-256 against the write-once .prov.json sidecar) while they are decompressed and scanned.
    Nothing is written unless both checksums match and the slice is 5..10 MiB.
    """
    import hashlib
    if not (DBLP_FULL.is_file() and dslib.sidecar_path(DBLP_FULL).is_file()):
        raise SystemExit(f"missing raw input {DBLP_FULL} or its sidecar")
    side = json.loads(dslib.sidecar_path(DBLP_FULL).read_text(encoding="utf-8"))
    md5, sha = hashlib.md5(), hashlib.sha256()
    scan = dblp_xml.StreamScan()
    chosen, full = select_spread(scan.records(gzip_chunks(DBLP_FULL, (md5, sha))), rate)
    want_md5 = published_md5(DBLP_FULL)
    if md5.hexdigest() != want_md5 or sha.hexdigest() != side.get("sha256"):
        dslib.log(f"checksum mismatch: md5 {md5.hexdigest()} (published {want_md5}), sha256 "
                  f"{sha.hexdigest()} (sidecar {side.get('sha256')}); nothing written")
        return 1
    doctype = re.search(r"<!DOCTYPE\s+dblp\s+SYSTEM\s+\"([^\"]+)\"", scan.head)
    recs, rejected = [], []
    for tag, raw, offset in chosen:
        try:
            recs.append(dblp_xml.parse_record(raw, offset))
        except Exception:  # unparseable record: counted and left out, never repaired
            rejected.append(dblp_xml.record_key(raw) or f"@{offset}")
    header = ('<?xml version="1.0" encoding="ISO-8859-1"?>\n'
              f'<!DOCTYPE dblp SYSTEM "{doctype.group(1) if doctype else "dblp.dtd"}">\n'
              f'<!-- ScholarChain spread slice of {DBLP_SNAPSHOT} (CC0 1.0, dblp team): records kept with '
              f'probability {rate} by random.Random({SEED}) in dump order. Records are verbatim byte copies; '
              'see datasets/dataset-manifest.yaml. -->\n<dblp>\n')
    data = (header + "\n".join(r.raw for r in recs) + "\n</dblp>\n").encode("latin-1")
    if not (SPREAD_MIN_BYTES <= len(data) <= SPREAD_MAX_BYTES):
        dslib.log(f"slice is {len(data)} bytes, outside {SPREAD_MIN_BYTES}..{SPREAD_MAX_BYTES}; "
                  "nothing written (adjust --rate)")
        return 1
    st = slice_record_stats(recs)
    deciles = [0] * 10
    for r in recs:
        deciles[min(9, r.offset * 10 // scan.total_chars)] += 1
    status = dslib.write_if_changed(DBLP_SPREAD_SAMPLE, data)
    rel = lambda p: p.relative_to(dslib.DATASETS_DIR.parent).as_posix()  # noqa: E731
    prov = {
        "dataset_id": "dblp", "source_type": "dblp", "license": "CC0-1.0",
        "stage": "build_samples.py dblp-spread", "script": "datasets/scripts/build_samples.py",
        "input_dataset_id": "dblp", "input_snapshot": DBLP_SNAPSHOT,
        "input_uri": rel(DBLP_FULL), "input_sha256": sha.hexdigest(), "input_md5": md5.hexdigest(),
        "input_md5_verified_against_published": True, "input_bytes": DBLP_FULL.stat().st_size,
        "input_decompressed_chars": scan.total_chars, "input_trailing_chars": scan.trailing_chars,
        "output_uri": rel(DBLP_SPREAD_SAMPLE), "file": DBLP_SPREAD_SAMPLE.name,
        "sha256": dslib.sha256_bytes(data), "bytes": len(data),
        "seed": SEED, "rate": rate, "method": "Bernoulli per complete record, random.Random(seed).random() < rate, dump order",
        "records_in": full["complete_records"], "records_selected": len(chosen),
        "records_out": len(recs), "records_rejected": len(rejected), "rejected_keys": rejected,
        "input_records_by_tag": full["records_by_tag"], "input_journal_articles": full["journal_articles"],
        "output": st, "output_offset_deciles": deciles,
        "built_on": dslib.utc_now_iso()[:10],
        **dslib.script_revision("datasets/scripts/build_samples.py"),
    }
    dslib.write_if_changed(dslib.sidecar_path(DBLP_SPREAD_SAMPLE),
                           (json.dumps(prov, indent=2, sort_keys=True) + "\n").encode("utf-8"))
    lines = ["tag\tfull_dump_records\tslice_records"]
    lines += [f"{t}\t{full['records_by_tag'][t]}\t{st['records_by_tag'][t]}" for t in dblp_xml.RECORD_TAGS]
    lines += [f"total\t{full['complete_records']}\t{len(recs)}",
              f"article_key_starts_journals/\t{full['journal_articles']}\t{st['journal_articles']}"]
    dslib.write_if_changed(PHASE04B / "dblp-spread-counts.tsv", ("\n".join(lines) + "\n").encode("utf-8"))
    dslib.log(f"{rel(DBLP_SPREAD_SAMPLE)}: {status} ({len(recs)} records, {len(rejected)} rejected, "
              f"{len(data)} bytes, from {full['complete_records']} records)")
    print(json.dumps({k: prov[k] for k in ("records_in", "records_selected", "records_out", "records_rejected",
                                           "bytes", "sha256", "input_md5", "input_sha256",
                                           "input_decompressed_chars", "input_records_by_tag",
                                           "input_journal_articles", "output", "output_offset_deciles")},
                     indent=1))
    return 0


def dblp_spread_records() -> list[dblp_xml.DblpRecord]:
    return list(dblp_xml.iter_records(DBLP_SPREAD_SAMPLE.read_bytes().decode("latin-1")))


# --------------------------------------------------------------------------- enrichment DOI list

ENRICH_TARGET_DOIS = 20000
ENRICH_MIN_POOL = 20000
CROSSREF_ENRICH_CAP = 5000
OPENALEX_DOI_LIST = PHASE04B / "openalex-request-dois.txt"
CROSSREF_DOI_LIST = PHASE04B / "crossref-request-dois.txt"


def select_enrichment_dois(slice_dois: set[str], prefix_dois: set[str], target: int = ENRICH_TARGET_DOIS,
                           seed: int = SEED) -> list[str]:
    """Seeded request list: every slice DOI (up to ``target``), then a seeded sample of prefix-only DOIs.

    The combined list is shuffled with the same ``random.Random(seed)``, so any leading part of the
    list (for example a per-run cap) is itself a uniform seeded subsample of the selection.
    """
    rng = random.Random(seed)
    from_slice = sorted(slice_dois)
    if len(from_slice) > target:
        from_slice = sorted(rng.sample(from_slice, target))
    rest = sorted(prefix_dois - slice_dois)
    chosen = from_slice + rng.sample(rest, min(target - len(from_slice), len(rest)))
    rng.shuffle(chosen)
    return chosen


def build_enrichment_dois() -> int:
    prefix = {d for r in load_dblp_pool() for d in r.dois}
    spread = {d for r in dblp_spread_records() for d in r.dois}
    union = prefix | spread
    counts = {"prefix_distinct_dois": len(prefix), "slice_distinct_dois": len(spread),
              "overlap": len(prefix & spread), "union_distinct_dois": len(union)}
    print(json.dumps(counts))
    if len(union) < ENRICH_MIN_POOL:
        dslib.log(f"only {len(union)} distinct DOIs (< {ENRICH_MIN_POOL}); enrichment stops here")
        return 3
    chosen = select_enrichment_dois(spread, prefix)
    oa_data = ("\n".join(chosen) + "\n").encode("ascii")
    cr_data = ("\n".join(chosen[:CROSSREF_ENRICH_CAP]) + "\n").encode("ascii")
    dslib.write_if_changed(OPENALEX_DOI_LIST, oa_data)
    dslib.write_if_changed(CROSSREF_DOI_LIST, cr_data)
    out = {"openalex_list": len(chosen), "openalex_list_from_slice": len(set(chosen) & spread),
           "crossref_list": min(CROSSREF_ENRICH_CAP, len(chosen))}
    rel = lambda p: p.relative_to(dslib.DATASETS_DIR.parent).as_posix()  # noqa: E731
    prefix_path = dslib.RAW_DIR / "dblp" / DBLP_SNAPSHOT / DBLP_PREFIX_FILE
    prov = {"stage": "build_samples.py enrichment-dois", "script": "datasets/scripts/build_samples.py",
            "seed": SEED, "target": ENRICH_TARGET_DOIS, "crossref_cap": CROSSREF_ENRICH_CAP,
            "method": "all slice DOIs, then random.Random(seed).sample of prefix-only DOIs (sorted), "
                      "then rng.shuffle of the combined list; crossref list = leading 5,000",
            "inputs": [{"uri": rel(prefix_path), "sha256": dslib.file_digest(prefix_path)},
                       {"uri": rel(DBLP_SPREAD_SAMPLE), "sha256": dslib.file_digest(DBLP_SPREAD_SAMPLE)}],
            "outputs": [{"uri": rel(OPENALEX_DOI_LIST), "sha256": dslib.sha256_bytes(oa_data), "records": len(chosen)},
                        {"uri": rel(CROSSREF_DOI_LIST), "sha256": dslib.sha256_bytes(cr_data),
                         "records": out["crossref_list"]}],
            "counts": {**counts, **out}, "records_rejected": 0,
            **dslib.script_revision("datasets/scripts/build_samples.py")}
    dslib.write_if_changed(PHASE04B / "enrichment-dois.prov.json",
                           (json.dumps(prov, indent=2, sort_keys=True) + "\n").encode("utf-8"))
    print(json.dumps(out))
    return 0


# --------------------------------------------------------------------------- enrichment statistics

ENRICH_LABEL = "api-2026-11-05"


def openalex_enrichment_stats(raw_dir: Path) -> dict:
    """Counts over every raw OpenAlex batch in ``raw_dir`` (abstracts read from the stored inverted index)."""
    requested, works = [], {}
    for f in sorted(p for p in raw_dir.glob("works-doi-*.json") if not p.name.endswith(".prov.json")):
        if not dslib.raw_is_current(f):
            raise SystemExit(f"unverified raw file {f}")
        requested += json.loads(dslib.sidecar_path(f).read_text(encoding="utf-8"))["request_dois"]
        for w in json.loads(f.read_text(encoding="utf-8")).get("results", []):
            works[w["id"]] = w
    req = set(requested)
    found = {dslib.normalize_doi(w.get("doi")) for w in works.values()} & req
    orcids = {dslib.normalize_orcid((a.get("author") or {}).get("orcid"))
              for w in works.values() for a in w.get("authorships") or []} - {None}
    return {
        "dois_requested": len(req), "works_returned": len(works), "dois_found": len(found),
        "works_with_abstract": sum(1 for w in works.values() if w.get("abstract_inverted_index")),
        "works_with_author_orcid": sum(1 for w in works.values() if any(
            (a.get("author") or {}).get("orcid") for a in w.get("authorships") or [])),
        "distinct_author_orcids": len(orcids),
        "works_with_institution": sum(1 for w in works.values() if any(
            a.get("institutions") for a in w.get("authorships") or [])),
        "works_with_topics": sum(1 for w in works.values() if w.get("topics")),
        "works_type_article": sum(1 for w in works.values() if w.get("type") == "article"),
    }


def crossref_enrichment_stats(raw_dir: Path, requested: list[str]) -> dict:
    stored = []
    for doi in requested:
        f = raw_dir / (doi.replace("/", "_") + ".json")
        if f.is_file():
            if not dslib.raw_is_current(f):
                raise SystemExit(f"unverified raw file {f}")
            stored.append(json.loads(f.read_text(encoding="utf-8"))["message"])
    return {
        "dois_requested": len(requested), "dois_found": len(stored),
        "works_with_abstract": sum(1 for m in stored if m.get("abstract")),
        "works_with_author_orcid": sum(1 for m in stored if any(a.get("ORCID") for a in m.get("author", []))),
        "works_with_affiliation": sum(1 for m in stored if any(a.get("affiliation") for a in m.get("author", []))),
        "works_type_journal_article": sum(1 for m in stored if m.get("type") == "journal-article"),
    }


def enrichment_counts_path(label: str) -> Path:
    """The first label keeps its original file name; every later label gets its own file."""
    return PHASE04B / ("enrichment-counts.tsv" if label == ENRICH_LABEL else f"enrichment-counts-{label}.tsv")


def build_enrichment_stats(openalex_requested: int, crossref_requested: int, label: str = ENRICH_LABEL,
                           write: bool = True, openalex_only: bool = False) -> int:
    """Counts for one raw label. ``write=False`` prints only (used between fetch chunks)."""
    oa = openalex_enrichment_stats(dslib.RAW_DIR / "openalex" / label)
    if oa["dois_requested"] != openalex_requested:
        dslib.log(f"note: OpenAlex sidecars list {oa['dois_requested']} DOIs, expected {openalex_requested}")
    lines = ["source\tmetric\tvalue"] + [f"openalex\t{k}\t{v}" for k, v in oa.items()]
    extra = []
    if not openalex_only:
        cr_list = CROSSREF_DOI_LIST.read_text(encoding="ascii").split()[:crossref_requested]
        cr = crossref_enrichment_stats(dslib.RAW_DIR / "crossref" / label / "works", cr_list)
        lines += [f"crossref\t{k}\t{v}" for k, v in cr.items()]
        cr_orcids = crossref_distinct_orcids(dslib.RAW_DIR / "crossref" / label / "works", cr_list)
        # The first label's file is pinned to its manifest entry, so the new metric is printed only.
        (extra if label == ENRICH_LABEL else lines).append(f"crossref\tdistinct_author_orcids\t{cr_orcids}")
    if write:
        if openalex_only:
            raise SystemExit("--openalex-only is print-only; drop it to write the counts file")
        dslib.write_if_changed(enrichment_counts_path(label), ("\n".join(lines) + "\n").encode("utf-8"))
    print("\n".join(lines + [f"{e}\t(printed only)" for e in extra]))
    return 0


def crossref_distinct_orcids(raw_dir: Path, requested: list[str]) -> int:
    """Distinct normalised author ORCID iDs over the stored Crossref responses for ``requested``."""
    orcids = set()
    for doi in requested:
        f = raw_dir / (doi.replace("/", "_") + ".json")
        if f.is_file():
            if not dslib.raw_is_current(f):
                raise SystemExit(f"unverified raw file {f}")
            for a in json.loads(f.read_text(encoding="utf-8"))["message"].get("author", []):
                orcids.add(dslib.normalize_orcid(a.get("ORCID")))
    return len(orcids - {None})


# --------------------------------------------------------------------------- phase 4b: OpenAlex split

WORK_PHASE04B = dslib.DATASETS_DIR / "work" / "phase-04b"


def _openalex_raw_batches(raw_dir: Path) -> list[Path]:
    files = sorted(p for p in raw_dir.glob("works-doi-*.json") if not p.name.endswith(".prov.json"))
    if not files:
        raise SystemExit(f"no raw OpenAlex batches in {raw_dir}")
    for f in files:
        if not dslib.raw_is_current(f):
            raise SystemExit(f"unverified raw file {f}")
    return files


def openalex_doi_multiplicity(raw_dir: Path) -> dict:
    """Explains works_returned versus dois_found: DOIs that map to several works, and works whose
    DOI was not requested or is missing. Works are de-duplicated by OpenAlex ID across batches."""
    requested, works, batch_rows = [], {}, 0
    for f in _openalex_raw_batches(raw_dir):
        requested += json.loads(dslib.sidecar_path(f).read_text(encoding="utf-8"))["request_dois"]
        for w in json.loads(f.read_text(encoding="utf-8")).get("results", []):
            batch_rows += 1
            works[w["id"]] = w
    req = set(requested)
    by_doi = collections.defaultdict(list)
    for w in works.values():
        by_doi[dslib.normalize_doi(w.get("doi"))].append(w["id"])
    multi = {d: sorted(ids) for d, ids in by_doi.items() if d in req and len(ids) > 1}
    return {
        "dois_requested": len(req), "result_rows": batch_rows, "works_returned": len(works),
        "dois_found": len(set(by_doi) & req),
        "works_without_doi": len(by_doi.get(None, [])),
        "works_with_unrequested_doi": sum(len(v) for d, v in by_doi.items() if d is not None and d not in req),
        "dois_with_multiple_works": len(multi),
        "extra_works_from_multi_work_dois": sum(len(v) - 1 for v in multi.values()),
        "multi_work_dois": multi,
        "unrequested_doi_works": sorted((wid, d, _requested_dois_elsewhere(works[wid], req))
                                        for d, ids in by_doi.items()
                                        if d is not None and d not in req for wid in ids),
    }


_DOI_IN_TEXT = re.compile(r"10\.\d{4,9}/[^\s\"<>]+", re.IGNORECASE)


def _requested_dois_elsewhere(work: dict, requested: set[str]) -> str:
    """Requested DOIs that occur anywhere in the work object other than its primary ``doi`` field
    (for example in ``locations[].landing_page_url``), joined by ','; '-' when there is none."""
    rest = {k: v for k, v in work.items() if k != "doi"}
    found = {dslib.normalize_doi(m.group(0).rstrip(".,;)")) for m in _DOI_IN_TEXT.finditer(json.dumps(rest))}
    hits = sorted(d for d in found if d in requested)
    return ",".join(hits) if hits else "-"


def build_openalex_multiplicity(label: str) -> int:
    st = openalex_doi_multiplicity(dslib.RAW_DIR / "openalex" / label)
    lists = ("multi_work_dois", "unrequested_doi_works")
    lines = ["metric\tvalue"] + [f"{k}\t{v}" for k, v in st.items() if k not in lists]
    lines += [f"multi_work_doi\t{d}\t{' '.join(ids)}" for d, ids in sorted(st["multi_work_dois"].items())]
    lines += [f"unrequested_doi_work\t{wid}\t{d}\trequested_doi_elsewhere={hit}"
              for wid, d, hit in st["unrequested_doi_works"]]
    lines.append(f"unrequested_doi_works_matching_a_requested_doi_elsewhere\t"
                 f"{sum(1 for _, _, h in st['unrequested_doi_works'] if h != '-')}")
    dslib.write_if_changed(PHASE04B / f"openalex-doi-multiplicity-{label}.tsv",
                           ("\n".join(lines) + "\n").encode("utf-8"))
    print("\n".join(lines))
    return 0


def split_openalex_works(raw_dir: Path) -> tuple[list[dict], list[dict], dict]:
    """Projected abstract-free works (J02 input shape, same projection as the committed sample) and
    abstract side records keyed by OpenAlex work ID. The first batch (by file name) that holds a work
    supplies it; the raw files are only read."""
    rel = lambda p: p.relative_to(dslib.DATASETS_DIR.parent).as_posix()  # noqa: E731
    works, abstracts, rows = {}, {}, 0
    for f in _openalex_raw_batches(raw_dir):
        digest = dslib.file_digest(f)
        for w in json.loads(f.read_text(encoding="utf-8")).get("results", []):
            rows += 1
            if w["id"] in works:
                continue
            proj = project_openalex_work(w)
            if "abstract_inverted_index" in proj or "abstract" in proj:
                raise SystemExit("projection must not carry abstracts")
            works[w["id"]] = proj
            if w.get("abstract_inverted_index"):
                abstracts[w["id"]] = {"work_id": w["id"], "doi": dslib.normalize_doi(w.get("doi")),
                                      "abstract_inverted_index": w["abstract_inverted_index"],
                                      "source_file": rel(f), "source_sha256": digest}
    counts = {"result_rows_in": rows, "works_out": len(works), "abstracts_out": len(abstracts),
              "duplicate_rows_dropped": rows - len(works)}
    return [works[k] for k in sorted(works)], [abstracts[k] for k in sorted(abstracts)], counts


def build_openalex_split(label: str) -> int:
    import raw_inventory
    raw_dir = dslib.RAW_DIR / "openalex" / label
    works, abstracts, counts = split_openalex_works(raw_dir)
    inv = raw_inventory.summary(raw_inventory.inventory(f"openalex/{label}"))
    rel = lambda p: p.relative_to(dslib.DATASETS_DIR.parent).as_posix()  # noqa: E731
    outputs = (
        (WORK_PHASE04B / f"openalex-works-{label}.jsonl", works,
         "abstract-free projection (project_openalex_work), one work per line, sorted by OpenAlex ID; "
         "J02 input shape. Not a sample and not in the manifest."),
        (WORK_PHASE04B / f"openalex-abstracts-{label}.jsonl", abstracts,
         "abstract side file keyed by work_id (OpenAlex ID), abstract_inverted_index as stored upstream. "
         "Never a J02 input. Not for commit (abstracts may be publisher-sourced)."),
    )
    for path, recs, purpose in outputs:
        data = ("".join(dslib.dumps_canonical(r) + "\n" for r in recs)).encode("utf-8")
        state = dslib.write_if_changed(path, data)
        prov = {"stage": f"build_samples.py openalex-split --label {label}", "purpose": purpose,
                "input_uri": rel(raw_dir) + "/", "input_files": inv["files"], "input_bytes": inv["bytes"],
                "input_inventory_sha256": inv["inventory_sha256"], "license": "CC0-1.0",
                "output_uri": rel(path), "sha256": dslib.sha256_bytes(data), "bytes": len(data),
                "records_out": len(recs), "records_rejected": 0, "counts": counts,
                **dslib.script_revision("datasets/scripts/build_samples.py")}
        dslib.write_if_changed(dslib.sidecar_path(path),
                               (json.dumps(prov, indent=2, sort_keys=True) + "\n").encode("utf-8"))
        print(f"{rel(path)}\t{state}\tbytes={len(data)}\trecords={len(recs)}\tsha256={prov['sha256']}")
    return 0


# --------------------------------------------------------------------------- phase 4b: seeded subset

SUBSET_SIZE = 4000


def openalex_works_path(label: str) -> Path:
    return WORK_PHASE04B / f"openalex-works-{label}.jsonl"


def openalex_subset_path(label: str, size: int = SUBSET_SIZE, seed: int = SEED) -> Path:
    return WORK_PHASE04B / f"openalex-works-{label}-subset-{seed}-{size}.jsonl"


def _jsonl_lines(data: bytes) -> list[bytes]:
    """Split JSON Lines on b"\\n" only (never on U+2028 or other Unicode separators)."""
    if data and not data.endswith(b"\n"):
        raise SystemExit("JSON Lines input does not end with a newline")
    return data.split(b"\n")[:-1] if data else []


def select_subset_lines(lines: list[bytes], size: int, seed: int = SEED) -> list[bytes]:
    """``random.Random(seed).sample`` of line indices; kept lines stay byte-identical, in input order."""
    if size > len(lines):
        raise SystemExit(f"subset of {size} requested from {len(lines)} lines")
    keep = sorted(random.Random(seed).sample(range(len(lines)), size))
    return [lines[i] for i in keep]


def build_openalex_subset(label: str, size: int = SUBSET_SIZE) -> int:
    src = openalex_works_path(label)
    prov_in = json.loads(dslib.sidecar_path(src).read_text(encoding="utf-8"))
    data = src.read_bytes()
    if dslib.sha256_bytes(data) != prov_in["sha256"]:
        raise SystemExit(f"{src} does not match its sidecar sha256; rebuild it with openalex-split")
    lines = _jsonl_lines(data)
    chosen = select_subset_lines(lines, size)
    for ln in chosen:
        if b"abstract_inverted_index" in ln:
            raise SystemExit("subset line carries an abstract")
    out = b"".join(ln + b"\n" for ln in chosen)
    dst = openalex_subset_path(label, size)
    state = dslib.write_if_changed(dst, out)
    rel = lambda p: p.relative_to(dslib.DATASETS_DIR.parent).as_posix()  # noqa: E731
    prov = {"stage": f"build_samples.py openalex-subset --label {label} --size {size}",
            "method": "random.Random(seed).sample(range(n_lines), size); kept lines byte-identical, "
                      "in input order (sorted by OpenAlex ID)",
            "seed": SEED, "size": size, "input_uri": rel(src), "input_sha256": prov_in["sha256"],
            "input_records": len(lines), "parent_raw_inventory_sha256": prov_in["input_inventory_sha256"],
            "license": "CC0-1.0", "output_uri": rel(dst), "sha256": dslib.sha256_bytes(out), "bytes": len(out),
            "records_in": len(lines), "records_out": len(chosen), "records_rejected": 0,
            **dslib.script_revision("datasets/scripts/build_samples.py")}
    dslib.write_if_changed(dslib.sidecar_path(dst), (json.dumps(prov, indent=2, sort_keys=True) + "\n").encode())
    print(f"{rel(dst)}\t{state}\tbytes={len(out)}\trecords={len(chosen)}\tsha256={prov['sha256']}")
    return 0


def subset_join_yield(works: list[dict], dblp_sets: dict[str, list[dblp_xml.DblpRecord]]) -> dict:
    """Join on DOI. OpenAlex side: the work's ``doi`` field. DBLP side: ``<ee>`` doi.org links
    (DblpRecord.dois). Both sides pass through dslib.normalize_doi. A DBLP work is a record key."""
    oa = {}
    for w in works:
        d = dslib.normalize_doi(w.get("doi"))
        if d:
            oa.setdefault(d, set()).add(w["id"])
    out = {"subset_works": len(works), "subset_works_with_doi": sum(len(v) for v in oa.values()),
           "subset_distinct_dois": len(oa),
           "subset_works_ids_doi_differs": sum(1 for w in works if dslib.normalize_doi((w.get("ids") or {}).get("doi"))
                                               != dslib.normalize_doi(w.get("doi")))}
    keys_all, works_all = set(), set()
    for name, recs in dblp_sets.items():
        idx = collections.defaultdict(set)
        for r in recs:
            for d in r.dois:
                nd = dslib.normalize_doi(d)
                if nd:
                    idx[nd].add(r.key)
        hit = set(idx) & set(oa)
        keys = {k for d in hit for k in idx[d]}
        wids = {wid for d in hit for wid in oa[d]}
        out[f"{name}_matched_dois"] = len(hit)
        out[f"{name}_subset_works_matched"] = len(wids)
        out[f"{name}_distinct_dblp_works_covered"] = len(keys)
        keys_all |= keys
        works_all |= wids
    out["combined_subset_works_matched"] = len(works_all)
    out["combined_distinct_dblp_works_covered"] = len(keys_all)
    return out


def build_subset_join(label: str, size: int = SUBSET_SIZE) -> int:
    path = openalex_subset_path(label, size)
    works = [json.loads(ln) for ln in _jsonl_lines(path.read_bytes())]
    st = subset_join_yield(works, {"prefix": load_dblp_pool(), "slice": dblp_spread_records()})
    lines = ["metric\tvalue"] + [f"{k}\t{v}" for k, v in st.items()]
    dslib.write_if_changed(PHASE04B / f"subset-join-yield-{label}-{SEED}-{size}.tsv",
                           ("\n".join(lines) + "\n").encode("utf-8"))
    print("\n".join(lines))
    return 0


SUBSET_LABEL = "api-2026-11-05b"
SUBSET_MAX_BYTES = 25_000_000  # human-approved named exemption for the seeded OpenAlex subset (25 MB, decimal)
OPENALEX_SUBSET_SAMPLE = S / "openalex" / f"openalex-works-{SUBSET_LABEL}-subset-{SEED}-{SUBSET_SIZE}.jsonl"


def build_openalex_subset_sample() -> int:
    """Copy the seeded subset from datasets/work/ into samples/ byte for byte, with a sidecar.
    The work/ original is only read."""
    src = openalex_subset_path(SUBSET_LABEL)
    prov_src = json.loads(dslib.sidecar_path(src).read_text(encoding="utf-8"))
    data = src.read_bytes()
    if dslib.sha256_bytes(data) != prov_src["sha256"]:
        raise SystemExit(f"{src} does not match its sidecar; rebuild it with openalex-subset")
    if len(data) > SUBSET_MAX_BYTES:
        raise SystemExit(f"subset is {len(data)} bytes, above the {SUBSET_MAX_BYTES}-byte exemption bound")
    state = dslib.write_if_changed(OPENALEX_SUBSET_SAMPLE, data)
    rel = lambda p: p.relative_to(dslib.DATASETS_DIR.parent).as_posix()  # noqa: E731
    prov = {"stage": "build_samples.py openalex-subset-sample", "dataset_id": "openalex",
            "file": OPENALEX_SUBSET_SAMPLE.name, "license": "CC0-1.0",
            "method": prov_src["method"], "seed": prov_src["seed"], "size": prov_src["size"],
            "input_uri": prov_src["input_uri"], "input_sha256": prov_src["input_sha256"],
            "input_records": prov_src["input_records"],
            "parent_raw_uri": f"datasets/raw/openalex/{SUBSET_LABEL}/",
            "parent_raw_inventory_sha256": prov_src["parent_raw_inventory_sha256"],
            "copied_from_uri": rel(src), "copied_from_sha256": prov_src["sha256"],
            "output_uri": rel(OPENALEX_SUBSET_SAMPLE), "sha256": dslib.sha256_bytes(data), "bytes": len(data),
            "records_in": prov_src["records_in"], "records_out": prov_src["records_out"],
            "records_rejected": prov_src["records_rejected"], "size_bound_bytes": SUBSET_MAX_BYTES,
            "abstracts": "none: abstract_inverted_index is not in the projection",
            **dslib.script_revision("datasets/scripts/build_samples.py")}
    dslib.write_if_changed(dslib.sidecar_path(OPENALEX_SUBSET_SAMPLE),
                           (json.dumps(prov, indent=2, sort_keys=True) + "\n").encode("utf-8"))
    print(f"{rel(OPENALEX_SUBSET_SAMPLE)}\t{state}\tbytes={len(data)}\tsha256={prov['sha256']}")
    return 0


# --------------------------------------------------------------------------- phase 4b: coauthor pairs

def coauthor_pair_stats(record_sets: dict[str, list[dblp_xml.DblpRecord]]) -> dict:
    """Distinct unordered coauthor pairs. Authors are dblp <author> name strings as written (dblp's own
    disambiguated names, e.g. 'Chen Tang 0001'); editors are not authors. Records are de-duplicated by
    dblp key across the sets (first set wins), and a name repeated within a record counts once."""
    by_key: dict[str, dblp_xml.DblpRecord] = {}
    seen_in = collections.Counter()
    for recs in record_sets.values():
        keys = set()
        for r in recs:
            if r.key in keys:
                continue
            keys.add(r.key)
            seen_in[r.key] += 1
            by_key.setdefault(r.key, r)
    ids: dict[str, int] = {}
    pairs: set[int] = set()
    instances, records_with_pair, max_authors = 0, 0, 0
    for r in by_key.values():
        names = sorted({n for n, _ in r.authors if n})
        if len(names) < 2:
            continue
        records_with_pair += 1
        max_authors = max(max_authors, len(names))
        nums = [ids.setdefault(n, len(ids)) for n in names]
        for i in range(len(nums)):
            for j in range(i + 1, len(nums)):
                a, b = (nums[i], nums[j]) if nums[i] < nums[j] else (nums[j], nums[i])
                pairs.add(a << 32 | b)
                instances += 1
    out = {f"{name}_records": len(recs) for name, recs in record_sets.items()}
    out.update({"records_shared_by_key": sum(1 for v in seen_in.values() if v > 1),
                "records_after_dedup": len(by_key), "records_with_2plus_authors": records_with_pair,
                "max_distinct_authors_in_a_record": max_authors, "distinct_author_names_in_pairs": len(ids),
                "pair_instances": instances, "distinct_unordered_pairs": len(pairs)})
    return out


def build_coauthor_pairs() -> int:
    st = coauthor_pair_stats({"prefix": load_dblp_pool(), "slice": dblp_spread_records()})
    lines = ["metric\tvalue"] + [f"{k}\t{v}" for k, v in st.items()]
    dslib.write_if_changed(PHASE04B / "coauthor-pairs-prefix-slice.tsv", ("\n".join(lines) + "\n").encode("utf-8"))
    print("\n".join(lines))
    return 0


# --------------------------------------------------------------------------- phase 4b: abstract lengths

def rebuild_abstract(inverted) -> str:
    """Same rule as OpenAlexNormalizer.abstractText: every (position, word), stable sort by position,
    join with one space, strip."""
    if not isinstance(inverted, dict):
        return ""
    placed = [(int(p), w) for w, ps in inverted.items() if isinstance(ps, list)
              for p in ps if isinstance(p, (int, float)) and not isinstance(p, bool)]
    placed.sort(key=lambda t: t[0])
    return " ".join(w for _, w in placed).strip()


def utf16_units(s: str) -> int:
    return len(s.encode("utf-16-le")) // 2


def abstract_length_stats(side_lines: list[bytes], min_chars: int = 200) -> dict:
    texts = [rebuild_abstract(json.loads(ln)["abstract_inverted_index"]) for ln in side_lines]
    return {"side_file_records": len(texts), "non_empty": sum(1 for t in texts if t),
            f"non_empty_and_at_least_{min_chars}_code_points": sum(1 for t in texts if t and len(t) >= min_chars),
            f"non_empty_and_at_least_{min_chars}_utf16_units": sum(1 for t in texts if t and utf16_units(t) >= min_chars),
            f"under_{min_chars}_code_points": sum(1 for t in texts if t and len(t) < min_chars)}


def build_abstract_lengths(label: str) -> int:
    side = WORK_PHASE04B / f"openalex-abstracts-{label}.jsonl"
    data = side.read_bytes()
    if dslib.sha256_bytes(data) != json.loads(dslib.sidecar_path(side).read_text(encoding="utf-8"))["sha256"]:
        raise SystemExit(f"{side} does not match its sidecar")
    st = abstract_length_stats(_jsonl_lines(data))
    lines = ["metric\tvalue"] + [f"{k}\t{v}" for k, v in st.items()]
    dslib.write_if_changed(PHASE04B / f"abstract-lengths-{label}.tsv", ("\n".join(lines) + "\n").encode("utf-8"))
    print("\n".join(lines))
    return 0


# --------------------------------------------------------------------------- phase 4b: slice ORCIDs

def slice_orcid_stats(recs: list[dblp_xml.DblpRecord]) -> dict:
    """Distinct <author orcid> values in the spread slice, with and without www (person) records."""
    def orcids(rs): return {o for r in rs for _, o in r.authors if o}
    non_www = orcids(r for r in recs if r.tag != "www")
    www = orcids(r for r in recs if r.tag == "www")
    return {"records": len(recs), "www_records": sum(1 for r in recs if r.tag == "www"),
            "www_records_with_author_orcid": sum(1 for r in recs if r.tag == "www" and any(o for _, o in r.authors)),
            "distinct_author_orcids_all": len(non_www | www),
            "distinct_author_orcids_excluding_www": len(non_www),
            "distinct_author_orcids_only_in_www": len(www - non_www)}


def build_slice_orcids() -> int:
    st = slice_orcid_stats(dblp_spread_records())
    lines = ["metric\tvalue"] + [f"{k}\t{v}" for k, v in st.items()]
    dslib.write_if_changed(PHASE04B / "dblp-spread-orcids.tsv", ("\n".join(lines) + "\n").encode("utf-8"))
    print("\n".join(lines))
    return 0


def dblp_sample_records() -> list[dblp_xml.DblpRecord]:
    return list(dblp_xml.iter_records(DBLP_SAMPLE.read_bytes().decode("latin-1")))


def dblp_sample_dois() -> list[str]:
    return sorted({d for r in dblp_sample_records() for d in r.dois})


# --------------------------------------------------------------------------- openalex

OPENALEX_WORK_FIELDS = ["id", "doi", "title", "display_name", "publication_year", "publication_date",
                        "type", "language", "ids", "biblio", "is_retracted", "cited_by_count",
                        "referenced_works_count", "referenced_works", "updated_date", "created_date"]


def project_openalex_work(w: dict) -> dict:
    out = {k: w.get(k) for k in OPENALEX_WORK_FIELDS if k in w}
    pl = w.get("primary_location") or {}
    src = pl.get("source") or None
    out["primary_location"] = {
        "landing_page_url": pl.get("landing_page_url"),
        "source": None if src is None else {k: src.get(k) for k in
                                           ("id", "display_name", "issn_l", "issn", "type",
                                            "host_organization", "host_organization_name")},
    }
    out["authorships"] = [{
        "author_position": a.get("author_position"),
        "author": {k: (a.get("author") or {}).get(k) for k in ("id", "display_name", "orcid")},
        "institutions": [{k: i.get(k) for k in ("id", "display_name", "ror", "country_code", "type")}
                         for i in a.get("institutions") or []],
        "countries": a.get("countries"),
        "is_corresponding": a.get("is_corresponding"),
        "raw_author_name": a.get("raw_author_name"),
        "raw_affiliation_strings": a.get("raw_affiliation_strings"),
    } for a in w.get("authorships") or []]

    def topic(t):
        return None if not t else {
            "id": t.get("id"), "display_name": t.get("display_name"), "score": t.get("score"),
            **{lvl: (None if not t.get(lvl) else {"id": t[lvl].get("id"),
                                                  "display_name": t[lvl].get("display_name")})
               for lvl in ("subfield", "field", "domain")}}
    out["primary_topic"] = topic(w.get("primary_topic"))
    out["topics"] = [topic(t) for t in (w.get("topics") or [])[:3]]
    return out


def build_openalex() -> None:
    raw_dir = dslib.RAW_DIR / "openalex" / OPENALEX_LABEL
    files = sorted(p for p in raw_dir.glob("works-doi-*.json") if not p.name.endswith(".prov.json"))
    if not files:
        raise SystemExit(f"no raw OpenAlex batches in {raw_dir}; run fetch_openalex.py first")
    wanted = set(dblp_sample_dois())
    works: dict[str, dict] = {}
    for f in files:
        if not dslib.raw_is_current(f):
            raise SystemExit(f"unverified raw file {f}")
        for w in json.loads(f.read_text(encoding="utf-8")).get("results", []):
            doi = dslib.normalize_doi(w.get("doi"))
            if doi in wanted:
                works[w["id"]] = project_openalex_work(w)
    lines = [dslib.dumps_canonical(works[k]) for k in sorted(works)]
    data = ("\n".join(lines) + "\n").encode("utf-8")
    dslib.log(f"{OPENALEX_SAMPLE.relative_to(dslib.DATASETS_DIR)}: "
              f"{dslib.write_if_changed(OPENALEX_SAMPLE, data)} ({len(lines)} works for {len(wanted)} DOIs)")


def openalex_sample() -> list[dict]:
    return [json.loads(line) for line in OPENALEX_SAMPLE.read_text(encoding="utf-8").splitlines() if line]


# --------------------------------------------------------------------------- crossref

CROSSREF_FIELDS = ["DOI", "type", "title", "container-title", "short-container-title", "ISSN", "ISBN",
                   "publisher", "member", "prefix", "issued", "published", "page", "event",
                   "is-referenced-by-count", "references-count", "URL", "source"]


def project_crossref(msg: dict) -> dict:
    out = {k: msg[k] for k in CROSSREF_FIELDS if k in msg}
    out["author"] = [{k: a[k] for k in ("given", "family", "name", "sequence", "ORCID",
                                        "authenticated-orcid") if k in a}
                     | {"affiliation": [{k: af[k] for k in ("name", "id") if k in af}
                                        for af in a.get("affiliation", [])]}
                     for a in msg.get("author", [])]
    # References: keep only the structural link fields. Unstructured citation strings
    # and abstracts are excluded (abstracts may be publisher-copyrighted).
    out["reference"] = [{k: r[k] for k in ("key", "DOI", "doi-asserted-by") if k in r}
                        for r in msg.get("reference", [])]
    return out


def crossref_sample_dois() -> list[str]:
    """Seeded subset of paper-level DOIs (inproceedings/article/incollection) in both samples."""
    oa = {dslib.normalize_doi(w.get("doi")) for w in openalex_sample()}
    paper_dois = {d for r in dblp_sample_records() if r.tag in ("inproceedings", "article", "incollection")
                  for d in r.dois}
    both = sorted(d for d in paper_dois if d in oa)
    return sorted(random.Random(SEED).sample(both, min(CROSSREF_SAMPLE_SIZE, len(both))))


def build_crossref() -> None:
    raw_dir = dslib.RAW_DIR / "crossref" / CROSSREF_LABEL / "works"
    out = []
    for doi in crossref_sample_dois():
        f = raw_dir / (doi.replace("/", "_") + ".json")
        if not dslib.raw_is_current(f):
            dslib.log(f"crossref raw missing for {doi}; skipping (run fetch_crossref.py)")
            continue
        body = json.loads(f.read_text(encoding="utf-8"))
        if body.get("status") != "ok":
            continue
        out.append(project_crossref(body["message"]))
    out.sort(key=lambda m: m["DOI"].lower())
    data = ("\n".join(dslib.dumps_canonical(m) for m in out) + "\n").encode("utf-8")
    dslib.log(f"{CROSSREF_SAMPLE.relative_to(dslib.DATASETS_DIR)}: "
              f"{dslib.write_if_changed(CROSSREF_SAMPLE, data)} ({len(out)} works)")


# --------------------------------------------------------------------------- ror

def ror_sample_ids() -> list[str]:
    ids = sorted({dslib.normalize_ror(i.get("ror")) for w in openalex_sample()
                  for a in w["authorships"] for i in a["institutions"] if i.get("ror")} - {None})
    return sorted(random.Random(SEED).sample(ids, min(ROR_SAMPLE_SIZE, len(ids))))


def build_ror() -> None:
    raw_dir = dslib.RAW_DIR / "ror" / ROR_LABEL
    out = []
    for rid in ror_sample_ids():
        f = raw_dir / f"{rid}.json"
        if not dslib.raw_is_current(f):
            dslib.log(f"ror raw missing for {rid}; skipping (run fetch_ror.py)")
            continue
        out.append(json.loads(f.read_text(encoding="utf-8")))
    out.sort(key=lambda o: o["id"])
    data = ("\n".join(dslib.dumps_canonical(o) for o in out) + "\n").encode("utf-8")
    dslib.log(f"{ROR_SAMPLE.relative_to(dslib.DATASETS_DIR)}: {dslib.write_if_changed(ROR_SAMPLE, data)} "
              f"({len(out)} organizations)")


# --------------------------------------------------------------------------- opencitations

def build_opencitations() -> None:
    """Every reference row OpenCitations returns for every DOI in the dblp sample.

    No random choice. Rows keep all seven API fields with unchanged values; they are
    re-serialised canonically, de-duplicated by `oci`, and ordered by `oci`.
    """
    raw_dir = dslib.RAW_DIR / "opencitations" / OPENCITATIONS_LABEL / "references"
    rows: dict[str, dict] = {}
    missing = 0
    for doi in dblp_sample_dois():
        f = raw_dir / (doi.replace("/", "_") + ".json")
        if not dslib.raw_is_current(f):
            missing += 1
            dslib.log(f"opencitations raw missing for {doi}; skipping (run fetch_opencitations.py)")
            continue
        for row in json.loads(f.read_text(encoding="utf-8")):
            if set(row) != set(OPENCITATIONS_FIELDS):
                raise SystemExit(f"unexpected OpenCitations fields in {f.name}: {sorted(row)}")
            rows[row["oci"]] = row
    data = ("\n".join(dslib.dumps_canonical(rows[k]) for k in sorted(rows)) + "\n").encode("utf-8")
    dslib.log(f"{OPENCITATIONS_SAMPLE.relative_to(dslib.DATASETS_DIR)}: "
              f"{dslib.write_if_changed(OPENCITATIONS_SAMPLE, data)} ({len(rows)} citation rows, "
              f"{missing} DOIs without raw)")


def opencitations_pids(field: str) -> dict[str, list[str]]:
    """Split an OpenCitations PID list ("omid:br/06... doi:10... openalex:W...") by scheme."""
    out: dict[str, list[str]] = collections.defaultdict(list)
    for tok in field.split():
        scheme, _, value = tok.partition(":")
        out[scheme].append(value)
    return out


def opencitations_join_stats() -> dict[str, int]:
    rows = [json.loads(x) for x in OPENCITATIONS_SAMPLE.read_text(encoding="utf-8").splitlines() if x]
    dblp_dois = set(dblp_sample_dois())
    oa = openalex_sample()
    oa_refs = {(dslib.normalize_doi(w.get("doi")), r.rsplit("/", 1)[-1])
               for w in oa for r in w.get("referenced_works") or []}
    cr = [json.loads(x) for x in CROSSREF_SAMPLE.read_text(encoding="utf-8").splitlines() if x]
    cr_refs = {(c["DOI"].lower(), dslib.normalize_doi(r["DOI"])) for c in cr for r in c.get("reference", [])
               if r.get("DOI")}
    cr_dois = {c["DOI"].lower() for c in cr}
    pairs_oa, pairs_doi = set(), set()
    citing_dois, citing_with_oa = set(), set()
    for r in rows:
        citing, cited = opencitations_pids(r["citing"]), opencitations_pids(r["cited"])
        for d in citing.get("doi", []):
            citing_dois.add(d)
            for w in cited.get("openalex", []):
                pairs_oa.add((d, w))
            for c in cited.get("doi", []):
                pairs_doi.add((d, c))
    oa_dois = {dslib.normalize_doi(w.get("doi")) for w in oa}
    citing_with_oa = citing_dois & oa_dois
    cr_scope = {p for p in pairs_doi if p[0] in cr_dois}
    return {
        "rows": len(rows),
        "distinct_citing_dois": len(citing_dois),
        "citing_dois_in_dblp_sample": len(citing_dois & dblp_dois),
        "citing_dois_in_openalex_sample": len(citing_with_oa),
        "rows_cited_has_doi": sum(1 for r in rows if opencitations_pids(r["cited"]).get("doi")),
        "rows_cited_has_openalex": sum(1 for r in rows if opencitations_pids(r["cited"]).get("openalex")),
        "citation_pairs_also_in_openalex_referenced_works": len(pairs_oa & oa_refs),
        "citation_pairs_for_crossref_sample_dois": len(cr_scope),
        "citation_pairs_also_in_crossref_reference_dois": len(cr_scope & cr_refs),
        "cited_works_inside_dblp_sample": sum(1 for _, c in pairs_doi if c in dblp_dois),
    }


# --------------------------------------------------------------------------- checksums

def sample_files() -> list[Path]:
    return sorted(p for p in S.rglob("*") if p.is_file() and p.name not in {"SHA256SUMS", ".gitkeep"}
                  and not p.name.endswith(".partial") and not p.name.endswith(".prov.json"))


def build_sums() -> None:
    lines = [f"{dslib.file_digest(p)}  {p.relative_to(S).as_posix()}" for p in sample_files()]
    data = ("\n".join(lines) + "\n").encode("ascii")
    dslib.log(f"samples/SHA256SUMS: {dslib.write_if_changed(SUMS, data)}")
    print(data.decode("ascii"), end="")


def main(argv: list[str] | None = None) -> int:
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("stage", choices=["dblp", "openalex", "crossref", "ror", "opencitations", "sums", "all",
                                      "dblp-spread", "enrichment-dois", "enrichment-stats",
                                      "openalex-multiplicity", "openalex-split", "slice-orcids",
                                      "openalex-subset", "subset-join", "openalex-subset-sample",
                                      "coauthor-pairs", "abstract-lengths"])
    ap.add_argument("--stats", action="store_true",
                    help="print dblp strata membership / OpenCitations join statistics")
    ap.add_argument("--rate", type=float, default=SPREAD_RATE, help="dblp-spread inclusion probability")
    ap.add_argument("--openalex-requested", type=int, default=0, help="enrichment-stats: DOIs sent to OpenAlex")
    ap.add_argument("--crossref-requested", type=int, default=0, help="enrichment-stats: DOIs sent to Crossref")
    ap.add_argument("--label", default=ENRICH_LABEL,
                    help="enrichment-stats / openalex-multiplicity / openalex-split: raw API label")
    ap.add_argument("--no-write", action="store_true", help="enrichment-stats: print only")
    ap.add_argument("--size", type=int, default=SUBSET_SIZE, help="openalex-subset / subset-join: works kept")
    ap.add_argument("--openalex-only", action="store_true", help="enrichment-stats: OpenAlex rows only (print only)")
    args = ap.parse_args(argv)
    # Phase 4b stages read the full dump or new raw labels; they are not part of `all`.
    if args.stage == "openalex-multiplicity":
        return build_openalex_multiplicity(args.label)
    if args.stage == "openalex-split":
        return build_openalex_split(args.label)
    if args.stage == "slice-orcids":
        return build_slice_orcids()
    if args.stage == "openalex-subset":
        return build_openalex_subset(args.label, args.size)
    if args.stage == "subset-join":
        return build_subset_join(args.label, args.size)
    if args.stage == "openalex-subset-sample":
        rc = build_openalex_subset_sample()
        if rc == 0:
            build_sums()
            write_build_record(args.stage)
        return rc
    if args.stage == "coauthor-pairs":
        return build_coauthor_pairs()
    if args.stage == "abstract-lengths":
        return build_abstract_lengths(args.label)
    if args.stage == "dblp-spread":
        rc = build_dblp_spread(args.rate)
        if rc == 0:
            build_sums()
            write_build_record(args.stage)
        return rc
    if args.stage == "enrichment-dois":
        return build_enrichment_dois()
    if args.stage == "enrichment-stats":
        return build_enrichment_stats(args.openalex_requested, args.crossref_requested, args.label,
                                      write=not args.no_write, openalex_only=args.openalex_only)
    if args.stage in ("dblp", "all"):
        build_dblp(args.stats)
    if args.stage in ("openalex", "all"):
        build_openalex()
    if args.stage in ("crossref", "all"):
        build_crossref()
    if args.stage in ("ror", "all"):
        build_ror()
    if args.stage in ("opencitations", "all"):
        build_opencitations()
        if args.stats:
            for k, v in opencitations_join_stats().items():
                print(f"{k}: {v}")
    if args.stage in ("sums", "all"):
        build_sums()
    write_build_record(args.stage)
    return 0


BUILD_RECORD = dslib.DATASETS_DIR / "build-records" / "samples-build.json"


def write_build_record(stage: str) -> None:
    """Record which code produced the samples: script/dslib sha256, git commit, dirty flag.

    Kept outside samples/ so it does not change the sample set or SHA256SUMS. git_commit and
    git_dirty are null when git is unavailable; nothing is guessed. The record describes the most
    recent build invocation (``last_stage``); ``samples_sha256sums_sha256`` pins the sample set.
    """
    rec = {"script": "datasets/scripts/build_samples.py", "last_stage": stage,
           "seed": SEED,
           "samples_sha256sums_sha256": dslib.file_digest(SUMS) if SUMS.exists() else None,
           **dslib.script_revision("datasets/scripts/build_samples.py")}
    data = (json.dumps(rec, indent=2, sort_keys=True) + "\n").encode("utf-8")
    dslib.log(f"build-records/samples-build.json: {dslib.write_if_changed(BUILD_RECORD, data)}")


if __name__ == "__main__":
    sys.exit(main())
