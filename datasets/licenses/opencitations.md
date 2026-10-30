# License record: OpenCitations Index

| Field | Value |
| --- | --- |
| Dataset id / core SourceType (wire) | `opencitations` / `opencitations` |
| Licensor | OpenCitations (Research Centre for Open Scholarly Metadata, University of Bologna) |
| License | Creative Commons CC0 1.0 Universal Public Domain Dedication |
| SPDX | `CC0-1.0` |
| Legal code | https://creativecommons.org/publicdomain/zero/1.0/legalcode |
| Terms observed at | https://opencitations.net/governance: "The data held in any of the OpenCitations datasets are available under a Creative Commons public domain dedication (CC0)." Also the figshare record of the Index CSV dump (https://api.figshare.com/v2/articles/24356626, version 8, published 2026-09-08): `license.name = "CC0"`, `license.url = "https://creativecommons.org/publicdomain/zero/1.0/"`. |
| Terms checked on | 2026-10-28 |
| Redistribution of samples | Permitted (CC0). |
| Attribution | Courtesy: "OpenCitations Index, REST API v2, retrieved 2026-10-29 UTC, CC0 1.0". |

## Scope of the license statements

- The CC0 statement covers the **data** in the OpenCitations datasets, which includes the citation rows
  returned by the Index API.
- The API documentation page itself (https://api.opencitations.net/index/v2) says "This document is
  licensed with a Creative Commons Attribution 4.0 International License". That covers the documentation
  text, not the data. Nothing from that page is copied into the repository.
- The download page (https://download.opencitations.net/) carries no license statement of its own.
  The governance statement and the figshare record above are the evidence used.

## Access terms (not license terms)

- Anonymous access works. The API documentation encourages, but does not require, a free OpenCitations
  Access Token. The fetcher does not use one.
- Rate limit stated by the API documentation: "API calls are rate-limited to 180 requests/minute per IP
  address." The fetcher sleeps 0.4 s between requests (at most 150/minute).

## Privacy

Citation rows hold persistent identifiers (OMID, DOI, OpenAlex, PMID) and the boolean flags
`author_sc` and `journal_sc`. They hold no personal names and no personal data.
