Data step (Phase 4b). Goal: give the pipeline real enrichment data and real journal articles. Stay inside the paths you own; write evidence to docs/agent-runs/phase-04b/. No commits or pushes. No aws commands.
  Network only to the OpenAlex and Crossref APIs, within the fetch scripts' rate limits and hard caps. If a step is blocked (for example the fence refuses gzip -dc), do not work around it: record it, skip to
  any independent step, and list it in agent-report.md.                                                                                                                      

  1. dataset-engineer: from the full DBLP dump I just downloaded (datasets/raw/dblp/dblp-2026-10-03/dblp-2026-10-03.xml.gz, snapshot 2026-10-03), cut a seeded (seed 441) spread sample of 5-10 MiB decompressed
  that includes journals/ articles. Give it its own label, manifest entry and checksums. Report counts by record type.

  2. dataset-engineer: enrichment, within the fetch scripts' rate limits and hard caps.
     a. Count distinct DOIs in the existing prefix plus the new slice and report the number. If it is under 20,000, stop and report.
     b. OpenAlex: request about 20,000 DOIs (seed 441), batched if the script supports it. Keep abstracts. Goal: at least 10,000 works with a non-empty abstract. Keep authorship ORCID iDs, institutions and
  topics.
     c. Crossref: same DOI list, capped at 5,000.
     d. Skip OpenCitations and Semantic Scholar this step.
     e. Report per source: DOIs requested, found, with abstract, with ORCID iD (OpenAlex authorships), and how many DBLP records in the new slice carry orcid attributes.
     f. Update the dataset manifest with actual availability, snapshot or fetch dates, licenses, checksums, size and known staleness for every new file. Note: ORCID iDs taken from DBLP and OpenAlex records;
  direct ORCID API fetch deferred pending coverage counts.

  3. Stop. Do not run Hadoop. I will commit the new data first. Write agent-report.md listing every new file, its size and checksum, and anything that did not go as planned.