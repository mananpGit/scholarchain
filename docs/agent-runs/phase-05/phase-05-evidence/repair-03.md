# Repair 03: M1 (clustering-only variant), non-head parts of a conflict group were not held apart

## Finding
`ExactIdResolution.scala` (former lines 251-287) writes CONFLICT decisions only from the head
part's representative to each other part's representative. In a group with three or more parts,
two non-head parts have no cannot-link between them. Both carry the same ORCID, so the ORCID
constraint cannot separate them either. A later accepted edge could therefore merge them.

## Check before the fix (current run, unchanged code paths)
I added a read-only mode to the module's Inspect tool (`Inspect --conflict-parts
<identifier-conflicts.jsonl> --clusters <researcher-clusters.tsv.gz>`). It splits each blocking
group into parts the same way the resolver does and looks up each member's cluster. Result over
`target/er-phase05/er-run/run=2d15ada20e845d426f38ea57231e7ad0`, exit 0:

| Group (ORCID) | Part | Size | Representative | Cluster |
| --- | --- | --- | --- | --- |
| 0000-0002-1505-6766 | 0 (head) | 1 | mnt:416fc923… | rcl:d2c0b88c6aa482a3ba60bc92 |
| 0000-0002-1505-6766 | 1 | 1 | mnt:72964392… | rcl:76f0c524ee562d49e96b4306 |
| 0000-0002-9781-948X | 0 (head, DBLP core) | 32 | mnt:09ee7da1… | rcl:b6aa812a41de6558055cf373 |
| 0000-0002-9781-948X | 1 | 1 | mnt:f5cca0f6… | rcl:310295aabb0de8b6091fc6a6 |
| 0000-0002-9781-948X | 2 | 1 | mnt:a57a0f69… | rcl:eb869ce088fe4e81539ad358 |
| 0000-0003-3155-3145 | 0 (head) | 1 | mnt:d5de235a… | rcl:c6a2a4dee22139b63b9517d9 |
| 0000-0003-3155-3145 | 1 | 1 | mnt:54a8d443… | rcl:830feccfb2c27c002780f4f5 |
| 0009-0000-4888-4050 | 0 (head) | 1 | mnt:9d05c186… | rcl:0ab2a24af639b12dba4509a2 |
| 0009-0000-4888-4050 | 1 | 1 | mnt:e32fccd8… | rcl:acaf83ed15a5c508497bc5e4 |

`[inspect] 4 blocking conflict groups; 0 part pairs share a cluster`. **No non-head parts were
merged in the current run.** In particular, mnt:f5cca0f6… and mnt:a57a0f69… (ORCID
0000-0002-9781-948X) are in different clusters. Only that group has three parts.

## Change (no decision added)
- `ExactIdResolution` exposes `blockingParts`: for every blocking group, its entity kind and its
  parts as sorted record IDs.
- `ClusterStage.holdPartsApart` adds a cannot-link between every member of every part and every
  member of every other part, for each blocking group. Record IDs not already in the node index
  are skipped and never added. `ClusterStage.run` takes the parts. The pipeline passes researcher
  groups to researcher clustering and work groups to work clustering.
- `ConstrainedClustering`: these links are a second constraint set (`EdgeSet.holdApart`). They
  are checked after decision cannot-links under the same `decisionCannotLink` switch and counted
  under the new block reason `exact-conflict-parts-held-apart`. The CSR build was factored into a
  helper; decision cannot-links behave as before.
- Cluster summary adds `exactConflictGroupsHeldApart` and `exactConflictPartCannotLinks`.
  `cannotLinkEdges` still counts decision cannot-links only.
- No CONFLICT or other decision is written for the new links.

## Test
`ConstrainedClusteringSuite`, `M1: every pair of parts of a three-part blocking group is held apart
in clustering`. The group has a core of two DBLP mentions plus two OpenAlex parts (author IDs
A5010558184 and A5140884227). The test asserts there are only two CONFLICT pairs and none between
the two OpenAlex parts. It then adds a probabilistic accept between the two OpenAlex parts (same
ORCID on every node) and asserts 5 part links (2 + 2 + 1), the two parts in different clusters,
and one union blocked by `ExactConflictPart`. Without the part links, the same edges merge them.

Fails without the change: with `holdPartsApart` temporarily made a no-op, the test failed at
`ConstrainedClusteringSuite.scala:150`, and the run exited 1. With the change it passes.

## Cluster stats before and after (bounded run)
From `run-report.json` (before) and `run-report-repair.json` (after):

| Kind | Metric | Before | After |
| --- | --- | --- | --- |
| researcher | clusters | 419,446 | 419,446 |
| researcher | largest cluster (without constraints) | 252 (767) | 252 (767) |
| researcher | clusters above the giant threshold (300) | 0 | 0 |
| researcher | CONFLICT decisions / clusters touched by them | 3,071 / 1,742 | 3,071 / 1,742 |
| researcher | decision cannot-link edges | 5,948,140 | 5,948,140 |
| researcher | part cannot-links added | n/a | 68 over 4 groups (1 + 65 + 1 + 1) |
| researcher | unions blocked by `exact-conflict-parts-held-apart` | n/a | 0 |
| work | clusters / largest | 296,425 / 2 | 296,425 / 2 |
| work | CONFLICT decisions / clusters touched by them | 46 / 87 | 46 / 87 |
| work | part cannot-links | n/a | 0 (no blocking work group) |

`researcher-clusters.tsv.gz`, `work-clusters.tsv.gz`, `cluster-size-distribution.tsv`,
`top-clusters.tsv`, and `conflict-edge-clusters.tsv` are byte-identical between the old and new
runs (sha256 matches in `repair-rerun-vs-baseline-sha256.txt`). The `clusters` summary values in
`run-report.json` (clusters, largest cluster, conflict-touched clusters) are unchanged apart from
the new keys. **No cluster changed**, which matches the pre-fix Inspect check: no two parts shared
a cluster.

## Decisions and queue unchanged
See "Rerun comparison" in repair-01.md. All four decision sets are equal at record level, and the
queue is byte-identical.
