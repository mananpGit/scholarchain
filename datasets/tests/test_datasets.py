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
  * when local raw files exist (not in CI), they match their recorded checksums.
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

REQUIRED_DATASET_FIELDS = [
    "id", "source_type", "owner", "role", "in_required_portfolio", "specification_table_entry",
    "title", "source_url", "documentation_url", "retrieval_command", "upstream_schema", "license",
    "snapshot", "format", "sizes", "s3_prefixes", "checksums", "subset_rule", "sampling", "samples",
    "schema", "linkage_keys", "update_method", "limitations", "privacy_notes", "validation_commands",
]
REQUIRED_LICENSE_FIELDS = ["spdx", "name", "url", "file", "redistribution_of_samples", "checked_on"]
REQUIRED_SAMPLE_FIELDS = ["path", "sha256", "bytes", "record_count", "format", "synthetic", "derived_from"]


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
                   if p.is_file() and p.name not in {"SHA256SUMS", ".gitkeep"}}
        self.assertEqual(on_disk, set(self.listed))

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
        total = sum(s["bytes"] for s in self.listed.values())
        self.assertLess(total, MAX_SAMPLES_BYTES)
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
        r = self.run_script("datasets/scripts/fetch_crossref.py", "--max-dois", "1000")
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


if __name__ == "__main__":
    unittest.main(verbosity=2)
