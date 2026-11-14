# Phase 5 Human Gate: Entity Resolution

**Policy:** er-policy-v2 (accept >= 0.90, reject < 0.40, LLM band 0.60 to 0.90)

## What happened

1. **Build (er-policy-v1).** Built entity resolution on the 9,396,720 candidate pairs from run B: exact identifiers, deterministic rules, probabilistic scoring, an LLM interface (fake client only), clustering, a review queue and an evaluation harness.
2. **Rule fixes (er-policy-v2).** Added a DBLP homonym guard, same-source different-DOI rejection, a same-record rule, and a narrow preprint-version rule (arXiv DOI plus publisher DOI, matching title and authors, year gap of 1 or less). Core changes: repository-URL identifier, title markup stripping, WorkRecord v4. None of the rules used labels.
3. **Review and repair.** code-reviewer found 4 major and 5 minor issues. Fixed M1 to M4 and m1 to m3 (queue overwrite protection, conflicts checked before clustering, stronger label-isolation test). No decisions or frozen queue files changed. A second code-reviewer pass on that repair round (REQUEST CHANGES: 2 major, 8 minor) led to repair-10: queue-staging guards, Inspect comparison fix, extended label scan and new tests. The repair-10 changes were not independently re-reviewed. Open from that pass: finding 8 (the reason column in `cluster-blocked-accepts.tsv` is inferred, not taken from the blocking rule). Finding 1 (major; an accepted exact-ID pair spanning two parts of a conflict group could get both ACCEPTED and CONFLICT; 0 pairs in the run) was fixed afterwards in repair-11: the conflict check now runs on every accepted exact-ID pair after all identifier groups are resolved. The repair-11 change was also not independently reviewed. m4 and m5 are also left open.
4. **Test stability.** Two intermittent `sbt check` failures outside Phase 5 code: a Hadoop test timeout (fixed with a 120 s override) and a tests/ failure (R21, cause unknown, temp folders now kept on failure). Three clean `sbt check` runs followed on the previous tree.
5. **Labeled evaluation.** The review queue was labeled by hand and the evaluation harness was run on it on 2026-11-14 (see Labeled evaluation below).

## Results

- Decisions: 2,797,769 accepted, 6,082,201 rejected, 523,886 unresolved, 3,117 conflict. The accepted count covers researcher and work pairs together; separating them by sourceId prefix (`mnt:` or `work:`) is a Phase 6 step.
- 419,446 researcher clusters, largest 252 mentions.
- Tests: `sbt check` exit 0 on the final tree (604 s): core 543, Hadoop 361, entity-resolution 153, tests/ 186. Earlier clean runs on previous trees: 689 s (entity-resolution 149), then 702, 618, 560 s. Python dataset tests 152 passed.
- Repair-11 check: rerunning the pipeline on run B with the fix gives the same four decision sets as the v2 run (equal canonical digests; 2,797,769 / 6,082,201 / 523,886 / 3,117) and byte-identical cluster and conflict-report files.
- Accepted rows by match path (researcher and work together, duplicates not removed): deterministic-bibliographic 2,157,588; exact-id 570,477; probabilistic 69,704. Every row carries exactly one `path:` entry in `rulesFired`.

## Labeling

- I labeled all 235 review rows without opening the decisions file: 93 same, 115 different, 27 unsure. The labeled file (sha256 `ec278e75cebf3564a9d4183d385acd8f8d5d5de7ec441d9c79722349a1a35e44`) is kept outside git; this commit holds the blank template. Columns 1 to 23 are identical to the template (a diff of the two files printed nothing); only the label and label_notes columns differ.
- Labels are human-reviewed (by me, one reviewer), from the evidence columns only.
- Rules used: same ORCID or equal suffixed DBLP key = same; different suffixes on both sides, or clearly different given names = different; two mentions on one record = different; arXiv plus publisher DOI with matching title and authors = same (preprint-version); ORCID disagreement with everything else matching = unsure.

## Labeled evaluation

Harness er-gold-evaluation-v2 was run on the 235-row labeled queue. The split is 69 calibration rows and 166 held-out rows; 208 rows are labelled same or different and 27 are unsure. Headline figures use the 145 labelled held-out rows only (104 researcher, 41 work). Calibration rows are used only for threshold sensitivity and are not results.

- Researcher identity, held-out sample: precision 0.909 (40/44), recall 0.870 (40/46). Stratum-weighted: precision 0.990 (95% CI 0.983 to 0.998), recall 0.956 (0.929 to 0.985). The 0.99 weighted precision is dominated by the exact-ID and deterministic strata, whose labels share identifiers with the rules, so it overstates independent accuracy.
- Work, held-out sample: precision 1.0 (12/12), recall 0.60 (12/20). Stratum-weighted recall 0.78 (0.76 to 0.83). All 8 missed pairs are exact-ID CONFLICTs on the same work carrying two DOIs (six DAC papers with both IEEE and ACM DOIs, one off-by-one DOI, one preprint pair). No work false positives.
- Probabilistic path: 4 of 10 sampled accepts were wrong, all different people with near-identical spelled names (scores 0.90 to 0.99). The path accepted 69,704 pairs (about 2.5% of accepts), so an estimated 12k to 48k are wrong; this is an extrapolation from 10 rows. A threshold change alone does not fix it. er-policy-v2 is not changed, so the held-out rows stay independent of any rule.
- LLM-band rows (10 labelled) are all UNRESOLVED because the client was the fake one. They say nothing about a real LLM.
- Phase 6 must not merge on probabilistic accepts. It refines the Phase 5 clusters using exact-id and deterministic accepts only, and stores probabilistic accepts as possibleSame edges.

## Deferred / limitations

- **Real LLM adjudication: deferred.** The interface, cache, abstain handling and call cap are built and tested with a fake client. A capped run will follow later as an evaluation only.
- Block size 50 misses 27.3% of ORCID-linked true pairs.
- 253,539 pairs in the LLM band are unresolved because of the call budget.
- 3,717 same-DOI work pairs are not decisions; Phase 6 reads work clusters.
- m4 and m5 unfixed; R21 cause unknown; other long-running suites unaudited.
- Label isolation is enforced by a test, not by the build.
- Finding 8: the reason text in `cluster-blocked-accepts.tsv` is inferred from DOIs.
- A pair accepted by two exact-ID groups is still written twice, so 2,797,769 is not a distinct-pair count. Phase 6 dedupes by record-pair key (unordered sourceId, targetId).
- The repair-11 rerun (`er-phase05-fix1`) records commit 48c342e with a dirty tree in its metadata, so it is equivalence evidence only. Phase 6 reads the v2 run.
- Label-scan bypasses remain (run-time labeling path, column-index access); `beforeAll` failures don't keep the scratch folder; repair-10 tests were not run against the old code, and three of the four new repair-11 tests could not be (they use new counters). The converted finding 1 test was shown to fail on the old code.
- Probabilistic-path accepts (69,704): sampled precision about 0.6 on 10 rows, not fixed in Phase 5 (see Labeled evaluation).
- Work recall 0.60 comes entirely from CONFLICTs on same-paper pairs with two DOIs. They stay unmerged, which is the safe direction.
- Labels for DBLP-key and ORCID rows used the same identifiers as the exact-id and deterministic rules, so precision on those paths measures agreement with the rule, not independent truth. One reviewer. The 95% intervals on those paths are degenerate [1, 1] and must not be quoted. Recall covers decided pairs only and must be read together with blocking recall (fuzzy-path silver recall 0.727).

Evidence: `docs/agent-runs/phase-05/phase-05-evidence/` (56 files on disk; 55 in git, the 614 KB `sbt-check.log` is kept locally only because `*.log` is git-ignored). It includes `evaluation-report.json` (labeled held-out run); `evaluation-report-PENDING.json` is kept as history. Phase 6 must read the v2 run `run=2d15ada20e845d426f38ea57231e7ad0` and must not merge on probabilistic accepts.