# Schema notes: Crossref works (`crossref`)

Owner: dataset-engineer. Raw fields only. Core mapping is domain-engineer's contract.

- Upstream: REST API `GET https://api.crossref.org/works/{doi}`. The response is `{"status":"ok","message":{...}}`
  (raw, unmodified, under `datasets/raw/crossref/api-2026-10-27/works/`).
- Sample: `datasets/samples/crossref/crossref-works-sample.jsonl`. One projected `message` per line, keys sorted.
  **Abstracts and unstructured reference text are removed** (license precaution, see
  `datasets/licenses/crossref.md`).

## Fields

| Field | Type | Null? | Notes | Maps to |
| --- | --- | --- | --- | --- |
| `DOI` | string (bare DOI) | never | **Case as registered** (may be mixed case). Normalise per the core rule. | DOI key, `WorkRecord` source id |
| `type` | string | never | `proceedings-article`, `book-chapter`, `journal-article`, `reference-entry`, ... Springer encyclopedia entries can be typed `book-chapter`. | kind |
| `title` | list of string | may be empty | Usually one element. | title |
| `container-title`, `short-container-title` | list of string | may be absent | For chapters, the list can hold **both** the series title and the volume title. | `Venue` |
| `ISSN`, `ISBN` | list of string | absent if none | | `Venue` keys |
| `publisher`, `member`, `prefix` | string | | | |
| `issued`, `published` | `{"date-parts": [[Y, M?, D?]]}` | | Partial dates. | year |
| `page` | string | absent if none | | |
| `event` | object | absent | Conference name and location. Sparse. | `Venue` evidence |
| `author[]` | list | absent if none | `given`, `family` (or `name` for organisations), `sequence` (`first`/`additional`), optional `ORCID` (URL form) with `authenticated-orcid`, `affiliation[]` (`name`, optional `id[]` with ROR). | `AuthorMention` |
| `reference[]` | list | absent if not deposited | Kept: `key`, `DOI`, `doi-asserted-by` (`crossref` or `publisher`). | citation edges |
| `is-referenced-by-count`, `references-count` | int | | | |
| `URL`, `source` | string | | | provenance |

## Known quirks

1. Author ORCIDs and affiliations are **publisher-deposited and sparse**. None of the 10 sampled works has an
   author ORCID. dblp and OpenAlex provide those links instead.
2. `reference[].DOI` is present only for references that Crossref or the publisher matched to a DOI.
   The rest have only unstructured text, which the sample drops.
3. Crossref has no work for DOIs registered with other agencies (DataCite, mEDRA). The fetcher logs a 404 and stores nothing.
