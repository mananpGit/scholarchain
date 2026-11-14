# Repair 05: m1, the same-record rule was not applied to the representative pairs

## Finding
In `ExactIdResolution.scala` (former lines 251-271), the pairs between conflict-group parts' representatives
were written as CONFLICT (or as non-blocking ACCEPTED) even when both representatives were author
mentions on one source record (coauthors). The v2 same-record rule says such a pair is two
people.

## Change
`modules/entity-resolution/src/main/scala/scholarchain/er/exact/ExactIdResolution.scala`: under
the same-record rule, a researcher representative pair whose two members share one source record
(`source` plus `sourceKey`) is written as a REJECTED `sameRecord` pair instead of CONFLICT or
ACCEPTED. The pipeline turns such a pair into a REJECTED decision with reasons
`same-record-coauthors` and `identifier-shared-within-record`, as for pairs inside a part. The
group stays blocking, and its parts are still held apart. The count is exposed as
`sameRecordRepresentativePairs` (run report `exactIdentifierPath`).

## Test
`ExactIdResolutionSuite`, `m1: coauthors of one record as representatives of two conflict parts
are REJECTED`. One ORCID group holds two OpenAlex mentions of work W1 (positions 0 and 1) with
different author IDs. Under er-policy-v2 the test expects one REJECTED same-record pair, no
CONFLICT, the group still blocking, and the counter at 1. Under v1 (rule off) the pair is still
CONFLICT.

Fails without the change: with the new branch temporarily disabled, the test failed at
`ExactIdResolutionSuite.scala:143`, and the run exited 1. With the change it passes.

## Decisions and queue unchanged
The four blocking groups in the run have distinct sourceKeys for every member pair, so the branch
never fires. The run report shows `sameRecordRepresentativePairs: 0`. The rerun comparison
confirms that all four decision sets are equal at record level and the queue is byte-identical
(see repair-01.md).
