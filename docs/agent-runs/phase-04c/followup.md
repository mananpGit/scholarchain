# Phase 4c follow-up: read-only analysis of run B

Scope: read-only. Nothing was rerun, no code changed, nothing committed, no network. Nothing under
`modules/hadoop/target/bounded-run/` was written or deleted.

Abbreviations (all absolute under `/Users/mananpatel/CS441/scholarchain/modules/hadoop/target/bounded-run/`):

- `B` = `raw-dblp-prefix-spread/run2` (run B, commit 881090b). run1 and run2 are byte-identical per
  `raw-dblp-prefix-spread/checksums-run{1,2}.txt` (see `../phase-04c/runB-comparison.txt`), so run2 was read.
- `P4` = `raw-dblp-prefix/run2` (Phase 4 baseline).
- `B-SNAP` = `snapshot=crossref-api-2026-10-27-sample-10+dblp-2026-10-03-prefix-33554431+dblp-2026-10-03-sample-19516+openalex-api-2026-11-05b-sample-4000` (J05/J06) or the same with `+opencitations-api-2026-10-28-sample-248+ror-api-2026-10-27-sample-15` (J04).
- `P4-SNAP` = `snapshot=crossref-api-2026-10-27-sample-10+dblp-2026-10-03-prefix-33554431+openalex-api-2026-10-27-sample-41+opencitations-api-2026-10-28-sample-248+ror-api-2026-10-27-sample-15` (J04).

Counters are quoted from `raw-dblp-prefix-spread/counters-run2.tsv` and `raw-dblp-prefix/counters-run2.tsv`
as `stage / dataset / group / name = value`.

## 1. PAIR_WITH_SAME_RECORD_ID (95 -> 6,654)

Counter: `J06a-CandidatePairs / crossref+dblp+openalex / scholarchain.detail / PAIR_WITH_SAME_RECORD_ID`
= 6654 (run B), 95 (Phase 4).

Where it is incremented:
`/Users/mananpatel/CS441/scholarchain/modules/hadoop/src/main/scala/scholarchain/hadoop/jobs/BlockingTasks.scala:353`,
inside `CandidatePairReducer.reduceGroup` (lines 332-368). For each member pair `(i, j)` in a block,
line 352 tests `a.ref.recordId.value == b.ref.recordId.value`. If equal, line 353 increments the
detail counter and nothing is written. Only the `else` branch (lines 354-366) writes a `KeyedPair`
to `Outputs.KeyedPairs`. The scaladoc at lines 317-323 states this intent ("less any pair whose two
records share a stable ID").

Where the pairs come from (counted from J05b + J05c `ready-blocks`, which are J06a's whole input):

- Files: `B/J05b-BlockingKey/dataset=crossref+dblp+openalex/B-SNAP/run=6fd0d38c300aed634934dbc058c0d181/ready-blocks/part-r-0000[0-7]`
  and `B/J05c-BlockingKeyFallback/dataset=crossref+dblp+openalex/B-SNAP/run=6467a172ca15db32b566f2076dcef466/ready-blocks/part-r-0000[0-7]`.
- The extraction pattern matched 4,784,566 lines, equal to `J06a-CandidatePairs / ... / scholarchain / INPUT = 4784566`
  (= J05b `ready-blocks` 3,932,326 + J05c `ready-blocks` 852,240).
- Groups of members sharing (entityKind, block key, recordId), by group size:

  | entityKind | keyType | group size c | groups | pairs c(c-1)/2 |
  | --- | --- | --- | --- | --- |
  | work | title | 2 | 3,548 | 3,548 |
  | work | title | 4 | 1 | 6 |
  | work | year | 2 | 3,091 | 3,091 |
  | work | year | 3 | 3 | 9 |
  | total | | | 6,643 | 6,654 |

  The total equals the counter exactly. No researcher (`mnt:`) block and no other key type contributes.
  All shared record IDs have the `work:` prefix.
- Sources of the members of those 6,643 groups (distinct groups containing each source): dblp 6,643,
  openalex 6,627, crossref 17. Member lines by source: title dblp 3,550 / openalex 3,540 / crossref 10;
  year dblp 3,095 / openalex 3,089 / crossref 7.
- Literal duplicate members (same block key, recordId, source and sourceKey twice in one block): 0.

Hypothesis check ("the slice repeats prefix records, so one DBLP key appears in several mentions or blocks"):
not supported. No block holds the same DBLP key twice (0 literal duplicates), J01 already removed
repeated DBLP keys (`J01-DblpExtract / dblp / scholarchain.rejected / duplicate-superseded` = 411, 410
from the slice per `runB-comparison.txt`), and no researcher block is involved. Every group pairs a
DBLP work with another record that shares its `work:` record ID, and 6,627 of 6,643 groups contain an
OpenAlex work. Per `ExactIdentifierMatch` documentation in
`/Users/mananpatel/CS441/scholarchain/modules/core/src/main/scala/scholarchain/core/model/ExactIdentifiers.scala:86`
("a DOI-anchored work ID covers all records with that DOI"), work record IDs are shared by records with
the same DOI. The data therefore shows the new same-ID pairs are DBLP and OpenAlex records of the same
work (same DOI-anchored record ID) landing in the same `title` or `year` block. The growth tracks the
OpenAlex input change from the 41-work sample (`openalex-works-sample.jsonl`, Phase 4) to the 4,000-work
subset (`openalex-works-api-2026-11-05b-subset-441-4000.jsonl`, run B), per the input URIs in the two
chain reports. I did not establish a DOI-level cause per group beyond the shared record ID.

Phase 4 comparison (same method on `P4/J05b-.../ready-blocks` and `P4/J05c-.../ready-blocks`): member
lines in same-ID groups were all `work`: title crossref 10 / dblp 28 / openalex 28; year crossref 8 /
dblp 25 / openalex 25. The per-group size histogram was not computed for Phase 4.

Are they in the 9,396,720 match candidates? No. They are skipped before J06a writes anything (line 353
has no write), so they never reach J06b. Counter arithmetic confirms it:
`J06a-CandidatePairs / ... / scholarchain.output / keyed-pairs` = 12,748,195;
`J06b-CandidateJoin / ... / scholarchain / DUPLICATE` = 3,351,475;
12,748,195 - 3,351,475 = 9,396,720 = `J06b-CandidateJoin / ... / scholarchain.output / match-candidates`
= `J06b-CandidateJoin / ... / hadoop.task / REDUCE_INPUT_GROUPS`. Conclusion: harmless for the candidate
count. They do not inflate it.

## 2. J04b CONFLICT (2 -> 7)

Counter: `J04b-ExactIdentifierJoin / crossref+dblp+openalex+opencitations+ror / scholarchain / CONFLICT`
= 7 (run B), 2 (Phase 4). Incremented at
`/Users/mananpatel/CS441/scholarchain/modules/hadoop/src/main/scala/scholarchain/hadoop/jobs/ExactIdentifierTasks.scala:264`
when `ExactIdentifierMatch.outcome == Conflict`.

Files read (records with `"outcome":"conflict"`):

- Run B: `B/J04b-ExactIdentifierJoin/dataset=crossref+dblp+openalex+opencitations+ror/B-SNAP/run=9c9dd4c732389bb431767481f6abd435/exact-matches/part-r-0000[0-7]` (7 records).
- Phase 4: `P4/J04b-ExactIdentifierJoin/dataset=crossref+dblp+openalex+opencitations+ror/P4-SNAP/run=af674e531db38df74ca0375b6efd32fc/exact-matches/part-r-0000[0-7]` (2 records).

Correction to the premise: comparing the two files by (entityKind, identifierType, identifierValue),
only 1 of the 7 run B conflicts was also a conflict in Phase 4. 6 are new, and 1 Phase 4 conflict is no
longer a conflict in run B. The net change is +5 (6 new - 1 gone).

In every case the shared key is the join identifier and the disagreeing type is `openalex` (OpenAlex
work ID `W...` for works, OpenAlex author ID `A...` for researchers). Core reports this as an
observation; what it means is entity-resolution policy.

| # | Status vs Phase 4 | entityKind / join key | Members (source: sourceKey) | Disagreeing claims (type = value @ record) |
| --- | --- | --- | --- | --- |
| 1 | carried over (membership changed) | work / doi 10.1109/igarss.2003.1295372 (record `work:0b732da4611918c4e6e6b9b21d1f2149`) | crossref: 10.1109/igarss.2003.1295372; dblp: conf/igarss/UlfarssonSB03; dblp: synthetic/dblp/DoiCaseVariant01; openalex: W90000000002; opencitations: br/061203151085 | openalex = W2169943575 @ opencitations br/061203151085; openalex = W90000000002 @ openalex W90000000002 |
| 2 | NEW | work / doi 10.1007/11591962 (record `work:90f3b9958d9c42c238ff94fc8bde0ae1`) | dblp: series/lncs/3778; openalex: W2481797510; openalex: W595316397 | openalex = W2481797510 @ openalex W2481797510; openalex = W595316397 @ openalex W595316397 |
| 3 | NEW | work / doi 10.48550/arxiv.2007.04912 (record `work:1b6559db9f3cda08dcdf71fb4de32f74`) | dblp: journals/corr/abs-2007-04912; openalex: W3040990302; openalex: W4287725567 | openalex = W3040990302 @ openalex W3040990302; openalex = W4287725567 @ openalex W4287725567 |
| 4 | NEW | researcher / orcid 0000-0002-9781-948X | 34 members: 32 dblp mentions (31 conf/sigir/* keys plus journals/corr/abs-2208-09129) and 2 openalex mentions (W4292718557, W7133816629) | openalex = A5010558184 @ mnt:f5cca0f6109f6681f4e55cc573b147cb (W4292718557); openalex = A5140884227 @ mnt:a57a0f69a2765523e42cf774ce9c8ae2 (W7133816629) |
| 5 | NEW | researcher / orcid 0000-0002-1505-6766 | openalex: W2961453427 (mnt:416fc9237dbbf9e39e5f6522e0ba9f38); openalex: W7196947141 (mnt:72964392cbe9666752cf4127da84ec66) | openalex = A5068195118 @ W2961453427; openalex = A5100257701 @ W7196947141 |
| 6 | NEW | researcher / orcid 0000-0003-3155-3145 | openalex: W7196947141 (mnt:54a8d443a7d8de0f101e4710129fb6ee); openalex: W2961453427 (mnt:d5de235af15217f2ffaf9daa143b04e9) | openalex = A5100726041 @ W2961453427; openalex = A5144822283 @ W7196947141 |
| 7 | NEW | researcher / orcid 0009-0000-4888-4050 | openalex: W2901109866 (mnt:9d05c18666d9701f358b53237cb1f2fa); openalex: W4401109642 (mnt:e32fccd876417f28d03b764c08d5404d) | openalex = A5100415185 @ W2901109866; openalex = A5103719300 @ W4401109642 |

Phase 4 conflict that is no longer a conflict in run B:

- work / doi 10.1109/igarss.2018.8518832 (record `work:aabb1a1614d07f030cfaeff786e405e3`). Phase 4 members:
  dblp conf/igarss/SzigarskiJBTUPW18, openalex W2758159337, opencitations br/062602342319; claims
  openalex = W2758159337 @ openalex vs openalex = W4289749988 @ opencitations. In run B the same key
  has members dblp conf/igarss/SzigarskiJBTUPW18 and opencitations br/062602342319 only, outcome
  `exact-match`. OpenAlex W2758159337 is not in run B's OpenAlex input (`grep -c 'openalex.org/W2758159337"'`
  on `datasets/samples/openalex/openalex-works-api-2026-11-05b-subset-441-4000.jsonl` = 0).
- Conflict 1 changed membership the same way. Phase 4 also had member openalex W2169943575, which is
  absent in run B (`grep -c` on the subset for its `id` = 0). It stays a conflict because
  opencitations br/061203151085 still claims openalex W2169943575 against openalex W90000000002
  (synthetic edge-case work).

Where the new conflicts come from (from the members' `source` fields and these checks):

- Conflicts 2, 3, 5, 6, 7 are driven by records from the new OpenAlex subset (run B OpenAlex input URIs
  in the chain report: `openalex-works-api-2026-11-05b-subset-441-4000.jsonl` and `openalex-edge-cases.jsonl`;
  Phase 4: `openalex-works-sample.jsonl` and `openalex-edge-cases.jsonl`). The W/A IDs involved are not
  synthetic (`W9000...`) IDs. Attribution to the subset file rather than the edge-case file is
  inferred from that, not read from a per-record source URI.
- Conflicts 2 and 3: two distinct OpenAlex works carry the same DOI, and both share the DBLP work's
  record ID. DBLP side: `series/lncs/3778` is from the 32 MiB prefix (present in Phase 4 J01 output
  `P4/J01-DblpExtract/dataset=dblp/snapshot=dblp-2026-10-03-prefix-33554431/run=d020efd1b3814c103fc64f2ff56f3e71/attributes/part-r-00005`;
  not in the spread slice). `journals/corr/abs-2007-04912` is in the spread slice
  (`grep` for `key="journals/corr/abs-2007-04912"` in `datasets/samples/dblp/dblp-2026-10-03-spread-441.xml` = 1 hit).
- Conflict 4: in Phase 4 the same ORCID key was `exact-match` with 31 dblp conf/sigir members. Run B
  adds dblp `journals/corr/abs-2208-09129` (in the spread slice, 1 hit by the same grep) and two
  OpenAlex mentions with different OpenAlex author IDs. The 31 conf/sigir keys are not in the spread
  slice (grep found none of them), so they come from the prefix.
- Conflicts 5, 6, 7: OpenAlex-only. Two OpenAlex mentions on different works hold the same ORCID but
  different OpenAlex author IDs. Conflicts 5 and 6 both involve works W2961453427 and W7196947141.

## 3. J02 OpenAlex rejects (2 missing-key, 1 malformed-json)

Files (Read tool), all under
`B/J02-SourceNormalize/dataset=openalex/snapshot=openalex-api-2026-11-05b-sample-4000/run=dc8a5e16ee53081d35fcc48cbbbacaa0/rejected/v1/`.
The other part files in that directory are empty (`find -size +0` listed only these three part files
plus `_provenance.json`).

| File | sourceUri | sourceOffset | reason | scope | detail |
| --- | --- | --- | --- | --- | --- |
| part-r-00001 | file:///Users/mananpatel/CS441/scholarchain/datasets/samples/synthetic/openalex-edge-cases.jsonl | 3598 | missing-key | record | no id field |
| part-r-00004 | file:///Users/mananpatel/CS441/scholarchain/datasets/samples/synthetic/openalex-edge-cases.jsonl | 1635 | missing-key | field | authorship 0 has an institution with no usable ID or name |
| part-r-00002 | file:///Users/mananpatel/CS441/scholarchain/datasets/samples/synthetic/openalex-edge-cases.jsonl | 3797 | malformed-json | record | not valid JSON |

All 3 come from the synthetic edge-case file. None comes from
`openalex-works-api-2026-11-05b-subset-441-4000.jsonl`. This matches the counters: the two record-scope
rejects are `J02-SourceNormalize / openalex / scholarchain / REJECTED` = 2, and the field-scope reject
is `REJECTED_FIELD` = 1 (both quoted in `runB-comparison.txt`). The raw lines carry `_synthetic:true`
and `_expectation` values (`REJECT: missing required id field`, `REJECT_PARSE: truncated JSON line`, and
an `ACCEPT` record whose institution entry has no ID, rejected at field scope only).

## 4. Match candidates and oversize blocks by blocking key type

No counter splits these by key type. I checked `counters-run2.tsv` for both runs (no J05/J06 counter
names a key type) and the J05b `stats` side output, which holds only `largest-blocking-group` and
`largest-expanded-block`. Every number below was counted from the outputs with `grep -o | sort | uniq -c`.
Each total reconciles to the matching counter.

### 4a. Oversize blocks by key type

Files: `{B,P4}/J05b-BlockingKey/.../oversize-blocks/part-r-0000[0-7]` and
`{B,P4}/J05c-BlockingKeyFallback/.../oversize-blocks/part-r-0000[0-7]`.

J05c (`J05c-BlockingKeyFallback / crossref+dblp+openalex / scholarchain / OVERSIZE_BLOCK`; disposition
not expanded). Every J05c oversize block has keyType `composite`. The split is by the base key named in
the composite value (`<base>:<value>|<refinement>`):

| entityKind | composite base | refinement | Phase 4 | run B | delta |
| --- | --- | --- | --- | --- | --- |
| researcher | coauthor-context | `coauthor=<surname>` | 966 | 1,082 | +116 |
| researcher | initials | `year=` | 370 | 446 | +76 |
| researcher | initials | `coauthor=` | 159 | 192 | +33 |
| researcher | initials (subtotal) | | 529 | 638 | +109 |
| researcher | normalized-name | `coauthor=` | 8 | 8 | 0 |
| researcher | normalized-name | `year=` | 2 | 2 | 0 |
| work | title | `source=` | 1 | 1 | 0 |
| work | title | `title=` | 1 | 1 | 0 |
| total | | | 1,507 | 1,732 | +225 |

Largest coauthor-context fallback bases in run B: `chen` 197, `li` 197, `liu` 103, `wang` 80, `huang` 61
(Phase 4: 178, 184, 98, 69, 52).

J05b, before fallback (`J05b-BlockingKey / crossref+dblp+openalex / scholarchain / OVERSIZE_BLOCK`; disposition fallback-keys):

| entityKind | keyType | Phase 4 | run B | delta |
| --- | --- | --- | --- | --- |
| researcher | initials | 1,544 | 1,643 | +99 |
| researcher | coauthor-context | 1,231 | 1,355 | +124 |
| researcher | normalized-name | 594 | 624 | +30 |
| work | title | 1 | 1 | 0 |
| total | | 3,370 | 3,623 | +253 |

### 4b. Match candidates by key type

Two exact views were counted.

(i) Keyed pairs by key type: the J06a output, one line per (pair, block key). This is the per-key
contribution to candidates before J06b merges keys. Files: `{B,P4}/J06a-CandidatePairs/.../keyed-pairs/part-r-0000[0-7]`.
The totals equal `J06a-CandidatePairs / ... / scholarchain.output / keyed-pairs` (12,748,195 and 11,892,267).

| entityKind | keyType | Phase 4 | run B | delta |
| --- | --- | --- | --- | --- |
| researcher | composite | 3,802,457 | 4,208,115 | +405,658 |
| researcher | initials | 3,094,047 | 3,263,891 | +169,844 |
| researcher | normalized-name | 2,723,970 | 2,873,224 | +149,254 |
| researcher | coauthor-context | 2,125,045 | 2,248,266 | +123,221 |
| researcher | affiliation | 9 | 1,738 | +1,729 |
| work | venue | 86,548 | 86,890 | +342 |
| work | year | 49,066 | 54,089 | +5,023 |
| work | title | 11,024 | 11,874 | +850 |
| work | composite | 101 | 108 | +7 |
| total | | 11,892,267 | 12,748,195 | +855,928 |

(ii) Match candidates containing each key type: the J06b output, counting each candidate once per
distinct key type in its `blockingKeys`. Composite keys are split by base. A candidate with several key
types is counted under each, so the columns do not sum to the candidate total. Files:
`{B,P4}/J06b-CandidateJoin/.../match-candidates/part-r-0000[0-7]`. The extraction pattern matched
9,396,720 (run B) and 8,694,975 (Phase 4) records, equal to the `match-candidates` counters.

| entityKind | key type (composite split by base) | Phase 4 | run B | delta |
| --- | --- | --- | --- | --- |
| researcher | initials | 3,094,047 | 3,263,891 | +169,844 |
| researcher | normalized-name | 2,723,970 | 2,873,224 | +149,254 |
| researcher | coauthor-context | 2,023,616 | 2,136,448 | +112,832 |
| researcher | composite(initials) | 1,844,443 | 2,009,458 | +165,015 |
| researcher | composite(coauthor-context) | 1,603,907 | 1,812,180 | +208,273 |
| researcher | composite(normalized-name) | 223,229 | 239,805 | +16,576 |
| researcher | affiliation | 9 | 1,738 | +1,729 |
| work | venue | 86,548 | 86,890 | +342 |
| work | year | 49,066 | 54,089 | +5,023 |
| work | title | 11,024 | 11,874 | +850 |
| work | composite(title) | 101 | 108 | +7 |

For `initials`, `normalized-name`, `affiliation` and all work types, the incidence equals the keyed-pair
count in (i), so no candidate holds two keys of those types. `coauthor-context` and the composite types
can appear more than once on one candidate.

Candidates with exactly one blocking key (from the per-combination listing; candidates holding two keys
of the same type, for example `[coauthor-context,coauthor-context]`, are not included here):

| entityKind | single key | Phase 4 | run B |
| --- | --- | --- | --- |
| researcher | composite(coauthor-context) | 1,393,768 | 1,581,586 |
| researcher | composite(initials) | 1,405,180 | 1,541,716 |
| researcher | coauthor-context | 1,375,008 | 1,457,157 |
| researcher | initials | 1,206,705 | 1,304,169 |
| researcher | normalized-name | 697,892 | 769,090 |
| researcher | composite(normalized-name) | 45,472 | 53,797 |
| researcher | affiliation | 0 (no such combination) | 1,231 |
| work | venue | 73,423 | 73,758 |
| work | year | 35,391 | 40,225 |
| work | title | 10,054 | 10,727 |

## 5. Git commit in the chain report and a provenance file

- Chain report `B/_pipeline-run-f5b85daa5ae98fcee60284d475577cf03217623fbf43d2613274f9059f2f65c8.json`:
  `"gitCommit": "881090bdca31cffe8e29ed4a7eca4d796a90908e"`, `"gitDirty": false` (one occurrence of each key).
- Provenance file `B/J06b-CandidateJoin/dataset=crossref+dblp+openalex/B-SNAP/run=b250f0a9b211726d7b844aa6feaa1a55/_provenance.json`:
  `"gitCommit":"881090bdca31cffe8e29ed4a7eca4d796a90908e"`. This file has no `gitDirty` key.
- They agree, and both match the commit in `runB-comparison.txt` line 2.

Side observation, not acted on: `membersUri`, `inputUris` and `outputUris` inside run B records point at
`.../raw-dblp-prefix-spread/pipeline/...`, not at `run2/...` where the files now are. This was seen in the
J05b `oversize-blocks` and J06b `match-candidates` records.

## Refused commands (skipped, not retried in another form)

1. A zsh `for d in raw-dblp-prefix raw-dblp-prefix-spread; do ...; done` loop over the two J04b outputs
   (refused by agent-fence, not in the Bash allowlist). Rerun as two separate plain `grep` commands.
2. `awk 'BEGIN{print "awk ok"}'` (refused by agent-fence, not in the allowlist). awk was not used. The
   counts were done with `grep -o | sed | sort | uniq -c`.
3. A pipeline that included `tee /dev/stderr` (refused by agent-fence, write outside the repository).
   This was my error. It was rerun without the `tee`.
4. `echo '1+2' | bc` (refused by agent-fence, not in the allowlist). Sums in this file were done by hand
   from listed counts. Only exact per-type incidence was counted by the tools.
