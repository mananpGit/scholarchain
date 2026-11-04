This phase is accepted, with the remaining risks listed below.

The agents were given the Phase 4 work order (Hadoop MapReduce pipeline). During the work I made these decisions:
- DBLP works with no year are rejected; enrichment records keep a null year and are counted.
- Samples and cut prefixes get their own snapshot labels. Inputs are checksum-verified before any job by default (--unverified-inputs turns it off and is recorded).
- No full DBLP dump download yet; I will approve it later.
- EMR submit, commits and deletes are human-only.
- I installed the stop-hook change myself (patch sha256 46c4f9fd, installed file sha256 59cef8da). A flake can now replay for up to 24 hours unless I delete .git/claude-hooks/last-failure.
- I will ratify am-3 after this gate. Its hook changes are already enforced and are committed unratified.
- Fence is a guardrail, not a security boundary.
- I accepted limits P01, P02, P03, P04, P30, R06, R09 and the lone-surrogate output limit. Hashing refusal is deferred until before RAG work.

What I reviewed:
- The Phase 4 agent report, the three evidence reports (review-report.md, test-report.md, repair-01.md), and the full counters file of the final raw run (24 jobs), which I read myself.
- The raw DBLP prefix itself (human-run counts, below).

Gate items status
- 2+ real MapReduce jobs: done, locally (23 jobs on samples, 24 on the raw prefix, Hadoop 3.4.2 local runner)
- DBLP record boundaries: done, with limits (nested attributes untested on the full dump)
- Pair generation (1, 2, 3, larger teams): done (oversize teams get a reject, not pairs)
- Counters and rejects visible: done (13 sample rejects; 27,827 reject lines on the raw prefix)
- Repeated runs equivalent: done on samples (377 files identical) and on the raw prefix (655 files each, cmp exit 0 on checksums and counters). Two local runs on one machine.
- Sample provenance: done with limits (sample run recorded dirty=true, so it does not name the code that ran). The raw runs record git-dirty 0 and inputs-verified 1 on all 24 jobs.
- Adversarial tests: done with limits (full tests/ project passes; some tests not revert-checked, P27 weak)
- Code review: APPROVE, by reading only (it has no shell and does not ratify am-3; it never read c90d38b or the raw runs)
- sbt check: exit 0 (core 512, hadoop 348, tests 177), run on the uncommitted tree, not on c90d38b

Raw runs (commit c90d38b, local runner, 3% prefix):
- Checksums digest 99e338a3...e602, counters digest 78a28f70...59e0. 655 files each, 0 differences.
- 8,694,975 match candidates; 1,507 blocks stayed oversize after fallback at block size 50 and were never expanded; 2 exact-identifier conflicts; largest exact group 212; largest team 62.
- Prefix composition (I counted it from my own terminal, because the fence refused gzip -dc for the agents): 233,858 inproceedings, 44,942 incollection, 4,725 book, 3,692 proceedings, 27,810 data, 6 mastersthesis, 3 phdthesis, 3 article. All 27,810 unsupported-record-type rejects are data elements. The 3,692 gap between accepted and works is the proceedings records. The 3 articles are dblpnote placeholders (no year, authors or venue), all rejected correctly.

EMR: nothing has run on EMR. Before any EMR run I must download the full dump and run the nested-attribute scan, add the s3:// input mapping, handle the single-mapper gzip limit, close the Terraform gaps, check the EMR role's delete scope, make sure IAM denies step submission, cluster creation and S3 deletes, and approve block size and cost.

Remaining risk:
- Enrichment is nearly empty: 41 OpenAlex works, 10 Crossref and 248 OpenCitations rows, selected from the 63-record sample, not the 283,619-work prefix. Enrichment is barely exercised.
- The prefix has no real journal articles, so journal acceptance is untested on real data.
- 1,507 unexpanded blocks mean recall is unmeasured; the block limit of 50 (default 1,000) is a Phase 5 decision.
- J06 produced 11.9M pairs and 8.7M candidates (16.9 GB), a cost risk for EMR. About 60% of DBLP records have no exact identifier, so blocking carries most matches.
- Untraced: +337 candidates, +6 enrichment variants and 11,148 extra J01 attributes versus the older run; 15 duplicates in J04a and 239 in J09.
- Output correctness against the source was not checked, and the README job contracts were not re-compared to the code this round.
- "Deterministic" means two local runs on one machine. The prefix does not predict full-dump or EMR behavior.
- 31 hook/fence gaps are KNOWN OPEN, and the stop hook is not yet observed on a real stop.
- Unexplained: one "Cannot initialize Cluster" failure (it did not recur) and a test-suite slowdown (170 s to 200 s).

Manual work (disclosed):
- I installed test-stop.sh.
- I ran the raw-prefix element counts from my own terminal.
- I copied the raw-run checksum and counter files into this folder (raw-final-* and raw-old-*) and deleted the old raw output (raw-dblp-prefix-pre-final) myself.
- review-report.md, test-report.md and repair-01.md were compiled by the orchestrator and saved by me.
- Edited and committed by hand: this file, commit.txt, and the Phase 3 gate lines.
- No manual edits to code.

Phase 5 carry-overs: null years; SupportingWork.year requires a year; recheck block size using the new data (final-run baseline: 8,694,975 candidates at block size 50); close the enrichment coverage gap (DOIs from the prefix, a mid-dump journal slice, coverage report) before judging cost or recall.