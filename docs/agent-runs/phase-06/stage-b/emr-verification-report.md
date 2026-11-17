# Phase 6 Stage B (EMR): verification report

  Tags: [M] confirmed from a file (path given or under `modules/spark/target/phase-06/`); [?] stated by the user in the session, not confirmable from a file; [I] inferred.

  ## OUTPUTS
  - Evidence synced locally: `modules/spark/target/phase-06/stage-b/a01/` [M]
    - `round-1/`, `round-2/`, `round-2-flagged/`, `round-3/`, `round-4/`: `run-manifest.json`, `stage-metrics.tsv`, `physical-plans.txt` [M]
    - `evidence-cluster2/`: Round 3 and 4 driver logs, `.start` and `.exit` files, manifest copies, `jar-sha256.txt`, `yarn-applications.txt`, `eventlogs/round-3/` and `eventlogs/round-4/` [M]
    - `emr-logs/j-00859163D4OUGBL2T58C/` (cluster 1 container logs) and `emr-logs/j-00917182N4BY2UJ638L4/` [M]
  - Tables and export stay in S3: `s3://scholarchainmpate372-phase6/scholarchain/phase-06/stage-b/a01/` [?]
  - Cluster 2 logs, manifests and event logs in S3: `s3://scholarchainmpate372-phase6/scholarchain/phase-06/evidence/a01-cluster2/` (event logs under `eventlogs/round-3/` and `eventlogs/round-4/`) [?]; local copy
  `evidence-cluster2/` [M]
  - Synced run-manifest.json sha256 [M: shasum -a 256]:
    - round-1 `f19c6e1fd39f38baa2242fb67fc3bfcb022b7146e5a84fae29952ab73ba8d7f1`
    - round-2 `71ed2ffad0c43c1176d75a5547acd860128ec14489bf37d6ecc05954776801b8`
    - round-2-flagged `8e1ebeca4d21af63433313c23590c5c8f5e7b9bac9e4a3e2a56a10672a3d8f5e`
    - round-3 `49d7d1821f399b3c57ba502f3d033c2ee69fd87db0c23bcf395d41c6ad63c496`
    - round-4 `0bbb023678383e6d1cbea668d27b45caebaaf3f5593dacd32038866bb136d37f`

  STATUS: COMPLETE (verification of synced evidence; the runs themselves were submitted by the user)
  OWNER: orchestrator (read-only verification); EMR submission by the user (human-only, docs/agents.md section 4)
  WORK ORDER: Read the synced Stage B manifests and report: configHash against the local runs, versions.scalaLibraryRuntime, invariants and counts against the local runs, EMR-versus-local run times, and what is
  missing.

  FILES CREATED: none by any agent. The evidence under `modules/spark/target/phase-06/stage-b/a01/` was synced by the user [?].
  FILES MODIFIED: none.

  COMMANDS RUN (orchestrator, read-only, all exit 0 unless stated):
  - `ls` of `stage-b/a01/` and its subfolders
  - `jq` over the five EMR and five local (`final/round-*`) run manifests: runId, status, configHash, startedAt, finishedAt, gitCommit, gitDirty, versions, invariants, constructionGuards, counts, params,
  totalShuffleReadBytes, totalShuffleWriteBytes, longestStageMs
  - `jq` over `final/round-4/export/export-manifest.json` (column lists of coauthor_edge, researcher_metrics, window_comparison)
  - `shasum -a 256` of the five synced manifests
  - `cmp` of the four `evidence-cluster2/a01-r*-manifest.json` copies against the synced manifests (identical)
  - `cat` of `evidence-cluster2/a01-round-3.exit`, `a01-round-4.exit`, `.start` files, `jar-sha256.txt`, `yarn-applications.txt`
  - `grep -c` on `evidence-cluster2/a01-round-3.log` and `a01-round-4.log` for FAIL and for NoSuchMethod, NoClassDefFound, LinkageError, AbstractMethodError, IncompatibleClassChange, ClassCastException (all 0)
  - Refused by the fence, nothing ran: `zgrep` and `find -exec` over `emr-logs/` (gzipped container logs); one `jq` heredoc

  TEST RESULTS: N/A (no code changed; no tests run in this step)

  VALIDATION RESULTS:

  ### Clusters and release
  - Release emr-spark-8.1.0; primary m5.xlarge, 2x core m5.2xlarge [?]. Manifests record Spark `4.1.1-amzn-0`, Java 17.0.21 (Amazon.com Inc.), master `yarn`, defaultParallelism 8, shufflePartitions 64, 
  driverMaxHeapMiB 8192, availableProcessors 4 [M: versions].
  - Cluster 1 j-00859163D4OUGBL2T58C ran Rounds 1, 2, 2-flagged [?; folder name M]. Its two core nodes were terminated at 18:41:19 local and the cluster ended at 18:43:06 local, by the project spend-limit control,
  after Round 2-flagged had finished [?]. Its driver logs were lost [?].
  - Cluster 2 j-00917182N4BY2UJ638L4 ran Rounds 3 and 4 [?; folder name M]. Created 19:01 local, terminated by the user at about 19:46 local, ran 45 minutes 35 seconds [?].
  - Jar on cluster 2's primary node: sha256 `0df545cfeda9c7c5f8d16428a831380fea1d4527fb9868994294940350eadcbb` [M: evidence-cluster2/jar-sha256.txt]. No jar hash file exists for cluster 1 [M: absent].
  - Every manifest records commit `4c5123cd9f75473965b6dea0556c691080a91650` and gitDirty true [M].

  ### Status and exit codes
  | Round | Run ID [M] | Status [M] | Exit code | Exit-code source |
  |---|---|---|---|---|
  | 1 | run:5f475c6374f20f0bb3fe55440d460ba7 | COMPLETE | 0 | user's terminal output [?] |
  | 2 | run:7e35645a61a15f161d2c55f1fad40edd | COMPLETE | 0 | user's terminal output [?] |
  | 2-flagged | run:41311b88878745eddfcf82517ad2726e | COMPLETE | 0 | user's terminal output [?] |
  | 3 | run:b652759bbdfbed9be19c61f9790e14b3 | COMPLETE | 0 | `evidence-cluster2/a01-round-3.exit` [M] |
  | 4 | run:9ac1c8748a9a7f5b07947130ed10c699 | COMPLETE | 0 | `evidence-cluster2/a01-round-4.exit` [M] |

  YARN: application_1794877666380_0001 `phase06-round3-graph-analytics` and _0002 `phase06-round4-windows-summaries-export`, both FINISHED / SUCCEEDED [M: yarn-applications.txt]. The Round 3 and 4 driver logs each
  contain `manifest written: s3a://…/stage-b/a01/round-N/run-manifest.json status=COMPLETE` [M].

  ### configHash against the local runs (`final/round-*`) [M]
  | Round | EMR configHash | Local configHash | Equal |
  |---|---|---|---|
  | 1 | sha256:f1e919df68958d340b742eaa6634f9e1b10014f8e278bddc08723ebb5b3c6da5 | sha256:f1e919df68958d340b742eaa6634f9e1b10014f8e278bddc08723ebb5b3c6da5 | yes |
  | 2 | sha256:917f7d542b2ef30ec21cd9030b908fe9da81f60e85d9eaaa9d99973744f987be | sha256:97f8cb2d13d538624b1b4bc58cb69969ea953ecfdf2754405afa93a4834f14fd | no (expected) |
  | 2-flagged | sha256:917f7d542b2ef30ec21cd9030b908fe9da81f60e85d9eaaa9d99973744f987be | sha256:97f8cb2d13d538624b1b4bc58cb69969ea953ecfdf2754405afa93a4834f14fd | no (expected) |
  | 3 | sha256:e5916a341e3daf4e3a8aecb4483e1ae238801a9e00d8ca13f8923126a281a5b0 | sha256:0a4390f6c611cd2064032d1e0dd1aab58f52bfdccf6caea8453c843c26c77d3f | no (expected) |
  | 4 | sha256:44264453a8985891d93e7d7fe4c836b440d6bb34ffc136222c298070b3d74def | sha256:2914273c330378c1026727ab048f74fa9ed398e58907814941bf34b1043a55c3 | no (expected) |

  - Round 1 equality is the check required by the runbook (section 4.0): the program arguments matched the local run [M].
  - Rounds 2 to 4 differ because their upstream run IDs and manifest sha256 values are config parameters, and those differ on EMR [M: params; reason I].

  ### Upstream chain [M: params and manifest text]
  - Rounds 2, 2-flagged, 3 and 4 cite Round 1 `run:5f475c6374f20f0bb3fe55440d460ba7`, sha256 `f19c6e1f…8d7f1`, equal to the shasum of the synced Round 1 manifest.
  - Rounds 3 and 4 cite Round 2-flagged `run:41311b88878745eddfcf82517ad2726e`, sha256 `8e1ebeca…8f5e`.
  - Round 4 cites Round 3 `run:b652759bbdfbed9be19c61f9790e14b3`, sha256 `49d7d182…c496`.
  - Round 2-flagged cites EMR Round 2 `run:7e35645a61a15f161d2c55f1fad40edd` and sha256 `71ed2ffa…01b8`; its `previous-round2-manifest-sha256`, `previous-round2-run-id`, `previous-round2-rows.*` and 
  `rerun-equals-original-round2.*` checks PASS.
  - The chain continued on cluster 2 from the a01 outputs in S3 without a new attempt token [?]. No round had failed, so the runbook's restart-from-round-1 retry rule did not apply [I].

  ### scala-library [M: versions]
  - All five EMR manifests: `scalaLibraryRuntime 2.13.17`, `scalaLibraryLocal 2.13.17`, `scalaLibraryJar file:/usr/lib/spark/jars/scala-library-2.13.17.jar`. The cluster's scala-library was loaded ahead of the 
  2.13.18 bundled in the jar, as runbook section 3.5 and PHASE6-ROUND4-SCHEMAS.md expected.
  - Local runs recorded 2.13.18 [M].
  - The Round 3 and 4 driver logs contain no NoSuchMethodError, NoClassDefFoundError, LinkageError, AbstractMethodError, IncompatibleClassChangeError or ClassCastException [M: grep, 0 each].
  - `versions.scala3Library` reads `0.1.0` on EMR, which is the jar's own version, not a Scala version [M; reading I]. Cosmetic.

  ### Invariants and guards against the local runs [M]
  | Round | Hard PASS/FAIL | Soft PASS/FAIL | Guards PASS/FAIL | Named checks with equal violation counts |
  |---|---|---|---|---|
  | 1 | 55/0 | 6/0 | 2/0 | 49 of 49 |
  | 2 | 84/0 | 0/8 | 16/0 | 108 of 108 |
  | 2-flagged | 98/0 | 0/8 | 16/0 | 122 of 122 |
  | 3 | 59/0 | 8/0 | 2/0 | 69 of 69 |
  | 4 | 344/0 | 2/0 | 77/0 | 423 of 423 |

  The PASS/FAIL totals equal the local runs in every round. The 8 soft FAILs in Rounds 2 and 2-flagged are `core-researcher-metrics-contract`, the flagged rows kept by the human's Round 2 decision, as in the local
  runs.

  ### Counts and tables against the local runs [M]
  - Row counts: equal for every table in every round (Round 1 21/21, Round 2 6/6, Round 2-flagged 6/6, Round 3 7/7, Round 4 9/9) and for all 64 Round 4 export tables.
  - Content-hash sums differ for:
    - Round 1 `coauthor_edge`; Round 2 and Round 2-flagged `researcher_metrics`; Round 4 export `coauthor_edge` and `researcher_metrics` (both roles). These tables carry `supportingWorksUri` / 
  `inputSupportingWorksUri` and `maximumTeamWorksUri` / `inputMaximumTeamWorksUri` string columns [M: export-manifest.json columns] that embed the output location (`s3a://…/stage-b/a01/…` on EMR, `file:///…` 
  locally), so their hashes cannot match [I].
    - Round 4 `window_comparison` (table and both export roles), and the Round 4 `job9.community` / `job9.component` counts: the only differing values are the last 2 to 3 digits of `weightedBestMatchJaccardAtoB` 
  and `weightedBestMatchJaccardBtoA` (for example 0.5563605708620311 on EMR against 0.5563605708620334 locally); every integer and every other ratio is identical [M]. Floating-point summation order on a different 
  partition layout [I].
  - Round 1 other counts: 90 of 91 equal; `work.links.crossCluster.examples` lists a different 10 examples, the counted values are equal [M].
  - Round 4 other counts: after removing `uri`, `parquetFiles`, `mainInputs` and `localUri` fields, the only differences are the job9 floating-point digits and the hash sums above [M].
  - `parquetFiles` differs in several tables (for example Round 1 coauthor_edge 26 on EMR, 512 locally): file layout only [M; reading I].

  ### Run times
  | Round | EMR manifest startedAt to finishedAt (UTC) [M] | EMR (s) [M] | User terminal start to end (UTC) | Local (s) [M] | EMR / local |
  |---|---|---:|---|---:|---:|
  | 1 | 2026-11-16 23:45:42 to 23:59:05 | 803.3 | 23:44:54 to 23:59:07 [?] | 759.2 | 1.06 |
  | 2 | 2026-11-17 00:04:28 to 00:15:46 | 677.4 | 00:04:12 to 00:15:46 [?] | 488.4 | 1.39 |
  | 2-flagged | 00:23:27 to 00:35:02 | 694.7 | 00:23:11 to 00:35:03 [?] | 471.0 | 1.47 |
  | 3 | 01:14:52 to 01:25:29 | 637.1 | 01:14:14 to 01:25:29 [M: .start, .exit] | 416.2 | 1.53 |
  | 4 | 01:29:01 to 01:42:57 | 836.0 | 01:28:45 to 01:42:57 [M: .start, .exit] | 483.8 | 1.73 |

  - Totals: EMR 3,648.5 s; local 2,618.6 s [M].
  - Longest single stage (ms), EMR / local: Round 1 85,548 / 45,953; Round 2 5,507 / 4,994; Round 2-flagged 6,536 / 4,145; Round 3 4,453 / 2,986; Round 4 140,929 / 90,514 [M].
  - Shuffle read / write (bytes), EMR then local [M]:
    - Round 1: 17,866,687,655 / 17,393,532,366; 14,893,124,457 / 14,482,721,425
    - Round 2: 43,874,561,561 / 43,532,526,265; 43,990,239,283 / 43,990,098,168
    - Round 2-flagged: 44,224,419,396 / 43,896,577,159; 43,990,260,769 / 43,990,119,654
    - Round 3: 58,972,468,348 / 58,977,186,437; 52,179,181,592 / 52,198,259,900
    - Round 4: 22,138,026,238 / 21,996,974,261; 21,599,883,655 / 21,507,981,341
  - The higher Round 1 and Round 3 shuffle on EMR was not investigated.

  ### Cost
  - About $2.61 total project spend, as shown on the AWS Budgets page on 2026-11-17; not EMR alone [?].

  ASSUMPTIONS:
  - The synced files are unmodified copies of what the clusters wrote to S3 [?]. The four cluster-2 manifest copies are byte-identical to the synced manifests [M].
  - The hash differences in the URI-bearing tables come only from the URI columns [I].

  RISKS:
  - Rounds 1, 2 and 2-flagged have no driver log, no `.exit` file and no event log; their success rests on manifest status COMPLETE, their invariants, and the user's terminal output.
  - No table-by-table data comparison of the EMR outputs against `final/` was run; equality rests on manifest row counts and content-hash sums.
  - Evidence is stamped gitDirty true against commit 4c5123c until the user commits.

  MANUAL ACTION REQUIRED:
  - The user lowers the spend limit from $1,000 when planned [?].

  BLOCKED-ON OWNER: none
  BLOCKED-ON EVIDENCE: cluster 1 driver logs (unrecoverable [?])
  NEXT GATE: user confirms docs/agent-runs/phase-06/human-gate.md and commits.

  NOT VERIFIED:
  - That the content-hash differences are caused only by the URI columns and floating-point digits (Parquet not read; tables are in S3).
  - A table-by-table comparison of EMR and local outputs (not run).
  - Cluster 1's gzipped executor container logs for linkage errors or other errors (`zgrep` and `find -exec` refused by the fence).
  - Round 4 `export-manifest.json` and `load-manifests/` from EMR (not synced).
  - The cause of the higher EMR shuffle in Rounds 1 and 3.
  - Cluster instance types, release, termination times, spend limit, S3 evidence paths and cost (user-stated [?]).

