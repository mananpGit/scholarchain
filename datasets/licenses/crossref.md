# License record: Crossref metadata (REST API)

| Field | Value |
| --- | --- |
| Dataset id / core SourceType (wire) | `crossref` / `crossref` |
| Licensor | Crossref (metadata deposited by member publishers) |
| License | No single license. Crossref states that bibliographic metadata is essentially facts, free to use for any purpose. Abstracts are excluded. |
| SPDX | none. Recorded as `LicenseRef-Crossref-Metadata-Terms`. |
| Terms observed at | https://www.crossref.org/documentation/retrieve-metadata/rest-api/ : "almost none of the metadata is subject to copyright, and you may use it for any purpose." and "Some abstracts contained in the metadata may be subject to copyright by publishers or authors." |
| Terms checked on | 2026-10-27; re-checked 2026-10-28 (same statements: "almost none of the metadata is subject to copyright", "you may use it for any purpose", abstracts "may be subject to copyright by publishers or authors") |
| Redistribution of samples | Permitted for bibliographic metadata, **excluding abstracts**. The committed sample drops `abstract` and unstructured reference strings (`unstructured`, `article-title`, `journal-title`, `author` inside references) and keeps only the structural link fields `key`, `DOI`, and `doi-asserted-by`. |
| Attribution | Courtesy: "Metadata from Crossref REST API (api.crossref.org), retrieved 2026-10-27". |

## Intended use and compatibility

The API responses are kept unmodified under `datasets/raw/crossref/` (not committed). The committed sample
`datasets/samples/crossref/crossref-works-sample.jsonl` is a field projection without abstracts.
Crossref adds publisher-asserted reference DOIs (citation edges), ISSN/ISBN, and
publisher-asserted ORCID and affiliation data. Those are facts.

## Escalation note

The website footer licenses the Crossref *web site text* under CC BY 4.0. That does not apply
to API metadata. Treat the `LicenseRef` as **needs human confirmation** before any bulk
redistribution beyond the small committed sample (for example, publishing derived Crossref
data in S3 for third parties).

## Access terms

Anonymous, no registration. The optional `mailto` parameter (polite pool) is set only from
the `SCHOLARCHAIN_CONTACT_EMAIL` environment variable, never committed, and redacted from
provenance sidecars.
