# Phase 5 entity resolution: known limitations (human decisions, repair round)

Policy er-policy-v2 (`sha256:ee320bd232b8d99487b2f6ed3b9bdd2eb459dc04400e7054f59341f790d64e5e`,
unchanged). Bounded run: `modules/hadoop/target/bounded-run/raw-dblp-prefix-spread/run2`, ER run
`run:2d15ada20e845d426f38ea57231e7ad0`. None of the items below changes a decision or the frozen
review queue.

1. **Same-DOI source-record pairs are not written as decisions.** Source records that carry one DOI
   share one DOI-anchored work ID, and core `MatchDecision` refuses a self pair, so these pairs are
   resolved by identity and listed in `resolved-entities/work-clusters.tsv.gz`. Phase 6 reads the
   work clusters. No alias contract will be requested from domain-engineer.
   - Count: the human decision gives 6,654 pairs. I could not find that number in the run2
     outputs. The counter there is `side/work.same-id-source-record-pairs` = 3,717
     (`run-report.json`, `workIdentity.sourceRecordPairsSharingOneWorkId`), over 3,708 work IDs
     with several source records. The two figures are not reconciled here. The human should say
     which one is meant.
2. **Preprint pairs with a year gap over 1 stay REJECTED (14 pairs).** Counter
   `diag/work-preprint-shape/cross-source/title=true/authors=true/year-gap=gt1/REJECTED` = 14.
   The preprint-version rule has no year parameter of its own. It inherits
   `identifierConflictYearGapMax` (1) from the strong-bibliographic check it sits under. Adding a
   parameter would change the policy hash, so none was added (see repair-07.md).
3. **The review queue stays at 235 rows, and four strata are empty:** `r-det-other`, `r-other`,
   `w-det-accepted`, and `w-llm`, each with population 0 in `review-queue-v1-strata.tsv`. They
   have no rows to sample. The four strata with no labelled rows give no estimate, and the report
   must say so, not impute one.
4. **Back up the frozen queue.** The frozen queue (`review-queue-v1-*` in this folder and in
   `target/er-phase05/er-run/run=2d15ada20e845d426f38ea57231e7ad0/review-queue/`) lives under the
   git-ignored `target/` tree, so `sbt clean` would delete it, including any labels entered.
   **Human action:** copy the five queue files and `review-queue-v1-checksums.txt` out of `target/`
   (or into `docs/agent-runs/phase-05/` through its owner) before labelling, and keep a copy of the
   labelled file. The pipeline itself no longer overwrites an existing queue file (repair-01.md),
   but it cannot protect against `sbt clean`.
5. **Deferred code-review findings (not fixed; both would change outputs or the policy hash):**
   - **m4:** some decision constants live in code, not in the policy resource (for example the
     identifier and deterministic confidences 1.0 and 0.97, the review-queue constants, and the
     DBLP-distinct and same-source rules). Moving them into the policy would change the hash.
   - **m5:** an absent `name_ambiguity` feature counts as unambiguous in the DBLP person-key rule
     (`!is(f, NameAmbiguity, 1.0)`), so a key agreement with no ambiguity information is accepted.
     Treating absence as ambiguous would change decisions.
6. **Accepted but cluster-blocked work decisions (human decision: the clustering rule wins).** The
   ACCEPTED exact-identifier work decisions whose two records carry different primary DOIs stay
   ACCEPTED as decisions, but clustering keeps them apart (`publisher-doi-differs`). They are listed
   in `cluster-blocked-accepts.tsv`, and their count is in `run-report.json`
   (`clusterBlockedAccepts`). The decision records are not edited.
7. **OPEN (Major), code-review finding 1, deferred by human decision (repair-10.md).** ACCEPTED
   exact-identifier pairs from other identifier groups are written without a `conflictBetween`
   check (`DecisionPipeline` exact-pair loop; `ExactIdResolution` star and non-blocking
   representative pairs). So one record pair across the parts of a blocking conflict group can be
   both ACCEPTED and CONFLICT. The M3 fix covers only candidate pairs. In this run 0 pairs are
   affected (`conflictBypassedByTransitivity` = 0, `run-report.json:219`). Fixing it changes
   decision logic. `DecisionPipelineSuite` pins it with a munit `.fail` test, `known open:
   finding 1`.
8. **The `reason` column of `cluster-blocked-accepts.tsv` is inferred, not observed (code-review
   finding 8).** `publisher-doi-differs` is derived from the pair's own two primary DOIs
   (`DecisionPipeline.clusterBlockedAccepts`). It is not the `BlockReason` that actually refused
   the union. A cluster-level attribute (another member's DOI) or a decision cannot-link may be
   the real cause. Read the column as "the pair's own DOIs would trip this constraint", not as the
   recorded cause.
