# Phase 5 Human Gate: Entity Resolution

**Policy:** er-policy-v2 (accept >= 0.90, reject < 0.40, LLM band 0.60 to 0.90)

## What happened

1. **Build (er-policy-v1).** Built entity resolution on the 9,396,720 candidate pairs from run B: exact identifiers, deterministic rules, probabilistic scoring, an LLM interface (fake client only), clustering, a review queue and an evaluation harness.
2. **Rule fixes (er-policy-v2).** Added a DBLP homonym guard, same-source different-DOI rejection, a same-record rule, and a narrow preprint-version rule (arXiv DOI plus publisher DOI, matching title and authors, year gap of 1 or less). Core changes: repository-URL identifier, title markup stripping, WorkRecord v4. None of the rules used labels.
3. **Review and repair.** code-reviewer found 4 major and 5 minor issues. Fixed M1 to M4 and m1 to m3 (queue overwrite protection, conflicts checked before clustering, stronger label-isolation test). No decisions or frozen queue files changed. A second code-reviewer pass on that repair round (REQUEST CHANGES: 2 major, 8 minor) led to repair-10: queue-staging guards, Inspect comparison fix, extended label scan and new tests. The repair-10 changes were not independently re-reviewed. Open from that pass: finding 1 (major; an accepted exact-ID pair spanning two parts of a conflict group could get both ACCEPTED and CONFLICT; 0 pairs in this run, so no decision is affected; fix deferred) and finding 8 (the reason column in `cluster-blocked-accepts.tsv` is inferred, not taken from the blocking rule). m4 and m5 are also left open.
4. **Test stability.** Two intermittent `sbt check` failures outside Phase 5 code: a Hadoop test timeout (fixed with a 120 s override) and a tests/ failure (R21, cause unknown, temp folders now kept on failure). Three clean `sbt check` runs followed on the previous tree.

## Results

- Decisions: 2,797,769 accepted, 6,082,201 rejected, 523,886 unresolved, 3,117 conflict.
- 419,446 researcher clusters, largest 252 mentions.
- Tests: `sbt check` exit 0 on the final tree (689 s): core 543, Hadoop 361, entity-resolution 149, tests/ 186. Three earlier clean runs on the previous tree (702, 618, 560 s). Python dataset tests 152 passed.

## Labeling

- I labeled all 235 review rows (27 `unsure`) without opening the decisions file. The labeled file is kept outside git for now; this commit holds the blank template.
- Real metrics are pending the harness run. No accuracy figure is claimed yet.
- Labels are human-reviewed (by me, one reviewer).

## Deferred / limitations

- **Real LLM adjudication: deferred.** The interface, cache, abstain handling and call cap are built and tested with a fake client. A capped run will follow later as an evaluation only.
- Block size 50 misses 27.3% of ORCID-linked true pairs.
- 253,539 pairs in the LLM band are unresolved because of the call budget.
- 3,717 same-DOI work pairs are not decisions; Phase 6 reads work clusters.
- m4 and m5 unfixed; R21 cause unknown; other long-running suites unaudited.
- Label isolation is enforced by a test, not by the build.
- Finding 1 (major, open): conflict check is missing on the accepted exact-ID emission path. 0 affected pairs in this run. Exact-ID conflicts did not silently merge in this run (3,117 conflicts, none merged in clusters), but one code path is unguarded.
- Finding 8: the reason text in `cluster-blocked-accepts.tsv` is inferred from DOIs.
- Label-scan bypasses remain (run-time labeling path, column-index access); `beforeAll` failures don't keep the scratch folder; repair-10 tests were not run against the old code.

Evidence: `docs/agent-runs/phase-05/phase-05-evidence/`. Phase 6 must read the v2 run `run=2d15ada20e845d426f38ea57231e7ad0`.