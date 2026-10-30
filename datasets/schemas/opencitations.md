# Schema notes: OpenCitations Index (`opencitations`)

Owner: dataset-engineer. Raw fields only. Mapping to core records is domain-engineer's contract.

- Upstream: OpenCitations Index REST API v2, `GET https://api.opencitations.net/index/v2/references/doi:{doi}`.
  The documentation page states "Version 2.2.0 (2025-04-15)". The response is a JSON array with one object
  per outgoing citation of the requested work. An unknown DOI, or a work with no indexed references,
  returns `[]` with HTTP 200, and that empty array is stored too, as evidence of absence.
- Raw: `datasets/raw/opencitations/api-2026-10-28/references/<doi with / replaced by _>.json`, unmodified,
  each with a `.prov.json` sidecar.
- Sample: `datasets/samples/opencitations/opencitations-references-sample.jsonl`. Every row returned for
  every DOI in the dblp sample, re-serialised canonically (sorted keys, no whitespace), de-duplicated by
  `oci`, ordered by `oci`. Values are unchanged.

## Fields (all strings)

| Field | Null? | Notes | Downstream use |
| --- | --- | --- | --- |
| `oci` | never | Open Citation Identifier, `<citing OMID digits>-<cited OMID digits>`. Unique per row. | citation edge id / provenance |
| `citing` | never | Space-separated PID list of the citing work, e.g. `omid:br/06101888408 doi:10.1145/1837274.1837396 openalex:W2020177995`. **The token order varies between rows**; parse by scheme prefix, never by position. Schemes seen in the sample (citing+cited sides, 496 sides): `omid` 496, `doi` 497, `openalex` 495, `isbn` 11, `pmid` 6. One side carries **two** `doi:` tokens, so a PID list is a multi-map, not one value per scheme. | `CITES` source (DOI join to dblp/OpenAlex/Crossref) |
| `cited` | never | Same format, for the cited work. A row can lack `doi:` or `openalex:` (1 of 248 sample rows has no `openalex:`). | `CITES` target |
| `creation` | may be `""` | Publication date of the citing work: `YYYY` (124 sample rows), `YYYY-MM` (69), or `YYYY-MM-DD` (41). Empty in 14 rows. | citation year |
| `timespan` | may be `""` | XSD duration between the cited and citing publication dates, e.g. `P12Y`. Can be negative (1 sample row starts with `-`) when the cited work's recorded date is later than the citing work's. | not used |
| `journal_sc` | never | `"yes"` / `"no"`: journal self-citation. | not used |
| `author_sc` | never | `"yes"` / `"no"`: author self-citation (OpenCitations' own heuristic). | possible ER evidence, not a match decision |

## Normalisation notes

- DOIs inside `citing`/`cited` are already lowercase. Still apply the core DOI rule (strip prefixes, lowercase,
  `10.\d{4,9}/\S+`).
- `openalex:` values are bare work ids (`W...`); OpenAlex itself uses `https://openalex.org/W...`.
- Booleans are the strings `yes` and `no`, not JSON booleans.

## Known quirks

1. Coverage is per-DOI. 20 of the 43 dblp-sample DOIs return `[]`. Most of them are volume-level
   (proceedings) DOIs, which deposit no references.
2. The Index aggregates citations from several upstream sources (exact list unverified in this run). The
   API row does not say which source asserted a citation. The separate provenance and "citation data
   sources info" dumps on download.opencitations.net carry that information.
3. The API serves the current index. The dump is versioned on figshare (Index CSV version 8, 2026-09-08 at
   retrieval time). API responses are pinned only by our raw sha256.
