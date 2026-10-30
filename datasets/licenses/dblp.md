# License record: dblp computer science bibliography

| Field | Value |
| --- | --- |
| Dataset id / core SourceType (wire) | `dblp` / `dblp` |
| Licensor | dblp team (Schloss Dagstuhl - Leibniz Center for Informatics, University of Trier) |
| License | Creative Commons Zero v1.0 Universal (public-domain dedication) |
| SPDX | `CC0-1.0` |
| Legal code | https://creativecommons.org/publicdomain/zero/1.0/legalcode |
| Terms observed at | https://drops.dagstuhl.de/entities/artifact/10.4230/dblp.xml.2026-10-03 (artifact page for the pinned snapshot; license field reads "Creative Commons Zero v1.0 Universal") |
| Terms checked on | 2026-10-27 |
| Redistribution of samples | Permitted (CC0). |
| Attribution | Not legally required. Given as a courtesy: "dblp computer science bibliography, monthly snapshot release dblp-2026-10-03, doi:10.4230/dblp.xml.2026-10-03, CC0 1.0". |

## Intended use and compatibility

ScholarChain parses, normalises, links, and indexes the records, and redistributes a small
verbatim subset as `datasets/samples/dblp/dblp-sample.xml`. CC0 allows all of these uses.

## Access constraints (not license terms)

- dblp.org and its search API serve an anti-bot challenge (Anubis) to non-browser clients
  (observed 2026-10-27). ScholarChain does not try to get past it. Acquisition uses only the
  Dagstuhl DROPS snapshot archive (`drops.dagstuhl.de/storage/artifacts/dblp/xml/...`), which
  served HTTP Range requests anonymously.
- Personal names, and the ORCID iDs that dblp attaches to author mentions, are personal data
  even when CC0. See the privacy notes in `datasets/dataset-manifest.yaml`.
