Use the spark-engineer agent to implement the ScholarChain Spark collaboration-analysis pipeline.

EXECUTION PLAN: THIS IS ROUND 1 OF 5. Build only what is marked ROUND 1. Jobs marked DEFERRED are
included so you can design schemas that serve them; do not implement them. Rounds: 1 = spike, jobs 1-2;
2 = jobs 3, 4, 8; 3 = jobs 6, 7, 5; 4 = jobs 9, 10, 11; 5 = sbt check, code review, repairs.
Bounded EMR run is last and human-only. Do not run EMR or any AWS call other than reading docs.

TARGET STACK
- emr-spark-8.1.0: Spark 4.1.1, Hadoop 3.4.2, Scala 2.13, Java 17. Use no Spark API newer than 4.1.1.
- Build is Scala 3.3.9 on _2.13 artifacts. No Spark TypeTags under Scala 3: use the DataFrame API
  with explicit StructType schemas, never case-class encoders or spark.implicits.
- EMR 8.x drops EMRFS and AWS SDK v1. Take all paths from a configurable base URI; keep job code
  scheme-agnostic (file:// locally, s3a:// on EMR). Record the scheme in the run manifest.

ROUND 1 STEP 0: SPIKE (report before writing real jobs)
A tiny local job in the Test scope on Java 17: read a small TSV, groupBy, write Parquet, read it back,
assert equality. Report the sbt command, module and result. If it needs a build change, stop with
BLOCKED-ON build-engineer.

ROUND 1 INPUTS (read explicitly; do not guess paths or formats)
- Phase 5 run: modules/entity-resolution/target/er-phase05/er-run/run=2d15ada20e845d426f38ea57231e7ad0/
  Only this run. run=2ce73daf... is superseded; er-phase05-fix1 is not an input.
- resolved-entities/researcher-clusters.tsv.gz (header: cluster_id, cluster_size, mention_id, source,
  source_work_key, position, raw_name, orcid). It holds mention-to-cluster assignments only: no edges,
  no match path.
- resolved-entities/work-clusters.tsv.gz: report its columns before using it.
- decisions/accepted/part-*.jsonl.gz (gzipped JSON lines) plus _provenance.json. Each row has
  sourceId, targetId, decision, rulesFired (contains one "path:..." entry) and a features object.
  Use no other decision set except to count it.
- Hadoop outputs: modules/hadoop/target/bounded-run/raw-dblp-prefix-spread/run2/ (J01-J06a). Inventory
  the folders, report which holds author-paper data and which holds pair candidates. If Topic,
  Institution or Venue source data is missing, report the gap per table. Do not invent rows.

ROUND 1 DECISION RULES (apply to jobs 1 and 2)
- Match path = the single rulesFired entry starting with "path:" (exact-id, deterministic-bibliographic,
  probabilistic, llm-adjudicated). Never infer it from the part-file name. Zero or more than one path:
  entry is an invariant violation: count it, list examples, fail the run.
- Record kind comes from the sourceId prefix: mnt: = researcher mention, work: = work. Never from the
  part-file name.
- Dedupe ACCEPTED rows on the unordered pair (min(sourceId,targetId), max(...)). Report counts by
  (kind, path) before and after, and duplicates dropped. If duplicates of one pair carry different
  paths, keep exact-id > deterministic-bibliographic > probabilistic and count those cases separately.
- Expected pre-dedupe counts (human-verified): deterministic-bibliographic 2,157,464 (part-c) + 124
  (part-w); exact-id 453,317 (part-c) + 117,160 (part-x); probabilistic 69,704; total 2,797,769
  (researcher and work together). Report any mismatch.
- Background: Phase 5 held-out evaluation found probabilistic accepts unreliable (4 of 10 sampled were
  different people with near-identical names), so they must not merge researchers.

----- JOB 1 (ROUND 1) -----
1. Canonical researcher and authorship builder
- Read accepted researcher and work entity links plus Hadoop author-paper outputs.
- Construct canonical Researcher, Work, AUTHORED, Topic, Institution, and Venue tables.
- Preserve unresolved author mentions without forcing a merge.
- Validate that every canonical authorship edge points to existing nodes.

Round 1 additions:
- Refined researcher clustering: within each Phase 5 cluster, connected components over exact-id and
  deterministic-bibliographic accepted pairs only. Each component is one canonical researcher; a
  mention with no remaining edge is a singleton. Never build clusters from scratch; never merge across
  Phase 5 clusters. Probabilistic accepts are stored as possibleSame edges (kept, not merged).
- Config flag includeProbabilisticMerges (default false); true uses the full Phase 5 clusters. Run both
  and report cluster count, singleton count, largest cluster, mentions moved, clusters split, size
  distribution.
- Never merge the 24 cluster-blocked accepts, the 523,886 unresolved pairs or the 3,117 conflict pairs.
  Unresolved mentions stay as their own researchers.
- Invariants: no refined cluster spans two Phase 5 clusters; no conflict pair shares a refined cluster.
- Works: state exactly whether canonical Work IDs come from accepted work pairs, work-clusters, or both.
  Known: 3,717 same-DOI work pairs appear in work-clusters but are not decisions; 14 preprint pairs
  with a year gap over 1 stay rejected.
- Quarantine AUTHORED rows that point at missing nodes; report counts and examples. Never drop silently.
- Downstream requirement (from the Round 2 design): keep enough on Work and AUTHORED to compute per-work
  author counts and per-researcher work lists later, without rereading raw inputs.

----- JOB 2 (ROUND 1) -----
2. Temporal weighted coauthorship graph builder
- Map Hadoop pair candidates onto canonical researcher IDs.
- Drop self-pairs created by identity resolution.
- Canonicalize pair order so each logical undirected pair has one identity.
- Aggregate duplicate pairs.
- Store jointPublicationCount, firstCollaborationYear, lastCollaborationYear, and supporting work IDs or
  a stable pointer to them.
- Support configurable year windows.

Round 1 additions:
- Count the self-pairs dropped.
- Window start and end are explicit in the schema or partition of every output.
- SupportingWork.year for undated works: no sentinel such as 0. Keep it missing, exclude undated works
  from windows, report how many were excluded. If core's year: Int must change, report BLOCKED-ON
  domain-engineer and use a Spark-side nullable column meanwhile.
- Report the longest per-researcher work-ID list seen in the pair data (maximumTeamWorkIds is job 3;
  this informs the cap decision).

BACKGROUND, ROUND 1 TO 2: Rounds 2 to 4 all read your Researcher, Work, AUTHORED and coauthor edge
tables. A schema mistake here corrupts every later metric, so the human will check your counts and
invariants before Round 2 starts.

----- ROUND 2: DEFERRED, DO NOT BUILD -----
3. Researcher collaboration breadth and team-size statistics
For each researcher and time window compute:
- publicationCount P_r
- distinctCoauthorCount C_r
- totalCoauthorOccurrences T_r
- averageCoauthorsPerPaper A_r
- maximumCoauthorsOnOnePaper M_r
- weightedDegree W_r
- the work IDs responsible for M_r
Keep every component visible. Do not replace these measures with one opaque collaboration score.

4. Connected components
- Compute connected components of the researcher coauthorship graph.
- Store component ID and component size.
- Report the fraction of researchers in the largest component and the number of singleton researchers
  when applicable.

8. K-core or equivalent dense-subgraph measure
- Compute coreness or a justified alternative that captures whether a researcher is embedded in a dense
  collaboration structure.
- Test against small hand-checkable graphs.

BACKGROUND, ROUND 2: exact measures, checkable on small fixtures. Component IDs from job 4 are inputs to
Round 3 (paths and communities run per component). Job 3 needs the per-work author counts and
per-researcher work lists that Round 1 must preserve.

----- ROUND 3: DEFERRED, DO NOT BUILD -----
5. Researcher connectivity and path support
- Provide a scalable method for shortest paths between selected researcher pairs.
- Materialize or cache bounded path evidence for benchmark queries.
- Where feasible, estimate component-level average path length or effective diameter using sampling or
  another documented scalable method.
- Never compute all-pairs shortest paths by collecting the graph on the driver.

6. Collaboration communities
- Compute a documented community method appropriate to the selected Spark stack, such as label
  propagation or another justified algorithm.
- Store community membership, community size, and cross-community edges.

7. Bridge analysis
- Compute at least one documented bridge measure such as exact or approximate betweenness centrality,
  cross-community degree, or participation coefficient.
- Record algorithm parameters and approximation strategy when exact computation is impractical.
- Report the number of distinct communities directly connected by each selected researcher when
  derivable.

BACKGROUND, ROUND 3: iterative and approximate, so each measure needs a written definition and stated
limitations. Checkpointing applies here. Community and bridge results depend on the Round 1 clustering
choice; every output must record includeProbabilisticMerges.

----- ROUND 4: DEFERRED, DO NOT BUILD -----
9. Temporal collaboration analysis
- Recompute selected metrics over configured time windows or yearly snapshots.
- Measure changes in distinct coauthors, team sizes, component membership, community membership, and
  bridge behavior.
- Do not compare windows with incompatible inclusion rules without stating the limitation.

10. Semantic-context preparation
- Produce researcher-profile summaries, community summaries, collaboration-path summaries, and selected
  paper or topic summaries for later embedding.
- Summaries must be generated from computed data and source records, not invented metrics.

11. Export
- Write partitioned Parquet node, edge, metric, community, component, path-evidence, and
  semantic-summary tables.
- Produce load manifests for Neptune, DynamoDB, S3 Vectors, and ordinary S3.

BACKGROUND, ROUND 4: needs the final schemas from Rounds 1 to 3. Window inclusion rules, including how
undated works are treated, must be stated in the outputs.

OPERATIONAL REQUIREMENTS (all rounds; apply to Round 1)
- Explain partitioning and shuffle boundaries: partition counts, join strategy, shuffle read and write
  sizes per stage.
- Avoid collecting the full graph or large tables on the driver.
- Configure checkpointing where iterative algorithms require it (none in Round 1).
- Emit counts and invariant failures.
- Make every run reproducible from a run manifest: input run ID and file list, git commit, config flags,
  Spark, Scala and Java versions, path scheme, counts, output paths.
- Local run: set explicit driver memory and shuffle partitions and say what you chose. If any single
  full-data stage runs longer than 30 minutes, stop and report.
- Outputs under modules/spark/target/phase-06/round-1/ (git-ignored) as partitioned Parquet.

ROUND 1 TESTS (before any full-data run; expected values written out in each test)
- Job 2: pair weights, duplicate aggregation, self-pair dropping, pair-order canonicalization, window
  boundaries.
- Refined clustering: a cluster with a probabilistic bridge splits; one without stays whole; a conflict
  pair never shares a cluster.
- Path rule: zero, one and two path: entries.
- Then run on the full Phase 5 input.

BOUNDARIES
- Edit only modules/spark/**. Do not edit build.sbt, project/, CLAUDE.md, docs/agents.md, .claude/,
  datasets/, docs/agent-runs/ or any other module. A needed change elsewhere is a BLOCKED-ON report.
- Run sparkAnalytics tests only. Do not run the full sbt check; the human runs it after the round.
- No EMR and no AWS API calls. Reading AWS docs is allowed. Also check from the docs whether
  emr-spark-8.1.0 is offered in us-east-2 and report the URL.
- Report whether sparkAnalytics imports anything from entityResolution.

REPORT
Spike result; input mapping (which Hadoop folder is which); counts by (kind, path) before and after
dedupe; invariant results with violation counts; refined versus full clustering delta; table row counts;
graph counts (nodes, edges, self-pairs dropped); fixture test results; partition counts and shuffle
metrics; the SupportingWork.year decision; longest work-ID list; run manifest path; output paths;
BLOCKED-ON items; what you did not do. Tag each number as measured here or taken from a report.



Use the spark-engineer agent to implement the ScholarChain Spark collaboration-analysis pipeline.
  EXECUTION PLAN: THIS IS ROUND 1 OF 5. Build only what is marked ROUND 1. Jobs marked DEFERRED are                                                                          
  included so you can design schemas that serve them; do not implement them. Rounds: 1 = spike, jobs 1-2;
  2 = jobs 3, 4, 8; 3 = jobs 6, 7, 5; 4 = jobs 9, 10, 11; 5 = sbt check, code review, repairs.
  Bounded EMR run is last and human-only. Do not run EMR or any AWS call other than reading docs.
  TARGET ST[...Truncated text #3 +188 lines...]T
  Spike result; input mapping (which Hadoop folder is which); counts by (kind, path) before and after
  dedupe; invariant results with violation counts; refined versus full clustering delta; table row counts;
  graph counts (nodes, edges, self-pairs dropped); fixture test results; partition counts and shuffle
  metrics; the SupportingWork.year decision; longest work-ID list; run manifest path; output paths;
  BLOCKED-ON items; what you did not do. Tag each number as measured here or taken from a report.
  
  ROUND 1 ADDENDUM
  - Coauthor pairs: entity-resolution candidate pairs (blocking, J05b/J06b-style MatchCandidate
    records, "might be the same person") are NOT coauthor edges. Never use them as such. Before                                                                              
    building job 2, state which Hadoop output, if any, holds real coauthor pairs. If none exists,
    derive coauthor pairs from AUTHORED by a distributed self-join on canonical Work ID, state that
    you did so, and report the Hadoop folder you did not use and why.
  - The spike report is a status line, not a stop. Continue to the real jobs unless the spike failed.
  - Treat all inputs under modules/entity-resolution/target and modules/hadoop/target as read-only.
    Do not run git add, commit or push.
  - Write modules/spark/PHASE6-ROUND1-SCHEMAS.md listing every table's columns, types, nullability,
    keys and partitioning, plus each decision you made (Work ID source, SupportingWork.year, dedupe).
  - Save every command you ran with its exit code and duration to
    modules/spark/target/phase-06/round-1/commands-and-exit-codes.txt.
  - If an input does not look as described here (columns, counts, formats), stop and report the
    discrepancy instead of adapting silently.
─────────────────────────────────────────────────

