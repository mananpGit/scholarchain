# Considered and excluded sources

These candidates were reviewed and not acquired. No data from them is committed. Revisiting
any of them needs a human decision recorded in `datasets/dataset-manifest.yaml`
(`excluded_datasets`).

## ORCID (Public Data File and Public API), core SourceType `orcid`

Re-examined 2026-10-28. **Decision: still excluded, for a corrected reason.** The license is not
the blocker for the Public Data File. The blockers are access method and size: no CC0 channel
lets us fetch only the ORCID records that link to our samples within 64 MiB per acquisition.
The one channel that can (the Public API) is under different, non-CC0 terms. Core defines the
`orcid` SourceType, but no committed record carries `source = orcid`. ORCID iDs appear only as
linkage keys inside dblp and OpenAlex records (both CC0).

### Channel 1: Public Data File (CC0 1.0)

- Terms, https://info.orcid.org/public-data-file/ and https://info.orcid.org/public-data-file-use-policy/
  (both fetched 2026-10-28):
  - "The Public Data File is available under a Creative Commons CC0 1.0 Universal public domain dedication."
  - ORCID "does not impose any conditions on access to and use of the Public Data File."
  - Requests (not conditions): "Please give attribution to ORCID as the source of the Public Data File
    and link back to this page"; "Respect the rights of privacy and publicity of the individuals featured
    in the Public Data File."; "the underlying data elements remain subject to any rights of the
    individuals featured"; "Do not modify any data so as to make it false, incomplete, defamatory, or
    misleading."
  - The use-policy page shows no "last updated" date (unverified).
- Release and size: 2025 release, https://doi.org/10.23640/07243.30375589.v1 (figshare, published
  2025-10-20, license CC0). Figshare API `https://api.figshare.com/v2/articles/30375589`, fetched
  2026-10-28, lists 12 files totalling **237,733,993,308 bytes** (published metadata, not downloaded):
  `ORCID_2025_10_summaries.tar.gz` 46,328,319,190 bytes, plus 11 `ORCID_2025_10_activities_{0-9,X}.tar.gz`
  files of 16,235,318,721 to 18,708,829,290 bytes each. Format: XML (record schema 3.0) inside tar.gz.
  "From 2018, the file is provided only in XML format." (https://info.orcid.org/documentation/integration-guide/working-with-bulk-data/).
- Why a bounded, linked subset is not feasible from this channel:
  - Each file is one gzip stream over a tar archive. Gzip has no index, so to reach a given member you
    must decompress everything before it. Targeted retrieval of the ~50 ORCID iDs in our samples would mean
    streaming up to the whole 46 GB summaries file (or 16-19 GB per activities file). That is a full
    download in all but name, far above 64 MiB.
  - A byte-range prefix (at most 64 MiB) is technically possible if figshare's download host honours
    Range requests (unverified; not tested, to avoid acquiring personal data without need). It would
    hold whichever records the tar lists first (member order unverified; ORCID says only that summaries
    are "grouped by the last three characters of the ORCID iD"). Those are arbitrary researchers with
    effectively zero overlap with our ~50 linked iDs. The result is redistributable (CC0), but it adds
    no join, and committing tens of thousands of unrelated people's profiles cuts against ORCID's privacy
    request and the data-minimisation principle. Rejected.
  - ORCID also points to a Google BigQuery copy (https://info.orcid.org/orcid-public-data-file-on-google-big-query/).
    That needs a Google Cloud account and credentials, which breaks the anonymous-access rule. Its terms
    were not checked (unverified).

### Channel 2: Public API (per-record retrieval, not CC0)

- Terms, https://info.orcid.org/public-client-terms-of-service/ ("Last updated 23 October 2024", fetched
  2026-10-28): "we grant you a limited license to use any Registry data marked “public” subject to these
  Terms of Service." and "All rights not explicitly granted herein are reserved by ORCID." The terms
  contain no clause that grants redistribution or republication. They define non-commercial as "you may
  not charge any re-use fees for the Public APIs".
- Per-record retrieval (`GET https://pub.orcid.org/v3.0/{orcid}`, anonymous, XML) is technically
  bounded: ~50 small records.
- **Which terms apply:** records retrieved through the Public API are governed by the Public API terms,
  not by the Public Data File's CC0 dedication. CC0 attaches to the Public Data File release. An API
  response is a different copy, often with newer content than the 2025 file, received under a "limited
  license" with rights reserved.
- **Effect on a committed sample:** using API responses locally for testing fits the limited license.
  Committing them to the repository (redistribution) is **not clearly permitted**. Whether the subset of
  a record that is identical to its 2025 Data File copy can be redistributed under CC0 is a legal
  question this agent does not decide. That question is escalated to the human.

### Linkage impact

ORCID iDs reach ScholarChain as linkage keys through CC0 sources: dblp `<author orcid>` (50 distinct
iDs in the dblp sample) and OpenAlex `authorships[].author.orcid`. Entity resolution of the sample does
not need ORCID record content (names, employment, works lists). The portfolio meets the "DBLP + 3 table
datasets" requirement without ORCID: OpenAlex, Crossref, and OpenCitations.

## Semantic Scholar (S2 API, S2AG datasets), core SourceType `semanticscholar`

- The API License Agreement (https://www.semanticscholar.org/product/api/license, checked
  2026-10-27) grants a "non-transferable, non-sublicensable" license. Its prohibited uses
  include "distribute, or sublicense the API". Dataset content is "separately governed by the
  licenses that accompany such S2 Data" (examples include CC BY-NC and ODC-BY). Bulk datasets
  need an API key.
- Redistributing samples in this repository conflicts with those terms, and OpenAlex (CC0)
  supplies the same linkage value (DOIs, citations, authors). Excluded.

## arXiv (metadata), core SourceType `arxiv`

Not acquired in this run. This was a choice, not a license finding. The committed dblp, OpenAlex,
and Crossref samples contain **no arXiv identifiers** (checked 2026-10-28 with
`grep -oi 'arxiv[^",<]*'` over the three sample files, no matches). An arXiv sample would join to
nothing. OpenCitations, keyed by DOI, was chosen instead. The arXiv metadata license (reported as CC0
for metadata) was **not re-verified** in this run. Verify it before any future acquisition.

## S2ORC and Papers with Code

Not evaluated in this run (no license check, no acquisition). S2ORC is distributed through the Semantic
Scholar datasets API, which needs an API key (see below). Both stay out of scope until a human asks for
them.

## Microsoft Academic Graph

Retired in 2021. Its successor data is in OpenAlex. Excluded.

## Google Scholar

No bulk data offering, and the terms of service forbid automated scraping. Excluded.
