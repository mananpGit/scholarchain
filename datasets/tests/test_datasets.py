#!/usr/bin/env python3
"""Dataset validation tests for ScholarChain (stdlib unittest, no network).

Owner: dataset-engineer. Run from the repository root:

    python3 -I datasets/tests/test_datasets.py        # exit 0 = all pass

Checks:
  * manifest parses (strict YAML subset) and every dataset entry has every required field, including
    owner, documentation_url, retrieval_command, upstream_schema, sizes (observed/published/estimated),
    and the portfolio flags; no "TBD" integrity value remains;
  * the portfolio block is consistent with the dataset entries (DBLP + >=3 specification-table datasets);
  * source ids are lowercase core SourceType wire values (read-only from core Enums.scala);
    checksums are "sha256:<64 hex>";
  * S3 prefixes are templated (no real bucket names or account ids);
  * every committed sample is listed and its sha256, byte size, and record count match the manifest
    and datasets/samples/SHA256SUMS;
  * samples parse (synthetic files fail exactly on their declared reject records);
  * DOI / ORCID / ROR values satisfy the core normalisation rules, and the linkage keys join across datasets;
  * entity-resolution edge cases are present (homonyms, unicode, missing DOI);
  * the fetch scripts refuse unbounded pulls without explicit confirmation and touch no credentials;
  * when local raw files exist (not in CI), they match their recorded checksums;
  * every byte-range cut has its own snapshot label, parent, range, and "not corpus-complete" statement;
  * every sample has its own snapshot label; synthetic samples are marked and have no parent snapshot;
  * every input of the local bounded runs has a path and sha256 that a line-based reader can get, and
    the line-based reader in modules/hadoop (read-only here) still gets each dataset's snapshot id.
"""

from __future__ import annotations

import collections
import json
import re
import subprocess
import sys
import tempfile
import unicodedata
import unittest
from pathlib import Path
from unittest import mock

DATASETS = Path(__file__).resolve().parents[1]
REPO = DATASETS.parent
sys.path.insert(0, str(DATASETS / "scripts"))

import build_samples  # noqa: E402
import dblp_xml  # noqa: E402
import dslib  # noqa: E402
import fetch_dblp  # noqa: E402
import fetch_openalex  # noqa: E402
import fetch_ror  # noqa: E402
import inspect_dblp_prefix  # noqa: E402
import minyaml  # noqa: E402
import raw_inventory  # noqa: E402

MANIFEST = DATASETS / "dataset-manifest.yaml"
CORE_ENUMS = REPO / "modules/core/src/main/scala/scholarchain/core/model/Enums.scala"
# Expected core SourceType wire values. The test below also re-reads core (read-only) to detect drift.
SOURCE_TYPES = {"dblp", "openalex", "crossref", "orcid", "ror", "arxiv", "opencitations", "semanticscholar"}
SHA_RE = re.compile(r"^sha256:[0-9a-f]{64}$")
UPSTREAM_RE = re.compile(r"^(sha256:[0-9a-f]{64}|md5:[0-9a-f]{32}|none-published)$")
DOI_CORE_RE = re.compile(r"^10\.\d{4,9}/\S+$")
MAX_SAMPLES_BYTES = 1_000_000
OC_SAMPLE = DATASETS / "samples/opencitations/opencitations-references-sample.jsonl"
DBLP_PREFIX = DATASETS / "raw/dblp/dblp-2026-10-03/dblp-2026-10-03.xml.gz.bytes-0-33554431"
LOCAL_BOUNDED_RUN = REPO / "modules/hadoop/src/test/scala/scholarchain/hadoop/pipeline/LocalBoundedRun.scala"
BYTE_RANGE_PATH_RE = re.compile(r"\.bytes-(\d+)-(\d+)$")
SPREAD_SLICE = DATASETS / "samples/dblp/dblp-2026-10-03-spread-441.xml"
DBLP_FULL_DUMP = DATASETS / "raw/dblp/dblp-2026-10-03/dblp-2026-10-03.xml.gz"
PHASE04B = DATASETS / "build-records/phase-04b"

REQUIRED_DATASET_FIELDS = [
    "id", "source_type", "owner", "role", "in_required_portfolio", "specification_table_entry",
    "title", "source_url", "documentation_url", "retrieval_command", "upstream_schema", "license",
    "snapshot", "format", "sizes", "s3_prefixes", "checksums", "subset_rule", "sampling", "samples",
    "schema", "linkage_keys", "update_method", "limitations", "privacy_notes", "validation_commands",
]
REQUIRED_LICENSE_FIELDS = ["spdx", "name", "url", "file", "redistribution_of_samples", "checked_on"]
REQUIRED_SAMPLE_FIELDS = ["path", "sha256", "bytes", "record_count", "format", "synthetic", "derived_from",
                          "snapshot_label", "parent_snapshot", "corpus_complete"]


def load_manifest() -> dict:
    return minyaml.load_file(MANIFEST)


def read_jsonl(path: Path) -> tuple[list[dict], list[int]]:
    ok, bad = [], []
    for i, line in enumerate(path.read_text(encoding="utf-8").splitlines(), 1):
        if not line.strip():
            continue
        try:
            ok.append(json.loads(line))
        except json.JSONDecodeError:
            bad.append(i)
    return ok, bad


def read_dblp(path: Path) -> tuple[list[dblp_xml.DblpRecord], list[str]]:
    """Parse record by record; return (records, keys that failed to parse)."""
    text = path.read_bytes().decode("latin-1")
    ok, bad = [], []
    for m in dblp_xml._RECORD_RE.finditer(text):
        try:
            ok.append(dblp_xml.parse_record(m.group(0), m.start()))
        except Exception:
            key = re.search(r'key="([^"]+)"', m.group(0))
            bad.append(key.group(1) if key else f"@{m.start()}")
    return ok, bad


def count_records(path: Path) -> int:
    if path.suffix == ".xml":
        return len(dblp_xml._RECORD_RE.findall(path.read_bytes().decode("latin-1")))
    return sum(1 for line in path.read_text(encoding="utf-8").splitlines() if line.strip())


class MinYamlTests(unittest.TestCase):
    def test_subset_roundtrip(self):
        doc = minyaml.loads(
            'a: 1\nb: "x: y"\nc:\n  - p: 1\n    q: [r, "s"]\n  - plain # comment\n'
            "d: |\n  line1\n  line2\ne: >-\n  folded\n  text\nf: []\ng: null\n")
        self.assertEqual(doc, {"a": 1, "b": "x: y", "c": [{"p": 1, "q": ["r", "s"]}, "plain"],
                               "d": "line1\nline2\n", "e": "folded text", "f": [], "g": None})

    def test_rejects_duplicates_and_ambiguity(self):
        with self.assertRaises(minyaml.YamlSubsetError):
            minyaml.loads("a: 1\na: 2\n")
        with self.assertRaises(minyaml.YamlSubsetError):
            minyaml.loads("a: b: c\n")
        with self.assertRaises(minyaml.YamlSubsetError):
            minyaml.loads("a: &anchor 1\n")


class ManifestCompletenessTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.m = load_manifest()

    def test_top_level(self):
        for k in ("schema_version", "manifest_version", "owner", "datasets", "excluded_datasets"):
            self.assertIn(k, self.m)
        self.assertIsInstance(self.m["schema_version"], int)
        self.assertEqual(self.m["owner"], "dataset-engineer")

    def test_primary_is_dblp(self):
        roles = {d["id"]: d["role"] for d in self.m["datasets"]}
        self.assertEqual(roles.get("dblp"), "primary")
        self.assertEqual(sum(1 for r in roles.values() if r == "primary"), 1)

    def test_required_fields(self):
        for d in self.m["datasets"]:
            with self.subTest(dataset=d.get("id")):
                missing = [f for f in REQUIRED_DATASET_FIELDS if d.get(f) in (None, "", [], {})]
                self.assertEqual(missing, [], f"missing fields: {missing}")
                lic_missing = [f for f in REQUIRED_LICENSE_FIELDS if not d["license"].get(f)]
                self.assertEqual(lic_missing, [])
                self.assertIn("id", d["snapshot"])
                self.assertIn("upstream", d["checksums"])
                self.assertIn("raw", d["s3_prefixes"])
                for k in ("script", "command", "seed"):
                    self.assertIn(k, d["sampling"])
                for s in d["samples"]:
                    self.assertEqual([f for f in REQUIRED_SAMPLE_FIELDS if f not in s], [])
                for lk in d["linkage_keys"]:
                    for f in ("key", "field", "normalization"):
                        self.assertIn(f, lk)

    def test_new_required_fields_are_well_formed(self):
        for d in self.m["datasets"]:
            with self.subTest(dataset=d["id"]):
                self.assertEqual(d["owner"], "dataset-engineer")
                self.assertIsInstance(d["in_required_portfolio"], bool)
                self.assertRegex(d["documentation_url"], r"^https://\S+$")
                cmd = d["retrieval_command"]
                m = re.match(r"^python3 -I (datasets/scripts/fetch_[a-z]+\.py)( |$)", cmd)
                self.assertIsNotNone(m, cmd)
                self.assertTrue((REPO / m.group(1)).is_file(), m.group(1))
                us = d["upstream_schema"]
                for k in ("name", "version", "source"):
                    self.assertTrue(isinstance(us.get(k), str) and us[k].strip(), (d["id"], k))
                sizes = d["sizes"]
                self.assertEqual(set(sizes), {"observed", "published", "estimated"})
                self.assertTrue(sizes["observed"], "every dataset has at least one observed size")
                for kind in ("observed", "published"):
                    for e in sizes[kind]:
                        self.assertTrue(e.get("metric") and e.get("value") is not None and e.get("source"), e)
                for e in sizes["estimated"]:
                    self.assertTrue(e.get("metric") and e.get("value") is not None and e.get("basis"), e)

    def test_no_tbd_integrity_values(self):
        text = MANIFEST.read_text(encoding="utf-8")
        self.assertNotRegex(text, r"(?i)\bTBD\b")
        self.assertNotIn("see per-file", text)
        for d in self.m["datasets"]:
            with self.subTest(dataset=d["id"]):
                up = d["checksums"]["upstream"]
                self.assertRegex(up["value"], UPSTREAM_RE)
                self.assertTrue(up.get("source") and up.get("how_verified"))
                if "bulk_release" in up:
                    self.assertRegex(up["bulk_release"]["value"], UPSTREAM_RE)
                    self.assertTrue(up["bulk_release"].get("verified_by"))
                self.assertTrue(d["checksums"]["acquisitions"])
                for a in d["checksums"]["acquisitions"]:
                    if a["path"].endswith("/"):
                        self.assertRegex(a["inventory_sha256"], SHA_RE)
                        self.assertIsInstance(a["files"], int)
                        self.assertIsInstance(a["bytes"], int)
                        self.assertIn("raw_inventory.py", a["inventory_command"])
                    else:
                        self.assertRegex(a["sha256"], SHA_RE)

    def test_portfolio_consistent(self):
        p = self.m["portfolio"]
        table = set(p["specification_table"])
        by_id = {d["id"]: d for d in self.m["datasets"]}
        self.assertIn("dblp", by_id)
        in_table = sorted(i for i, d in by_id.items()
                          if d["in_required_portfolio"] and d["specification_table_entry"] in table)
        self.assertEqual(sorted(p["required_members"]), sorted(["dblp"] + in_table))
        self.assertEqual(p["required_met"], len(in_table) >= 3)
        self.assertTrue(p["required_met"])
        for i, d in by_id.items():
            # The flag is true exactly for dblp and for specification-table datasets.
            self.assertEqual(d["in_required_portfolio"], i == "dblp" or d["specification_table_entry"] in table, i)
        rec = {"openalex", "orcid"} <= set(by_id) and bool({"crossref", "semanticscholar"} & set(by_id))
        self.assertEqual(p["recommended_met"], rec)
        if not rec:
            self.assertTrue(p["recommended_missing"] and p["recommended_missing_reason"])
        self.assertFalse(by_id["ror"]["in_required_portfolio"])
        self.assertEqual(p["extras_outside_table"], ["ror"])
        for x in self.m["excluded_datasets"]:
            self.assertIs(x["in_required_portfolio"], False, x["id"])

    def test_core_source_type_wire_values_match(self):
        """Read core's SourceType (read-only) and check the manifest uses only its wire names."""
        if not CORE_ENUMS.is_file():
            self.skipTest("core Enums.scala not present")
        text = CORE_ENUMS.read_text(encoding="utf-8")
        block = text.split("enum SourceType", 1)[1].split("object SourceType", 1)[0]
        core = set(re.findall(r'extends SourceType\("([^"]+)"\)', block))
        self.assertEqual(core, SOURCE_TYPES)

    def test_source_types_are_core_wire_values(self):
        ids = [d["id"] for d in self.m["datasets"]]
        self.assertEqual(len(ids), len(set(ids)))
        for d in self.m["datasets"]:
            self.assertIn(d["source_type"], SOURCE_TYPES)
            self.assertEqual(d["id"], d["source_type"])
        for x in self.m["excluded_datasets"]:
            for f in ("id", "decision", "reason", "license_record", "specification_table_entry"):
                self.assertIn(f, x)
            self.assertTrue((REPO / x["license_record"]).is_file())
            if not x["source_type"].startswith("N/A"):
                self.assertIn(x["source_type"], SOURCE_TYPES)
                self.assertNotIn(x["source_type"], ids, "a dataset cannot be both acquired and excluded")

    def test_referenced_files_exist(self):
        for d in self.m["datasets"]:
            self.assertTrue((REPO / d["license"]["file"]).is_file(), d["license"]["file"])
            self.assertTrue((REPO / d["schema"]["file"]).is_file(), d["schema"]["file"])
            self.assertTrue((REPO / d["sampling"]["script"]).is_file(), d["sampling"]["script"])

    def test_checksum_format(self):
        for d in self.m["datasets"]:
            for s in d["samples"]:
                self.assertRegex(s["sha256"], SHA_RE)
            for a in d["checksums"].get("acquisitions", []):
                self.assertRegex(a.get("sha256") or a.get("inventory_sha256"), SHA_RE)
            self.assertRegex(d["checksums"]["upstream"]["value"], UPSTREAM_RE)

    def test_s3_prefixes_are_templated(self):
        for d in self.m["datasets"]:
            for name, prefix in d["s3_prefixes"].items():
                with self.subTest(dataset=d["id"], prefix=name):
                    self.assertTrue(prefix.startswith("s3://${SCHOLARCHAIN_RAW_BUCKET}/"), prefix)
                    self.assertTrue(prefix.endswith("/"))
                    self.assertNotRegex(prefix, r"\d{12}")

    def test_every_acquisition_states_its_script_revision(self):
        for d in self.m["datasets"]:
            for a in d["checksums"]["acquisitions"]:
                with self.subTest(dataset=d["id"], path=a["path"]):
                    self.assertRegex(a["script_revision"], r"^(legacy-unrecorded|sha256:[0-9a-f]{64})$")

    def test_no_real_bucket_or_account_ids_anywhere(self):
        text = MANIFEST.read_text(encoding="utf-8")
        for m in re.finditer(r"s3://([^/\s\"]+)", text):
            self.assertIn(m.group(1), {"${SCHOLARCHAIN_RAW_BUCKET}", "openalex"}, m.group(0))
        self.assertNotRegex(text, r"arn:aws:[^\s]*:\d{12}:")


class SampleIntegrityTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.m = load_manifest()
        cls.listed = {s["path"]: s for d in cls.m["datasets"] for s in d["samples"]}

    def test_every_sample_listed_and_every_listed_sample_exists(self):
        on_disk = {p.relative_to(REPO).as_posix() for p in (DATASETS / "samples").rglob("*")
                   if p.is_file() and p.name not in {"SHA256SUMS", ".gitkeep"}
                   and not p.name.endswith(".prov.json")}
        self.assertEqual(on_disk, set(self.listed))
        # A provenance sidecar belongs to a listed sample; it is never a sample itself.
        for side in (DATASETS / "samples").rglob("*.prov.json"):
            rel = side.relative_to(REPO).as_posix().removesuffix(".prov.json")
            self.assertIn(rel, self.listed, side)

    def test_checksums_bytes_counts_match_manifest(self):
        for path, s in self.listed.items():
            with self.subTest(sample=path):
                p = REPO / path
                self.assertEqual("sha256:" + dslib.file_digest(p), s["sha256"])
                self.assertEqual(p.stat().st_size, s["bytes"])
                self.assertEqual(count_records(p), s["record_count"])

    def test_sha256sums_file_matches(self):
        lines = (DATASETS / "samples" / "SHA256SUMS").read_text(encoding="ascii").splitlines()
        sums = {ln.split("  ", 1)[1]: ln.split("  ", 1)[0] for ln in lines if ln}
        expected = {p.removeprefix("datasets/samples/"): s["sha256"].removeprefix("sha256:")
                    for p, s in self.listed.items()}
        self.assertEqual(sums, expected)

    def test_total_size_bound(self):
        # Smoke samples keep the original 1 MB bound. Two separately declared, separately bounded
        # artefacts are exempt: the phase 4b spread slice (5..10 MiB) and the phase 4b OpenAlex
        # seeded subset (at most 25,000,000 bytes). Nothing else is exempt.
        smoke = sum(s["bytes"] for s in self.listed.values() if s.get("spread_slice") is not True and s.get("seeded_subset") is not True)
        self.assertLess(smoke, MAX_SAMPLES_BYTES)
        self.assertEqual(smoke, self.m["smoke_samples_total_bytes"])
        slices = [p for p, s in self.listed.items() if s.get("spread_slice") is True]
        self.assertEqual(slices, [SPREAD_SLICE.relative_to(REPO).as_posix()])
        for p in slices:
            self.assertGreaterEqual(self.listed[p]["bytes"], build_samples.SPREAD_MIN_BYTES)
            self.assertLessEqual(self.listed[p]["bytes"], build_samples.SPREAD_MAX_BYTES)
        subsets = [p for p, s in self.listed.items() if s.get("seeded_subset") is True]
        self.assertEqual(subsets, ["datasets/samples/openalex/openalex-works-api-2026-11-05b-subset-441-4000.jsonl"])
        for p in subsets:
            self.assertLessEqual(self.listed[p]["bytes"], build_samples.SUBSET_MAX_BYTES)
        total = sum(s["bytes"] for s in self.listed.values())
        self.assertEqual(total, self.m["samples_total_bytes"])

    def test_synthetic_flag_matches_location(self):
        for path, s in self.listed.items():
            self.assertEqual(s["synthetic"], "/synthetic/" in path, path)


class SampleParseTests(unittest.TestCase):
    def test_dblp_sample_parses_fully(self):
        recs, bad = read_dblp(DATASETS / "samples/dblp/dblp-sample.xml")
        self.assertEqual(bad, [])
        self.assertEqual(len(recs), 63)
        tags = collections.Counter(r.tag for r in recs)
        self.assertEqual(dict(tags), {"inproceedings": 29, "proceedings": 27, "book": 2, "article": 1,
                                      "incollection": 1, "phdthesis": 1, "mastersthesis": 1, "data": 1})
        for r in recs:
            self.assertTrue(r.key and re.fullmatch(r"\d{4}-\d{2}-\d{2}", r.mdate), r.key)
        self.assertEqual(len({r.key for r in recs}), len(recs))

    def test_dblp_sample_is_well_formed_document(self):
        import xml.etree.ElementTree as ET
        text = (DATASETS / "samples/dblp/dblp-sample.xml").read_bytes().decode("latin-1")
        body = dblp_xml.resolve_entities(text.split("<dblp>", 1)[1])
        root = ET.fromstring("<dblp>" + body)
        self.assertEqual(len(root), 63)

    def test_dblp_synthetic_rejects_exactly_declared(self):
        m = load_manifest()
        decl = next(s for d in m["datasets"] for s in d["samples"] if s["path"].endswith("dblp-edge-cases.xml"))
        recs, bad = read_dblp(DATASETS / "samples/synthetic/dblp-edge-cases.xml")
        self.assertEqual(bad, decl["expected_parse_failures"])
        self.assertTrue(all(r.key.startswith("synthetic/") for r in recs))
        self.assertEqual(len(recs) + len(bad), decl["record_count"])

    def test_jsonl_samples_parse(self):
        for rel in ("openalex/openalex-works-sample.jsonl", "crossref/crossref-works-sample.jsonl",
                    "ror/ror-organizations-sample.jsonl",
                    "opencitations/opencitations-references-sample.jsonl"):
            with self.subTest(sample=rel):
                ok, bad = read_jsonl(DATASETS / "samples" / rel)
                self.assertEqual(bad, [])
                self.assertTrue(ok)
        oa, _ = read_jsonl(DATASETS / "samples/openalex/openalex-works-sample.jsonl")
        for w in oa:
            self.assertRegex(w["id"], r"^https://openalex\.org/W\d+$")
            self.assertNotIn("abstract_inverted_index", w)
        cr, _ = read_jsonl(DATASETS / "samples/crossref/crossref-works-sample.jsonl")
        for c in cr:
            self.assertNotIn("abstract", c)
            for ref in c.get("reference", []):
                self.assertLessEqual(set(ref), {"key", "DOI", "doi-asserted-by"})
        ror, _ = read_jsonl(DATASETS / "samples/ror/ror-organizations-sample.jsonl")
        for o in ror:
            self.assertTrue(any("ror_display" in n["types"] for n in o["names"]))

    def test_openalex_synthetic_rejects_exactly_declared(self):
        m = load_manifest()
        decl = next(s for d in m["datasets"] for s in d["samples"]
                    if s["path"].endswith("openalex-edge-cases.jsonl"))
        ok, bad = read_jsonl(DATASETS / "samples/synthetic/openalex-edge-cases.jsonl")
        self.assertEqual(bad, decl["expected_parse_failures"])
        self.assertTrue(all(o.get("_synthetic") is True and o.get("_expectation") for o in ok))
        self.assertEqual(sum(1 for o in ok if "id" not in o), 1)


class OpenCitationsSampleTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.rows, cls.bad = read_jsonl(OC_SAMPLE)
        cls.entry = next(d for d in load_manifest()["datasets"] if d["id"] == "opencitations")

    def test_rows_parse_with_exact_field_set(self):
        self.assertEqual(self.bad, [])
        self.assertEqual(len(self.rows), 248)
        for r in self.rows:
            self.assertEqual(set(r), set(build_samples.OPENCITATIONS_FIELDS), r.get("oci"))
            self.assertTrue(all(isinstance(v, str) for v in r.values()))
            self.assertIn(r["journal_sc"], ("yes", "no"))
            self.assertIn(r["author_sc"], ("yes", "no"))
            self.assertRegex(r["oci"], r"^\d+-\d+$")
            self.assertRegex(r["creation"], r"^(|\d{4}(-\d{2}(-\d{2})?)?)$")

    def test_unique_sorted_canonical(self):
        ocis = [r["oci"] for r in self.rows]
        self.assertEqual(ocis, sorted(set(ocis)))
        lines = OC_SAMPLE.read_text(encoding="utf-8").splitlines()
        self.assertEqual(lines, [dslib.dumps_canonical(r) for r in self.rows])

    def test_every_pid_doi_valid_and_citing_in_dblp_sample(self):
        dblp_dois = set(build_samples.dblp_sample_dois())
        for r in self.rows:
            citing = build_samples.opencitations_pids(r["citing"])
            self.assertTrue(set(citing["doi"]) & dblp_dois, r["oci"])
            for side in (r["citing"], r["cited"]):
                pids = build_samples.opencitations_pids(side)
                self.assertTrue(pids.get("omid"), side)
                for d in pids.get("doi", []):
                    self.assertRegex(dslib.normalize_doi(d) or "", DOI_CORE_RE)

    def test_join_statistics_match_manifest(self):
        stats = build_samples.opencitations_join_stats()
        self.assertEqual(stats, self.entry["sampling"]["join_statistics"])
        # Real joins, not coincidences: most pairs agree with OpenAlex, all with Crossref.
        self.assertGreaterEqual(stats["citation_pairs_also_in_openalex_referenced_works"], 200)
        self.assertEqual(stats["citation_pairs_also_in_crossref_reference_dois"],
                         stats["citation_pairs_for_crossref_sample_dois"])


class DblpPrefixStatisticsTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.st = next(d for d in load_manifest()["datasets"] if d["id"] == "dblp")["prefix_statistics"]

    def test_internal_consistency(self):
        st = self.st
        self.assertEqual(sum(st["records_by_tag"].values()), st["complete_records"])
        self.assertEqual(set(st["records_by_tag"]), set(dblp_xml.RECORD_TAGS))
        self.assertEqual(sum(st["records_by_tag"][t] for t in inspect_dblp_prefix.WORK_TAGS), st["complete_works"])
        self.assertEqual(sum(st["works_with_ge2_authors_by_tag"].values()), st["works_with_ge2_authors"])
        self.assertLessEqual(st["works_with_ge2_authors"] + st["works_with_zero_authors"], st["complete_works"])
        for k in ("complete_record", "work", "work_exclusions", "author_count"):
            self.assertTrue(st["definitions"][k])

    def test_matches_recomputation_on_local_prefix(self):
        if not DBLP_PREFIX.is_file():
            self.skipTest("raw dblp prefix not present (expected in CI)")
        data = DBLP_PREFIX.read_bytes()
        self.assertEqual("sha256:" + dslib.sha256_bytes(data), self.st["input_sha256"])
        got = inspect_dblp_prefix.prefix_stats(inspect_dblp_prefix.decompress_prefix(data).decode("latin-1"))
        for k, v in self.st.items():
            if k in got:
                self.assertEqual(got[k], v, k)


def bounded_prefix_problems(acq: dict, snapshot_id: str, parent_bytes: int) -> list[str]:
    """Why an acquisition of a byte-range cut does not properly describe itself; [] when it does."""
    m = BYTE_RANGE_PATH_RE.search(acq["path"])
    if not m:
        return []
    first, last = int(m.group(1)), int(m.group(2))
    problems = []
    if acq.get("snapshot_label") != f"{snapshot_id}-prefix-{last}":
        problems.append("snapshot_label")
    if acq.get("parent_snapshot") != snapshot_id:
        problems.append("parent_snapshot")
    if acq.get("byte_range") != [first, last] or first != 0:
        problems.append("byte_range")
    if acq.get("content_range") != f"bytes {first}-{last}/{parent_bytes}":
        problems.append("content_range")
    if acq.get("bytes") != last - first + 1 or acq.get("bytes", parent_bytes) >= parent_bytes:
        problems.append("bytes")
    if acq.get("bounded_prefix") is not True:
        problems.append("bounded_prefix")
    if acq.get("corpus_complete") is not False:
        problems.append("corpus_complete")
    if not SHA_RE.match(str(acq.get("sha256"))):
        problems.append("sha256")
    verification = acq.get("verification") or {}
    if not all(verification.get(k) for k in ("verified_on", "command", "method", "result")):
        problems.append("verification")
    return problems


def sample_label_problems(sample: dict, dataset_id: str, snapshot_id: str,
                          additional_snapshot_ids: tuple[str, ...] | list[str] = ()) -> list[str]:
    """Why a samples[] entry does not properly state what it is; [] when it does.

    A real sample's parent is the dataset's snapshot.id, or one of the snapshot IDs the dataset
    declares in snapshot.additional_snapshot_ids; its label is always <parent>-sample-<record_count>.
    """
    problems = []
    synthetic = sample.get("synthetic")
    if not isinstance(synthetic, bool):
        return ["synthetic"]
    count = sample.get("record_count")
    if synthetic:
        label, parent = f"{dataset_id}-synthetic-{count}", None
    else:
        declared = sample.get("parent_snapshot")
        parent = declared if declared in additional_snapshot_ids else snapshot_id
        label = f"{parent}-sample-{count}"
    if sample.get("snapshot_label") != label:
        problems.append("snapshot_label")
    if "parent_snapshot" not in sample or sample["parent_snapshot"] != parent:
        problems.append("parent_snapshot")
    if sample.get("corpus_complete") is not False:
        problems.append("corpus_complete")
    return problems


def entry_closed_by(line: str, dash_indent: int) -> bool:
    """Same rule as closedBy in ManifestInfo.parse: a real line no deeper than the entry's own dash."""
    stripped = line.strip()
    return bool(stripped) and not stripped.startswith("#") and line.index(stripped) <= dash_indent


def scan_input_entries(text: str) -> dict[str, dict[str, str]]:
    """Fields per `- path:` entry, by the same line rules as ManifestInfo.parse in PipelineConfig.scala.

    Values are raw text, so `parent_snapshot: null` reads "null". The first value of a field wins, and
    an entry without a flat sha256 (a raw directory has inventory_sha256) lists no file and is dropped.
    """
    field_res = {
        "sha256": re.compile(r'^\s+sha256:\s*"?(sha256:[0-9a-f]{64})"?\s*$'),
        "snapshot_label": re.compile(r'^\s+snapshot_label:\s*"?([^"\s]+)"?\s*$'),
        "parent_snapshot": re.compile(r'^\s+parent_snapshot:\s*"?([^"\s]+)"?\s*$'),
        "synthetic": re.compile(r"^\s+synthetic:\s*(true|false)\s*$"),
    }
    found: dict[str, dict[str, str]] = {}
    current, path, dash_indent, fields = None, None, 0, {}

    def close() -> None:
        nonlocal path, fields
        if path is not None and "sha256" in fields:
            found[path] = fields
        path, fields = None, {}

    for line in text.splitlines():
        if line.startswith("excluded_datasets:"):
            break
        if path is not None and entry_closed_by(line, dash_indent):
            close()
        dataset = re.match(r"^\s*- id:\s*(\S+)\s*$", line)
        entry = re.match(r'^(\s*)- path:\s*"?([^"\s]+)"?\s*$', line)
        if dataset:
            current = dataset.group(1)
        elif entry:
            # As in the Scala, an entry is only opened inside a dataset.
            path, dash_indent, fields = (entry.group(2), len(entry.group(1)), {}) if current else (None, 0, {})
        elif path is not None:
            for name, pattern in field_res.items():
                m = pattern.match(line)
                if m:
                    fields.setdefault(name, m.group(1))
    close()
    return found


def scan_input_field(text: str, field: str) -> dict[str, str]:
    """Raw text of `field` for each listed input that has it."""
    return {p: f[field] for p, f in scan_input_entries(text).items() if field in f}


def scan_path_checksums(text: str) -> dict[str, str]:
    """The manifest's path-to-sha256 pairs, read by line, as a reader without a YAML library would."""
    return scan_input_field(text, "sha256")


def scan_snapshots_like_hadoop(text: str) -> dict[str, str]:
    """Same rules as ManifestInfo.parse in modules/hadoop PipelineConfig.scala, which reads by line."""
    snapshots, current, in_snapshot = {}, None, False
    for line in text.splitlines():
        if line.startswith("excluded_datasets:"):
            break
        dataset = re.match(r"^\s*- id:\s*(\S+)\s*$", line)
        snapshot_id = re.match(r"^\s+id:\s*(\S+)\s*$", line)
        if dataset:
            current, in_snapshot = dataset.group(1), False
        elif line.strip() == "snapshot:":
            in_snapshot = True
        elif snapshot_id and in_snapshot:
            snapshots[current] = snapshot_id.group(1)
            in_snapshot = False
    return snapshots


class BoundedPrefixEntryTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.m = load_manifest()
        cls.dblp = next(d for d in cls.m["datasets"] if d["id"] == "dblp")
        cls.entry = next(a for a in cls.dblp["checksums"]["acquisitions"]
                         if a["path"] == DBLP_PREFIX.relative_to(REPO).as_posix())
        cls.parent_bytes = next(e["value"] for e in cls.dblp["sizes"]["observed"]
                                if e["metric"] == "compressed_bytes_content_length")

    def test_prefix_entry_states_exact_values(self):
        e = self.entry
        self.assertEqual(e["snapshot_label"], "dblp-2026-10-03-prefix-33554431")
        self.assertEqual(e["parent_snapshot"], "dblp-2026-10-03")
        self.assertEqual(e["byte_range"], [0, 33554431])
        self.assertIs(e["bounded_prefix"], True)
        self.assertIs(e["corpus_complete"], False)
        self.assertIs(e["verification"]["upstream_md5_verified"], False)
        self.assertEqual(e["sha256"], self.dblp["prefix_statistics"]["input_sha256"])

    def test_every_byte_range_cut_describes_itself(self):
        for d in self.m["datasets"]:
            for a in d["checksums"]["acquisitions"]:
                with self.subTest(path=a["path"]):
                    self.assertEqual(bounded_prefix_problems(a, d["snapshot"]["id"], self.parent_bytes), [])

    def test_incomplete_entries_are_refused(self):
        # A rule that accepts everything is no rule: each damaged copy must name what is wrong.
        damaged = [("snapshot_label", "dblp-2026-10-03"), ("snapshot_label", None),
                   ("parent_snapshot", "dblp-2026-09-01"), ("byte_range", [0, 33554432]),
                   ("content_range", "bytes 0-33554431/1"), ("bytes", 33554431), ("bounded_prefix", False),
                   ("corpus_complete", True), ("corpus_complete", None), ("sha256", "abc"),
                   ("verification", {})]
        for field, value in damaged:
            with self.subTest(field=field, value=value):
                bad = dict(self.entry)
                bad[field] = value
                self.assertIn(field, bounded_prefix_problems(bad, "dblp-2026-10-03", self.parent_bytes))
        self.assertEqual(bounded_prefix_problems({"path": "datasets/raw/x/whole.xml.gz"}, "x", 1), [])

    def test_label_is_distinct_and_safe_as_a_path_segment(self):
        label = self.entry["snapshot_label"]
        self.assertRegex(label, r"^[a-z0-9][a-z0-9.-]*$")  # used in .../snapshot=<label>/...
        self.assertNotIn(label, {d["snapshot"]["id"] for d in self.m["datasets"]})

    def test_local_file_and_sidecar_match_entry(self):
        if not DBLP_PREFIX.is_file():
            self.skipTest("raw dblp prefix not present (expected in CI)")
        self.assertEqual("sha256:" + dslib.file_digest(DBLP_PREFIX), self.entry["sha256"])
        self.assertEqual(DBLP_PREFIX.stat().st_size, self.entry["bytes"])
        side = json.loads(dslib.sidecar_path(DBLP_PREFIX).read_text(encoding="utf-8"))
        self.assertEqual("sha256:" + side["sha256"], self.entry["sha256"])
        self.assertEqual(side["byte_range"], self.entry["byte_range"])
        self.assertEqual(side["content_range"], self.entry["content_range"])
        self.assertEqual(side["snapshot"], self.entry["parent_snapshot"])


class SampleLabelTests(unittest.TestCase):
    EXPECTED = {
        "datasets/samples/dblp/dblp-sample.xml": ("dblp-2026-10-03-sample-63", "dblp-2026-10-03", False),
        "datasets/samples/synthetic/dblp-edge-cases.xml": ("dblp-synthetic-13", None, True),
        "datasets/samples/openalex/openalex-works-sample.jsonl":
            ("openalex-api-2026-10-27-sample-41", "openalex-api-2026-10-27", False),
        "datasets/samples/synthetic/openalex-edge-cases.jsonl": ("openalex-synthetic-6", None, True),
        "datasets/samples/crossref/crossref-works-sample.jsonl":
            ("crossref-api-2026-10-27-sample-10", "crossref-api-2026-10-27", False),
        "datasets/samples/opencitations/opencitations-references-sample.jsonl":
            ("opencitations-api-2026-10-28-sample-248", "opencitations-api-2026-10-28", False),
        "datasets/samples/ror/ror-organizations-sample.jsonl":
            ("ror-api-2026-10-27-sample-15", "ror-api-2026-10-27", False),
        "datasets/samples/dblp/dblp-2026-10-03-spread-441.xml":
            ("dblp-2026-10-03-sample-19516", "dblp-2026-10-03", False),
        "datasets/samples/openalex/openalex-works-api-2026-11-05b-subset-441-4000.jsonl":
            ("openalex-api-2026-11-05b-sample-4000", "openalex-api-2026-11-05b", False),
    }

    @classmethod
    def setUpClass(cls):
        cls.m = load_manifest()

    def samples(self):
        return [(d, s) for d in self.m["datasets"] for s in d["samples"]]

    def test_exact_values(self):
        got = {s["path"]: (s["snapshot_label"], s["parent_snapshot"], s["synthetic"]) for _, s in self.samples()}
        self.assertEqual(got, self.EXPECTED)

    def test_every_sample_follows_the_convention(self):
        for d, s in self.samples():
            with self.subTest(sample=s["path"]):
                self.assertEqual(sample_label_problems(s, d["id"], d["snapshot"]["id"],
                                                       d["snapshot"].get("additional_snapshot_ids", [])), [])

    def test_undeclared_parent_snapshot_is_refused(self):
        sub = next(s for _, s in self.samples() if "subset-441-4000" in s["path"])
        self.assertEqual(sample_label_problems(sub, "openalex", "openalex-api-2026-10-27",
                                               ["openalex-api-2026-11-05b"]), [])
        self.assertIn("parent_snapshot", sample_label_problems(sub, "openalex", "openalex-api-2026-10-27"))
        relabelled = dict(sub, snapshot_label="openalex-api-2026-10-27-sample-4000")
        self.assertIn("snapshot_label", sample_label_problems(relabelled, "openalex", "openalex-api-2026-10-27",
                                                              ["openalex-api-2026-11-05b"]))

    def test_damaged_entries_are_refused(self):
        real = next(s for d, s in self.samples() if s["path"].endswith("dblp-sample.xml"))
        synth = next(s for d, s in self.samples() if s["path"].endswith("dblp-edge-cases.xml"))
        snap = "dblp-2026-10-03"
        cases = [(real, "snapshot_label", snap), (real, "snapshot_label", None),
                 (real, "parent_snapshot", None), (real, "corpus_complete", True),
                 (synth, "snapshot_label", snap), (synth, "parent_snapshot", snap),
                 (synth, "corpus_complete", None), (real, "synthetic", "false")]
        for base, field, value in cases:
            with self.subTest(sample=base["path"], field=field, value=value):
                bad = dict(base)
                bad[field] = value
                self.assertIn(field, sample_label_problems(bad, "dblp", snap))
        missing = {k: v for k, v in synth.items() if k != "parent_snapshot"}
        self.assertIn("parent_snapshot", sample_label_problems(missing, "dblp", snap))
        # A real file flagged synthetic no longer fits its label, so the flag cannot be flipped alone.
        flipped = dict(real)
        flipped["synthetic"] = True
        self.assertIn("snapshot_label", sample_label_problems(flipped, "dblp", snap))

    def test_labels_are_unique_safe_and_never_a_snapshot_id(self):
        snapshot_ids = {d["snapshot"]["id"] for d in self.m["datasets"]}
        labels = [e["snapshot_label"] for d in self.m["datasets"]
                  for e in d["samples"] + d["checksums"]["acquisitions"] if "snapshot_label" in e]
        self.assertEqual(len(labels), 10)
        self.assertEqual(len(labels), len(set(labels)))
        for label in labels:
            with self.subTest(label=label):
                self.assertNotIn(label, snapshot_ids)
                self.assertRegex(label, r"^[a-z0-9][a-z0-9.-]*$")

    def test_manifest_version_follows_generated_on(self):
        self.assertRegex(self.m["manifest_version"], r"^\d{4}-\d{2}-\d{2}\.[1-9]\d*$")
        self.assertEqual(self.m["manifest_version"].rsplit(".", 1)[0], self.m["generated_on"])
        self.assertNotEqual(self.m["manifest_version"], "2026-10-28.1")


class DriverChecksumLookupTests(unittest.TestCase):
    """What a pipeline driver without a YAML library needs from this manifest."""

    @classmethod
    def setUpClass(cls):
        cls.text = MANIFEST.read_text(encoding="utf-8")
        cls.m = minyaml.loads(cls.text)
        cls.scanned = scan_path_checksums(cls.text)

    def test_line_scan_agrees_with_the_parsed_manifest(self):
        parsed = {}
        for d in self.m["datasets"]:
            for entry in d["samples"] + d["checksums"]["acquisitions"]:
                if "sha256" in entry:
                    self.assertNotIn(entry["path"], parsed, "a path has one checksum")
                    parsed[entry["path"]] = entry["sha256"]
        self.assertEqual(self.scanned, parsed)

    def test_every_local_bounded_run_input_has_a_checksum(self):
        if not LOCAL_BOUNDED_RUN.is_file():
            self.skipTest("LocalBoundedRun.scala not present")
        source = LOCAL_BOUNDED_RUN.read_text(encoding="utf-8")
        # Read-only drift check: a new input added there without a manifest checksum fails here.
        samples = re.findall(r'"([a-z]+/[A-Za-z0-9._-]+\.(?:xml|jsonl))"', source)
        raw = re.findall(r'"(datasets/raw/[^"]+)"', source)
        self.assertEqual(len(set(samples)), 9, samples)
        self.assertEqual(len(raw), 1, raw)
        for rel in [f"datasets/samples/{s}" for s in samples] + raw:
            with self.subTest(input=rel):
                self.assertRegex(self.scanned.get(rel, ""), SHA_RE)
                self.assertIn(rel, scan_input_field(self.text, "snapshot_label"))
                self.assertIn(rel, scan_input_field(self.text, "parent_snapshot"))
                self.assertIn(scan_input_field(self.text, "synthetic").get(rel), ("true", "false"))

    def test_line_scan_of_labels_and_markers_agrees_with_the_parsed_manifest(self):
        inputs = [e for d in self.m["datasets"] for e in d["samples"] + d["checksums"]["acquisitions"]
                  if "snapshot_label" in e]
        labels = scan_input_field(self.text, "snapshot_label")
        parents = scan_input_field(self.text, "parent_snapshot")
        synthetic = scan_input_field(self.text, "synthetic")
        self.assertEqual(len(inputs), 10)
        self.assertEqual(set(labels), {e["path"] for e in inputs})
        for e in inputs:
            with self.subTest(input=e["path"]):
                self.assertEqual(labels[e["path"]], e["snapshot_label"])
                self.assertEqual(parents[e["path"]], e["parent_snapshot"] or "null")
                self.assertEqual(synthetic[e["path"]], str(e["synthetic"]).lower())

    def test_hadoop_line_reader_still_gets_each_snapshot_id(self):
        expected = {d["id"]: d["snapshot"]["id"] for d in self.m["datasets"]}
        self.assertEqual(scan_snapshots_like_hadoop(self.text), expected)

    def test_hadoop_line_reader_rules_match_their_source(self):
        # The copy above is only useful while the original keeps these patterns.
        source = REPO / "modules/hadoop/src/main/scala/scholarchain/hadoop/pipeline/PipelineConfig.scala"
        if not source.is_file():
            self.skipTest("PipelineConfig.scala not present")
        text = source.read_text(encoding="utf-8")
        for pattern in (r'"""^\s*- id:\s*(\S+)\s*$"""', r'"""^\s+id:\s*(\S+)\s*$"""', 'l.strip() == "snapshot:"',
                        r'''"""^(\s*)- path:\s*"?([^"\s]+)"?\s*$"""''',
                        r'''"""^\s+sha256:\s*"?(sha256:[0-9a-f]{64})"?\s*$"""''',
                        r'''"""^\s+snapshot_label:\s*"?([^"\s]+)"?\s*$"""''',
                        r'''"""^\s+parent_snapshot:\s*"?([^"\s]+)"?\s*$"""''',
                        r'"""^\s+synthetic:\s*(true|false)\s*$"""',
                        'stripped.nonEmpty && !stripped.startsWith("#") && line.indexOf(stripped) <= e.indent'):
            self.assertIn(pattern, text)


class EntryBoundaryScanTests(unittest.TestCase):
    """An entry ends at a line no deeper than its own dash. Hand-written text, not the real manifest."""

    A, B, C = ("sha256:" + c * 64 for c in "abc")

    def test_entry_without_sha256_does_not_take_a_later_sections(self):
        text = ("datasets:\n  - id: x\n    samples:\n      - path: no-checksum.txt\n        bytes: 1\n"
                f'    checksums:\n      sha256: "{self.A}"\n')
        self.assertEqual(scan_path_checksums(text), {})

    def test_line_at_the_dash_indent_also_ends_the_entry(self):
        text = ("datasets:\n  - id: x\n    samples:\n      - path: no-checksum.txt\n        bytes: 1\n"
                f'      other:\n        sha256: "{self.A}"\n')
        self.assertEqual(scan_path_checksums(text), {})

    def test_later_section_cannot_fill_labels_or_markers_either(self):
        text = (f'datasets:\n  - id: x\n    samples:\n      - path: partial.txt\n        sha256: "{self.A}"\n'
                "    other:\n      snapshot_label: wrong\n      parent_snapshot: wrong\n      synthetic: true\n")
        self.assertEqual(scan_input_entries(text), {"partial.txt": {"sha256": self.A}})

    def test_directory_entry_followed_by_a_file_entry_stays_empty(self):
        text = ("datasets:\n  - id: x\n    acquisitions:\n      - path: dir/\n"
                f'        inventory_sha256: "{self.A}"\n      - path: file.txt\n        sha256: "{self.B}"\n')
        self.assertEqual(scan_path_checksums(text), {"file.txt": self.B})

    def test_blank_lines_comments_and_deeper_lines_do_not_end_an_entry(self):
        text = ("datasets:\n  - id: x\n    samples:\n      - path: f.txt\n\n# column-zero comment\n"
                f'        verification:\n          method: m\n        sha256: "{self.A}"\n')
        self.assertEqual(scan_path_checksums(text), {"f.txt": self.A})

    def test_first_value_wins_and_excluded_section_is_not_read(self):
        text = (f'datasets:\n  - id: x\n    samples:\n      - path: f.txt\n        sha256: "{self.A}"\n'
                f'        sha256: "{self.B}"\n'
                f'excluded_datasets:\n  - id: y\n    samples:\n      - path: g.txt\n        sha256: "{self.C}"\n')
        self.assertEqual(scan_path_checksums(text), {"f.txt": self.A})

    def test_path_outside_any_dataset_is_ignored(self):
        text = f'other:\n  - path: f.txt\n    sha256: "{self.A}"\n'
        self.assertEqual(scan_path_checksums(text), {})

    def test_closing_rule_directly(self):
        self.assertTrue(entry_closed_by("    checksums:", 6))
        self.assertTrue(entry_closed_by("      other:", 6))
        self.assertTrue(entry_closed_by("      - path: x", 6))
        self.assertFalse(entry_closed_by("        sha256: x", 6))
        self.assertFalse(entry_closed_by("", 6))
        self.assertFalse(entry_closed_by("   ", 6))
        self.assertFalse(entry_closed_by("# comment", 6))


class IdentifierAndLinkageTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.dblp, _ = read_dblp(DATASETS / "samples/dblp/dblp-sample.xml")
        cls.oa, _ = read_jsonl(DATASETS / "samples/openalex/openalex-works-sample.jsonl")
        cls.cr, _ = read_jsonl(DATASETS / "samples/crossref/crossref-works-sample.jsonl")
        cls.ror, _ = read_jsonl(DATASETS / "samples/ror/ror-organizations-sample.jsonl")
        cls.dblp_dois = {dslib.normalize_doi(d) for r in cls.dblp for d in r.dois}
        cls.oa_dois = {dslib.normalize_doi(w["doi"]) for w in cls.oa}

    def test_normalisers_follow_core_rules(self):
        self.assertEqual(dslib.normalize_doi("https://dx.doi.org/10.1109/Igarss.2003.1295372"),
                         "10.1109/igarss.2003.1295372")
        self.assertEqual(dslib.normalize_doi("doi:10.1145/3539618"), "10.1145/3539618")
        self.assertIsNone(dslib.normalize_doi("https://doi.org/not-a-doi"))
        self.assertTrue(dslib.orcid_checksum_ok("0000-0002-1825-0097"))
        self.assertFalse(dslib.orcid_checksum_ok("0000-0002-1825-0098"))
        self.assertTrue(dslib.ror_checksum_ok("03v76x132"))

    def test_all_real_dois_match_core_pattern(self):
        self.assertEqual(len(self.dblp_dois), 43)
        for d in self.dblp_dois | self.oa_dois | {dslib.normalize_doi(c["DOI"]) for c in self.cr}:
            self.assertIsNotNone(d)
            self.assertRegex(d, DOI_CORE_RE)

    def test_all_real_orcids_have_valid_check_digit(self):
        orcids = {o for r in self.dblp for _, o in r.people if o}
        orcids |= {dslib.normalize_orcid(a["author"]["orcid"]) for w in self.oa
                   for a in w["authorships"] if a["author"].get("orcid")}
        self.assertEqual(len({o for r in self.dblp for _, o in r.people if o}), 50)
        for o in orcids:
            self.assertTrue(dslib.orcid_checksum_ok(o), o)

    def test_synthetic_bad_orcid_is_the_only_bad_one_and_is_labelled(self):
        recs, _ = read_dblp(DATASETS / "samples/synthetic/dblp-edge-cases.xml")
        bad = [(r.key, o) for r in recs for _, o in r.people if o and not dslib.orcid_checksum_ok(o)]
        self.assertEqual(bad, [("synthetic/dblp/BadOrcidChecksum01", "0000-0002-1825-0098")])
        rec = next(r for r in recs if r.key == "synthetic/dblp/BadOrcidChecksum01")
        self.assertIn('<note type="synthetic-expectation">DROP_IDENTIFIER', rec.raw)
        for r in recs:  # every synthetic record states its expectation
            self.assertIn('<note type="synthetic-expectation">', r.raw, r.key)

    def test_all_ror_ids_valid(self):
        ids = {dslib.normalize_ror(i["ror"]) for w in self.oa for a in w["authorships"]
               for i in a["institutions"] if i.get("ror")}
        ids |= {dslib.normalize_ror(o["id"]) for o in self.ror}
        for i in ids:
            self.assertIsNotNone(i)
            self.assertTrue(dslib.ror_checksum_ok(i), i)

    def test_doi_join_dblp_openalex(self):
        joined = self.dblp_dois & self.oa_dois
        self.assertEqual(len(joined), 41)
        self.assertEqual(self.oa_dois, joined)

    def test_doi_join_crossref_subset(self):
        cr = {dslib.normalize_doi(c["DOI"]) for c in self.cr}
        self.assertEqual(len(cr), 10)
        self.assertLessEqual(cr, self.dblp_dois & self.oa_dois)

    def test_orcid_join_dblp_openalex(self):
        d = {o for r in self.dblp for _, o in r.people if o}
        o = {dslib.normalize_orcid(a["author"]["orcid"]) for w in self.oa for a in w["authorships"]
             if a["author"].get("orcid")}
        self.assertGreaterEqual(len(d & o), 10)

    def test_ror_join_openalex_ror(self):
        oa_ror = {dslib.normalize_ror(i["ror"]) for w in self.oa for a in w["authorships"]
                  for i in a["institutions"] if i.get("ror")}
        ror_ids = {dslib.normalize_ror(o["id"]) for o in self.ror}
        self.assertEqual(len(ror_ids), 15)
        self.assertLessEqual(ror_ids, oa_ror)

    def test_venue_closure(self):
        keys = {r.key for r in self.dblp}
        for r in self.dblp:
            if r.tag == "inproceedings" and r.crossref:
                self.assertIn(r.crossref, keys, r.key)

    def test_er_edge_cases_present(self):
        bases = collections.defaultdict(set)
        for r in self.dblp:
            for n, _ in r.authors:
                b, s = dblp_xml.split_homonym(n)
                bases[b].add(s)
        homonym_groups = {b for b, s in bases.items() if len(s) >= 2}
        self.assertTrue({"Ning Xie", "Weimin Wu"} <= homonym_groups, homonym_groups)
        self.assertTrue(any(ord(c) > 127 for r in self.dblp for n, _ in r.people for c in n))
        self.assertTrue(any(not r.dois for r in self.dblp if r.tag == "inproceedings"))
        self.assertTrue(any(not r.people for r in self.dblp if r.tag != "proceedings"))
        # Mixed-case DOI upstream that must normalise.
        self.assertTrue(any(any(c.isupper() for c in d) for r in self.dblp for d in
                            [e for e in r.ees if "doi.org" in e]))

    def test_nfd_synthetic_normalises_to_real_nfc(self):
        recs, _ = read_dblp(DATASETS / "samples/synthetic/dblp-edge-cases.xml")
        nfd = next(r for r in recs if r.key == "synthetic/dblp/UnicodeNfd01")
        real = {n for r in self.dblp for n, _ in r.people}
        for n, _ in nfd.authors:
            self.assertNotIn(n, real)
            self.assertIn(unicodedata.normalize("NFC", n), real)


class ScriptSafetyTests(unittest.TestCase):
    def run_script(self, *args):
        return subprocess.run([sys.executable, "-I", *args], cwd=REPO, capture_output=True, text=True, timeout=60)

    def test_full_pull_requires_confirmation(self):
        r = self.run_script("datasets/scripts/fetch_dblp.py", "--full")
        self.assertEqual(r.returncode, 2, r.stderr)
        r = self.run_script("datasets/scripts/fetch_dblp.py", "--max-bytes", "1GiB")
        self.assertEqual(r.returncode, 2, r.stderr)
        r = self.run_script("datasets/scripts/fetch_openalex.py", "snapshot", "--entity", "works")
        self.assertEqual(r.returncode, 2, r.stderr)
        r = self.run_script("datasets/scripts/fetch_ror.py", "--full")
        self.assertEqual(r.returncode, 2, r.stderr)
        r = self.run_script("datasets/scripts/fetch_crossref.py", "--full")
        self.assertEqual(r.returncode, 3, r.stderr)
        r = self.run_script("datasets/scripts/fetch_crossref.py", "--max-dois", "2001")
        self.assertEqual(r.returncode, 2, r.stderr)
        r = self.run_script("datasets/scripts/fetch_opencitations.py", "--full")
        self.assertEqual(r.returncode, 3, r.stderr)
        r = self.run_script("datasets/scripts/fetch_opencitations.py", "--max-dois", "1000")
        self.assertEqual(r.returncode, 2, r.stderr)
        r = self.run_script("datasets/scripts/fetch_ror.py", "--full", "--dump-url", "https://example.invalid/x.zip",
                            "--confirm-bytes", str(65 * 2**20))
        self.assertEqual(r.returncode, 2, r.stderr)

    def test_non_positive_confirm_bytes_refused_before_network(self):
        # These exit during argument validation, before any HEAD or GET is attempted.
        for value in ("-1", "0"):
            with self.subTest(value=value):
                r = self.run_script("datasets/scripts/fetch_dblp.py", "--full", "--confirm-bytes", value)
                self.assertEqual(r.returncode, 2, r.stderr)
                self.assertIn("positive", r.stderr)
                r = self.run_script("datasets/scripts/fetch_dblp.py", "--full", "--confirm-bytes", "100",
                                    "--max-full-bytes", value)
                self.assertEqual(r.returncode, 2, r.stderr)
                r = self.run_script("datasets/scripts/fetch_ror.py", "--full", "--dump-url",
                                    "https://example.invalid/x.zip", "--confirm-bytes", value)
                self.assertEqual(r.returncode, 2, r.stderr)
                self.assertIn("positive", r.stderr)

    def test_no_credentials_or_env_files_in_scripts(self):
        for p in list((DATASETS / "scripts").glob("*.py")) + [Path(__file__)]:
            text = p.read_text(encoding="utf-8")
            with self.subTest(script=p.name):
                self.assertNotRegex(text, r"AKIA[0-9A-Z]{16}")
                self.assertNotRegex(text, r"""open\([^)]*['"][^'"]*\.env""")
                self.assertNotRegex(text, r"(?i)aws_secret_access_key\s*=")
                self.assertNotRegex(text, r"[A-Za-z0-9._%+-]+@(gmail|yahoo|outlook|hotmail)\.com")

    def test_redaction(self):
        u = dslib.redact_url("https://api.openalex.org/works?filter=doi:x&mailto=a@b.c&api_key=K")
        self.assertNotIn("a@b.c", u)
        self.assertNotIn("=K", u)

    def test_writes_outside_datasets_refused(self):
        with self.assertRaises(PermissionError):
            dslib.ensure_inside_datasets(REPO / "modules" / "x")


class _FakeResp:
    def __init__(self, payload: bytes):
        self._b = payload
        self._pos = 0

    def read(self, n=-1):
        n = len(self._b) - self._pos if n is None or n < 0 else n
        chunk = self._b[self._pos:self._pos + n]
        self._pos += len(chunk)
        return chunk

    def __enter__(self):
        return self

    def __exit__(self, *exc):
        return False


class _TmpRaw(unittest.TestCase):
    """Redirects dslib.RAW_DIR to a throw-away directory inside datasets/work (git-ignored)."""

    def setUp(self):
        (DATASETS / "work").mkdir(exist_ok=True)
        self._tmp = tempfile.TemporaryDirectory(dir=DATASETS / "work")
        self.addCleanup(self._tmp.cleanup)
        self.raw = Path(self._tmp.name).resolve() / "raw"
        self.raw.mkdir()
        old = dslib.RAW_DIR
        dslib.RAW_DIR = self.raw
        self.addCleanup(setattr, dslib, "RAW_DIR", old)
        self.base = self.raw / "openalex" / "snapshot-test"


class ProvenanceStampTests(_TmpRaw):
    HEX64 = re.compile(r"^[0-9a-f]{64}$")

    def test_sidecar_records_script_version_and_git_state(self):
        target = self.raw / "dblp" / "x.bin"
        dslib.write_raw_once(target, b"abc", {"dataset_id": "dblp", "source_type": "dblp",
                                              "script": "datasets/scripts/fetch_dblp.py"})
        side = json.loads(dslib.sidecar_path(target).read_text(encoding="utf-8"))
        self.assertEqual(dslib.file_digest(DATASETS / "scripts" / "fetch_dblp.py"), side["script_sha256"])
        self.assertEqual(dslib.file_digest(DATASETS / "scripts" / "dslib.py"), side["dslib_sha256"])
        self.assertIn("git_commit", side)
        self.assertIn("git_dirty", side)
        self.assertTrue(side["git_commit"] is None or re.fullmatch(r"[0-9a-f]{40}", side["git_commit"]))
        self.assertIn(side["git_dirty"], (None, True, False))
        self.assertEqual(side["source_type"], side["source_type"].lower())

    def test_git_unavailable_is_recorded_as_null_and_never_fails(self):
        for exc in (FileNotFoundError("no git"), subprocess.TimeoutExpired("git", 1)):
            with mock.patch.object(dslib.subprocess, "run", side_effect=exc):
                self.assertEqual({"git_commit": None, "git_dirty": None}, dslib.git_state())

    def test_git_failure_exit_code_is_null(self):
        bad = subprocess.CompletedProcess(["git"], 128, stdout="", stderr="not a git repository")
        with mock.patch.object(dslib.subprocess, "run", return_value=bad):
            self.assertEqual({"git_commit": None, "git_dirty": None}, dslib.git_state())

    def test_unreadable_script_gives_null_hash_not_a_guess(self):
        rev = dslib.script_revision("datasets/scripts/does_not_exist.py")
        self.assertIsNone(rev["script_sha256"])
        self.assertRegex(rev["dslib_sha256"], self.HEX64)

    def test_every_fetcher_declares_its_script_for_the_stamp(self):
        for p in (DATASETS / "scripts").glob("fetch_*.py"):
            with self.subTest(script=p.name):
                self.assertIn(f'"script": "datasets/scripts/{p.name}"', p.read_text(encoding="utf-8"))

    def test_build_record_has_script_and_git_fields(self):
        rec = json.loads((DATASETS / "build-records" / "samples-build.json").read_text(encoding="utf-8"))
        self.assertRegex(rec["script_sha256"], self.HEX64)
        self.assertEqual("datasets/scripts/build_samples.py", rec["script"])
        # The recorded hashes must be those of the scripts on disk now. A mismatch means the
        # committed samples were built by a different script revision: report it, rebuild the
        # samples, and never edit the build record by hand to hide the difference.
        current = dslib.file_digest(DATASETS / "scripts" / "build_samples.py")
        self.assertEqual(rec["script_sha256"], current,
                         f"build_samples.py changed since the samples were built: recorded "
                         f"{rec['script_sha256']}, current {current}")
        current_dslib = dslib.file_digest(DATASETS / "scripts" / "dslib.py")
        self.assertEqual(rec["dslib_sha256"], current_dslib,
                         f"dslib.py changed since the samples were built: recorded "
                         f"{rec['dslib_sha256']}, current {current_dslib}")
        self.assertIn("git_commit", rec)
        self.assertIn("git_dirty", rec)
        self.assertEqual(dslib.file_digest(DATASETS / "samples" / "SHA256SUMS"),
                         rec["samples_sha256sums_sha256"])


class OpenAlexSnapshotSafetyTests(_TmpRaw):
    def fetch(self, key, payload, expected, opener=None):
        return fetch_openalex.fetch_snapshot_file(
            self.base, key, expected, 1, "test", opener or (lambda url: _FakeResp(payload)))

    def test_matching_size_accepted_with_verified_sidecar(self):
        data = b"x" * 100
        self.assertEqual("written", self.fetch("data/works/a.gz", data, 100))
        t = self.base / "data/works/a.gz"
        self.assertEqual(data, t.read_bytes())
        side = json.loads(dslib.sidecar_path(t).read_text(encoding="utf-8"))
        self.assertTrue(side["size_verified_against_manifest"])
        self.assertEqual(dslib.sha256_bytes(data), side["sha256"])
        self.assertRegex(side["script_sha256"], r"^[0-9a-f]{64}$")
        self.assertFalse(list(self.base.rglob("*.partial")))

    def test_size_mismatch_fails_and_removes_partial(self):
        for payload in (b"x" * 99, b"x" * 101):
            with self.assertRaises(dslib.FetchError):
                self.fetch("data/works/b.gz", payload, 100)
            self.assertFalse((self.base / "data/works/b.gz").exists())
            self.assertFalse(list(self.base.rglob("*.partial")))
            self.assertFalse(list(self.base.rglob("*.prov.json")))

    def test_interrupted_download_removes_partial(self):
        class Boom(_FakeResp):
            def read(self, n=-1):
                if self._pos:
                    raise OSError("connection reset")
                return super().read(10)
        with self.assertRaises(OSError):
            self.fetch("data/works/c.gz", b"x" * 100, 100, lambda url: Boom(b"x" * 100))
        self.assertFalse(list(self.base.rglob("*.partial")))
        self.assertFalse((self.base / "data/works/c.gz").exists())

    def test_existing_file_with_matching_size_is_skipped_without_network(self):
        t = self.base / "data/works/d.gz"
        t.parent.mkdir(parents=True)
        t.write_bytes(b"y" * 50)

        def no_network(url):
            raise AssertionError("must not fetch")
        self.assertEqual("skipped", self.fetch("data/works/d.gz", b"", 50, no_network))
        self.assertEqual(b"y" * 50, t.read_bytes())

    def test_existing_file_with_other_size_is_not_overwritten(self):
        t = self.base / "data/works/e.gz"
        t.parent.mkdir(parents=True)
        t.write_bytes(b"old-evidence")

        def no_network(url):
            raise AssertionError("must not fetch")
        with self.assertRaises(dslib.RawImmutableError):
            self.fetch("data/works/e.gz", b"z" * 100, 100, no_network)
        self.assertEqual(b"old-evidence", t.read_bytes())

    def test_mismatch_does_not_touch_other_existing_files(self):
        other = self.base / "data/works/keep.gz"
        other.parent.mkdir(parents=True)
        other.write_bytes(b"keep")
        with self.assertRaises(dslib.FetchError):
            self.fetch("data/works/f.gz", b"short", 100)
        self.assertEqual(b"keep", other.read_bytes())

    def test_path_traversal_and_absolute_paths_rejected(self):
        bad = ["../escape.gz", "data/../../escape.gz", "/etc/passwd", "..", "", "data\\..\\x",
               "C:/x", "a\0b"]
        for key in bad:
            with self.subTest(key=key):
                with self.assertRaises(ValueError):
                    self.fetch(key, b"x", 1)
                with self.assertRaises(ValueError):
                    fetch_openalex.plan_snapshot_file(
                        self.base, {"url": "s3://openalex/" + key, "meta": {"content_length": 1}})
        self.assertFalse((self.raw.parent / "escape.gz").exists())

    def test_symlink_escape_rejected(self):
        outside = self.raw.parent / "outside"
        outside.mkdir()
        (self.base / "data").mkdir(parents=True)
        (self.base / "data" / "link").symlink_to(outside)
        with self.assertRaises(ValueError):
            self.fetch("data/link/x.gz", b"x", 1)
        self.assertFalse(list(outside.iterdir()))

    def test_manifest_entry_validation(self):
        ok = fetch_openalex.plan_snapshot_file(
            self.base, {"url": "s3://openalex/data/works/updated_date=2026-01-01/part_000.gz",
                        "meta": {"content_length": 7, "record_count": 3}})
        self.assertEqual(("data/works/updated_date=2026-01-01/part_000.gz", 7, 3), ok)
        for entry in ({"url": "https://evil.example/x", "meta": {"content_length": 1}},
                      {"url": "s3://other-bucket/x", "meta": {"content_length": 1}},
                      {"url": "s3://openalex/x", "meta": {}},
                      {"url": "s3://openalex/x", "meta": {"content_length": "7"}},
                      {"url": "s3://openalex/x", "meta": {"content_length": True}}):
            with self.subTest(entry=entry):
                with self.assertRaises(ValueError):
                    fetch_openalex.plan_snapshot_file(self.base, entry)

    def test_snapshot_command_validates_all_paths_before_downloading(self):
        man_dir = self.raw / "openalex" / "snapshot-test" / "manifests"
        man_dir.mkdir(parents=True)
        man = man_dir / "works.manifest.json"
        body = json.dumps({"content_length": 2, "files": [
            {"url": "s3://openalex/data/works/ok.gz", "meta": {"content_length": 1}},
            {"url": "s3://openalex/../evil.gz", "meta": {"content_length": 1}}]}).encode()
        dslib.write_raw_once(man, body, {"dataset_id": "openalex", "script": "x"})
        args = fetch_openalex.argparse.Namespace(full=True, confirm_bytes=2, release="test", entity="works")
        with mock.patch.object(fetch_openalex, "_default_opener",
                               side_effect=AssertionError("must not download")):
            self.assertEqual(1, fetch_openalex.cmd_snapshot(args))
        self.assertFalse((self.base / "data").exists())


class DblpFullDownloadGuardTests(_TmpRaw):
    """fetch_dblp.py --full byte cap. No network: HEAD, GET, and urlopen are mocked."""

    def test_cap_rules(self):
        cap = fetch_dblp.full_download_cap
        self.assertEqual(100, cap(100, 100))
        self.assertEqual(100, cap(100, 100, 200))
        self.assertEqual(50, cap(100, None, 50))
        self.assertEqual(50, cap(100, -1, 50))
        refused = [(-1, -1, None), (-1, None, None), (0, 0, None), (0, None, 10), (-1, -1, 10),
                   (100, None, None), (100, -1, None), (100, 99, None), (100, 100, 99),
                   (100, None, 0), (100, None, -5), (True, 1, None), (100, 100, 0)]
        for args in refused:
            with self.subTest(args=args):
                with self.assertRaises(ValueError):
                    cap(*args)

    def test_content_length_parsing(self):
        p = fetch_dblp.parse_content_length
        self.assertEqual(7, p({"content-length": "7"}))
        for hdrs in ({}, {"content-length": "-1"}, {"content-length": "abc"}, {"content-length": ""}):
            with self.subTest(hdrs=hdrs):
                self.assertIsNone(p(hdrs))

    def test_stream_stops_once_cap_exceeded(self):
        class Endless:
            def __init__(self):
                self.read_total = 0

            def read(self, n=-1):
                self.read_total += n
                return b"x" * n
        import io
        src, out = Endless(), io.BytesIO()
        with self.assertRaises(dslib.FetchError):
            fetch_dblp.stream_capped(src, out, 5)
        self.assertLessEqual(len(out.getvalue()), 5)
        self.assertLessEqual(src.read_total, 6)
        for bad in (0, -1):
            with self.assertRaises(ValueError):
                fetch_dblp.stream_capped(_FakeResp(b""), io.BytesIO(), bad)
        out = io.BytesIO()
        self.assertEqual(5, fetch_dblp.stream_capped(_FakeResp(b"y" * 5), out, 5))
        self.assertEqual(b"y" * 5, out.getvalue())

    def _run_full(self, argv, head, payload=None):
        import hashlib
        md5_body = (hashlib.md5(payload or b"").hexdigest() + "  dblp-2026-10-03.xml.gz\n").encode()

        def fake_get(url, **kw):
            if not url.endswith(".md5"):
                raise AssertionError(f"unexpected GET {url}")
            return 200, {}, md5_body

        def opener(req, timeout=None):
            if payload is None:
                raise AssertionError("must not start the download")
            return _FakeResp(payload)
        with mock.patch.object(dslib, "http_get", side_effect=fake_get), \
                mock.patch.object(dslib, "http_head", return_value=head), \
                mock.patch.object(fetch_dblp.urllib.request, "urlopen", side_effect=opener):
            return fetch_dblp.main(["--full", *argv])

    def target(self):
        return self.raw / "dblp" / "dblp-2026-10-03" / "dblp-2026-10-03.xml.gz"

    def test_unknown_size_without_cap_refuses(self):
        for argv in (["--confirm-bytes", "100"], ["--confirm-bytes", "1107081001"]):
            with self.subTest(argv=argv):
                self.assertEqual(2, self._run_full(argv, {}))
                self.assertEqual(2, self._run_full(argv, {"content-length": "-1"}))
        self.assertFalse(self.target().exists())

    def test_non_positive_confirm_bytes_never_downloads(self):
        for value in ("-1", "0"):
            with self.subTest(value=value):
                self.assertEqual(2, self._run_full(["--confirm-bytes", value], {}))
                self.assertEqual(2, self._run_full(["--confirm-bytes", value, "--max-full-bytes", "10"], {}))

    def test_unknown_size_with_cap_aborts_when_body_exceeds_cap(self):
        rc = self._run_full(["--confirm-bytes", "10", "--max-full-bytes", "10"], {}, payload=b"x" * 11)
        self.assertEqual(1, rc)
        self.assertFalse(self.target().exists())
        self.assertFalse(list(self.raw.rglob("*.partial")))
        self.assertFalse(dslib.sidecar_path(self.target()).exists())

    def test_known_size_body_longer_than_reported_aborts(self):
        rc = self._run_full(["--confirm-bytes", "10"], {"content-length": "10"}, payload=b"x" * 12)
        self.assertEqual(1, rc)
        self.assertFalse(self.target().exists())
        self.assertFalse(list(self.raw.rglob("*.partial")))

    def test_known_size_within_cap_is_written_with_sidecar(self):
        rc = self._run_full(["--confirm-bytes", "10"], {"content-length": "10"}, payload=b"z" * 10)
        self.assertEqual(0, rc)
        self.assertEqual(b"z" * 10, self.target().read_bytes())
        self.assertTrue(dslib.raw_is_current(self.target()))


class RorDumpFilenameTests(unittest.TestCase):
    def test_zenodo_content_url_gives_zip_name(self):
        url = "https://zenodo.org/api/records/23500708/files/v2.15-2026-10-20-ror-data.zip/content"
        self.assertEqual("v2.15-2026-10-20-ror-data.zip", fetch_ror.dump_filename(url))
        m = load_manifest()
        ror = next(d for d in m["datasets"] if d["id"] == "ror")
        manifest_url = re.search(r"--dump-url (\S+)", ror["full_retrieval_command"]).group(1)
        self.assertEqual(ror["checksums"]["upstream"]["bulk_release"]["file"],
                         fetch_ror.dump_filename(manifest_url))

    def test_other_url_shapes(self):
        f = fetch_ror.dump_filename
        self.assertEqual("a.zip", f("https://example.invalid/x/a.zip"))
        self.assertEqual("a.zip", f("https://example.invalid/x/a.zip/"))
        self.assertEqual("a.zip", f("https://example.invalid/x/a.zip/content?download=1"))
        self.assertEqual("a.zip", f("https://example.invalid/x/a.zip/download"))

    def test_unsafe_or_missing_names_rejected(self):
        for url in ("https://example.invalid/content", "https://example.invalid/", "https://example.invalid/x/a.json",
                    "https://example.invalid/x/..%2Fa.zip", "https://example.invalid/x/.a.zip",
                    "https://example.invalid/x/%2E%2E.zip/content"):
            with self.subTest(url=url):
                with self.assertRaises(ValueError):
                    fetch_ror.dump_filename(url)


class RorFullDownloadGuardTests(_TmpRaw):
    """fetch_ror.py --full Content-Length guard. No network: HEAD, GET, and urlopen are mocked."""

    URL = "https://zenodo.org/api/records/23500708/files/v2.15-2026-10-20-ror-data.zip/content"

    def _run_full(self, head, confirm_bytes=39263398, payload=None):
        get = mock.Mock(return_value=(200, {}, payload))
        if payload is None:
            get.side_effect = AssertionError("must not start the download")
        urlopen = mock.Mock(side_effect=AssertionError("must not open any URL"))
        log = mock.Mock()
        with mock.patch.object(dslib, "http_head", return_value=head) as head_mock, \
                mock.patch.object(dslib, "http_get", get), \
                mock.patch.object(dslib.urllib.request, "urlopen", urlopen), \
                mock.patch.object(dslib, "log", log):
            rc = fetch_ror.main(["--full", "--dump-url", self.URL, "--confirm-bytes", str(confirm_bytes)])
        head_mock.assert_called_once_with(self.URL)
        urlopen.assert_not_called()
        return rc, get, [c.args[0] for c in log.call_args_list]

    def _assert_nothing_written(self):
        self.assertEqual([], [p for p in self.raw.rglob("*") if p.is_file()])
        self.assertFalse(list(self.raw.rglob("*.partial")))

    def test_server_content_length_parsing(self):
        p = fetch_ror.server_content_length
        self.assertEqual(7, p({"content-length": "7"}))
        self.assertEqual(7, p({"content-length": " 7 "}))
        with self.assertRaisesRegex(dslib.FetchError, r"^server sent no Content-Length;"):
            p({})
        for bad in ("abc", "", "  ", "12.5", "-1", "+7", "0x10", "7 bytes", "٣"):
            with self.subTest(value=bad):
                with self.assertRaisesRegex(dslib.FetchError, r"^server sent a non-numeric Content-Length "):
                    p({"content-length": bad})
        with self.assertRaisesRegex(dslib.FetchError, r"^server reported Content-Length 0;"):
            p({"content-length": "0"})

    def test_missing_content_length_refuses_without_download(self):
        for head in ({}, {"content-type": "application/zip"}):
            with self.subTest(head=head):
                rc, get, logs = self._run_full(head)
                self.assertEqual(2, rc)
                get.assert_not_called()
                self.assertEqual(["refusing --full: server sent no Content-Length; "
                                  "the dump size cannot be confirmed"], logs)
                self._assert_nothing_written()

    def test_non_numeric_content_length_refuses_without_download(self):
        for value in ("abc", "39263398 bytes", "", "3.9e7"):
            with self.subTest(value=value):
                rc, get, logs = self._run_full({"content-length": value})
                self.assertEqual(2, rc)
                get.assert_not_called()
                self.assertEqual([f"refusing --full: server sent a non-numeric Content-Length {value!r}; "
                                  "the dump size cannot be confirmed"], logs)
                self._assert_nothing_written()

    def test_valid_matching_content_length_reaches_download(self):
        """Positive control: the same harness does reach GET when the size is confirmed."""
        rc, get, _ = self._run_full({"content-length": "10"}, confirm_bytes=10, payload=b"z" * 10)
        self.assertEqual(0, rc)
        get.assert_called_once()
        target = self.raw / "ror" / "dumps" / "v2.15-2026-10-20-ror-data.zip"
        self.assertEqual(b"z" * 10, target.read_bytes())
        self.assertTrue(dslib.raw_is_current(target))


class StreamScanTests(unittest.TestCase):
    """The streaming splitter used on the full dump must agree with the whole-text reader."""

    def test_same_records_for_any_chunking(self):
        data = (DATASETS / "samples/dblp/dblp-sample.xml").read_bytes()
        expected = [(r.tag, r.raw, r.offset) for r in dblp_xml.iter_records(data.decode("latin-1"))]
        for size in (1, 7, 4096, len(data)):
            with self.subTest(chunk=size):
                scan = dblp_xml.StreamScan()
                got = list(scan.records(data[i:i + size] for i in range(0, len(data), size)))
                self.assertEqual(got, expected)
                self.assertEqual(scan.total_chars, len(data))
                self.assertEqual(scan.head, data[:4096].decode("latin-1"))
                self.assertEqual(scan.trailing_chars, len("\n</dblp>\n"))

    def test_record_cut_at_stream_end_is_dropped_and_counted_as_trailing(self):
        text = b'<dblp>\n<article key="journals/x/A" mdate="2020-01-01"><title>A</title></article>\n<www key="h'
        scan = dblp_xml.StreamScan()
        got = list(scan.records([text[:30], text[30:]]))
        self.assertEqual([(t, dblp_xml.record_key(r)) for t, r, _ in got], [("article", "journals/x/A")])
        self.assertEqual(scan.trailing_chars, len('\n<www key="h'))

    def test_record_key(self):
        self.assertEqual(dblp_xml.record_key('<article mdate="2020" key="journals/a/B1">x</article>'),
                         "journals/a/B1")
        self.assertEqual(dblp_xml.record_key('<www mdate="2020"><title key="no">x</title></www>'), "")


class GzipChunksTests(unittest.TestCase):
    def setUp(self):
        (DATASETS / "work").mkdir(exist_ok=True)
        self._tmp = tempfile.TemporaryDirectory(dir=DATASETS / "work")
        self.addCleanup(self._tmp.cleanup)
        self.dir = Path(self._tmp.name)

    def test_multi_member_gzip_and_hashing(self):
        import gzip
        import hashlib
        payload = gzip.compress(b"first member\n") + gzip.compress(b"second member\n")
        p = self.dir / "m.gz"
        p.write_bytes(payload)
        h = hashlib.sha256()
        with mock.patch.object(build_samples, "GZIP_READ_CHUNK", 5):
            out = b"".join(build_samples.gzip_chunks(p, (h,)))
        self.assertEqual(out, b"first member\nsecond member\n")
        self.assertEqual(h.hexdigest(), hashlib.sha256(payload).hexdigest())

    def test_truncated_gzip_raises(self):
        import gzip
        p = self.dir / "t.gz"
        p.write_bytes(gzip.compress(b"x" * 1000)[:-12])
        with self.assertRaises(ValueError):
            b"".join(build_samples.gzip_chunks(p))


class SpreadSelectionTests(unittest.TestCase):
    @staticmethod
    def stream(n):
        for i in range(n):
            tag = ("article", "inproceedings", "www")[i % 3]
            key = f"journals/j/K{i}" if tag == "article" and i % 2 else f"conf/c/K{i}"
            yield tag, f'<{tag} key="{key}" mdate="2020-01-01"></{tag}>', i * 100

    def test_deterministic_and_seed_dependent(self):
        a, sa = build_samples.select_spread(self.stream(30000), 0.01)
        b, sb = build_samples.select_spread(self.stream(30000), 0.01)
        c, _ = build_samples.select_spread(self.stream(30000), 0.01, seed=442)
        self.assertEqual(a, b)
        self.assertEqual(sa, sb)
        self.assertNotEqual(a, c)

    def test_counts_every_record_and_journal_articles(self):
        _, st = build_samples.select_spread(self.stream(30000), 0.01)
        self.assertEqual(st["complete_records"], 30000)
        self.assertEqual(st["records_by_tag"]["article"], 10000)
        self.assertEqual(st["journal_articles"], 5000)
        self.assertEqual(set(st["records_by_tag"]), set(dblp_xml.RECORD_TAGS))

    def test_selection_is_spread_over_the_whole_stream(self):
        chosen, _ = build_samples.select_spread(self.stream(30000), 0.01)
        tenths = collections.Counter(off * 10 // (30000 * 100) for _, _, off in chosen)
        self.assertEqual(set(tenths), set(range(10)))
        self.assertTrue(200 <= len(chosen) <= 400, len(chosen))

    def test_rate_out_of_range_refused(self):
        for rate in (0.0, 1.0, -0.1):
            with self.assertRaises(ValueError):
                build_samples.select_spread(self.stream(10), rate)


class EnrichmentDoiSelectionTests(unittest.TestCase):
    def test_all_slice_dois_then_seeded_prefix_fill(self):
        sl = {f"10.1000/s{i}" for i in range(30)}
        pre = {f"10.1000/p{i}" for i in range(500)} | {"10.1000/s1"}
        got = build_samples.select_enrichment_dois(sl, pre, target=100)
        self.assertEqual(len(got), 100)
        self.assertEqual(len(set(got)), 100)
        self.assertTrue(sl <= set(got))
        self.assertEqual(got, build_samples.select_enrichment_dois(sl, pre, target=100))
        self.assertNotEqual(got, sorted(got), "request order is the seeded shuffle, not sorted")

    def test_slice_larger_than_target_is_subsampled(self):
        sl = {f"10.1000/s{i}" for i in range(300)}
        got = build_samples.select_enrichment_dois(sl, set(), target=100)
        self.assertEqual(len(got), 100)
        self.assertTrue(set(got) <= sl)

    def test_read_doi_file_keeps_file_order(self):
        (DATASETS / "work").mkdir(exist_ok=True)
        with tempfile.TemporaryDirectory(dir=DATASETS / "work") as d:
            p = Path(d) / "dois.txt"
            p.write_text("10.2000/b\nnot-a-doi\nhttps://doi.org/10.1000/A\n10.2000/b\n", encoding="utf-8")
            self.assertEqual(dslib.read_doi_file(p), ["10.2000/b", "10.1000/a"])

    def test_openalex_cap_takes_leading_dois_in_file_order(self):
        (DATASETS / "work").mkdir(exist_ok=True)
        with tempfile.TemporaryDirectory(dir=DATASETS / "work") as d:
            p = Path(d) / "dois.txt"
            order = [f"10.1000/z{i:03d}" for i in range(120, 0, -1)]
            p.write_text("\n".join(order) + "\n", encoding="utf-8")
            sent = []

            def fake_get(url, **kw):
                sent.append(url)
                return 200, {}, b'{"meta": {"count": 0}, "results": []}'

            old = dslib.RAW_DIR
            dslib.RAW_DIR = Path(d).resolve() / "raw"
            try:
                with mock.patch.object(dslib, "http_get", side_effect=fake_get), \
                        mock.patch.object(fetch_openalex.time, "sleep"):
                    rc = fetch_openalex.main(["works", "--label", "t", "--max-dois", "60", "--doi-file", str(p)])
            finally:
                dslib.RAW_DIR = old
            self.assertEqual(rc, 0)
            self.assertEqual(len(sent), 2)
            import urllib.parse as up
            first = up.parse_qs(up.urlsplit(sent[0]).query)["filter"][0].removeprefix("doi:").split("|")
            self.assertEqual(first, order[:50])

    def test_caps_are_unchanged(self):
        # Phase 4b ran inside the existing caps; raising them is a human decision. HUMAN - raised to 20000
        self.assertEqual(fetch_openalex.HARD_CAP_DOIS, 20000)
        self.assertIn("HARD_CAP = 2000", (DATASETS / "scripts/fetch_crossref.py").read_text(encoding="utf-8"))


class SpreadSliceTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.m = load_manifest()
        cls.dblp = next(d for d in cls.m["datasets"] if d["id"] == "dblp")
        cls.entry = next(s for s in cls.dblp["samples"] if s["path"] == SPREAD_SLICE.relative_to(REPO).as_posix())
        cls.recs, cls.bad = read_dblp(SPREAD_SLICE)
        cls.prov = json.loads(dslib.sidecar_path(SPREAD_SLICE).read_text(encoding="utf-8"))

    def test_parses_fully_and_is_a_well_formed_document(self):
        import xml.etree.ElementTree as ET
        self.assertEqual(self.bad, [])
        self.assertEqual(len(self.recs), self.entry["record_count"])
        self.assertEqual(len({r.key for r in self.recs}), len(self.recs))
        text = SPREAD_SLICE.read_bytes().decode("latin-1")
        root = ET.fromstring("<dblp>" + dblp_xml.resolve_entities(text.split("<dblp>", 1)[1]))
        self.assertEqual(len(root), len(self.recs))

    def test_counts_match_manifest_and_sidecar(self):
        st = build_samples.slice_record_stats(self.recs)
        self.assertEqual(st, self.prov["output"])
        self.assertEqual(st, self.entry["slice_statistics"])
        self.assertGreater(st["journal_articles"], 1000)
        self.assertEqual(self.prov["records_out"], len(self.recs))
        self.assertEqual(self.prov["records_selected"], self.prov["records_out"] + self.prov["records_rejected"])

    def test_sidecar_provenance(self):
        p = self.prov
        self.assertEqual("sha256:" + p["sha256"], self.entry["sha256"])
        self.assertEqual(p["sha256"], dslib.file_digest(SPREAD_SLICE))
        self.assertEqual(p["bytes"], SPREAD_SLICE.stat().st_size)
        self.assertEqual(p["seed"], 441)
        self.assertEqual(p["rate"], build_samples.SPREAD_RATE)
        self.assertIs(p["input_md5_verified_against_published"], True)
        full = next(a for a in self.dblp["checksums"]["acquisitions"]
                    if a["path"] == DBLP_FULL_DUMP.relative_to(REPO).as_posix())
        self.assertEqual("sha256:" + p["input_sha256"], full["sha256"])
        self.assertEqual("md5:" + p["input_md5"], self.dblp["checksums"]["upstream"]["value"])
        self.assertEqual(p["input_uri"], full["path"])
        self.assertEqual(p["output_uri"], self.entry["path"])
        self.assertEqual(p["input_records_by_tag"], self.dblp["full_dump_statistics"]["records_by_tag"])
        fs = self.dblp["full_dump_statistics"]
        self.assertEqual(p["records_in"], fs["complete_records"])
        self.assertEqual(p["input_decompressed_chars"], fs["decompressed_chars"])
        self.assertEqual(p["input_trailing_chars"], fs["trailing_chars_after_last_complete_record"])
        self.assertEqual(p["input_journal_articles"], fs["journal_articles"])
        self.assertEqual(sum(fs["records_by_tag"].values()), fs["complete_records"])
        self.assertEqual(p["records_selected"], self.entry["record_count"] + p["records_rejected"])
        for k in ("script_sha256", "dslib_sha256", "git_commit", "git_dirty", "stage"):
            self.assertIn(k, p)
        self.assertTrue(all(n > 0 for n in p["output_offset_deciles"]), "spread over the whole dump")

    def test_counts_tsv_matches_sidecar(self):
        rows = [ln.split("\t") for ln in (PHASE04B / "dblp-spread-counts.tsv").read_text().splitlines()[1:]]
        got = {r[0]: (int(r[1]), int(r[2])) for r in rows}
        for t in dblp_xml.RECORD_TAGS:
            self.assertEqual(got[t], (self.prov["input_records_by_tag"][t], self.prov["output"]["records_by_tag"][t]))
        self.assertEqual(got["total"], (self.prov["records_in"], self.prov["records_out"]))

    def test_request_lists(self):
        oa = (PHASE04B / "openalex-request-dois.txt").read_text(encoding="ascii").split()
        cr = (PHASE04B / "crossref-request-dois.txt").read_text(encoding="ascii").split()
        self.assertEqual(len(oa), build_samples.ENRICH_TARGET_DOIS)
        self.assertEqual(len(set(oa)), len(oa))
        self.assertEqual(cr, oa[:build_samples.CROSSREF_ENRICH_CAP])
        self.assertTrue({d for r in self.recs for d in r.dois} <= set(oa))
        prov = json.loads((PHASE04B / "enrichment-dois.prov.json").read_text(encoding="utf-8"))
        self.assertEqual(prov["seed"], 441)
        for o in prov["outputs"]:
            self.assertEqual(dslib.file_digest(REPO / o["uri"]), o["sha256"], o["uri"])
        slice_in = next(i for i in prov["inputs"] if i["uri"] == self.entry["path"])
        self.assertEqual("sha256:" + slice_in["sha256"], self.entry["sha256"])
        self.assertGreaterEqual(prov["counts"]["union_distinct_dois"], build_samples.ENRICH_MIN_POOL)

    def test_enrichment_counts_tsv_matches_manifest(self):
        rows = [ln.split("\t") for ln in (PHASE04B / "enrichment-counts.tsv").read_text().splitlines()[1:]]
        tsv = collections.defaultdict(dict)
        for src, k, v in rows:
            tsv[src][k] = int(v)
        for src, path in (("openalex", "datasets/raw/openalex/api-2026-11-05/"),
                          ("crossref", "datasets/raw/crossref/api-2026-11-05/works/")):
            with self.subTest(source=src):
                d = next(x for x in self.m["datasets"] if x["id"] == src)
                acq = next(a for a in d["checksums"]["acquisitions"] if a["path"] == path)
                self.assertEqual(acq["counts"], tsv[src])

    def test_enrichment_counts_recompute_from_local_raw(self):
        oa_dir = DATASETS / "raw/openalex/api-2026-11-05"
        cr_dir = DATASETS / "raw/crossref/api-2026-11-05/works"
        if not (oa_dir.is_dir() and cr_dir.is_dir()):
            self.skipTest("phase 4b raw API responses not present (expected in CI)")
        rows = [ln.split("\t") for ln in (PHASE04B / "enrichment-counts.tsv").read_text().splitlines()[1:]]
        tsv = collections.defaultdict(dict)
        for src, k, v in rows:
            tsv[src][k] = int(v)
        self.assertEqual(build_samples.openalex_enrichment_stats(oa_dir), tsv["openalex"])
        cr_list = (PHASE04B / "crossref-request-dois.txt").read_text(encoding="ascii").split()[:100]
        self.assertEqual(build_samples.crossref_enrichment_stats(cr_dir, cr_list), tsv["crossref"])


class SecondFetchBatchTests(_TmpRaw):
    """Phase 4b second batch: abstract-free split, abstract side file, DOI multiplicity, slice ORCIDs."""

    def _batch(self, label, request, results):
        d = self.raw / "openalex" / label
        body = json.dumps({"meta": {"count": len(results)}, "results": results}).encode("utf-8")
        h = dslib.sha256_bytes("\n".join(request).encode())[:12]
        dslib.write_raw_once(d / f"works-doi-{h}.json", body, {"request_dois": request, "license": "CC0-1.0"})
        return d

    @staticmethod
    def _work(wid, doi, abstract=None, landing=None):
        w = {"id": f"https://openalex.org/{wid}", "doi": f"https://doi.org/{doi}", "title": wid,
             "authorships": [], "topics": [], "primary_location": {"landing_page_url": landing, "source": None},
             "locations": [{"landing_page_url": landing}] if landing else []}
        if abstract is not None:
            w["abstract_inverted_index"] = abstract
        return w

    def test_split_drops_abstracts_and_keys_side_file_by_work_id(self):
        w1, w2, w3 = (self._work("W1", "10.1000/a"), self._work("W2", "10.1000/b", {"hello": [0]}),
                      self._work("W3", "10.1000/c", {}))
        self._batch("t", ["10.1000/a", "10.1000/b"], [w2, w1])
        d = self._batch("t", ["10.1000/b", "10.1000/c"], [self._work("W2", "10.1000/b", {"other": [0]}), w3])
        works, abstracts, counts = build_samples.split_openalex_works(d)
        self.assertEqual([w["id"] for w in works], [f"https://openalex.org/W{i}" for i in (1, 2, 3)])
        self.assertEqual(works[0], build_samples.project_openalex_work(w1), "same projection as the sample")
        self.assertEqual(works[2], build_samples.project_openalex_work(w3))
        for w in works:
            self.assertNotIn("abstract_inverted_index", w)
        self.assertEqual([a["work_id"] for a in abstracts], ["https://openalex.org/W2"])
        self.assertEqual(abstracts[0]["doi"], "10.1000/b")
        self.assertIn(abstracts[0]["abstract_inverted_index"], ({"hello": [0]}, {"other": [0]}))
        self.assertEqual(abstracts[0]["source_sha256"], dslib.file_digest(REPO / abstracts[0]["source_file"]))
        self.assertEqual(counts, {"result_rows_in": 4, "works_out": 3, "abstracts_out": 1,
                                  "duplicate_rows_dropped": 1})
        self.assertEqual(build_samples.split_openalex_works(d), (works, abstracts, counts), "deterministic")

    def test_split_refuses_a_raw_file_that_differs_from_its_sidecar(self):
        d = self._batch("t", ["10.1000/a"], [self._work("W1", "10.1000/a")])
        f = next(p for p in d.glob("works-doi-*.json") if not p.name.endswith(".prov.json"))
        f.write_bytes(f.read_bytes() + b" ")
        with self.assertRaises(SystemExit):
            build_samples.split_openalex_works(d)

    def test_multiplicity_explains_extra_works(self):
        d = self._batch("t", ["10.1000/a", "10.1000/b", "10.48550/arxiv.1"], [
            self._work("W1", "10.1000/a"), self._work("W2", "10.1000/a"), self._work("W3", "10.1000/b"),
            self._work("W4", "10.9000/published", landing="https://doi.org/10.48550/arXiv.1")])
        st = build_samples.openalex_doi_multiplicity(d)
        self.assertEqual(st["works_returned"], 4)
        self.assertEqual(st["dois_found"], 2)
        self.assertEqual(st["multi_work_dois"], {"10.1000/a": ["https://openalex.org/W1", "https://openalex.org/W2"]})
        self.assertEqual(st["extra_works_from_multi_work_dois"], 1)
        self.assertEqual(st["unrequested_doi_works"],
                         [("https://openalex.org/W4", "10.9000/published", "10.48550/arxiv.1")])
        self.assertEqual(st["works_returned"], st["dois_found"] + st["extra_works_from_multi_work_dois"]
                         + st["works_with_unrequested_doi"] + st["works_without_doi"])

    def test_slice_orcid_stats_separates_www_records(self):
        text = ('<dblp><article key="journals/x/A"><author orcid="0000-0002-1825-0097">A</author>'
                '<title>T</title></article>'
                '<www key="homepages/1/B"><author orcid="0000-0001-5109-3700">B</author><title>Home Page</title></www>'
                '<www key="homepages/1/A"><author orcid="0000-0002-1825-0097">A</author><title>Home Page</title></www>'
                '</dblp>')
        st = build_samples.slice_orcid_stats(list(dblp_xml.iter_records(text)))
        self.assertEqual(st, {"records": 3, "www_records": 2, "www_records_with_author_orcid": 2,
                              "distinct_author_orcids_all": 2, "distinct_author_orcids_excluding_www": 1,
                              "distinct_author_orcids_only_in_www": 1})

    def test_counts_file_name_per_label(self):
        self.assertEqual(build_samples.enrichment_counts_path(build_samples.ENRICH_LABEL).name,
                         "enrichment-counts.tsv")
        self.assertEqual(build_samples.enrichment_counts_path("api-2026-11-05b").name,
                         "enrichment-counts-api-2026-11-05b.tsv")

    def test_crossref_distinct_orcids(self):
        d = self.raw / "crossref" / "t" / "works"
        for doi, orcids in (("10.1000/a", ["http://orcid.org/0000-0002-1825-0097", None]),
                            ("10.1000/b", ["https://orcid.org/0000-0002-1825-0097"])):
            msg = {"message": {"author": [{"ORCID": o} if o else {} for o in orcids]}}
            dslib.write_raw_once(d / (doi.replace("/", "_") + ".json"), json.dumps(msg).encode(), {"doi": doi})
        self.assertEqual(build_samples.crossref_distinct_orcids(d, ["10.1000/a", "10.1000/b", "10.1000/missing"]), 1)


class SeededSubsetTests(unittest.TestCase):
    def test_subset_is_seeded_byte_identical_and_ordered(self):
        lines = [json.dumps({"id": f"W{i:05d}", "t": "a b"}, ensure_ascii=False).encode() for i in range(500)]
        data = b"".join(ln + b"\n" for ln in lines)
        parsed = build_samples._jsonl_lines(data)
        self.assertEqual(parsed, lines, "split on \\n only, not on U+2028")
        a = build_samples.select_subset_lines(parsed, 40)
        self.assertEqual(a, build_samples.select_subset_lines(parsed, 40))
        self.assertNotEqual(a, build_samples.select_subset_lines(parsed, 40, seed=442))
        self.assertEqual(len(a), 40)
        self.assertEqual(a, sorted(a), "input order kept")
        self.assertTrue(set(a) <= set(lines))
        with self.assertRaises(SystemExit):
            build_samples.select_subset_lines(parsed, 501)
        with self.assertRaises(SystemExit):
            build_samples._jsonl_lines(b'{"id":1}')

    def test_join_yield_normalises_and_counts_dblp_keys(self):
        works = [{"id": "W1", "doi": "https://doi.org/10.1000/A%2FB", "ids": {"doi": "https://doi.org/10.1000/a%2fb"}},
                 {"id": "W2", "doi": "https://doi.org/10.1000/c"},
                 {"id": "W3", "doi": None}]
        text = ('<dblp><article key="journals/x/1"><ee>https://doi.org/10.1000/a/b</ee><title>t</title></article>'
                '<inproceedings key="conf/x/2"><ee>https://doi.org/10.1000/A/B</ee><title>t</title></inproceedings>'
                '<article key="journals/x/3"><ee>https://doi.org/10.1000/zzzz</ee><title>t</title></article></dblp>')
        prefix = list(dblp_xml.iter_records(text))
        slice_ = [r for r in prefix if r.key == "journals/x/1"]
        st = build_samples.subset_join_yield(works, {"prefix": prefix, "slice": slice_})
        self.assertEqual(st["subset_works_with_doi"], 2)
        self.assertEqual(st["subset_works_ids_doi_differs"], 1, "W2 has no ids.doi; W3 has neither -> equal")
        self.assertEqual((st["prefix_matched_dois"], st["prefix_subset_works_matched"],
                          st["prefix_distinct_dblp_works_covered"]), (1, 1, 2))
        self.assertEqual((st["slice_matched_dois"], st["slice_distinct_dblp_works_covered"]), (1, 1))
        self.assertEqual((st["combined_subset_works_matched"], st["combined_distinct_dblp_works_covered"]), (1, 2))


class PairAndAbstractCountTests(unittest.TestCase):
    def test_coauthor_pairs_unordered_dedup_by_key_and_names(self):
        a = ('<dblp><article key="k/1"><author>A</author><author>B</author><author>C</author><title>t</title></article>'
             '<inproceedings key="k/2"><author>B</author><author>A</author><author>A</author><title>t</title></inproceedings>'
             '<proceedings key="k/3"><editor>X</editor><editor>Y</editor><title>t</title></proceedings></dblp>')
        b = ('<dblp><article key="k/1"><author>A</author><author>B</author><author>C</author><title>t</title></article>'
             '<article key="k/4"><author>C</author><author>D</author><title>t</title></article></dblp>')
        st = build_samples.coauthor_pair_stats({"prefix": list(dblp_xml.iter_records(a)),
                                                "slice": list(dblp_xml.iter_records(b))})
        self.assertEqual(st["records_shared_by_key"], 1)
        self.assertEqual(st["records_after_dedup"], 4)
        self.assertEqual(st["records_with_2plus_authors"], 3)
        # {A,B},{A,C},{B,C} from k/1; {A,B} again from k/2; {C,D} from k/4; editors never pair.
        self.assertEqual(st["pair_instances"], 5)
        self.assertEqual(st["distinct_unordered_pairs"], 4)

    def test_abstract_rebuild_and_length_rule(self):
        inv = {"world": [1], "hello": [0, 2], "x": ["bad"]}
        self.assertEqual(build_samples.rebuild_abstract(inv), "hello world hello")
        self.assertEqual(build_samples.rebuild_abstract({}), "")
        self.assertEqual(build_samples.rebuild_abstract(None), "")
        long_inv = {f"w{i}": [i] for i in range(60)}  # 60 words -> well over 200 characters
        emoji = {"\U0001F600" * 150: [0]}  # 150 code points, 300 UTF-16 units
        lines = [json.dumps({"abstract_inverted_index": v}).encode() for v in (inv, {}, long_inv, emoji)]
        st = build_samples.abstract_length_stats(lines)
        self.assertEqual(st["non_empty"], 3)
        self.assertEqual(st["non_empty_and_at_least_200_code_points"], 1)
        self.assertEqual(st["non_empty_and_at_least_200_utf16_units"], 2)


class ManifestDraftTests(unittest.TestCase):
    """The phase 4b draft parses as the manifest's YAML subset and agrees with its build records."""

    def setUp(self):
        self.d = minyaml.load_file(PHASE04B / "manifest-draft.yaml")

    def _tsv(self, name):
        out = collections.defaultdict(dict)
        for src, k, v in (ln.split("\t") for ln in (PHASE04B / name).read_text().splitlines()[1:]):
            out[src][k] = int(v)
        return out

    def test_acquisition_counts_match_tsv(self):
        tsv = self._tsv("enrichment-counts-api-2026-11-05b.tsv")
        for src in ("openalex", "crossref"):
            with self.subTest(source=src):
                (acq,) = self.d[src]["acquisitions"]
                self.assertEqual(acq["counts"], tsv[src])
                self.assertRegex(acq["inventory_sha256"], SHA_RE)
                self.assertNotIn("sha256", acq, "a raw directory has inventory_sha256 only")

    def test_derived_entries_and_no_flat_sha_for_side_file_input(self):
        sub, side = self.d["openalex"]["derived_local"]
        self.assertEqual(sub["record_count"], build_samples.SUBSET_SIZE)
        self.assertEqual(sub["sampling"]["seed"], 441)
        self.assertTrue(sub["path"].startswith("datasets/work/"))
        self.assertTrue(side["path"].startswith("datasets/work/"))
        self.assertEqual(side["key"], "work_id")
        p = REPO / sub["path"]
        if p.is_file():
            prov = json.loads(dslib.sidecar_path(p).read_text(encoding="utf-8"))
            self.assertEqual(sub["sha256"], "sha256:" + prov["sha256"])
            self.assertEqual(sub["bytes"], prov["bytes"])

    def test_merged_manifest_agrees_with_the_draft(self):
        m = load_manifest()
        for src in ("openalex", "crossref"):
            with self.subTest(source=src):
                (draft,) = self.d[src]["acquisitions"]
                d = next(x for x in m["datasets"] if x["id"] == src)
                real = next(a for a in d["checksums"]["acquisitions"] if a["path"] == draft["path"])
                for k in ("files", "bytes", "inventory_sha256", "counts", "script_revision", "retrieved_at"):
                    self.assertEqual(real[k], draft[k], k)
        oa = next(x for x in m["datasets"] if x["id"] == "openalex")
        sub, side = self.d["openalex"]["derived_local"]
        real_sub = next(s for s in oa["samples"] if s["path"] == sub["proposed_samples_path"])
        for k in ("sha256", "bytes", "record_count", "snapshot_label", "parent_snapshot"):
            self.assertEqual(real_sub[k], sub[k], k)
        (real_side,) = oa["local_side_files"]
        self.assertEqual(real_side["side_file"], side["path"])
        self.assertEqual("sha256:" + real_side["content_sha256"], side["sha256"])


class SeededSubsetSampleTests(unittest.TestCase):
    """Phase 4b seeded OpenAlex subset in samples/ and the note-only abstract side file."""
    REL = "datasets/samples/openalex/openalex-works-api-2026-11-05b-subset-441-4000.jsonl"

    @classmethod
    def setUpClass(cls):
        cls.text = MANIFEST.read_text(encoding="utf-8")
        cls.m = minyaml.loads(cls.text)
        cls.oa = next(d for d in cls.m["datasets"] if d["id"] == "openalex")
        cls.entry = next(s for s in cls.oa["samples"] if s["path"] == cls.REL)
        cls.path = REPO / cls.REL

    def test_entry_flags_and_bound(self):
        self.assertIs(self.entry["seeded_subset"], True)
        self.assertNotIn("spread_slice", self.entry)
        self.assertEqual(self.entry["size_bound_bytes"], build_samples.SUBSET_MAX_BYTES)
        self.assertEqual(build_samples.SUBSET_MAX_BYTES, 25_000_000)
        self.assertLessEqual(self.entry["bytes"], self.entry["size_bound_bytes"])
        self.assertIn(self.entry["parent_snapshot"], self.oa["snapshot"]["additional_snapshot_ids"])

    def test_file_sidecar_and_manifest_agree(self):
        data = self.path.read_bytes()
        prov = json.loads(dslib.sidecar_path(self.path).read_text(encoding="utf-8"))
        self.assertEqual("sha256:" + dslib.sha256_bytes(data), self.entry["sha256"])
        self.assertEqual(prov["sha256"], dslib.sha256_bytes(data))
        self.assertEqual((prov["bytes"], len(data)), (self.entry["bytes"], self.entry["bytes"]))
        lines = build_samples._jsonl_lines(data)
        self.assertEqual(len(lines), self.entry["record_count"])
        self.assertEqual(prov["records_out"], self.entry["record_count"])
        self.assertEqual((prov["seed"], prov["size"]), (441, 4000))
        self.assertNotIn(b"abstract_inverted_index", data)
        ids = [json.loads(ln)["id"] for ln in lines]
        self.assertEqual(ids, sorted(set(ids)))
        raw = next(a for a in self.oa["checksums"]["acquisitions"] if a["path"] == self.entry["derived_from"])
        self.assertEqual("sha256:" + prov["parent_raw_inventory_sha256"], raw["inventory_sha256"])

    def test_work_copy_is_identical_when_present(self):
        src = build_samples.openalex_subset_path("api-2026-11-05b")
        if not src.is_file():
            self.skipTest("datasets/work/ copy not present (expected in CI)")
        self.assertEqual(dslib.file_digest(src), dslib.file_digest(self.path))

    def test_side_file_is_note_only_and_never_a_driver_input(self):
        (side,) = self.oa["local_side_files"]
        self.assertNotIn("path", side)
        self.assertNotIn("sha256", side)
        self.assertRegex(side["content_sha256"], r"^[0-9a-f]{64}$")
        self.assertIn("No chain stage reads this file", side["chain_use"])
        self.assertNotIn(side["side_file"], scan_path_checksums(self.text))
        self.assertNotIn(side["side_file"], scan_input_entries(self.text))
        p = REPO / side["side_file"]
        if p.is_file():
            self.assertEqual(dslib.file_digest(p), side["content_sha256"])
            self.assertEqual(p.stat().st_size, side["bytes"])


class SecondFetchBatchLocalArtefactTests(unittest.TestCase):
    """Runs only where the git-ignored derived files exist locally."""
    WORK = DATASETS / "work/phase-04b"

    def test_derived_files_match_sidecars_and_split_rules(self):
        works = self.WORK / "openalex-works-api-2026-11-05b.jsonl"
        side = self.WORK / "openalex-abstracts-api-2026-11-05b.jsonl"
        if not (works.is_file() and side.is_file()):
            self.skipTest("phase 4b derived OpenAlex files not present (expected in CI)")
        for p in (works, side):
            prov = json.loads(dslib.sidecar_path(p).read_text(encoding="utf-8"))
            self.assertEqual(prov["sha256"], dslib.file_digest(p), p.name)
            self.assertEqual(prov["bytes"], p.stat().st_size, p.name)
        # JSON Lines (and Hadoop's LineReader) split on "\n" only. str.splitlines() would also split on
        # U+2028/U+0085, which ensure_ascii=False leaves inside titles; json.dumps escapes "\r".
        raw_bytes = works.read_bytes()
        self.assertNotIn(b"\r", raw_bytes)
        text = raw_bytes.decode("utf-8")
        self.assertNotIn("abstract_inverted_index", text)
        ids = [json.loads(ln)["id"] for ln in text.split("\n")[:-1]]
        self.assertEqual(ids, sorted(set(ids)))
        prov = json.loads(dslib.sidecar_path(works).read_text(encoding="utf-8"))
        self.assertEqual(len(ids), prov["records_out"])
        side_ids = [json.loads(ln)["work_id"] for ln in side.read_text(encoding="utf-8").split("\n")[:-1]]
        self.assertEqual(side_ids, sorted(set(side_ids)))
        self.assertTrue(set(side_ids) <= set(ids))
        self.assertNotIn("datasets/work/", LOCAL_BOUNDED_RUN.read_text(encoding="utf-8"),
                         "the side file is never a J02 input")

    def test_seeded_subset_matches_sidecar_and_parent(self):
        works = self.WORK / "openalex-works-api-2026-11-05b.jsonl"
        sub = build_samples.openalex_subset_path("api-2026-11-05b")
        if not (works.is_file() and sub.is_file()):
            self.skipTest("phase 4b seeded subset not present (expected in CI)")
        prov = json.loads(dslib.sidecar_path(sub).read_text(encoding="utf-8"))
        data = sub.read_bytes()
        self.assertEqual(prov["sha256"], dslib.sha256_bytes(data))
        self.assertEqual(prov["bytes"], len(data))
        self.assertEqual(prov["input_sha256"], dslib.file_digest(works))
        parent = build_samples._jsonl_lines(works.read_bytes())
        self.assertEqual(build_samples._jsonl_lines(data),
                         build_samples.select_subset_lines(parent, prov["size"], prov["seed"]))
        self.assertEqual((prov["seed"], prov["records_out"]), (441, 4000))
        self.assertNotIn(b"abstract_inverted_index", data)


class LocalRawProvenanceTests(unittest.TestCase):
    """Runs only where raw downloads exist locally (raw/ is git-ignored)."""

    def test_raw_files_match_sidecars_and_manifest(self):
        m = load_manifest()
        checked = 0
        for d in m["datasets"]:
            for a in d["checksums"]["acquisitions"]:
                p = REPO / a["path"]
                if a["path"].endswith("/") and p.is_dir():
                    inv = raw_inventory.inventory(a["path"].removeprefix("datasets/raw/").rstrip("/"))
                    self.assertTrue(all(e["matches_sidecar"] for e in inv), a["path"])
                    s = raw_inventory.summary(inv)
                    self.assertEqual((s["files"], s["bytes"], "sha256:" + s["inventory_sha256"]),
                                     (a["files"], a["bytes"], a["inventory_sha256"]), a["path"])
                    checked += 1
                elif p.is_file():
                    self.assertEqual("sha256:" + dslib.file_digest(p), a["sha256"], a["path"])
                    self.assertTrue(dslib.raw_is_current(p))
                    checked += 1
        for side in (DATASETS / "raw").rglob("*.prov.json") if (DATASETS / "raw").exists() else []:
            target = side.with_name(side.name.removesuffix(".prov.json"))
            if target.is_file() and "snapshot-" not in side.as_posix():
                self.assertTrue(dslib.raw_is_current(target), target)
            prov = json.loads(side.read_text(encoding="utf-8"))
            self.assertNotIn("mailto=", json.dumps(prov).replace("mailto=REDACTED", ""))
            if "script_sha256" not in prov:  # older script revision: manifest must say so
                rel = target.relative_to(REPO).as_posix()
                owners = [a for d in m["datasets"] for a in d["checksums"]["acquisitions"]
                          if rel == a["path"] or (a["path"].endswith("/") and rel.startswith(a["path"]))]
                self.assertTrue(owners, f"{rel} not covered by a manifest acquisition")
                for a in owners:
                    self.assertEqual("legacy-unrecorded", a["script_revision"], rel)
        if checked == 0:
            self.skipTest("no local raw downloads (expected in CI)")


DBLP_DTD = DATASETS / "raw/dblp/dtd/dblp-2023-06-28.dtd"


class DblpDtdTests(unittest.TestCase):
    """Phase 4c: the dblp DTD named by the snapshot's DOCTYPE has an integrity record that matches the file."""

    @classmethod
    def setUpClass(cls):
        cls.m = load_manifest()
        cls.dblp = next(d for d in cls.m["datasets"] if d["id"] == "dblp")
        cls.us = cls.dblp["upstream_schema"]
        rel = DBLP_DTD.relative_to(REPO).as_posix()
        cls.entry = next(a for a in cls.dblp["checksums"]["acquisitions"] if a["path"] == rel)

    def test_manifest_records_a_verified_dtd(self):
        us, e = self.us, self.entry
        self.assertEqual(us["version"], DBLP_DTD.name)
        self.assertEqual(self.dblp["format"]["dtd"], DBLP_DTD.name)
        self.assertEqual(us["dtd_url"], "https://dblp.org/xml/release/" + DBLP_DTD.name)
        self.assertTrue(us["dtd_url_status"].startswith("verified "), us["dtd_url_status"])
        self.assertNotIn("unverified", us["dtd_url_status"])
        self.assertEqual(us["dtd_path"], e["path"])
        self.assertRegex(us["dtd_sha256"], SHA_RE)
        self.assertEqual(us["dtd_sha256"], e["sha256"])
        self.assertIsInstance(us["dtd_bytes"], int)
        self.assertGreater(us["dtd_bytes"], 0)
        self.assertEqual(us["dtd_bytes"], e["bytes"])
        self.assertEqual(us["dtd_retrieved_on"], "2026-11-06")
        self.assertEqual(e["retrieved_at"][:10], us["dtd_retrieved_on"])
        self.assertEqual(e["source_url"], us["dtd_url"])
        self.assertRegex(e["script_revision"], r"^sha256:[0-9a-f]{64}$")
        self.assertEqual(e["verification"]["result"], "match")
        self.assertNotIn("snapshot_label", e, "the DTD is not a pipeline record input")

    def test_snapshot_doctype_names_this_dtd(self):
        head = SPREAD_SLICE.read_bytes()[:200].decode("iso-8859-1")
        self.assertIn(f'<!DOCTYPE dblp SYSTEM "{DBLP_DTD.name}">', head)

    def test_stored_file_matches_recorded_checksum_and_size(self):
        if not DBLP_DTD.is_file():
            self.skipTest("raw dblp DTD not present (git-ignored raw; expected in CI)")
        data = DBLP_DTD.read_bytes()
        self.assertEqual("sha256:" + dslib.sha256_bytes(data), self.us["dtd_sha256"])
        self.assertEqual(len(data), self.us["dtd_bytes"])
        self.assertEqual("sha256:" + dslib.file_digest(DBLP_DTD), self.entry["sha256"])
        self.assertEqual(DBLP_DTD.stat().st_size, self.entry["bytes"])
        side = json.loads(dslib.sidecar_path(DBLP_DTD).read_text(encoding="utf-8"))
        self.assertEqual("sha256:" + side["sha256"], self.entry["sha256"])
        self.assertEqual(side["bytes"], self.entry["bytes"])
        self.assertEqual(side["source_url"], self.us["dtd_url"])
        self.assertEqual(side["retrieved_at"], self.entry["retrieved_at"])
        self.assertEqual("sha256:" + side["script_sha256"], self.entry["script_revision"])
        self.assertIn(b"<!ELEMENT dblp", data)

    def test_reader_entity_table_covers_the_dtd(self):
        # schemas/dblp.md and dblp_xml.py claim the HTML entity table is a superset of the DTD entities.
        if not DBLP_DTD.is_file():
            self.skipTest("raw dblp DTD not present (git-ignored raw; expected in CI)")
        text = DBLP_DTD.read_text(encoding="iso-8859-1")
        declared = re.findall(r'<!ENTITY\s+([A-Za-z][A-Za-z0-9]*)\s+"&#(\d+);"', text)
        self.assertEqual(len(declared), len(re.findall(r"<!ENTITY\s+[A-Za-z]", text)))
        self.assertGreater(len(declared), 50)
        for name, cp in declared:
            with self.subTest(entity=name):
                self.assertEqual(dblp_xml.resolve_entities(f"&{name};"), f"&#{cp};")


class FetchDblpDtdStageTests(_TmpRaw):
    """fetch_dblp.py --dtd: exactly one GET, write-once, refuses HTML and non-DTD bodies. No network."""

    NAME = "dblp-2023-06-28.dtd"
    BODY = b'<!-- test -->\n<!ELEMENT dblp (article)*>\n<!ENTITY auml "&#228;">\n'

    def _run(self, argv, response=None):
        calls = []

        def fake_get(url, **kw):
            calls.append((url, kw))
            if response is None:
                raise AssertionError(f"unexpected GET {url}")
            if isinstance(response, Exception):
                raise response
            return response

        with mock.patch.object(dslib, "http_get", side_effect=fake_get), \
                mock.patch.object(dslib, "http_head", side_effect=AssertionError("no HEAD")), \
                mock.patch.object(fetch_dblp.urllib.request, "urlopen", side_effect=AssertionError("no urlopen")):
            return fetch_dblp.main(argv), calls

    def target(self):
        return self.raw / "dblp" / "dtd" / self.NAME

    def test_one_get_to_dblp_org_and_write_once(self):
        ok = (200, {"content-type": "application/xml-dtd"}, self.BODY)
        rc, calls = self._run(["--dtd", self.NAME], ok)
        self.assertEqual(rc, 0)
        self.assertEqual([c[0] for c in calls], ["https://dblp.org/xml/release/" + self.NAME])
        self.assertLessEqual(calls[0][1]["max_bytes"], 1 << 20)
        self.assertEqual(self.target().read_bytes(), self.BODY)
        side = json.loads(dslib.sidecar_path(self.target()).read_text(encoding="utf-8"))
        self.assertEqual(side["sha256"], dslib.sha256_bytes(self.BODY))
        self.assertEqual(side["bytes"], len(self.BODY))
        self.assertEqual(side["source_type"], "dblp")
        rc, calls = self._run(["--dtd", self.NAME])  # second run: no network at all
        self.assertEqual((rc, calls), (0, []))

    def test_refuses_bad_names_and_mixed_modes_before_network(self):
        for argv in (["--dtd", "../x.dtd"], ["--dtd", "dblp.dtd"], ["--dtd", "dblp-2023-06-28.xml"],
                     ["--dtd", self.NAME, "--full", "--confirm-bytes", "1"]):
            with self.subTest(argv=argv):
                self.assertEqual(self._run(argv), (2, []))
        self.assertFalse((self.raw / "dblp").exists())

    def test_html_error_and_non_dtd_bodies_write_nothing(self):
        for response in (dslib.FetchError("returned HTML"), (404, {}, b"not found"),
                         (200, {"content-type": "text/plain"}, b"<html>challenge</html>")):
            with self.subTest(response=response):
                rc, calls = self._run(["--dtd", self.NAME], response)
                self.assertEqual((rc, len(calls)), (1, 1))
                self.assertFalse(self.target().exists())
                self.assertFalse(dslib.sidecar_path(self.target()).exists())

    def test_dry_run_touches_no_network(self):
        self.assertEqual(self._run(["--dtd", self.NAME, "--dry-run"]), (0, []))


if __name__ == "__main__":
    unittest.main(verbosity=2)
