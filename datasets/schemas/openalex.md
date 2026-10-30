# Schema notes: OpenAlex works (`openalex`)

Owner: dataset-engineer. Raw fields only. Core mapping is domain-engineer's contract.

- Upstream: REST API `GET /works?filter=doi:<a>|<b>|...` (raw responses unmodified under
  `datasets/raw/openalex/api-2026-10-27/`), and the snapshot `s3://openalex/data/jsonl/works/`
  (release 2026-10-14), which uses the same Work object shape as gzip JSON Lines.
- Sample: `datasets/samples/openalex/openalex-works-sample.jsonl`, UTF-8 JSON Lines, one Work per line,
  keys sorted. It is a **field projection** (built by `project_openalex_work` in `datasets/scripts/build_samples.py`).
  Every listed field is kept verbatim. Dropped: `abstract_inverted_index`, `concepts`, `mesh`,
  `keywords`, `counts_by_year`, `locations`, `best_oa_location`, `open_access`, `grants`/`awards`,
  `sustainable_development_goals`, `apc_*`, `fwci`, and similar. `topics` is truncated to the first 3.

## Fields

| Field | Type | Null? | Notes | Maps to |
| --- | --- | --- | --- | --- |
| `id` | URL `https://openalex.org/W<digits>` | never (synthetic reject case omits it) | Stable OpenAlex work id. Works can be **merged**, and a merged id redirects in the API. | `WorkRecord` source id |
| `doi` | URL `https://doi.org/<doi>` | yes | **Lowercased** by OpenAlex. Normalise per the core rule. | DOI linkage key |
| `title`, `display_name` | string | yes | Identical in practice. No trailing period (dblp titles have one). | `WorkRecord.title` |
| `publication_year` | int | yes | | `WorkRecord.year` |
| `publication_date` | `YYYY-MM-DD` | yes | Often `YYYY-01-01` when only the year is known. | |
| `type` | string | no | for example `article`, `book-chapter`, `book`, `conference-paper` (newer releases), `dataset`. | `WorkRecord` kind |
| `language` | ISO 639-1 | yes | | |
| `ids` | object | no | `openalex`, `doi`, `mag`, `pmid`, `pmcid` when known. | extra linkage keys |
| `biblio` | object | no | `volume`, `issue`, `first_page`, `last_page` (strings, nullable). | |
| `is_retracted` | bool | no | | flag |
| `cited_by_count`, `referenced_works_count` | int | no | | |
| `referenced_works` | list of work-id URLs | no (may be empty) | **Outgoing citation edges.** The targets are usually outside the sample. | citation edges |
| `primary_location.source` | object | yes | `id` (`S...`), `display_name`, `issn_l`, `issn[]`, `type` (`journal`, `conference`, `book series`, `repository`), `host_organization` (`P...`), `host_organization_name`. | `Venue` |
| `primary_location.landing_page_url` | URL | yes | | |
| `authorships[]` | list | no (may be empty) | Ordered. | `AuthorMention` |
| `authorships[].author_position` | `first` / `middle` / `last` | no | Not a numeric index. Use the list order for position. | position |
| `authorships[].author.id` | URL `https://openalex.org/A...` | yes (synthetic case) | OpenAlex author cluster. It can be over-merged or split (see release notes 2026-04 and 2026-05). | candidate researcher id |
| `authorships[].author.display_name` | string | yes | Unicode with diacritics. | mention name |
| `authorships[].author.orcid` | URL `https://orcid.org/...` | yes | Strip the URL. Validate MOD 11-2. | ORCID linkage key |
| `authorships[].raw_author_name` | string | yes | As printed by the publisher. **May be ASCII-folded** ("Pawel Szalachowski" against "Paweł Szałachowski"). | mention surface form |
| `authorships[].institutions[]` | list | no | `id` (`I...`), `display_name`, `ror` (URL), `country_code`, `type`. `ror` can be null. | `Institution` |
| `authorships[].raw_affiliation_strings` | list of string | no | Free text, unparsed. | `Institution` evidence |
| `authorships[].countries`, `is_corresponding` | list, bool | | | |
| `primary_topic`, `topics[]` | object | yes | `id` (`T...`), `display_name`, `score` (float), and `subfield`/`field`/`domain` `{id, display_name}`. | `Topic` |
| `updated_date`, `created_date` | ISO date or datetime | no | Changes on every refresh, so it is not stable across retrievals. | provenance |

## Linkage keys

DOI (to dblp `ee`, Crossref `DOI`), ORCID (to dblp `author/@orcid`), ROR (to ROR `id`), and
OpenAlex ids (`W`/`A`/`I`/`S`/`T`) inside OpenAlex.

## Known quirks

1. **Volume DOIs become works.** Proceedings-volume DOIs from dblp `proceedings` records resolve to OpenAlex
   works, some with authorships (editors or a chapter's authors). Seven works in the sample (volume-level DOIs) have 0 authorships.
2. Two of the 43 DOIs in the dblp sample had no OpenAlex work (41 of 43 found, API 2026-10-27).
3. API responses are **not snapshot-stable**. Counts and `updated_date` change daily. For pinned
   reproducibility, use the S3 snapshot release (2026-10-14) or the committed sample.
4. Author clusters change between releases (over-merge clean-ups). Treat `author.id` as evidence,
   not as ground truth.
