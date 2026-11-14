# Repair 08: human decision 1, accepted but cluster-blocked exact-ID work decisions

## Decision recorded
The 24 ACCEPTED exact-identifier work decisions on a shared DOI (from J04b) join records whose
primary DOIs differ (for example, an OpenAlex Springer DOI against a DBLP Morgan & Claypool DOI).
The cluster constraint `publisher-doi-differs` refuses their union. The human decided that the
clustering rule wins. The decisions stay ACCEPTED and unedited, and they are marked "accepted,
cluster-blocked".

## Change
`DecisionPipeline`:
- The exact-pair loop keeps every ACCEPTED exact-id work decision: its decision ID, both records,
  both primary DOIs, and the shared J04b DOI. `emit` now returns the written decision ID.
- After work clustering, `clusterBlockedAccepts` lists those whose two records are in different
  work clusters. The reason is `publisher-doi-differs`, `arxiv-doi-differs`, or
  `other-cluster-constraint`.
- The list is written to `resolved-entities/cluster-blocked-accepts.tsv` and staged as evidence.
  Columns: pair_id (decision ID), left/right record ID and source record, left/right primary DOI,
  shared_j04b_doi, decision_outcome, cluster_status, reason, and left/right cluster ID.
- `run-report.json` gains `clusterBlockedAccepts`: count, exactIdWorkAccepts, byReason, status
  `accepted, cluster-blocked`, the file URI, and a note.
- `ClusterStage.Output` gains `clusterIdOf` (record ID to cluster ID).

## Result (bounded run)
- `cluster-blocked-accepts.tsv` has 24 rows, all `ACCEPTED`, `cluster-blocked`, and
  `publisher-doi-differs`.
- `run-report-repair.json` shows `clusterBlockedAccepts.count = 24` of `exactIdWorkAccepts = 24`.
- This matches the work cluster summary `unionsBlocked.publisher-doi-differs = 24` and the 24
  `w-exact-accepted` rows of the queue strata.

## Test
`DecisionPipelineSuite`, `human decision 1: exact-id work accepts kept apart by clustering are
annotated`. A unit test of `clusterBlockedAccepts` checks that one blocked pair is listed with
`publisher-doi-differs` and that a merged pair is not listed. The test also checks that the
fixture run writes the file and the run-report fields.

## Decisions and queue unchanged
No decision record is edited, because the annotation is a separate file. See the rerun comparison
in repair-01.md.
