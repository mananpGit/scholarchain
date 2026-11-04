 # Phase 4 repair log

  Type: repair log, built from agent reports in the session transcript, with evidence checked against the current tree by a read-only agent and spot-checked by the orchestrator.

  - A file:line shows the test or code exists now, not that it passes. The passing evidence is the `sbt check` in test-report.md.
  - Round = the first review round (R1-R7) confirming the fix. NR = no review round traced. Timestamps are UTC, November 2026: `02T08:03` means 11-02 08:03Z.
  - IDs repeat across rounds, so they carry the round: R1-B1 and R2-B1 are different findings.
  - D16, D18, D19-D21, D23, D24 round cells are inferred through hadoop-engineer's "same as" mapping. R2 says it did not read the adversarial suites.
  - "Fixed by" comes from each fixer's own report. The reviewer states it can't tell who authored a change.
  - D22 and D30 are unused numbers: D22 passed and moved to MissingFieldSuite; D30 was dropped because its fixture never cut a surrogate.

  Key. Under `tests/src/test/scala/scholarchain/tests/hadoop/`: HDR HadoopDefectRegressionSuite, NSP NewSurfaceProbesSuite, SCS ScannerCapAndSurrogateSuite, DUP DuplicateIdSuite, HAR Harness, MFS
  MissingFieldSuite, PIS PipelineInvariantSuite, IVD InputVerificationThroughDriverSuite.
  Under `modules/hadoop/src/test/scala/scholarchain/hadoop/`: RS pipeline/RobustnessSuite, CIS pipeline/ChainIntegrationSuite, IVS pipeline/InputVerificationSuite, DRS dblp/DblpReaderSuite, CS common/CommonSuite,
  NS normalize/NormalizerSuite, LSS normalize/LoneSurrogateSuite, BS blocking/BlockingSuite.
  Under `modules/core/src/test/scala/scholarchain/core/`: EIS ExactIdentifierSuite, NZS NormalizationSuite, VS ValidationSuite.
  JR JobRunner.scala; README modules/hadoop/README.md; SMK infra/scripts/pipeline/emr-hadoop-smoke.sh.
  Under `.claude/hooks/`: FEN agent-fence.sh, GRD dangerous-command-guard.sh, SEC secret-guard.sh, VAL validate-agents.sh, STP test-stop.sh, POL agent-policy.json.

  ## A. Code-reviewer findings on Hadoop and core

  | ID | Finding | Found by | Fixed by | Round | Evidence | Status |
  |---|---|---|---|---|---|---|
  | R1-B1 | NUL in JSON aborts job | reviewer 02T07:38 | hadoop 02T14:33; domain 02T08:20 (DOI) | R2 | RS:478, RS:493; TeamAndExportTasks.scala:263; ExternalIds.scala:44 | fixed |
  | R1-B2 | No close tag swallows records | reviewer 02T07:38 | hadoop 02T14:33 | R2 | DRS:112, DRS:125 | fixed, limits P01, P02, P03, R06 |
  | R1-M1 | Dirty run reuses other code's output | reviewer 02T07:38 | hadoop 02T14:33 | R2 | CIS:445; JR:208 | fixed |
  | R1-M2 | Inputs not bound to bytes or snapshot | reviewer 02T07:38 | dataset 02T18:39, 02T18:46 (labels); hadoop 02T19:34 (driver) | R2 | IVD:77, :86, :96; IVS:89; dataset-manifest.yaml:229, :291 | partly:
  file: only; s3:// mapping open |
  | R1-M3 | -D settings missing from configHash | reviewer 02T07:38 | hadoop 02T14:33 | R2 | CIS:457; CS:287 | fixed |
  | R1-M4 | Superseded enrichment survives | reviewer 02T07:38 | hadoop 02T14:33 | R2 | RS:971, RS:1016 | fixed; R2: no test for superseded proceedings |
  | R1-M5 | False exact-identifier conflicts | reviewer 02T07:38 | domain 02T08:20 | R2 | ExactIdentifiers.scala:111; EIS:177, :183, :209 | fixed |
  | R1-M6 | Behaviours with no feature test | reviewer 02T07:38 | hadoop 02T14:33 | R2 | RS:1318, :1331, :1379, :1394, :1413 | fixed |
  | R1-minor1 | Sidecar identity unchecked | reviewer 02T07:38 | hadoop 02T14:33 | R2 | RS:1523, RS:1545; JR:148 | fixed; same-size edit is P30 |
  | R1-minor2 | Too-large reject carries false details | reviewer 02T07:38 | hadoop 02T14:33 | R2 | RS:414; DRS:346 | fixed |
  | R1-minor3 | Counter balance overstated | reviewer 02T07:38 | hadoop 02T14:33 | R2 | CIS:387; RS:1379 | fixed |
  | R1-minor4 | Argument typos silently accepted | reviewer 02T07:38 | hadoop 02T14:33 | R2 | CS:306 | fixed |
  | R1-minor5 | All-rejected input crashes run | reviewer 02T07:38 | hadoop 02T14:33 | R2 | RS:880, RS:897 | fixed |
  | R1-minor6 | Entity expansion uncapped | reviewer 02T07:38 | hadoop 02T14:33 | R2 | DRS:437; RS:221 | fixed |
  | R1-minor7 | No line cap on J02 input | reviewer 02T07:38 | hadoop 02T14:33 | R2 | RS:1100, RS:1119 | fixed; keeps P22 limit |
  | R1-minor8 | Two tests don't prove their claim | reviewer 02T07:38 | hadoop 02T14:33 | R2 | CIS:660, CIS:200 | fixed |
  | R1-minor10 | Duplicate hashing and ID-prefix logic | reviewer 02T07:38 | hadoop 02T14:33, 02T22:23 | R3 | InputVerification.scala:48; DblpNormalizer.scala:41 still repeats prefixes | partly |
  | R1-minor11 | README and docstring spec gaps | reviewer 02T07:38 | hadoop 02T14:33 | R2 | BlockingKeys.scala:21 | partly; docstring not rechecked by a reviewer |
  | R2-B2 | sbt check, bounded runs, reverts missing | reviewer 02T22:03 | hadoop 02T22:23, 03T01:09; domain 02T23:19; orchestrator (sbt) | R3 (reverts), R7 (sbt) | R3 section 4; R7 Q1 | fixed |
  | R2-M6 | `--mode submit` builds, uploads, then fails | reviewer 02T22:03 | infra 02T22:13; hadoop 02T22:23 (README) | R3 | SMK:166, :830, :868; README:30 | fixed by refusal; s3:// mapping open |
  | R2-Crossref venue | ISSN or short title with no container unreported | reviewer 02T22:03 | hadoop 02T22:23 | R3 | NS:564, NS:576; CrossrefNormalizer.scala:111, :115 | fixed |
  | R2-digest | Digest code duplicated | reviewer 02T22:03 | hadoop 02T22:23 | R3 | InputVerification.scala:48; PipelineDriver.scala:54 | fixed |
  | R2-issued | Malformed `issued` blocks valid `published` | reviewer 02T22:03 | hadoop 02T22:23; test 03T00:28 | R3 | NS:493, NS:526; MFS:211, :212 | fixed |
  | R2-scan wording | README says "full-dump", not any EMR run | reviewer 02T22:03 | hadoop 02T22:23 | R3 | README:166 | fixed |
  | R2-P04 | Probe accepts either branch | reviewer 02T22:03 | test 03T00:55 | R4 | NSP:98 | fixed; not revert-tested |
  | R2-P22 | Probe passes on a crash | reviewer 02T22:03 | test 03T00:55; hadoop 03T01:09 (revert) | R4 (r4b) | NSP:408 | fixed |
  | R2-P28 | `Try.isFailure` too loose | reviewer 02T22:03 | test 03T00:55 | R4 | NSP:621 | fixed; not revert-tested |
  | R2-P29 | `Try.isFailure` too loose | reviewer 02T22:03 | test 03T00:55 | R4 | NSP:630 | fixed; not revert-tested |
  | R2-JDK test | "decoding bytes" test can't fail | reviewer 02T22:03 | hadoop 02T22:23 | R3 | LSS:109; RS:821, RS:836 | fixed by relabel plus job tests |

  ## B. test-engineer defect findings

  | ID | Finding | Found by | Fixed by | Round | Evidence | Status |
  |---|---|---|---|---|---|---|
  | D01 | CDATA close tag rejected | test 02T08:03 | hadoop 02T14:33 | NR | HDR:25; DRS:65; RS:151 | fixed |
  | D02 | Record in CDATA becomes ghost | test 02T08:03 | hadoop 02T14:33 | NR | HDR:40; DRS:74 | fixed |
  | D03 | CDATA scanned for entities | test 02T08:03 | hadoop 02T14:33 | NR | HDR:51; DRS:397; RS:151 | fixed |
  | D04 | Comment in record breaks it | test 02T08:03 | hadoop 02T14:33 | NR | HDR:63; DRS:83; RS:151 | fixed |
  | D05 | CDATA apostrophe loses later records | test 02T08:03 | hadoop 02T14:33 | NR | HDR:76; DRS:94 | fixed |
  | D06 | PI record shape makes ghost | test 02T08:03 | hadoop 02T14:33 | NR | HDR:85; DRS:101 | fixed |
  | D07 | Unclosed record swallows next | test 02T08:03 | hadoop 02T14:33 | R3 (revert r8) | HDR:98; DRS:112; RS:170 | fixed |
  | D08 | Unbalanced quote loses later records | test 02T08:03 | hadoop 02T14:33 | NR | HDR:112; DRS:131 | fixed |
  | D09 | Unknown record type vanishes | test 02T08:03 | hadoop 02T14:33 | NR | HDR:125; DRS:137; RS:170 | fixed |
  | D10 | Comment ghost at some splits | test 02T08:03 | hadoop 02T14:33 | NR | HDR:140; DRS:358 | fixed |
  | D11 | CDATA ghost at some splits | test 02T08:03 | hadoop 02T14:33 | NR | HDR:154; DRS:364 | fixed |
  | D12 | Nested tag ghost at some splits | test 02T08:03 | hadoop 02T14:33 | NR | HDR:167; DRS:373 | fixed |
  | D13 | Next record read twice at some splits | test 02T08:03 | hadoop 02T14:33 | NR | HDR:180; DRS:379 | fixed |
  | D14 | Entity in prolog comment honoured | test 02T08:03 | hadoop 02T14:33 | NR | HDR:192; DRS:410; RS:221 | fixed |
  | D15 | Entity injects winning attribute | test 02T08:03 | hadoop 02T14:33 | NR | HDR:202; DRS:417; RS:221 | fixed |
  | D16 | Expansion bypasses size cap | test 02T08:03 | hadoop 02T14:33 | R2 (as R1-minor6) | HDR:215; DRS:437 | fixed |
  | D17 | Declared UTF-8 read as Latin-1 | test 02T08:03 | hadoop 02T14:33 | NR | HDR:234; RS:263, RS:295 | fixed |
  | D18 | Too-large checksum of empty string | test 02T08:03 | hadoop 02T14:33 | R2 (as R1-minor2) | HDR:247; DRS:346; RS:414 | fixed |
  | D19 | NUL in OCI fails J02 | test 02T08:03 | hadoop 02T14:33 | R2 (as R1-B1) | HDR:265; RS:435 | fixed |
  | D20 | NUL in OpenAlex DOI fails J03 | test 02T08:03 | domain 02T08:20; hadoop 02T14:33 | R2 (as R1-B1) | HDR:280; RS:451; NZS:129 | fixed |
  | D21 | NUL in OpenCitations DOI fails J03 | test 02T08:03 | domain 02T08:20; hadoop 02T14:33 | R2 (as R1-B1) | HDR:294; RS:451; NZS:129 | fixed |
  | D23 | All-rejected dblp fails chain | test 02T08:03 | hadoop 02T14:33 | R2 (as R1-minor5) | HDR:306; RS:880, RS:904 | fixed |
  | D24 | Empty dblp fails chain | test 02T08:03 | hadoop 02T14:33 | R2 (as R1-minor5) | HDR:314; RS:897 | fixed |
  | D25 | Space in path fails mid-job | test 02T08:03 | hadoop 02T14:33; domain 02T08:20 (control characters) | NR | HDR:320; CS:326, :333; VS:200, :207 | fixed by refusal |
  | D26 | Tie winner varies with reducers | test 02T08:03 | hadoop 02T14:33 | NR | HDR:354; RS:933 | fixed |
  | D27 | Tie winner varies with commit | test 02T08:03 | hadoop 02T14:33 | R3 (revert r2) | HDR:361; RS:937; NormalizeTasks.scala:75 | fixed |
  | D28 | Institution name varies with reducers | test 02T08:03 | hadoop 02T14:33 | NR | HDR:368; RS:944 | fixed |
  | D29 | Key cut through surrogate pair | test 02T08:03 | hadoop 02T14:33 | NR | HDR:396; RS:865 | fixed |
  | D31 | Lone surrogate silently becomes `?` | test 02T08:03 | hadoop 02T14:33 | R3 (revert r5) | HDR:420; RS:850; LSS:54 | fixed |
  | D32 | Zero-width character splits name | test 02T08:03 | domain 02T08:20 | NR | HDR:435; NZS:67 | fixed |
  | D33 | Zero-width joins another's block | test 02T08:03 | domain 02T08:20 | NR | HDR:441; NZS:75 | fixed |
  | D34 | Superseded venue written as orphan | test 02T08:03 | hadoop 02T14:33 | R2 | HDR:448; RS:971 | fixed |
  | D35 | Over-limit team not counted | test 02T08:03 | hadoop 02T14:33 | NR | HDR:472; RS:1029 | fixed; limit below threshold still allowed |
  | D36 | 2020.9 truncated to a year | test 02T08:03 | hadoop 02T14:33 | NR | HDR:494; RS:1050 | fixed |
  | D37 | C1 in name costs whole work | test 02T08:03 | hadoop 02T14:33 | NR | HDR:515; RS:1073, :1090 | fixed |
  | D38 | Long name costs whole work | test 02T08:03 | hadoop 02T14:33 | NR | HDR:520; RS:1073, :1090 | fixed |
  | T-note-NA | Driver says `Hadoop says: NA` | test 02T08:03 | hadoop 02T14:33 | NR | RS:1576 | fixed |
  | T-note-artic | Cut inside `<artic` gives no signal | test 02T08:03 | hadoop 02T14:33 | NR | RS:211; NSP:563 | fixed |
  | P04 | Unterminated comment gives no signal | test 02T15:16 | hadoop 02T16:40; test 03T00:55 | R4 | NSP:98; RS:350, :369; DRS:207 | partly: counter set; swallowing accepted |
  | P06 | `<!NOTE don't>` loses later records | test 02T15:16 | hadoop 02T16:40 | NR | NSP:127; DRS:216 | fixed |
  | P07 | Rootless `<software>` taken as root | test 02T15:16 | hadoop 02T16:40 | NR | NSP:135; DRS:244 | fixed |
  | P12 | Unbalanced tags quadratic | test 02T15:16 | hadoop 02T16:40 | NR | NSP:208, :242 | fixed |
  | P13 | Declared UTF-16 finishes silently | test 02T15:16 | hadoop 02T16:40 | NR | NSP:260; RS:317, :328 | fixed |
  | P14 | No-BOM UTF-16 finishes silently | test 02T15:16 | hadoop 02T16:40 | NR | NSP:268; RS:336 | fixed |
  | P17 | BOM rejects first JSON line | test 02T15:16 | hadoop 02T16:40 | NR | NSP:328; RS:1158, :1206, :1223 | fixed |
  | P28 | Deleted final part file reused | test 02T15:16 | hadoop 02T16:40; test 03T00:55 | R4 | NSP:621; RS:1262, :1276; JR:160 | fixed |
  | P29 | Deleted rejected file reused | test 02T15:16 | hadoop 02T16:40; test 03T00:55 | R4 | NSP:630; RS:1269; JR:160 | fixed |
  | T-note-dblp | `<dblp ` cut gives truncated-record | test 02T15:16 | hadoop 02T16:40 | NR | DRS:256 | fixed |
  | R04 | Capped self-closed tag loses record | test 02T18:08 | hadoop 02T19:34 | NR | SCS:63; RS:542 | fixed |
  | R05 | Capped self-closed record absorbs next | test 02T18:08 | hadoop 02T19:34 | NR | SCS:72; RS:551 | fixed |
  | R08 | `<![oops>` swallows file | test 02T18:08 | hadoop 02T19:34 | NR | SCS:125; RS:619 | fixed |
  | R19 | Two bad topic IDs give one reject | test 02T18:08 | hadoop 02T19:34 | NR | SCS:313 | fixed |
  | R20 | Missing ID or name lost silently | test 02T18:08 | hadoop 02T19:34; test 02T20:41 (assertions) | R2 | SCS:385; OpenAlexNormalizer.scala:98, :200; CrossrefNormalizer.scala:214, :269 | fixed; kept as
  attributes, no real records |
  | CIS timeouts | ChainIntegrationSuite at 30 s limit | test 02T18:08 | hadoop 02T19:34 | R2 | CIS:25, CIS:579 | fixed; cause was test design |

  ## C. Cross-agent findings

  | ID | Finding | Found by | Fixed by | Round | Evidence | Status |
  |---|---|---|---|---|---|---|
  | Old M5 test pin | DUP:317 pins old rule | domain 02T08:20 | test 02T08:43 | NR | DUP:279, DUP:335 | fixed |
  | Harness dup args | `extra` repeats flags, now refused | hadoop 02T14:33 | test 02T15:16 | NR | HAR:200 | fixed |
  | New rules vs tests | 75 failures: harness flag, old year rule | hadoop 02T19:34 | test 02T20:41 | R2 | HAR:203; MFS helpers; PIS:122 | fixed |
  | Python reader | Entry boundary rule missing in Python copy | hadoop 02T19:34 | dataset 02T20:46 | NR | datasets/tests/test_datasets.py:502, :776 | fixed |
  | Version pins | CS:376 and CIS:326 pin old manifest version | dataset 02T18:46 | hadoop 02T19:34 | NR | CS:378; CIS:349 | fixed |
  | Generated inputs | Strict check would refuse test inputs | dataset 02T18:39 | hadoop 02T19:34 | R2 | `--unverified-inputs`; IVD:77; HAR:203 | fixed |
  | Parser comment | Comment vs nested `- path:` behaviour | dataset 02T20:46 | hadoop 02T21:04 | NR | PipelineConfig.scala:227 | fixed |
  | snapshotId comment | Comment ignores snapshot_label | dataset 02T18:39 | domain 02T21:00 | NR | StableIds.scala:223 | fixed |
  | Digest collision | Digests and bounded may collide on surrogates | domain 02T16:57 | hadoop 02T17:26 | NR | Tasks.scala:67; BS:140, :159; SCS:194 | fixed; `?` output still a pinned limit |
  | Editor ORCIDs | dblp editor ORCID dropped | domain 02T06:41 | hadoop 02T07:27 | NR | DblpNormalizer.scala:30 | partly: iD not paired to editor |
  | hadoop jar class | README command passes class to driver | infra 02T07:47 | hadoop 02T14:33; infra 02T22:13 (plan) | NR (R3 left Main-Class UNVERIFIED) | README:13; SMK:541, :828 | fixed |
  | EMR delete IAM | J01/J02 need delete on working dirs | hadoop 02T14:33 | infra 02T22:13 (gap list only) | NR | SMK:61 | partly: no Terraform written |
  | consolidate delete | `fs.delete` result ignored | infra 02T22:13 | hadoop 02T23:49 | R3 | JR:391, :392, :399; RS:774, :788, :800 | fixed |

  ## D. Fence and guard hardening rounds
  Found by the reviewer, fixed by factory-engineer.

  | ID | Finding | Found | Fixed | Round | Evidence | Status |
  |---|---|---|---|---|---|---|
  | R2-B1 | `>&file` writes unchecked | 02T22:03 | 02T22:25 | R3 | FEN:209; VAL:584-596 | fixed; `>&12-3` residual |
  | R2-M1 | Deadline not in path and redirect loops | 02T22:03 | 02T22:25 | R3 | FEN:98, :318 | fixed |
  | R2-M2 | Env denylist gaps | 02T22:03 | 02T22:25 | R3 | FEN:344 | fixed |
  | R2-M3 | `git remote -v set-url` passes | 02T22:03 | 02T22:25 | R3 | FEN:425; VAL:652 | fixed |
  | R2-M4 | Secret-read sidesteps | 02T22:03 | 02T22:25 | R3 | GRD:302 | partly; see R3-N4 |
  | R2-M5 | `hadoop fs -rm` passes | 02T22:03 | 02T22:25 | R3 | POL:57; VAL:665, :940 | fixed |
  | R2-M7 | Secret guard has no crash trap | 02T22:03 | 02T22:25 | R3 | SEC:14 | fixed |
  | R2-sed -Ei | `sed -Ei.bak` evades in-place check | 02T22:03 | 02T22:25 | R3 | VAL:668 | fixed |
  | R2-path vars | Variables in path arguments pass | 02T22:03 | 02T22:25 | R3 | VAL:600 | fixed |
  | R2-curl/wget | Writer options evade destination checks | 02T22:03 | 02T22:25 | R3 | FEN:489, :503 | fixed |
  | R2-cd git | `cd /tmp/e; git status` runs planted config | 02T22:03 | 02T22:25 | R3 | FEN:413 | fixed; `../..` form KNOWN OPEN |
  | R2-over-refusals | `git grep --extended-regexp`, `uniq -f 1`, `sed -e's/x/i'`, `mkdir -m 777`, `git branch -a`, `git remote get-url` | 02T22:03 | 02T22:25 | R3 | VAL:694, :620; FEN:424, :428, :457 | fixed |
  | R3-B1 | Brace and tilde escape write checks | 03T00:39 | 03T01:30 | R4 | FEN:63; VAL:605-615 | fixed |
  | R3-N2 | Redirect checked against wrong directory | 03T00:39 | 03T01:30 | R4 | FEN:326; VAL:624 | fixed |
  | R3-N3 | `curl -No`, `wget -qO` clusters | 03T00:39 | 03T01:30 | R4 | FEN:489, :503; VAL:630, :632 | fixed |
  | R3-N4 | Three secret glob spellings | 03T00:39 | 03T01:30 | R4 | GRD:346, :349-359, :363 | partly: named spellings closed, class accepted |
  | R3-sed --i | Unlisted widening on GNU sed | 03T00:39 | 03T01:30 | R4 | FEN:395; VAL:641 | fixed |
  | R3-glob over-refusal | `grep '.*'` refused (also test 03T00:55) | 03T00:39 | 03T04:06 | R5 | GRD:311-336 | fixed; reopens with comment, newline, heredoc (documented) |
  | R4-K1 | `cd -` and `cd $X` mislead later rm | 03T01:34 | 03T04:06 | R5 | FEN:376 | fixed; variants are R5-K1a |
  | R4-K2 | Brace token loop has no deadline | 03T01:34 | 03T04:06 | R5 | GRD:342 | fixed |
  | R5-G1 | Comment apostrophe desyncs quote reader | 03T04:14 | 03T04:26 | R6 | GRD:313; VAL:916-918 | fixed |
  | R5-G3 | Fallback can't fire on awk failure | 03T04:14 | 03T04:26 | R6 | GRD:336; VAL:960 | fixed; partial-output awk not detected |
  | R6-C1 | G1 form hit incidental fence refusal; variant passes | 03T04:32 (reviewer's own correction) | 03T04:35, 03T04:47 | R7 | VAL:518-520, :916-918 | fixed |
  | R6-N1 | awk stub test sent unquoted pattern | 03T04:32 | 03T04:47 | R7 | VAL:959 | fixed |
  | R6-N2 | "Fence refuses" claim had no probe | 03T04:32 | 03T04:47 | R7 | VAL:522-527 | fixed |

  ## E. am-3 fixes
  Fixed by factory-engineer.

  | ID | Finding | Found by | Fixed | Round | Evidence | Status |
  | ID | Finding | Found by | Fixed | Round | Evidence | Status |
  |---|---|---|---|---|---|---|
  | Pipeline prefix | Agents could run pipeline scripts, including submit | infra 02T07:47 | 02T18:25, 02T19:15, 02T20:34, 02T21:17 | R3 | POL:16, :18, :57; FEN:247, :254 | fixed; limits in docs/agents.md section
  6 |
  | R2-git switch | `git switch -f` allowed, though section 1 says read-only inspection | reviewer 02T22:03 | 02T22:25 | R3 | VAL:688 | fixed |
  | R2-markers | am-3 description text unmarked | reviewer 02T22:03 | 02T22:25 | NR | .claude/commands/experiment.md:9; run-pipeline.md:9 | fixed |
  
  Other am-3 drafting fixes: not traced. The diff sections of factory-engineer's 02T18:25 and 02T21:17 reports were not read.
  
  ## F. test-stop.sh candidate 
  Found by the reviewer, fixed by factory-engineer.
  
  | ID | Finding | Found | Fixed | Round | Evidence | Status |
  |---|---|---|---|---|---|---|
  | R4-stop1 | Listing loop unproven on bash 3.2 | 03T01:34 | 03T04:06 | R5 | STP:84, :99 | fixed |
  | R4-stop2 | Block message lacks escape hatch | 03T01:34 | 03T04:06 | R5 | STP:128 | fixed | 
  | R4-stop3 | last-failure kept on pass, no expiry | 03T01:34 | 03T04:06 | R5 | STP:139, :127 | fixed |
  | R4-JAVA_TOOL | `JAVA_TOOL_OPTIONS` not fingerprinted | 03T01:34 | 03T04:06 | R5 | STP:82 | fixed |
  | R5-F1 | Replay message overstates comparison | 03T04:14 | 03T04:26 | R6 | STP:128, :23 | fixed |
  | R5-T1 | Count mismatch has no harness case | 03T04:14 | 03T04:26 | R6 | VAL:82-83 | fixed |
  
  ## Recorded or accepted, not fixed
  
  - Accepted limit, pinned by a test: P01 (NSP:38), P02 (NSP:61), P03 (NSP:78), P30 (NSP:645), R06 (SCS:92), R09 (SCS:136).
  - Accepted limit, other: P04 swallowing; R1-minor9 uncompressed inter-job output; `--unverified-inputs` labelling; `[[`, `if`, `for` and `submit` over-refusals; `last-pass` hashes source paths only; the 
  secret-read pattern class.
  - Deferred by human: `SupportingWork.year` (Bibliographic.scala:361); hash-level lone-surrogate refusal.
  - KNOWN OPEN: R3 `>&12-3` (VAL:728), R3 `cd ../..` (VAL:729), R3 `TF_CLI_CONFIG_FILE` (VAL:730), R5-G2 (VAL:970-975), R5-K1a (VAL:744, :745). 31 total print in `validate-agents.sh --all`; most were
  factory-engineer's own finds, so they have no row here.
  - Open before EMR: P01/P02 full-file scan, full-dump download approval, gzip one-mapper limit, s3:// mapping, Terraform for EMR delete scope.
  
  ## Not traced (no fix or ruling found)
  
  - `Cannot initialize Cluster` flake: unexplained at R7.
  - R2 `policy_version` still `am-1` (POL:2).
  - R2 CIS:646 `intercept[Exception]`.
  - R3 README:7 still says EMR "unchanged".
  - R3 README:13 Main-Class relies on auto-detect.
  - R4 P27 asserts only `"part files"`.
  - test 02T08:43: overlap masks differing IDs; single inconsistent record not flagged.
  - hadoop 02T23:49: `fs.mkdirs` result ignored (JR:230).
  - domain 02T08:20: `sourceKey` allows format and separator characters.
  - domain 02T03:26: ledger false positive (project/VersionLedger.scala:204).
  - dataset 02T20:46: `--dry-run` help says "no network" (datasets/scripts/fetch_dblp.py:132).
  - R1 escalation: `docs/agent-runs/**` has no owner, still a gap in docs/agents.md section 2.2.

  ## Evidence limits
  
  - Revert logs r1-r10 and r4b, stop-harness output, and `hooks-full.diff` were not reopened for this log; those cells rest on the reports.
  - The secret-spelling probe lines for R2-M4 and R3-N4 have no VAL line, because the guard refused the search. R3-N4 cites guard code read directly.
  - R3's minor KNOWN OPEN items were listed after R4 asked for them; no later round rechecks each one individually.
  
  ## Installed by the human
  
  `.claude/hooks/test-stop.sh`, installed by the human on 2026-11-02 at 22:51 CST.
  - Patch: `test-stop.diff`, sha256 `46c4f9fd25b163f635cd4ba4da42916478a8a8cc1bec682aef21b8f4549886a7`. The human reported that this hash matched, the patch applied with no rejects, and no check was running.
  - Installed file: sha256 `59cef8da39d632831feb98e580181a61e93391cc7cf35e10a611e29e6e856cc5`, computed 2026-11-03. It equals the reviewed candidate (`cmp` exit 0, checked at install).
  - Reviewer clearance: R6, for the exact bytes reviewed.
  - Not yet observed on a real stop under Claude Code.