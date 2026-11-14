# Repair 02: M3, an exact cluster was checked before an exact-group conflict

## Finding
`DecisionEngine.scala` (former lines 174-192) checked `exact.sameCluster` before
`exact.conflictBetween`. Suppose a blocking conflict group's parts are joined anyway by accepted
links from other groups (bypass by transitivity). A candidate pair across those parts would then
have been emitted as ACCEPTED (`exact-id-cluster`) instead of CONFLICT.

## Change
`modules/entity-resolution/src/main/scala/scholarchain/er/decision/DecisionEngine.scala`:
`decideFrom` now checks `conflictBetween` first (CONFLICT, `exact-group-identifier-disagreement`)
and only then `sameCluster`. Nothing else changed.

## Test
`DecisionEngineSuite`, `M3: a pair across a conflict that transitivity bypasses is a CONFLICT, not
ACCEPTED`. It builds a real `ExactIdResolution` from a kind-B group (one ORCID, OpenAlex author IDs
A1 and A2) plus a second OpenAlex group linking the same two mentions. It asserts that
`bypassedByTransitivity` is set, that both views are defined, and that the engine returns
CONFLICT on the exact-id path.

Fails without the change: with the old order temporarily restored, the test failed at
`DecisionEngineSuite.scala:83` (ACCEPTED), and the run exited 1. With the change it passes.

## Decisions and queue unchanged
The run had `conflictBypassedByTransitivity = 0`, so no pair is both in one exact cluster and
across a conflict, and the order cannot matter. The rerun confirms this: all four decision sets
are equal at record level, and the queue is byte-identical (see "Rerun comparison" in
repair-01.md).
