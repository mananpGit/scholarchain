# Phase 4b Part 1
Commit: c596451b96cd434ccade606dfe47f1c805004ab2

This phase is conditionally almost done, need Hadoop testing.
Part 1 checkpoint. Slice accepted; enrichment completed in part 2.

- New sample dblp-2026-10-03-spread-441.xml (19,516 records, 6,667 articles). SHA256SUMS gained one line; existing four unchanged.
- Agent edited existing scripts under datasets/scripts (build_samples, dblp_xml, dslib, fetch_crossref, fetch_openalex). Diffs reviewed: additive, except DOI file order is now kept instead of sorted.
- Fetch caps raised by hand: OpenAlex 200 -> 20,000, Crossref 100 -> 2,000. Agent did not change caps. I was the one who raised caps.
- Cap tests edited by hand: test_caps_are_unchanged (20000 and 2000) and the Crossref 2001 in test_full_pull_requires_confirmation.
- Sample size rule: only the spread slice is exempt from the 1 MB bound (own 5-10 MiB bound).
- First fetch: OpenAlex 200 requested / 180 found / 124 abstracts; Crossref 100 / 84 / 6. Second batch targets about 11,000 OpenAlex abstracts and about 1,000 Crossref DOIs.
- Agent worked around two fence refusals (read files one at a time; grepped fence rules). Harmless reads, logged here.
- Raw API responses stay in datasets/raw/, not committed.
- Resolved: In part 2: J02 input path (chain reads only manifest-listed files, so a subset was built); 189 vs 180 works (9 extra were arXiv/Zenodo DOIs); 6,666 vs 6,667 articles (one conf/ key, a definition difference); www records in slice: 6,346 (none carry an ORCID).
- Dataset tests: 124 run, OK.

# Part 2

Commit: e1ed4254b3a8db8811c694ac5dd91df2d3d88792

- Second fetch done: OpenAlex 17,339 works (11,996 with abstract), Crossref 875. Abstract side file stays in git-ignored datasets/work/, backed up outside the repo.
- Chain can't read raw data, so I used a seeded (441) 4,000-work abstract-free OpenAlex subset (21 MB) under a second named size exemption (25 MB bound). A 91.6 MB version was rejected. Size test and label-parent test edited and reviewed by me.
- Minimums measured: 1,594,702 distinct coauthor pairs (Phase 6 gives the official count); 11,874 abstracts of 200+ chars; 94% of the subset joins to DBLP by DOI.
- Open: J02 is not wired to the subset yet (hadoop-engineer), and chain cost is unmeasured until the staged Hadoop run. Dataset tests: 144 OK.