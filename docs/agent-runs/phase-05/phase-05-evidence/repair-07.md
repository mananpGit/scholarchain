# Repair 07: m2 (tests only), negative cases of the preprint-version rule

## Finding
Only the positive case and weak authors were tested. The negative cases were not pinned.

## Change
Tests only. No production code changed and no policy parameter was added, because a parameter
would change the policy hash.

**The rule inherits `identifierConflictYearGapMax`.** `DecisionEngine.workRules` reaches
`preprintVersion` only inside the `strongBibliographic(f) && !p.sameSource` branch, and
`strongBibliographic` requires `year_gap <= identifierConflictYearGapMax` (1 in er-policy-v2). So
the preprint rule has no year parameter of its own. A pair with a gap of 2 or a missing year never
reaches it.

## Tests (DecisionEngineSuite)
- `m2: preprint-version with a year gap of 2 is REJECTED, not accepted`. The test also asserts
  `identifierConflictYearGapMax == 1` and, as a control, that a gap of 1 is accepted.
- `m2: preprint-version with a missing year is REJECTED, not accepted`: `year_gap` is absent and
  `year_missing` is 1.
- `m2: a same-source arXiv/publisher pair is not accepted as preprint-version`: two DBLP records.
- `m2: arXiv-ID disagreement together with DOI disagreement is not preprint-version`: the result
  is CONFLICT (strong bibliographic match with two identifier disagreements), never ACCEPTED.

These tests pin existing behaviour, so they pass before and after. They fail if the rule is
loosened, for example by dropping the year check or the `disagree == Seq("doi")` condition.

## Decisions and queue unchanged
Tests only. See the rerun comparison in repair-01.md.
