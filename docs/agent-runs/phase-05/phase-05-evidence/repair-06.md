# Repair 06: m3, the changelog claimed that er-policy-v1.json keeps its v1 meaning

## Finding
`POLICY-CHANGELOG.md` (lines 38-39) said "Fields added in v2 have defaults that switch them off, so
`er-policy-v1.json` still loads with its v1 meaning." That is false. v2 items 3 (source-index
supplement of the exact-identifier groups), 8 (title recomputation with core's v4 rule), and 9
(URL validation of LLM output) have no policy switch and apply under every policy resource.

## Check
- `SourceIdentifierIndex.supplement` is called unconditionally in `DecisionPipeline.run`.
- `SideIndex` renormalises titles with `Normalization.title` unconditionally.
- `Adjudication` treats URLs as identifiers unconditionally.

## Change
`modules/entity-resolution/src/main/resources/er-policy/POLICY-CHANGELOG.md`:
- The v2 intro now says that v1 loads with items 1, 2, 4, 5, 6, and 7 off, and that items 3, 8,
  and 9 are unconditional code changes. A v1 run with the current code is therefore not the
  round-1 run, and the round-1 metrics remain the before baseline.
- Added a section "Phase 5 repair round (code only; er-policy-v2.json and its SHA-256 pin
  unchanged)" listing M3, M1, m1, m2, M2, and M4.

The corrected changelog is copied to this folder as `POLICY-CHANGELOG.md`.

## Test
`PolicyConfigSuite`, `m3: the changelog does not claim that er-policy-v1.json keeps its v1
meaning`. It reads the packaged changelog, asserts the false sentence is gone, and asserts that
items 3, 8, and 9 are named as unconditional. On the old text it fails on the first assertion.
This is a documentation regression test.

## Decisions and queue unchanged
The changelog is documentation only, and the policy JSON and its pin are unchanged (sha256
ee320bd2…64e5e). See the rerun comparison in repair-01.md.
