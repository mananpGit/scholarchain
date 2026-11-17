# Phase 6 Stage B (EMR) runbook

Owner: spark-engineer. Written in Phase 6 Round 5e and revised in Round 5f. Text only: nothing in
this file has been run against AWS or a cluster. The one exception is the local jar smoke test in
section 9, which the human ran on the laptop. **The human submits every run.** No agent submits
to EMR.

Every value marked **UNTESTED** is an EMR-specific proposal that no run has exercised. Numbers are
tagged **[measured 5e]** (read-only measurement in Round 5e) or **[manifest]** / **[log]** (taken
from the run manifests, stage-metrics.tsv files and logs of record under
`modules/spark/target/phase-06/final/`, written in Round 5c).

## 0. Fixed facts

| Item | Value |
| --- | --- |
| Jar | `modules/spark/target/scala-3.3.9/scholarchain-spark-0.1.0.jar`, 12,706,662 bytes [measured 5e] |
| Jar sha256 | `0df545cfeda9c7c5f8d16428a831380fea1d4527fb9868994294940350eadcbb` [measured 5e] |
| Main-Class | none in the jar, so `--class` is required |
| Classes | `scholarchain.spark.phase6.Round1GraphBuild`, `Round2GraphAnalytics` (used twice), `Round3GraphAnalytics`, `Round4Exports` |
| Git commit | `4c5123cd9f75473965b6dea0556c691080a91650`, `--git-dirty true` (see 0.1) |
| Bucket / region | `scholarchainmpate372-phase6`, `us-east-2` |
| EMR release | `emr-spark-8.1.0` (Spark 4.1.1, Scala 2.13.17 on the cluster) as given in the work order; not verified here. UNTESTED |
| Local settings of record | `local[8]`, driver heap `-Xmx12g` (manifest `driverMaxHeapMiB` 12288), 64 shuffle partitions [manifest] |

### 0.1 Why `--git-dirty true`

The Spark sources under `modules/spark/src/` are untracked at commit `4c5123c` and core has
uncommitted edits (`git status`, Round 5e). The commit alone does not identify the code, so
`--git-dirty true` is the only truthful value, and **the jar sha256 above is the code identity**.
Record it in every EMR commands log.

**Round 5e finding, and how it was closed.** `modules/spark/src/main/.../phase6/Round4Exports.scala`
and `ExportChecks.scala` have mtime 2026-11-15T17:29:48Z. That is after `final/round-4` finished
(16:03:41Z) and before the jar was built (17:56:43Z) [measured 5e, `stat`]. So the jar's Round 4 code
might have differed from the code that produced `final/round-4`.

The human ran the section 9 jar smoke test on 2026-11-15, in the VS Code terminal, and it passed.
Spark-engineer checked these figures in Round 5f against `final-jar-smoke/round-4/run-manifest.json`,
`final-jar-smoke/full-run-1.log` and `final-jar-smoke/compare-with-final-round-4.log`:
- run ID `run:18ca9f7e08237412eb2e9e8f28b5fcb7`, status `COMPLETE`;
- config hash `sha256:2914273c330378c1026727ab048f74fa9ed398e58907814941bf34b1043a55c3`. The config
  hash and the run ID both equal those of `final/round-4`;
- 0 lines containing `FAIL` in `full-run-1.log`. All 344 hard checks in the manifest
  (`invariants[]` with `hard=true`) are `PASS`, and so are the 2 checks that are not hard;
- the compare log reports `tables old=73 new=73`, 73 `EQUAL` lines and `R5C tablesDifferent=0`
  (sbt `[success] Total time: 735 s`, completed 15:20:39 CST, which is 21:20:39Z);
- `versions.scalaLibraryRuntime` 2.13.18, `versions.scalaLibraryJar` = the packaged jar,
  `versions.master` `local[8]`.

So the jar's Round 4 code gives the same output as `final/round-4` on the inputs of record. It
reproduces the same run ID and config hash, and every table and export compares equal. This closes
the finding for Stage B. It does not prove that the source text is identical. The record is in
`final-jar-smoke/commands-and-exit-codes.txt` (section 9).

## 1. S3 layout (proposed)

```text
s3://scholarchainmpate372-phase6/scholarchain/phase-06/
  jars/scholarchain-spark-0.1.0-0df545cf.jar
  inputs/er-run/run=2d15ada20e845d426f38ea57231e7ad0/            (Phase 5 ER run, subset, section 2)
  inputs/j09/run=7604eeb3714c447fa4d9246095cd5804/               (Hadoop J09 export, subset, section 2)
  stage-b/<attempt>/round-1/   round-2/   round-2-flagged/   round-3/   round-4/
  stage-b/<attempt>/eventlogs/                                   (optional, section 6.3)
  export/                                                        (NOT written by any run; see below)
```

- `<attempt>` is a new token for every attempt, for example `a01`, `a02`. **Every EMR run writes to
  a fresh, empty output prefix** (section 5).
- **Retry rule.** If any round fails, the whole chain restarts under a new attempt token, beginning
  at round-1. Never retry by hand-editing a URI, for example by pointing a later round at a
  `-r2` prefix or at a round from another attempt. Here is why. Every upstream check (4.0, 8.1)
  only confirms that the manifest at the URI passed has the run ID and sha256 passed. If someone
  edits a URI and pairs it with that run's own ID and sha256, the identity checks still pass. That
  holds even when the URI points at the wrong attempt, or at a prefix that holds stale partitions
  from an earlier run (section 5). Rounds 3 and 4 also check that their upstream manifests name each
  other (`round2-references-round1`, `round3-references-round1`,
  `round3-references-round2-flagged`). Round-2-flagged does not check which round-1 the previous
  round-2 used. So within an attempt, every round reads only from `stage-b/$A/`, and nothing is
  copied between attempts. Every round from round-2 on reads round-1. Restarting "from the failed
  round's predecessor onwards" under a new token would therefore always need round-1 under the new
  token, so in practice the restart always begins at round-1.
- The input keys drop the long local J09 path (`dataset=crossref+dblp+.../snapshot=...+.../`). It
  contains `+`, which some S3 tools and URL encoders treat as a space. No runner reads anything from
  the shape of the path. Round 1 takes the dataset, manifest and upstream run IDs from the
  `_provenance.json` sidecars, not from the URI.
- `scholarchain/phase-06/export` is the default `--export-prefix` of Round 4. Round 4 writes only
  the URI string `s3a://scholarchainmpate372-phase6/scholarchain/phase-06/export` into exported rows
  (`supportingWorksUri`, `maximumTeamWorksUri`) and into its params. It uploads nothing there. The
  real export is written under `<output-uri>/export`. Keep `--export-bucket` and the default prefix
  unchanged so that the export target, and the config hash input it feeds, match the local run.
  Never use that prefix as an `--output-uri`.
- The AWS CLI uses `s3://`. Spark uses `s3a://`. Both name the same bucket and key.

## 2. Upload set (inputs of Round 1)

Round 1 is the only round that reads data from outside Phase 6. Rounds 2 to 4 read only earlier
Phase 6 outputs, which the earlier EMR runs write to S3 (section 4). Source:
`final/round-1/run-manifest.json` `inputs.files` (126 files, with bytes), the 18 `inputUris` in
every Round 1 sidecar, and the `mainInputs` of the Round 1 tables [manifest]. Directory totals come
from `du -sk` [measured 5e].

Local roots:
- `<ER>` = `modules/entity-resolution/target/er-phase05/er-run/run=2d15ada20e845d426f38ea57231e7ad0`
- `<J09>` = `modules/hadoop/target/bounded-run/raw-dblp-prefix-spread/run2/J09-GraphCandidateExport/dataset=crossref+dblp+openalex+opencitations+ror/snapshot=crossref-api-2026-10-27-sample-10+dblp-2026-10-03-prefix-33554431+dblp-2026-10-03-sample-19516+openalex-api-2026-11-05b-sample-4000+opencitations-api-2026-10-28-sample-248+ror-api-2026-10-27-sample-15/run=7604eeb3714c447fa4d9246095cd5804`

| Local input (read by Round 1) | S3 key under `scholarchain/phase-06/inputs/` | Files | Bytes |
| --- | --- | --- | --- |
| `<ER>/resolved-entities/_provenance.json` (sidecar) | `er-run/run=2d15.../resolved-entities/_provenance.json` | 1 | 5,119 [measured 5e] |
| `<ER>/resolved-entities/researcher-clusters.tsv.gz` | `er-run/run=2d15.../resolved-entities/researcher-clusters.tsv.gz` | 1 | 44,547,833 [manifest] |
| `<ER>/resolved-entities/work-clusters.tsv.gz` | `er-run/run=2d15.../resolved-entities/work-clusters.tsv.gz` | 1 | 27,128,655 [manifest] |
| `<ER>/decisions/accepted/` (incl. `_provenance.json` sidecar) | `er-run/run=2d15.../decisions/accepted/` | 11 | 377,157,873 [manifest] |
| `<ER>/decisions/conflict/` | `er-run/run=2d15.../decisions/conflict/` | 11 | 473,610 [manifest] |
| `<ER>/decisions/rejected/` | `er-run/run=2d15.../decisions/rejected/` | 11 | 960,203,368 [manifest] |
| `<ER>/decisions/unresolved/` | `er-run/run=2d15.../decisions/unresolved/` | 10 | 82,269,174 [manifest] |
| `<J09>/_provenance.json` (sidecar) | `j09/run=7604.../_provenance.json` | 1 | 15,936 [measured 5e] |
| `<J09>/author-mention/` | `j09/run=7604.../author-mention/` | 9 | 1,298,863,613 [manifest] |
| `<J09>/author-paper/` | `j09/run=7604.../author-paper/` | 9 | 1,409,333,366 [manifest] |
| `<J09>/work/` | `j09/run=7604.../work/` | 9 | 469,359,335 [manifest] |
| `<J09>/team/` | `j09/run=7604.../team/` | 9 | 574,768,411 [manifest] |
| `<J09>/pair-candidate/` | `j09/run=7604.../pair-candidate/` | 9 | 2,453,048,386 [manifest] |
| `<J09>/venue/` | `j09/run=7604.../venue/` | 9 | 16,969,163 [manifest] |
| `<J09>/topic/` | `j09/run=7604.../topic/` | 9 | 1,949,679 [manifest] |
| `<J09>/institution/` | `j09/run=7604.../institution/` | 9 | 3,322,131 [manifest] |
| `<J09>/enrichment-mention-institution/` | `j09/run=7604.../enrichment-mention-institution/` | 9 | 16,673,051 [manifest] |
| **Minimum upload total** | | 128 | **7,736,088,703 bytes, about 7.20 GiB** (126 listed files, 7,736,067,648 bytes [manifest], plus the 2 root sidecars) |

The J09 data folders hold 8 `part-r-*` files plus a `_provenance.json` each. The ER decision
folders hold `part-*.jsonl.gz` files plus a `_provenance.json`. The decisions and
`resolved-entities/_provenance.json` sidecars are read as identity evidence.

**May be left out, because no round reads them** [measured 5e, `du -sk`, KiB on disk]:
- ER: `conflict-report/` (20 KiB), `metrics/` (696 KiB), `review-queue/` (392 KiB).
- J09: `citation/` (364 KiB), `enrichment-attribute/` (1,234,792 KiB, about 1.18 GiB),
  `_job-parameters.json`, `_SUCCESS`.
- Every hidden `.*.crc` checksum file in both trees. The runners skip names that start with `.`
  when they list inputs, and Spark ignores files that start with `.` or `_` when it reads data.

Full folders on disk, for comparison: `<ER>` 1,458,028 KiB, `<J09>` 7,381,088 KiB, both including
`.crc` files [measured 5e].

Upload commands. Text only, for the human; not run. Run them from the repository root on the
laptop. They work the same in bash and zsh: every expansion is quoted, and the region is written
out in each command. Do not put `--region us-east-2` in a variable. zsh does not split an unquoted
`$R`, so it would pass both words as a single argument.

```sh
ER=modules/entity-resolution/target/er-phase05/er-run/run=2d15ada20e845d426f38ea57231e7ad0
J09='modules/hadoop/target/bounded-run/raw-dblp-prefix-spread/run2/J09-GraphCandidateExport/dataset=crossref+dblp+openalex+opencitations+ror/snapshot=crossref-api-2026-10-27-sample-10+dblp-2026-10-03-prefix-33554431+dblp-2026-10-03-sample-19516+openalex-api-2026-11-05b-sample-4000+opencitations-api-2026-10-28-sample-248+ror-api-2026-10-27-sample-15/run=7604eeb3714c447fa4d9246095cd5804'
IN=s3://scholarchainmpate372-phase6/scholarchain/phase-06/inputs
aws s3 sync "$ER/resolved-entities" "$IN/er-run/run=2d15ada20e845d426f38ea57231e7ad0/resolved-entities" --exclude '*.crc' --region us-east-2
for d in accepted conflict rejected unresolved; do
  aws s3 sync "$ER/decisions/$d" "$IN/er-run/run=2d15ada20e845d426f38ea57231e7ad0/decisions/$d" --exclude '*.crc' --region us-east-2
done
aws s3 cp "$J09/_provenance.json" "$IN/j09/run=7604eeb3714c447fa4d9246095cd5804/_provenance.json" --region us-east-2
for d in author-mention author-paper work team pair-candidate venue topic institution enrichment-mention-institution; do
  aws s3 sync "$J09/$d" "$IN/j09/run=7604eeb3714c447fa4d9246095cd5804/$d" --exclude '*.crc' --region us-east-2
done
aws s3 cp modules/spark/target/scala-3.3.9/scholarchain-spark-0.1.0.jar \
  s3://scholarchainmpate372-phase6/scholarchain/phase-06/jars/scholarchain-spark-0.1.0-0df545cf.jar --region us-east-2
```

Afterwards, check with `aws s3 ls --recursive --summarize` that the inputs total 128 objects and
7,736,088,703 bytes.

Note that the upstream sidecars still name their original local `file://` output URIs. Round 1
does not check them. The EMR Round 1 manifest records the new `s3a://` input URIs.

## 3. spark-submit settings

### 3.1 What the runners set themselves

Each runner (`Round1GraphBuild.scala:43-51`, `Round2GraphAnalytics.scala:113-121`,
`Round3GraphAnalytics.scala:94-100`, `Round4Exports.scala:134-142`) builds its session with:

- `spark.sql.shuffle.partitions` = `--shuffle-partitions` (default 64)
- `spark.sql.sources.partitionOverwriteMode=dynamic`
- `spark.serializer=org.apache.spark.serializer.KryoSerializer`
- `spark.sql.session.timeZone=UTC`
- `spark.ui.enabled=false`
- `.master(m)` **only when the program argument `--master` is given**

Builder options override what spark-submit puts in SparkConf. So:

- **On EMR, leave out the program argument `--master`.** If `--master local[8]` were passed, the
  builder would override spark-submit's `--master yarn` and the whole run would execute in local
  mode on the driver. Without it, the master comes from spark-submit (`--master yarn`). `--master`
  is not part of any config hash or run ID (Round 1 to 4 `params`), so dropping it changes neither.
  The manifest records the master that actually ran in `versions.master`. On EMR it should read
  `yarn`.
- `--conf spark.sql.shuffle.partitions=64` on spark-submit is redundant, because the runner sets it
  from `--shuffle-partitions 64`. It is listed below only for readability. Pass
  `--shuffle-partitions 64` as a program argument in every round.

### 3.2 What `local[8]` implied, and the EMR equivalents (all UNTESTED)

| Local | Meaning | EMR setting |
| --- | --- | --- |
| `local[8]` | 8 task slots in one JVM; `sc.defaultParallelism` 8 (Round 1 manifest `versions.defaultParallelism`) | `--master yarn --deploy-mode client`; `--conf spark.default.parallelism=8` to keep the RDD default partitioning (Decode, RefinedClustering, CollaborationStats use RDDs) |
| `-Xmx12g`, one JVM | driver and executors share 12 GiB | driver 8g; executors sized as in 3.3 |
| Test JVM options (`build.sbt:85-91`) | `-Duser.timezone=UTC -Duser.language=en -Duser.country=US -Dfile.encoding=UTF-8` plus the JDK 17 `--add-opens` list | add the four `-D` flags with `--driver-java-options` (driver) and `--conf spark.executor.extraJavaOptions=...` (executors). Both are in the 3.5 prefix. spark-submit adds the `--add-opens` flags itself. Each of the two settings replaces any value of the same key in `/etc/spark/conf/spark-defaults.conf`. `--driver-java-options` sets `spark.driver.extraJavaOptions`. So 3.5 first reads both keys from that file on the primary node and appends the `-D` flags to whatever is there. UNTESTED: whether EMR sets either key, and what it sets |
| Spark 4 defaults recorded in the manifests | `sparkSqlAnsiEnabled=true`, `sparkSqlLegacySizeOfNull=true` [manifest] | pin both with `--conf`, in case EMR defaults differ |
| no dynamic allocation in local mode | fixed slots | `spark.dynamicAllocation.enabled=false` plus `--num-executors`. GraphIteration uses `localCheckpoint`, whose blocks live on executors, so an executor removed by dynamic allocation would lose iteration state |
| no speculation | | `spark.speculation=false` (the EMR default, pinned) |

### 3.3 Recommended size (UNTESTED)

The evidence comes from the stage-metrics.tsv files [manifest]. They show:
- **No disk spill in rounds 1, 2, 2-flagged and 3.** In round 4, one stage spilled: stage 3000
  (`write researcher_summary`, 9 tasks) with 6,914,306,944 bytes of memory spill and 1,016,600,829
  bytes of disk spill.
- Task heap available locally was about 12 GiB / 8 slots = about 1.5 GiB per running task.
- Largest per-stage shuffle write: 676,218,000 bytes (round 4 `write path_summary`).
- Largest task count per stage: 128 (round 1), 256 (rounds 2 and 3), 64 (round 4).
- Iterative rounds 2, 2-flagged and 3 run 2,126 to 3,391 short stages, so scheduling latency per
  stage matters more than raw executor count.

Proposal:
- Primary: 1 x m5.xlarge (4 vCPU, 16 GiB). The driver runs here in client mode with `--driver-memory 8g`.
  The driver holds the plan-listener text (round 1 `physical-plans.txt` is 112,828,000 bytes) and
  the magic-committer metadata for dynamic overwrites. 8g leaves headroom over that.
- Core: 2 x m5.2xlarge (8 vCPU, 32 GiB each), with HDFS for event logs and YARN.
- Executors: `--num-executors 4 --executor-cores 4 --executor-memory 9g` and
  `spark.executor.memoryOverhead=1g`. That is 2 executors of about 10 GiB per node, which stays
  under the YARN container memory of a 32 GiB node; check the EMR default for the instance type in
  the EMR task-configuration table. It gives 16 task slots (local had 8) and about 2.25 GiB of heap
  per task (local had about 1.5 GiB), so the round 4 spill stage has more memory than it had locally.
- Do not scale up beyond this without a cost estimate approved by the human (docs/agents.md section 4).
  Local total compute was about 44 minutes (section 7), so each attempt should need about 1 to
  1.5 cluster-hours on 3 instances. That is an estimate, not a measurement. Get prices from the
  EC2 and EMR pricing pages for us-east-2; they were not looked up here.

### 3.4 S3A

Since EMR 7.10.0, S3A is the default connector for `s3://`, `s3a://` and `s3n://` (AWS docs,
emr-overview-arch.html and emr-s3a-migrate.html). EMR has set `fs.s3a.endpoint.region` to the
cluster's region since 7.5.0 (Hadoop release notes, Hadoop-release-history-750.html). If the cluster
runs in us-east-2, nothing is needed. If it runs elsewhere, or a region error appears, add
`--conf spark.hadoop.fs.s3a.endpoint.region=us-east-2` to the prefix array (3.5), or per bucket
`--conf spark.hadoop.fs.s3a.bucket.scholarchainmpate372-phase6.endpoint.region=us-east-2`.
UNTESTED. Credentials come from the EMR instance profile. Do not pass keys. The EMR
MagicCommitProtocol is the default commit protocol with S3A and supports dynamic insert overwrite
(AWS docs, emr-spark-magic-commit-protocol.html).

### 3.5 Common spark-submit prefix (UNTESTED)

**Every command in sections 3.5 to 4.6 and 6.3 is written for bash on the EMR primary node**
(log in as `hadoop`; if the prompt is not bash, run `bash` first). The prefix is a bash array, and
each round runs it as `"${SUBMIT[@]}"`. Each element reaches spark-submit as one argument, so the
JVM option strings, which contain spaces, stay whole. Do not rewrite it as a single string variable.
Bash does not re-read quotes inside an expanded string, and zsh would treat the whole string as the
command name. Set all the variables below in the same shell session that runs the rounds.

The jar is assumed to be copied to the primary node first. Then check its hash against section 0.
Amazon Linux has `sha256sum`. `shasum -a 256` is the macOS equivalent.

```bash
aws s3 cp s3://scholarchainmpate372-phase6/scholarchain/phase-06/jars/scholarchain-spark-0.1.0-0df545cf.jar /home/hadoop/ --region us-east-2
sha256sum /home/hadoop/scholarchain-spark-0.1.0-0df545cf.jar   # must print 0df545cf...eadcbb (section 0)
```

```bash
B=s3a://scholarchainmpate372-phase6/scholarchain/phase-06    # Spark URIs
S3=s3://scholarchainmpate372-phase6/scholarchain/phase-06    # same keys, for the AWS CLI
A=a01            # attempt token: the ONLY place it is set. a01 for the first attempt, then a02, ... (section 1)
JAR=/home/hadoop/scholarchain-spark-0.1.0-0df545cf.jar
COMMIT=4c5123cd9f75473965b6dea0556c691080a91650
JOPTS='-Duser.timezone=UTC -Duser.language=en -Duser.country=US -Dfile.encoding=UTF-8'

# Both settings below replace the key of the same name in spark-defaults.conf. If EMR sets that
# key, keep its value and append JOPTS to it. The last matching line wins, as in a properties file.
# UNTESTED: whether EMR sets either key, and what it sets.
DEFAULTS=/etc/spark/conf/spark-defaults.conf
grep -E '^spark\.(driver|executor)\.extraJavaOptions' "$DEFAULTS"     # look first
DEF_DRV=$(grep -E '^spark\.driver\.extraJavaOptions[[:space:]=:]' "$DEFAULTS" | tail -n 1 | sed -E 's/^spark\.driver\.extraJavaOptions[[:space:]=:]+//')
DEF_EXE=$(grep -E '^spark\.executor\.extraJavaOptions[[:space:]=:]' "$DEFAULTS" | tail -n 1 | sed -E 's/^spark\.executor\.extraJavaOptions[[:space:]=:]+//')
DRV_OPTS="${DEF_DRV:+$DEF_DRV }$JOPTS"     # equals JOPTS when EMR sets nothing
EXE_OPTS="${DEF_EXE:+$DEF_EXE }$JOPTS"

SUBMIT=(
  spark-submit --master yarn --deploy-mode client
  --driver-memory 8g --num-executors 4 --executor-cores 4 --executor-memory 9g
  --conf spark.executor.memoryOverhead=1g
  --conf spark.dynamicAllocation.enabled=false
  --conf spark.default.parallelism=8
  --conf spark.sql.shuffle.partitions=64
  --conf spark.sql.ansi.enabled=true
  --conf spark.sql.legacy.sizeOfNull=true
  --conf spark.speculation=false
  --conf spark.eventLog.enabled=true
  --conf "spark.executor.extraJavaOptions=$EXE_OPTS"
  --driver-java-options "$DRV_OPTS"
)
# Optional elements. To use one, append it after the block above, as written:
# SUBMIT+=( --conf spark.hadoop.fs.s3a.endpoint.region=us-east-2 )     # 3.4
# SUBMIT+=( --conf "spark.eventLog.dir=$B/stage-b/$A/eventlogs/" )     # 6.3, option 2

printf '%q ' "${SUBMIT[@]}"; echo      # print the prefix as bash parsed it; check it before submitting
```

If EMR sets neither key, the two option values are exactly
`"-Duser.timezone=UTC -Duser.language=en -Duser.country=US -Dfile.encoding=UTF-8"`, each passed as
one argument. A value copied from `spark-defaults.conf` is passed through unchanged, including any
quotes inside it, such as `-XX:OnOutOfMemoryError='kill -9 %p'`. Spark splits the option string
itself, just as it would when it reads that value from the file. UNTESTED.

Do not set `spark.driver.userClassPathFirst` or `spark.executor.userClassPathFirst` (section 8.2).

## 4. The five runs, in order (all EMR values UNTESTED)

Each block gives the local argument of record from `final/<round>/commands-and-exit-codes.txt`
and the EMR value. Arguments not shown are unchanged. Run the rounds strictly in this order. Each
one needs the run ID and manifest sha256 of the EMR runs before it. All of them use the variables
and the `SUBMIT` array from 3.5, in the same bash session. Every URI is built from `$B` and `$A`.
Never type an attempt token or an upstream URI by hand (retry rule, section 1). Before each
submit, check that the output prefix is empty (section 5).

### 4.0 How to get an upstream run ID and sha256 (after each round)

The downloaded manifest is named after the attempt and the round, for example `./$A-r1-manifest.json`.
Values from different attempts therefore never share a file. The variable names per round are
`R1_*` (round-1), `R2_*` (round-2), `R2F_*` (round-2-flagged) and `R3_*` (round-3). After round-1:

```bash
M=./$A-r1-manifest.json
aws s3 cp "$S3/stage-b/$A/round-1/run-manifest.json" "$M" --region us-east-2
jq -r .status "$M"                        # must be COMPLETE
jq -r .configHash "$M"                    # round 1 only: must equal the local value below
R1_SHA=$(sha256sum "$M" | cut -d ' ' -f 1)   # 64 hex
R1_ID=$(jq -r .runId "$M")                   # run:<32 hex>
printf '%s\n' "$M" "R1_ID=$R1_ID" "R1_SHA=$R1_SHA"
```

For the other rounds, change only the round folder, the file tag and the variable names:
`round-2`, `$A-r2-manifest.json`, `R2_ID`/`R2_SHA`; `round-2-flagged`, `$A-r2f-manifest.json`,
`R2F_ID`/`R2F_SHA`; `round-3`, `$A-r3-manifest.json`, `R3_ID`/`R3_SHA`. When a new attempt starts
(new `A`), run the whole 3.5 block again. That rebuilds `SUBMIT`, which matters because the
optional `eventLog.dir` element contains `$A` and is fixed when the array is assigned. Also unset
the old values so that none of them carry over:
`unset R1_ID R1_SHA R2_ID R2_SHA R2F_ID R2F_SHA R3_ID R3_SHA`. `jq` is assumed to be installed on
the primary node. UNTESTED.

`aws s3 cp` copies the bytes unchanged. The runner hashes the raw bytes of `run-manifest.json`
(`Round2GraphAnalytics.scala:197-204`), so the `sha256sum` of the copy is the value to pass.
The S3 ETag is not a sha256. Do not use it. Do not reformat the JSON before hashing.

Why the values change. A run ID is minted from stage, commit, dataset, manifest version and
checksum, config hash, and the sorted input URIs (`core StableIds.runId`). It is not minted from
the output URI or `--git-dirty`. With `s3a://` input URIs, every EMR run ID differs from its local
run ID. For rounds 2 to 4 the config hash also differs, because the upstream run IDs and sha256
values are params. The config hash of round 1 does not depend on any URI, so the EMR round 1
manifest must show the local `configHash`
`sha256:f1e919df68958d340b742eaa6634f9e1b10014f8e278bddc08723ebb5b3c6da5` [manifest]. If it does
not, the arguments differ.

### 4.1 round-1: `--class scholarchain.spark.phase6.Round1GraphBuild`

| Argument | Local (final/round-1) | EMR |
| --- | --- | --- |
| `--er-run-uri` | `file://<repo>/<ER>` | `$B/inputs/er-run/run=2d15ada20e845d426f38ea57231e7ad0` |
| `--hadoop-export-uri` | `file://<repo>/<J09>` | `$B/inputs/j09/run=7604eeb3714c447fa4d9246095cd5804` |
| `--output-uri` | `file://<repo>/modules/spark/target/phase-06/final/round-1` | `$B/stage-b/$A/round-1` |
| `--git-commit` | `4c5123cd9f75473965b6dea0556c691080a91650` | same |
| `--git-dirty` | `true` | `true` |
| `--window` (x4) | `1000-2027`, `2011-2015`, `2016-2020`, `2021-2025` | same, same order |
| `--include-probabilistic-merges` | `both` | `both` |
| `--master` | `local[8]` | **omitted** (3.1) |
| `--shuffle-partitions` | `64` | `64` |

```bash
"${SUBMIT[@]}" --class scholarchain.spark.phase6.Round1GraphBuild "$JAR" \
  --er-run-uri "$B/inputs/er-run/run=2d15ada20e845d426f38ea57231e7ad0" \
  --hadoop-export-uri "$B/inputs/j09/run=7604eeb3714c447fa4d9246095cd5804" \
  --output-uri "$B/stage-b/$A/round-1" \
  --git-commit "$COMMIT" --git-dirty true \
  --window 1000-2027 --window 2011-2015 --window 2016-2020 --window 2021-2025 \
  --include-probabilistic-merges both --shuffle-partitions 64
```

Upstream values needed: none. Afterwards, get `R1_ID` and `R1_SHA` (4.0).
For reference, the local values were `run:107f555c1f2fcd390ac3c599d8daff0a` and
`31001f50...c9473bf` [manifest]. They are **not** valid for EMR runs.

### 4.2 round-2: `--class scholarchain.spark.phase6.Round2GraphAnalytics`

| Argument | Local (final/round-2) | EMR |
| --- | --- | --- |
| `--round1-uri` | `file://.../final/round-1` | `$B/stage-b/$A/round-1` |
| `--round1-run-id` | `run:107f555c1f2fcd390ac3c599d8daff0a` | `R1_ID` |
| `--round1-manifest-sha256` | `31001f500da8aff80982c38966c84f5405cabe3be039066eaf05f0d24c9473bf` | `R1_SHA` |
| `--output-uri` | `file://.../final/round-2` | `$B/stage-b/$A/round-2` |
| `--git-commit` / `--git-dirty` | `4c5123c...` / `true` | same / `true` |
| `--maximum-team-work-cap` | `100` | `100` |
| `--checkpoint-every` | `5` | `5` |
| `--max-iterations` | `200` | `200` |
| `--include-probabilistic-merges` | `both` | `both` |
| `--master` | `local[8]` | omitted |
| `--shuffle-partitions` | `64` | `64` |

```bash
"${SUBMIT[@]}" --class scholarchain.spark.phase6.Round2GraphAnalytics "$JAR" \
  --round1-uri "$B/stage-b/$A/round-1" --round1-run-id "$R1_ID" --round1-manifest-sha256 "$R1_SHA" \
  --output-uri "$B/stage-b/$A/round-2" \
  --git-commit "$COMMIT" --git-dirty true \
  --maximum-team-work-cap 100 --checkpoint-every 5 --max-iterations 200 \
  --include-probabilistic-merges both --shuffle-partitions 64
```

Afterwards, get `R2_ID` and `R2_SHA` from `stage-b/$A/round-2/run-manifest.json` (4.0, file
`./$A-r2-manifest.json`). The run writes
RDD checkpoints to `<output-uri>/checkpoints` (`Round2GraphAnalytics.scala:137-138`): 517,860 KiB
locally [measured 5e].

### 4.3 round-2-flagged: `--class scholarchain.spark.phase6.Round2GraphAnalytics`

Same arguments as 4.2, except as follows:

| Argument | Local (final/round-2-flagged) | EMR |
| --- | --- | --- |
| `--output-uri` | `file://.../final/round-2-flagged` | `$B/stage-b/$A/round-2-flagged` |
| `--previous-round2-uri` | `file://.../final/round-2` | `$B/stage-b/$A/round-2` |
| `--previous-round2-run-id` | `run:972631651818bd521286fea13cb34dd7` | `R2_ID` |
| `--previous-round2-manifest-sha256` | `16ab79b895850b6f472b9ae1249cef3b3c2473b993dff33fc24e7f662906d3ea` | `R2_SHA` |

```bash
"${SUBMIT[@]}" --class scholarchain.spark.phase6.Round2GraphAnalytics "$JAR" \
  --round1-uri "$B/stage-b/$A/round-1" --round1-run-id "$R1_ID" --round1-manifest-sha256 "$R1_SHA" \
  --output-uri "$B/stage-b/$A/round-2-flagged" \
  --git-commit "$COMMIT" --git-dirty true \
  --maximum-team-work-cap 100 --checkpoint-every 5 --max-iterations 200 \
  --include-probabilistic-merges both --shuffle-partitions 64 \
  --previous-round2-uri "$B/stage-b/$A/round-2" --previous-round2-run-id "$R2_ID" \
  --previous-round2-manifest-sha256 "$R2_SHA"
```

Afterwards, get `R2F_ID` and `R2F_SHA` (4.0, file `./$A-r2f-manifest.json`). This is the Round 2 that rounds 3 and 4 consume. Its
`rerun-equals-original-round2` invariant compares it with the EMR round-2.

### 4.4 round-3: `--class scholarchain.spark.phase6.Round3GraphAnalytics`

| Argument | Local (final/round-3) | EMR |
| --- | --- | --- |
| `--round1-uri` / `-run-id` / `-manifest-sha256` | `.../final/round-1`, `run:107f555c...`, `31001f50...` | `$B/stage-b/$A/round-1`, `R1_ID`, `R1_SHA` |
| `--round2-uri` / `-run-id` / `-manifest-sha256` | `.../final/round-2-flagged`, `run:cb3c983b29bf9a40bdc95bfb5717c0ac`, `98468da7a28e3dfc5ac1e50665cc6521b9bfeba361838ed692e79befc5395249` | `$B/stage-b/$A/round-2-flagged`, `R2F_ID`, `R2F_SHA` |
| `--output-uri` | `.../final/round-3` | `$B/stage-b/$A/round-3` |
| `--git-commit` / `--git-dirty` | `4c5123c...` / `true` | same / `true` |
| `--include-probabilistic-merges` | `both` | `both` |
| `--master` | `local[8]` | omitted |
| `--shuffle-partitions` | `64` | `64` |

```bash
"${SUBMIT[@]}" --class scholarchain.spark.phase6.Round3GraphAnalytics "$JAR" \
  --round1-uri "$B/stage-b/$A/round-1" --round1-run-id "$R1_ID" --round1-manifest-sha256 "$R1_SHA" \
  --round2-uri "$B/stage-b/$A/round-2-flagged" --round2-run-id "$R2F_ID" --round2-manifest-sha256 "$R2F_SHA" \
  --output-uri "$B/stage-b/$A/round-3" \
  --git-commit "$COMMIT" --git-dirty true \
  --include-probabilistic-merges both --shuffle-partitions 64
```

Afterwards, get `R3_ID` and `R3_SHA` (4.0, file `./$A-r3-manifest.json`). The run writes checkpoints to `<output-uri>/checkpoints`:
1,563,980 KiB locally [measured 5e].

### 4.5 round-4: `--class scholarchain.spark.phase6.Round4Exports`

| Argument | Local (final/round-4) | EMR |
| --- | --- | --- |
| `--round1-*` | `.../final/round-1`, `run:107f555c...`, `31001f50...` | `$B/stage-b/$A/round-1`, `R1_ID`, `R1_SHA` |
| `--round2-*` | `.../final/round-2-flagged`, `run:cb3c983b...`, `98468da7...` | `$B/stage-b/$A/round-2-flagged`, `R2F_ID`, `R2F_SHA` |
| `--round3-*` | `.../final/round-3`, `run:9ac4b2696c180e79ab8a7ef5a9bc20e2`, `09200ce4d876f0c4d660e99937d6ed22ea4aa835327708b197b6236df2baec47` | `$B/stage-b/$A/round-3`, `R3_ID`, `R3_SHA` |
| `--output-uri` | `.../final/round-4` | `$B/stage-b/$A/round-4` |
| `--git-commit` / `--git-dirty` | `4c5123c...` / `true` | same / `true` |
| `--export-bucket` | `scholarchainmpate372-phase6` | same (export prefix left at its default) |
| `--include-probabilistic-merges` | `both` | `both` |
| `--master` | `local[8]` | omitted |
| `--shuffle-partitions` | `64` | `64` |

```bash
"${SUBMIT[@]}" --class scholarchain.spark.phase6.Round4Exports "$JAR" \
  --round1-uri "$B/stage-b/$A/round-1" --round1-run-id "$R1_ID" --round1-manifest-sha256 "$R1_SHA" \
  --round2-uri "$B/stage-b/$A/round-2-flagged" --round2-run-id "$R2F_ID" --round2-manifest-sha256 "$R2F_SHA" \
  --round3-uri "$B/stage-b/$A/round-3" --round3-run-id "$R3_ID" --round3-manifest-sha256 "$R3_SHA" \
  --output-uri "$B/stage-b/$A/round-4" \
  --git-commit "$COMMIT" --git-dirty true \
  --export-bucket scholarchainmpate372-phase6 \
  --include-probabilistic-merges both --shuffle-partitions 64
```

### 4.6 What must be on S3 and read back

| Output | Read back by |
| --- | --- |
| `stage-b/$A/round-1` (`run-manifest.json`, `tables/*`) | round-2, round-2-flagged, round-3, round-4 |
| `stage-b/$A/round-2` | round-2-flagged only (`--previous-round2-*`) |
| `stage-b/$A/round-2-flagged` | round-3, round-4 |
| `stage-b/$A/round-3` | round-4 |
| `stage-b/$A/round-4` | nobody in Phase 6. Its `export/` is the hand-off to storage-engineer |

Sizes of the local outputs of record, from `du -sk` including `.crc` files [measured 5e]:

| final/ | Total KiB | tables/ KiB | other |
| --- | --- | --- | --- |
| round-1 | 2,948,052 | 2,836,712 | `physical-plans.txt` 112,828,000 bytes |
| round-2 | 1,025,432 | 470,140 | `checkpoints/` 517,860 |
| round-2-flagged | 1,025,636 | 470,248 | `checkpoints/` 517,860 |
| round-3 | 2,039,672 | 449,696 | `checkpoints/` 1,563,980 |
| round-4 | 5,226,372 | 1,043,864 | `export/` 4,158,748 |
| **all five** | **12,265,164 (about 11.7 GiB)** | | |

## 5. Existing output folders: overwrite behaviour, and the fresh-prefix rule

How the runners write:
- Parquet tables: `TableIO.writeAndReadBack` uses `df.write.mode("overwrite").partitionBy(...)`
  with `spark.sql.sources.partitionOverwriteMode=dynamic`. For a partitioned table, only the
  partitions present in the new data are replaced. **Partitions from an earlier attempt that the
  new run does not produce stay on disk and are read back as part of the table.** Tables are
  partitioned by mode (`includeProbabilisticMerges`), and in Round 4 also by
  `windowStart`/`windowEnd`.
- Sidecars (`_provenance.json`), `run-manifest.json`, `stage-metrics.tsv`, `physical-plans.txt`,
  `export-manifest.json` and `load-manifests/*.json` are written with
  `FileSystem.create(path, overwrite = true)`. They are replaced, while stale files next to them
  stay.
- Checkpoints (rounds 2, 2-flagged and 3): `sc.setCheckpointDir(<output-uri>/checkpoints)`. Spark
  creates a new UUID subfolder per application and does not delete it at the end, because
  `spark.cleaner.referenceTracking.cleanCheckpoints` is false by default. Repeated attempts in one
  prefix pile up checkpoint folders.
- No runner checks whether the output prefix is empty or deletes it.

**Rule: every EMR run writes to a fresh, empty S3 prefix** (`stage-b/$A/<round>`). A failed round
is never resubmitted into its own prefix or a suffixed one. The whole chain restarts under a new
attempt token (retry rule, section 1). Before you submit a round, check in the same bash session
that `aws s3 ls "$S3/stage-b/$A/<round>/" --region us-east-2` prints nothing, with `<round>`
written out (for example `round-3`). Never delete an earlier attempt to reuse its prefix. Deleting S3 data is a human
decision (docs/agents.md section 4).

## 6. Copying results back and the Phase 6 evidence

### 6.1 Sync commands (text only, for the human)

The local destination is a new folder, `modules/spark/target/phase-06/stage-b/<attempt>/`. It is
not `final/`, which stays read-only. Run this on the laptop from the repository root, in bash or
zsh. Set `A` first to the attempt token used on the cluster. The first line stops if `A` is unset.

```sh
: "${A:?set A to the attempt token used on the cluster}"
S="s3://scholarchainmpate372-phase6/scholarchain/phase-06/stage-b/$A"
L="modules/spark/target/phase-06/stage-b/$A"
for r in round-1 round-2 round-2-flagged round-3 round-4; do
  aws s3 sync "$S/$r" "$L/$r" --exclude 'checkpoints/*' --region us-east-2
done
```

Leave out `checkpoints/`. These are intermediate RDD state, are not evidence, and add about
2.5 GiB (local sizes). Also copy the commands log, the driver log and the event logs (6.2 and 6.3).

### 6.2 Evidence needed per run

| Artifact | Where |
| --- | --- |
| `run-manifest.json` (runId, configHash, status, invariants, counts, versions incl. `scalaLibraryRuntime` / `scalaLibraryJar`, `master`) | `<output-uri>/run-manifest.json` |
| `stage-metrics.tsv` | `<output-uri>/stage-metrics.tsv` |
| `physical-plans.txt` | `<output-uri>/physical-plans.txt` |
| tables, sidecars, Round 4 `export/` | `<output-uri>/tables`, `<output-uri>/export` |
| commands log (start UTC, exit code, seconds, full command, jar sha256, cluster ID, step or application ID) | written by the human, for example `stage-b/<attempt>/<round>/commands-and-exit-codes.txt` locally |
| driver log (the `PHASE6...` lines go to driver stdout) | client mode on the primary node: the terminal output (tee it to a file). If run as an EMR step: `s3://<cluster LogUri>/<cluster-id>/steps/<step-id>/stdout.gz` and `stderr.gz`. UNTESTED |
| executor logs | `s3://<cluster LogUri>/<cluster-id>/containers/<application-id>/...` when cluster logging is enabled. UNTESTED |
| Spark event log (stage DAGs) | 6.3 |

### 6.3 Spark event logs (UNTESTED)

The runners set `spark.ui.enabled=false`, which does not turn off event logging. According to the
AWS docs (app-history-spark-UI.html), EMR stores event logs in HDFS by default and uses them for
the persistent application UI. The usual directory is `hdfs:///var/log/spark/apps/`. Confirm with
`grep spark.eventLog /etc/spark/conf/spark-defaults.conf` on the primary node. Two options:
1. Keep the default. After each run, on the primary node, in the bash session of 3.5:
   `hdfs dfs -ls /var/log/spark/apps/`, then
   `hdfs dfs -get "/var/log/spark/apps/<application-id>" ./` and
   `aws s3 cp "./<application-id>" "$S3/stage-b/$A/eventlogs/<round>/" --recursive --region us-east-2`.
   Use `--recursive` only if the event log is a directory (rolling event logs). For a single file,
   leave it out. HDFS is lost when the cluster terminates, so do this before termination.
2. Write event logs to S3 directly with the optional element
   `SUBMIT+=( --conf "spark.eventLog.dir=$B/stage-b/$A/eventlogs/" )` (3.5).
   Spark requires the directory to exist, so first create the prefix, for example with an empty
   `aws s3api put-object --bucket scholarchainmpate372-phase6 --key "scholarchain/phase-06/stage-b/$A/eventlogs/" --region us-east-2`.
   The persistent application UI then does not work, because the docs say it needs HDFS.

The application ID appears in the driver log and in `yarn application -list -appStates FINISHED`.

## 7. Local time and shuffle per round (reference for EMR expectations)

The time comes from the manifest `startedAt` to `finishedAt` [manifest]. Wall time is the sbt
seconds in the commands log, including JVM start-up [log]. Shuffle totals come from the manifest
`totalShuffleReadBytes` and `totalShuffleWriteBytes` [manifest]. Stages, input, spill and the
longest stage come from stage-metrics.tsv (`stageId` rows) [manifest; summed in Round 5e].

| Round | Run time s | Wall s | Stages | Stage input bytes (sum) | Shuffle read | Shuffle write | Disk spill | Longest stage |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| round-1 | 759.2 | 770 | 799 | 96,543,343,136 | 14,893,124,457 | 14,482,721,425 | 0 | 45,953 ms `[false] coauthor edges` |
| round-2 | 488.4 | 498 | 3,313 | 81,209,853,638 | 43,990,239,283 | 43,990,098,168 | 0 | 4,994 ms `write researcher_metrics` |
| round-2-flagged | 471.0 | 481 | 3,391 | 81,466,146,214 | 43,990,260,769 | 43,990,119,654 | 0 | 4,145 ms `write researcher_metrics` |
| round-3 | 416.2 | 425 | 2,126 | 128,033,645,909 | 52,179,181,592 | 52,198,259,900 | 0 | 2,986 ms `write researcher_community` |
| round-4 | 483.8 | 491 | 2,235 | 63,489,525,239 | 21,599,883,655 | 21,507,981,341 | 1,016,600,829 (stage 3000) | 90,514 ms `write path_summary` (8 tasks) |
| **total** | **2,618.6 (about 43.6 min)** | 2,665 | | | 176.65 GB | 176.17 GB | | |

Stage input bytes are summed over stages, so cached or re-read data counts once per read. Do not
compare them with the upload size.

## 8. Failure notes

### 8.1 What a healthy start looks like

The local driver output of `final/round-1/full-run-1.log` [log]. The `[info]`/`[error]` prefixes
come from sbt and will not appear on EMR. The `WARN Utils` and `NativeCodeLoader` lines are local
only.

```text
15:14:17 WARN NativeCodeLoader: Unable to load native-hadoop library for your platform... using builtin-java classes where applicable
PHASE6 2026-11-15T15:14:18.207352Z step: input provenance
PHASE6 2026-11-15T15:14:19.024908Z step: decode accepted decisions
PHASE6 2026-11-15T15:14:19.938868Z step: decode J09 export
PHASE6 2026-11-15T15:14:20.176437Z step: count decoded decisions-accepted
PHASE6 count input.decisions-accepted.decoded = "2797769"
PHASE6 invariant core-decode-errors.decisions-accepted [-] violations=0 PASS
PHASE6 2026-11-15T15:15:05.353676Z step: count decoded decisions-conflict
PHASE6 count input.decisions-conflict.decoded = "3117"
```

Rounds 2 and 2-flagged print `PHASE6R2`, and round 4 prints `PHASE6R4`. Rounds 2 to 4 start with
the upstream identity invariants, for example
`PHASE6R2 invariant round1-manifest-sha256 [-] violations=0 PASS` and `... round1-run-id ... PASS`.
If either shows `FAIL`, the run ID or sha256 passed in does not match the upstream manifest on S3.
Recheck 4.0.

A healthy end looks like this:
`PHASE6 manifest written: <output-uri>/run-manifest.json status=COMPLETE` (round 1) and
`PHASE6R4 manifest written: ... status=COMPLETE` (round 4) [log]. A runner exits with 1 when a
hard invariant fails (it still writes the manifest, with `status=FAILED`), and with 2 on a bad
argument (usage printed to stderr).

Local warnings seen in all five logs [log; counted in Round 5e]. They are expected and not
failures:
- `WindowExec: No Partition Defined for Window operation! Moving all data to a single partition`:
  179 lines in total. On a cluster these steps run on a single task, so that one executor needs
  the memory.
- `DAGScheduler: Broadcasting large task binary with size ...`: up to 37.0 MiB.
- `SparkStringUtils: Truncated the string representation of a plan`: 3 lines.

### 8.2 The first things to check when a run fails

1. **Linkage: `NoSuchMethodError`, `NoClassDefFoundError`, `AbstractMethodError` or
   `IncompatibleClassChangeError` on a `scala.*` class.** The jar bundles scala-library 2.13.18
   and scala3-library 3.3.9. The cluster's Spark ships scala-library 2.13.17. With the default
   `userClassPathFirst=false`, the cluster's 2.13.17 wins for `scala.*`. Scala 2.13 is backward
   but not forward binary compatible, so code compiled against 2.13.18 can call a method that is
   missing in 2.13.17. The Round 5c note in every manifest (`scalaLibraryEmrTargetSource`) says the
   66-test suite passed with a session-only override to 2.13.17. That is not a cluster run. After
   a successful run, `versions.scalaLibraryRuntime` and `versions.scalaLibraryJar` in the manifest
   show which one actually ran. Expect 2.13.17 and a path under the cluster's Spark jars.
   UNTESTED. Do not switch `userClassPathFirst` on as a quick fix: it would put the jar's Scala
   ahead of Spark's own classes. Route a build fix (for example not bundling scala-library) to
   build-engineer.
2. **Linkage on Spark or Hadoop classes.** The jar contains no Spark or Hadoop classes and no
   `META-INF/services` entries (the jar's zip directory was scanned in Round 5e). Data sources
   (parquet, text) and the `s3a` FileSystem therefore resolve only from the cluster's jars. An
   error such as `No FileSystem for scheme "s3a"` or `Failed to find data source` points at the
   cluster setup, not at the jar.
3. **S3A errors.** Look for `AccessDenied` or `403`: the instance-profile role lacks
   `s3:GetObject`, `s3:ListBucket` or `s3:PutObject` on the bucket and prefix (an IAM change for
   infra-engineer, never ad hoc). Look for `NoAuthWithAWSException` or "Unable to load AWS
   credentials": no instance profile. Look for `301 Moved Permanently`,
   `AuthorizationHeaderMalformed` or "the region ... is wrong": set the region (3.4). Look for
   `FileNotFoundException` on `_provenance.json` or `run-manifest.json`: a key is missing from the
   upload, or the URI has a typo (compare with section 2).
4. **Executor OOM or lost executors.** Look for `ExecutorLostFailure`,
   `Container killed by YARN for exceeding memory limits`, `java.lang.OutOfMemoryError`, or
   `FetchFailedException` after an executor loss. Check the YARN container logs. First raise
   `spark.executor.memoryOverhead` (for example to 2g), then `--executor-memory`, keeping the
   container under the node's YARN memory. Likely places: round 4 stage `write researcher_summary`
   (the only stage that spilled locally) and the single-partition window steps (8.1). In rounds 2
   and 3, losing an executor can also lose `localCheckpoint` blocks, which surfaces as a missing
   block or checkpoint error. Keep dynamic allocation off.
5. **Driver OOM.** `--driver-memory 8g` should hold. If not, raise it on the primary node (m5.xlarge
   has 16 GiB).

### 8.3 Cheapest canary

**round-1** is the canary. It is the first run and every later round needs it, so no compute is
wasted. It has the smallest shuffle (14.9 GB read, against 21.6 to 52.2 GB for the other rounds)
and the fewest stages (799, against 2,126 to 3,391), and it uses no checkpoints. Its failure modes
show up within the first minute of the run: jar linkage, S3A credentials, region, missing input
keys, and core codec decoding. Locally, `input provenance` to the first count took about 2 s, and
the first decode count finished about 48 s after `startedAt` [log]. Its drawbacks: it is the longest round locally
(759 s) and it reads the full 7.2 GiB upload.

Another option is a round-4 canary on uploaded copies of `final/round-1`, `final/round-2-flagged`
and `final/round-3` (tables plus manifests, about 3.6 GiB more upload). The manifests are copied
byte for byte, so the local run IDs and sha256 values would verify. Its run ID would still differ
from local (s3a inputs). It is not recommended: it doubles the upload and does not test the
round-1 inputs.

## 9. Local jar smoke test (run by the human on 2026-11-15: PASS)

Goal: run `scholarchain.spark.phase6.Round4Exports` from the packaged jar, with Provided
Spark/Hadoop jars on the classpath as a cluster provides them, reading `final/round-1`,
`final/round-2-flagged` and `final/round-3`, writing
`modules/spark/target/phase-06/final-jar-smoke/round-4`, then comparing with `final/round-4`.

Round 5e: not run. The spark-engineer fence refused `java` ("command not in this agent's Bash
allowlist"), and `spark-submit` is not installed locally (exit 127).

**Result: the human ran it on 2026-11-15 in the VS Code terminal, and it passed.** Spark-engineer
checked each figure below in Round 5f against the files named:
- `final-jar-smoke/round-4/run-manifest.json`: `runId` `run:18ca9f7e08237412eb2e9e8f28b5fcb7`,
  `status` `COMPLETE`, `configHash`
  `sha256:2914273c330378c1026727ab048f74fa9ed398e58907814941bf34b1043a55c3`. Both equal
  `final/round-4/run-manifest.json`. 346 invariants: all 344 with `hard=true` are `PASS`, and so are
  the 2 that are not hard. `versions.scalaLibraryRuntime` 2.13.18; `versions.scalaLibraryJar`
  `file:.../modules/spark/target/scala-3.3.9/scholarchain-spark-0.1.0.jar`;
  `versions.scalaLibraryLocal` `unknown` (see PHASE6-ROUND4-SCHEMAS.md); `versions.master`
  `local[8]`; `startedAt` 2026-11-15T20:56:25.742819Z, `finishedAt` 2026-11-15T21:04:38.375981Z.
- `final-jar-smoke/full-run-1.log`: 0 lines containing `FAIL`; 423 `violations=N PASS` lines;
  `PHASE6R4 manifest written: ... status=COMPLETE`; first line timestamp 20:56:24 UTC; last line
  `21:04:38 INFO SparkContext: Successfully stopped SparkContext (Uptime: 493401 ms)`.
- `final-jar-smoke/compare-with-final-round-4.log`: `R5C tables old=73 new=73`, 73 `EQUAL` lines,
  `R5C tablesDifferent=0`, `[success] Total time: 735 s (0:12:15.0), completed Nov 15, 2026,
  3:20:39 PM` (CST, which is 21:20:39Z).
- The human did not capture shell exit codes. The evidence of success is the manifest status, the
  sbt `[success]` line and the comparison result.
- The human wrote the step 1 and 2 files under `final-jar-smoke/` (`extcp-lines.txt`, 212 lines;
  `provided-lines.txt`, 203 lines; plus `sbt-export.txt`), not in the working directory as the text
  below shows. The exact commands the human typed for steps 1 to 3 were not recorded.

The record is in `modules/spark/target/phase-06/final-jar-smoke/commands-and-exit-codes.txt`. The
section 9 text that the human followed is below, unchanged from Round 5e. It is the command of
record for the java run and the comparison. It was run from the repository root in the VS Code
terminal on macOS. The shell was not recorded. `$F` and `$PWD` are not quoted, which is safe only
because the repository path has no spaces:

```sh
# 1. Provided + transitive jars (read-only; resolves only, compiles nothing)
sbt -batch 'export sparkAnalytics/Compile/externalDependencyClasspath' | tail -1 | tr ':' '\n' > extcp-lines.txt
# 2. Drop what the jar already bundles: scala-library, scala3-library_3, upickle*, ujson, upack, geny, typesafe config
grep -v -E '/(scala-library|scala3-library_3|upickle_3|upickle-core_3|upickle-implicits_3|ujson_3|upack_3|geny_3)/|/com/typesafe/config/' extcp-lines.txt > provided-lines.txt
#    (Round 5e: 212 entries -> 203; 18 org/apache/{spark,hadoop} jars incl. spark-sql/core 4.1.1, hadoop-client-api/runtime 3.4.2)
# 3. Jar first, then the provided jars
CP="modules/spark/target/scala-3.3.9/scholarchain-spark-0.1.0.jar:$(paste -sd: provided-lines.txt)"
F=file://$PWD/modules/spark/target/phase-06/final
java -Xmx12g -XX:+IgnoreUnrecognizedVMOptions \
  --add-opens=java.base/java.lang=ALL-UNNAMED --add-opens=java.base/java.lang.invoke=ALL-UNNAMED \
  --add-opens=java.base/java.lang.reflect=ALL-UNNAMED --add-opens=java.base/java.io=ALL-UNNAMED \
  --add-opens=java.base/java.net=ALL-UNNAMED --add-opens=java.base/java.nio=ALL-UNNAMED \
  --add-opens=java.base/java.util=ALL-UNNAMED --add-opens=java.base/java.util.concurrent=ALL-UNNAMED \
  --add-opens=java.base/java.util.concurrent.atomic=ALL-UNNAMED --add-opens=java.base/jdk.internal.ref=ALL-UNNAMED \
  --add-opens=java.base/sun.nio.ch=ALL-UNNAMED --add-opens=java.base/sun.nio.cs=ALL-UNNAMED \
  --add-opens=java.base/sun.security.action=ALL-UNNAMED --add-opens=java.base/sun.util.calendar=ALL-UNNAMED \
  -Djdk.reflect.useDirectMethodHandle=false -Dio.netty.tryReflectionSetAccessible=true \
  -Duser.timezone=UTC -Duser.language=en -Duser.country=US -Dfile.encoding=UTF-8 \
  -cp "$CP" scholarchain.spark.phase6.Round4Exports \
  --round1-uri $F/round-1 --round1-run-id run:107f555c1f2fcd390ac3c599d8daff0a \
  --round1-manifest-sha256 31001f500da8aff80982c38966c84f5405cabe3be039066eaf05f0d24c9473bf \
  --round2-uri $F/round-2-flagged --round2-run-id run:cb3c983b29bf9a40bdc95bfb5717c0ac \
  --round2-manifest-sha256 98468da7a28e3dfc5ac1e50665cc6521b9bfeba361838ed692e79befc5395249 \
  --round3-uri $F/round-3 --round3-run-id run:9ac4b2696c180e79ab8a7ef5a9bc20e2 \
  --round3-manifest-sha256 09200ce4d876f0c4d660e99937d6ed22ea4aa835327708b197b6236df2baec47 \
  --output-uri file://$PWD/modules/spark/target/phase-06/final-jar-smoke/round-4 \
  --git-commit 4c5123cd9f75473965b6dea0556c691080a91650 --git-dirty true \
  --export-bucket scholarchainmpate372-phase6 --include-probabilistic-merges both \
  --master 'local[8]' --shuffle-partitions 64 \
  > modules/spark/target/phase-06/final-jar-smoke/full-run-1.log 2>&1
# 4. Compare (read-only tool in the test tree; writes nothing)
sbt -batch 'set sparkAnalytics / Test / javaOptions += "-Xmx12g"' \
  "sparkAnalytics/Test/runMain scholarchain.spark.tools.Round5aCompare $F/round-4 file://$PWD/modules/spark/target/phase-06/final-jar-smoke/round-4" \
  > modules/spark/target/phase-06/final-jar-smoke/compare-with-final-round-4.log 2>&1
```

Expected results and checks:
- The run ID should equal `run:18ca9f7e08237412eb2e9e8f28b5fcb7`. The output URI is not a run ID
  input, and the inputs, commit and config are the same.
- Table and export contents should be equal, by row count and the order-independent content hash
  sum. No table column carries the output path, so nothing needs normalising inside tables. Fields
  that do carry the output path, and may be normalised: run-manifest `outputUri`, `tablesUri`,
  `stageMetricsUri` and every `counts[*].uri`; `export-manifest.json` and `load-manifests/*.json`
  `localUri`; sidecar `outputUris`.
- Check the manifest `versions.scalaLibraryRuntime` (expected 2.13.18 from the jar) and
  `versions.scalaLibraryJar` (expected to point at the jar).
- Collect every `WARN` line.
