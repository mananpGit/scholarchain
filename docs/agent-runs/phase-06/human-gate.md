# Phase 6 human gate: Stage B (EMR)

## Overview
Phase 6 had two stages. Stage A was local development from the work order: rounds 1 to 4 were code development, and round 5 was repairs and sbt checks. Stage B was the run on EMR on AWS.

I ran every command myself, checked each line here, and added/edited any details I thought were missing; the Phase 6 agent session and Claude wrote the first draft of this gate and helped write the launch wrappers and hash checks. In a previous commit I also manually changed spark version to 4.1.1. The hash of the commit that completes Phase 6 is in `commit.txt`. Agent reports are in their round directories.

## What I ran
I submitted five EMR runs myself (round-1, round-2, round-2-flagged, round-3, round-4) from the primary node in client mode with `--master yarn`, following `modules/spark/PHASE6-EMR-RUNBOOK.md` (§3.5 and §4.1 to §4.5). Attempt token `a01`, commit `4c5123cd9f75473965b6dea0556c691080a91650`, git dirty true. Jar `scholarchain-spark-0.1.0-0df545cf.jar`, sha256 `0df545cfeda9c7c5f8d16428a831380fea1d4527fb9868994294940350eadcbb`, which I checked on each cluster.

## Clusters
- Release `emr-spark-8.1.0`. Primary `m5.xlarge`, two core `m5.2xlarge`, On-Demand, us-east-2.
- Cluster 1, `j-00859163D4OUGBL2T58C` (created 17:25 local): Rounds 1, 2, 2-flagged.
- Cluster 2, `j-00917182N4BY2UJ638L4` (created 19:01 local): Rounds 3, 4. I cloned cluster 1 and cut the idle auto-terminate to 15 minutes.

I needed two clusters because the project's spend limit control shut down the first one. It works from forecast spend against the $25 monthly limit, and actual spend was under $1. I raised the limit and carried on since I did not want to leave the run halfway.

## Runs
| Round | Run ID | Manifest start to finish (UTC) | Seconds | Exit | Exit-code source |
|---|---|---|---:|---|---|
| 1 | run:5f475c6374f20f0bb3fe55440d460ba7 | 2026-11-16 23:45:42 to 23:59:05 | 803.3 | 0 | my terminal output |
| 2 | run:7e35645a61a15f161d2c55f1fad40edd | 2026-11-17 00:04:28 to 00:15:46 | 677.4 | 0 | my terminal output |
| 2-flagged | run:41311b88878745eddfcf82517ad2726e | 00:23:27 to 00:35:02 | 694.7 | 0 | my terminal output |
| 3 | run:b652759bbdfbed9be19c61f9790e14b3 | 01:14:52 to 01:25:29 | 637.1 | 0 | `evidence-cluster2/a01-round-3.exit` |
| 4 | run:9ac1c8748a9a7f5b07947130ed10c699 | 01:29:01 to 01:42:57 | 836.0 | 0 | `evidence-cluster2/a01-round-4.exit` |

My terminal times for Rounds 1, 2 and 2-flagged (UTC): 23:44:54 to 23:59:07; 00:04:12 to 00:15:46; 00:23:11 to 00:35:03. All five manifests say COMPLETE. The Round 3 and 4 YARN applications are `application_1794877666380_0001` and `_0002`, both FINISHED and SUCCEEDED.

## What happened
- At 18:41:19 local the spend-limit control terminated cluster 1's two core nodes, and the cluster ended at 18:43:06. Rounds 1, 2 and 2-flagged were already done, and I hadn't launched Round 3. I lost cluster 1's driver logs and event logs. Only its executor container logs survive in `emr-logs/`.
- To answer for the 1st cluster terminating I bumped up the limit from $25 to $1000 just to let me use AWS services.
- I ran Rounds 3 and 4 on cluster 2 from the `a01` outputs in S3, with no new attempt token. No round had failed, so I didn't restart from round 1.
- Before terminating cluster 2, I saved its logs, manifests and event logs to `s3://scholarchainmpate372-phase6/scholarchain/phase-06/evidence/a01-cluster2/`. I terminated it at about 19:46 local (it ran 45 minutes 35 seconds). I also ensured all active services that I used (EC2 and EMR) would be turned off so nothing can build up in the cost.
- Total project spend on the Budgets page was about $2.61.

## Open items
- I'm waiting on the instructor about the enrichment portfolio and ORCID (open since Phase 3).
- Cluster 1's driver logs are gone, so Rounds 1, 2 and 2-flagged rest on their manifests and my terminal output.
- I haven't confirmed in the Parquet files that the content-hash differences come only from path columns and floating-point digits.
- Gate check: six of eight Phase 6 gate items are met. Two are partly met: bridge measures have only a general limitation statement (no per-measure limitations), and EMR partition, shuffle and skew behavior is only in the raw `stage-metrics.tsv` and the EMR-versus-local table in the Stage B report (runbook §3.2 and §3.3 still say UNTESTED). I will fix both in the next commit.
- The code review APPROVE is on the 5f scope and is recorded only in `round-5/agent-report-5f.md`; no review covered the Stage B outputs.
- No test enforces "nothing is collected to the driver". This rests on code reading, and two collects (`Round3GraphAnalytics.scala:887` and `:915`) are bounded by the data, not by a limit.

These findings are still open, they were minor and I left them the way they are.
- minor-1 runbook:541, 544: "The first line stops if A is unset" overstates it in pasted bash; harmless (empty prefix syncs nothing).
- minor-2 runbook:325-331: no non-empty check on R1_ID / R1_SHA; fails safe.
- minor-3 runbook:630-631, 675-677: the failure notes do not point back to the retry rule.
- minor-4 smoke log line 67: "exitCode 0" is Spark's stop code, not the shell's; correctly qualified at lines 29 and 37.
