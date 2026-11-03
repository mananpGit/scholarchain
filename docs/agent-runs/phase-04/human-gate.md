This phase is conditionally accepted. Final acceptance needs the two raw runs.

The agents were given the Phase 4 work order (Hadoop MapReduce pipeline). During the work I made these decisions:
- DBLP works with no year are rejected; enrichment records keep a null year and are counted.
- Samples and cut prefixes get their own snapshot labels. Inputs are checksum-verified before any job by default (--unverified-inputs turns it off and is recorded).
- No full DBLP dump download yet; I will approve it later.
- EMR submit, commits and deletes are human-only.
- I installed the stop-hook change myself. A flake can now replay for up to 24 hours unless I delete .git/claude-hooks/last-failure.
- I will ratify am-3 after this gate. Its hook changes are already enforced and are committed unratified.
- Fence is a guardrail, not a security boundary.
- I accepted limits P01, P02, P03, P04, P30, R06, R09 and the lone-surrogate output limit. Hashing refusal is deferred until before RAG work.

Gate items status:
- 2+ real MapReduce jobs: done, locally (23 jobs on samples)
- DBLP record boundaries: done, with limits (nested attributes untested on the full dump)
- Pair generation (1, 2, 3, larger teams): done (oversize teams get a reject, not pairs)
- Counters and rejects visible: done (13 sample rejects)
- Repeated runs equivalent: done on samples (377 files identical); raw comparison pending
- Sample provenance: done with limits (sample run recorded dirty=true, so it does not name the code that ran)
- Adversarial tests: done with limits (full tests/ project passes; some tests not revert-checked, P27 weak)
- Code review: APPROVE, by reading only (it has no shell and does not ratify am-3)
- sbt check: exit 0 (core 512, hadoop 348, tests 177)

EMR: nothing has run on EMR. Before any EMR run I must download the full dump and run the nested-attribute scan, add the s3:// input mapping, handle the single-mapper gzip limit, close the Terraform gaps, check the EMR role's delete scope, make sure IAM denies step submission, cluster creation and S3 deletes, and approve block size and cost.

Weaker than it sounds:
- "Deterministic" means two local runs on one machine.
- Samples are small and don't predict raw behavior.
- Some fixes have test evidence only, and some tests weren't revert-checked.
- 31 hook/fence gaps are KNOWN OPEN, and the stop hook is not yet observed on a real stop.
- Unexplained: one "Cannot initialize Cluster" failure and a test-suite slowdown (170 s to 200 s).

Why the raw runs: the samples are tiny (63 real DBLP records). Two runs on a larger real input (the 32 MiB prefix, about 3% of DBLP) on code I commit first show whether results stay identical on a larger input and give current figures, since the earlier raw numbers came from older code. They won't show full-dump or EMR behavior.

Phase 5 carry-overs: null years, SupportingWork.year requires a year, and 8,694,638 candidates from the older raw run (block size 50, 3% prefix) to recheck.

Raw runs: Pending.