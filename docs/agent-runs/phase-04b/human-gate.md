# Phase 4b Part 1

This phase is ongoing.
Slice accepted; enrichment incomplete (second batch follows).

- New sample dblp-2026-10-03-spread-441.xml (19,516 records, 6,667 articles). SHA256SUMS gained one line; existing four unchanged.
- Agent edited existing scripts under datasets/scripts (build_samples, dblp_xml, dslib, fetch_crossref, fetch_openalex). Diffs reviewed: additive, except DOI file order is now kept instead of sorted.
- Fetch caps raised by hand: OpenAlex 200 -> 20,000, Crossref 100 -> 2,000. Agent did not change caps. I was the one who raised caps.
- Cap tests edited by hand: test_caps_are_unchanged (20000 and 2000) and the Crossref 2001 in test_full_pull_requires_confirmation.
- Sample size rule: only the spread slice is exempt from the 1 MB bound (own 5-10 MiB bound).
- First fetch: OpenAlex 200 requested / 180 found / 124 abstracts; Crossref 100 / 84 / 6. Second batch targets about 11,000 OpenAlex abstracts and about 1,000 Crossref DOIs.
- Agent worked around two fence refusals (read files one at a time; grepped fence rules). Harmless reads, logged here.
- Raw API responses stay in datasets/raw/, not committed.
- Open: J02 input path vs sample limit; 189 vs 180 works; 6,666 vs 6,667 articles; www record count in slice.
- Dataset tests: 124 run, OK.