# Schema notes: dblp XML (`dblp`)

Owner: dataset-engineer. These notes describe the **raw fields** that downstream stages consume.
The binding mapping into core records (`WorkRecord`, `AuthorMention`, `Venue`, ...) is
domain-engineer's contract in `modules/core`. The "maps to" column is guidance only.

- Upstream: `dblp-2026-10-03.xml.gz` (DTD `dblp-2023-06-28.dtd`, fetched 2026-11-06 from
  https://dblp.org/xml/release/dblp-2023-06-28.dtd into `datasets/raw/dblp/dtd/` (git-ignored raw, write-once,
  13,134 bytes, sha256 `03ec35cb34a4227572a0e89da407b06b6e44a6cc23e19cabc3b49b702a5f897d`), recorded as
  `upstream_schema.dtd_url` / `dtd_sha256` in the manifest; the DROPS DOI https://doi.org/10.4230/dblp.xml.dtd.2023-06-28
  was not fetched or byte-compared), sample `datasets/samples/dblp/dblp-sample.xml`.
- Encoding: **ISO-8859-1** XML. Non-Latin-1 characters appear as numeric references (`&#8230;`).
  Latin-1 letters use **named entities declared only in the external DTD** (`&uuml;`, `&oacute;`).
  A parser must resolve those entities (load the DTD or use an equivalent table). Otherwise
  names containing them fail to parse. The reference reader `datasets/scripts/dblp_xml.py`
  maps them through the HTML entity table.
- Structure: one root `<dblp>`, then a flat sequence of record elements. Records never nest.
  In the upstream file, consecutive records are often on the same line (`</a><b ...>`).

## Record elements (one per publication or person record)

`article`, `inproceedings`, `proceedings`, `book`, `incollection`, `phdthesis`, `mastersthesis`,
`www` (person homepages, at the end of the dump, absent from the bounded prefix), `data`
(research data and artifacts), and rarely `person`.

| Attribute | Type | Null? | Notes | Maps to |
| --- | --- | --- | --- | --- |
| `key` | string, `/`-separated | never | Stable dblp record key, for example `conf/sigir/NguyenMY23`. **Primary dblp id.** The prefix encodes the stream (`conf/`, `journals/`, `series/`, `reference/`, `data/`, `ms/`, `dblpnote/`). | `WorkRecord` source id (`dblp:<key>`) |
| `mdate` | date `YYYY-MM-DD` | never | Last modification date of the record. | `Provenance`/record version |
| `publtype` | enum string | yes | for example `informal`, `encyclopedia`, `withdrawn`, `edited`, `survey`. `informal` entries (CoRR and similar) need care in the citation graph. | `WorkRecord` flags |
| `cdate` | date | yes | Creation date. Sometimes present. | not used |

## Child elements (repeatable unless stated)

| Element | Type | Null? | Notes | Maps to |
| --- | --- | --- | --- | --- |
| `author` | text, attr `orcid` (optional), attr `aux` | 0..n | **Order is significant** (author position). The name may end in a 4-digit **dblp homonym suffix** (`Ning Xie 0007`). dblp has already decided that this mention belongs to person 0007. Mentions without a suffix are not guaranteed to be unambiguous. The `orcid` attribute is the bare form `0000-0002-...` and may be absent even when the person has an ORCID. | `AuthorMention` (name, position, orcid) |
| `editor` | as `author` | 0..n | On `proceedings` and `book`. | `AuthorMention` with role editor |
| `title` | mixed text (may contain `<i>`, `<sub>`, `<sup>`) | 1 (0 in rare or synthetic-reject cases) | Usually ends with `.`. Use itertext() to flatten. | `WorkRecord.title` |
| `year` | 4-digit string | 0..1 | Missing on some `www` records and on `dblpnote`. | `WorkRecord.year` |
| `booktitle` | text | 0..1 | Short venue name for `inproceedings` (for example `IGARSS`). | `Venue` (name) |
| `journal` | text | 0..1 | For `article`. | `Venue` |
| `crossref` | dblp key | 0..1 | **Points to the parent `proceedings` record** (for example `conf/sigir/2023`). This is the canonical venue-instance link. The sample includes every parent proceedings record that a sampled record references and that is present in the prefix (the venue closure). | `Venue` instance id |
| `ee` | URL, attr `type` (`oa`, `archive`) | 0..n | Electronic editions. DOIs appear as `https://doi.org/<doi>`. **DOI case is not normalised by dblp** (for example `10.1109/IGARSS.2003.1295372`). | DOI linkage key |
| `url` | dblp-relative path | 0..1 | TOC position, for example `db/conf/sigir/sigir2023.html#NguyenMY23`. | not used |
| `pages`, `volume`, `number`, `series`, `publisher`, `isbn`, `school`, `note`, `cite`, `rel` | text | 0..n | `cite` (reference lists) is sparse and mostly legacy. **Do not rely on dblp for citation edges.** Use OpenAlex `referenced_works` or Crossref `reference`. | `WorkRecord` extras |

## Linkage keys

| Key | Where | Normalisation (core contract) |
| --- | --- | --- |
| DOI | `ee` with `doi.org` host | strip `https://doi.org/`, `dx.doi.org`, `doi:`; lowercase; must match `10.\d{4,9}/\S+` |
| dblp key | `@key` | none (case-sensitive) |
| ORCID | `author/@orcid`, `editor/@orcid` | `dddd-dddd-dddd-dddX` with a valid MOD 11-2 check digit |
| dblp person id | name text plus homonym suffix | `split_homonym()` gives (base name, suffix) |

## Known quirks

1. **Truncation at the prefix boundary.** A bounded byte-range prefix ends in the middle of a record.
   Readers must drop the final, unclosed record. Partial gzip decoding raises no error.
   A prefix is not the snapshot: the 32 MiB cut is labelled `dblp-2026-10-03-prefix-33554431`, with
   parent snapshot `dblp-2026-10-03`, in its `checksums.acquisitions` entry in the manifest. Samples have
   their own labels too: `dblp-sample.xml` is `dblp-2026-10-03-sample-63`, and the hand-constructed
   `synthetic/dblp-edge-cases.xml` is `dblp-synthetic-13`, with `synthetic: true` and no parent snapshot.
2. **Dump order is not chronological or alphabetical.** The 32 MiB prefix of dblp-2026-10-03
   holds `reference/`, `data/`, `series/`, and a band of `conf/` streams (igarss, cdc, wcnc, dac,
   sigir, ...), with only 3 `article` records. Journals and `www` homepages lie beyond the prefix.
3. **Proceedings-volume DOIs.** `proceedings` and `book` records carry the DOI of the whole volume.
   OpenAlex has "works" for these volume DOIs, sometimes with authorships, so match on type as well as DOI.
4. `title` of `dblpnote/*` entries can be a bare placeholder (`&#8230;`).
5. Homonym suffixes are dblp's own disambiguation decisions. An unsuffixed name such as "Ning Xie" may
   still be one of several people.
