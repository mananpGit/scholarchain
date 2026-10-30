# License record: OpenAlex

| Field | Value |
| --- | --- |
| Dataset id / core SourceType (wire) | `openalex` / `openalex` |
| Licensor | OurResearch (OpenAlex) |
| License | Creative Commons Zero v1.0 Universal |
| SPDX | `CC0-1.0` |
| Legal code | https://creativecommons.org/publicdomain/zero/1.0/legalcode |
| Terms observed at | https://help.openalex.org/access/overview/ ("the data itself is free and open under CC0"); `s3://openalex/LICENSE.txt` (CC0 1.0 Universal legal code, listed 2022-12-30) |
| Terms checked on | 2026-10-27 |
| Redistribution of samples | Permitted (CC0). |
| Attribution | Courtesy: "OpenAlex (Priem, Piwowar & Orr 2022), REST API retrieved 2026-10-27 / snapshot release 2026-10-14, CC0 1.0". |

## Intended use and compatibility

The API responses are kept unmodified under `datasets/raw/openalex/` (not committed). The committed sample
`datasets/samples/openalex/openalex-works-sample.jsonl` is a field projection of those
responses. CC0 permits the projection and its redistribution.

## Access terms (not license terms)

- The REST API is anonymous for basic use. A free API key raises the daily budget 10x. The
  documented keyless limit is 10 requests per second (help.openalex.org, checked 2026-10-27).
- The full snapshot is in the public S3 bucket `s3://openalex` (anonymous; also served at
  `https://openalex.s3.amazonaws.com/`).
- Abstracts (`abstract_inverted_index`) are left out of the committed sample to keep it small and
  as a precaution, because publisher abstracts may carry third-party rights even though
  OpenAlex distributes them under CC0.
