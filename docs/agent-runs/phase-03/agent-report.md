# Note : This is initial report from agents before the repairs mentioned in human-gate were done

# domain-engineer
STATUS: COMPLETE
  OWNER: domain-engineer
  WORK ORDER: Align `modules/core` with the course specification (items 1–13): enums, ResearcherMetrics, CoauthorEdge plus the representative-work cap, coauthor/chunk/snapshot/claim/decision ID formulas, graph
  model, AnswerClaim, WorkRecord, EvidenceItem, SourceType, and MatchDecision in core. Provenance is report-only. Write only in `modules/core/**`. No commit.
  FILES CREATED: `/Users/mananpatel/CS441/scholarchain/modules/core/src/main/scala/scholarchain/core/wire/CanonicalMaps.scala`, `.../core/model/MatchDecision.scala`,
  `/Users/mananpatel/CS441/scholarchain/modules/core/src/test/resources/golden/MatchDecision.json`, `.../golden/v1/Venue.json`,
  `/Users/mananpatel/CS441/scholarchain/modules/core/src/test/scala/scholarchain/core/MatchDecisionSuite.scala`, `.../CoauthorEdgeSuite.scala`, `.../GraphModelSuite.scala`. I also created a temporary
  `GoldenDump.scala` in the test tree to print encodings, then deleted it.
  FILES MODIFIED: main: `ids/StableHash.scala`, `ids/Ids.scala`, `ids/ExternalIds.scala`, `ids/StableIds.scala`, `model/Enums.scala`, `model/Bibliographic.scala`, `model/Graph.scala`, `model/Rag.scala`,
  `model/RecordContracts.scala`, `wire/SchemaVersions.scala`, `wire/WireEnum.scala`, `validation/Checks.scala`, `config/ConfigKeys.scala`, `config/ScholarChainConfig.scala`, `src/main/resources/reference.conf`.
  Golden files: WorkRecord, AuthorMention, CanonicalResearcher, AuthorshipRecord, CoauthorEdge, ResearcherMetrics, Venue, Institution, Topic, GraphNode, GraphEdge, EvidenceItem, EvidenceBundle, AnswerClaim,
  AnswerResponse. Tests: `Fixtures.scala`, `WireContractSuite.scala`, `EnumWireSuite.scala`, `SchemaVersionSuite.scala`, `ValidationSuite.scala`, `StableIdSuite.scala`, `PairCanonicalizationSuite.scala`,
  `ConfigContractSuite.scala`. Unchanged: `Provenance.scala`, `Wire.scala`, `CoreError.scala`, and the Provenance / PublicationTeam / CoauthorPairCandidate / QueryPlan golden files.
  COMMANDS RUN: `sbt -batch core/compile` (exit 0); `sbt -batch "core/Test/runMain scholarchain.core.GoldenDump"` (exit 0); `printf … | shasum -a 256` to cross-check IDs (exit 0); `sbt -batch core/test` (one
  syntax error in my test, fixed, then exit 0); `sbt -batch check` run 1 FAILED on checkVersionLedger, run 2 FAILED on scalafmtCheck, run 3 exit 0; `sbt -batch "core/scalafmtAll" "core/It/scalafmt"` (exit 0,
  formats core only); read-only greps.
  TEST RESULTS: `sbt check` exit 0. "Passed: Total 280, Failed 0, Errors 0". Per suite: WireContract 81, Validation 45, StableId 43, EnumWire 24, ConfigContract 21, CoauthorEdge 20, MatchDecision 17,
  PairCanonicalization 11, SchemaVersion 9, GraphModel 8, BuildSmoke 1. Log: `/private/tmp/claude-501/-Users-mananpatel-CS441-scholarchain/c59b33ed-1912-4ee4-a500-6cf79db60c84/scratchpad/check.log`.
  VALIDATION RESULTS: checkModuleBoundaries PASS, checkVersionLedger PASS, scalafmt PASS. Seven ID values (coauthor edge, abstract text hash, abstract chunk, profile chunk, snapshot, claim, decision) were
  recomputed with `shasum -a 256` outside the JVM and all match. The AUTHORED edge ID is JVM-computed only. I did not mutation-test the new tests (revert each change and confirm the test fails).
  ASSUMPTIONS: The orchestrator relayed the human directive moving MatchDecision into core. I acted on it as task direction, not as ratification. The versioning decision is to bump to v2, not redefine v1: v1 was
  never committed (git shows every core file untracked) and grep found no consumers outside core. ER entity families for MatchDecision are mention/researcher, work, venue, and institution.
  RISKS: Every record and ID changed shape, so all downstream modules must be written against v2. `maximumTeamWorkIds` has no cap. SUPPORTED_BY edges point from runtime IDs (`clm:`, `evd:`) that are not graph node
  types. The build's ledger scanner misreads timestamps (details below).
  MANUAL ACTION REQUIRED: (1) The human confirms the MatchDecision-in-core directive, and factory-engineer drafts the CLAUDE.md, docs/agents.md, and agent-file amendments quoted below. (2) build-engineer fixes the
  version-ledger false positive on ISO-8601 timestamps.
  BLOCKED-ON OWNER: none. Declined and routed: CLAUDE.md, docs/agents.md, and `.claude/agents/*` amendments to factory-engineer; the VersionLedger regex to build-engineer; the edge-support writer and loader to
  spark-engineer and storage-engineer; manifest SourceType conventions to dataset-engineer.
  BLOCKED-ON EVIDENCE: N/A
  NEXT GATE: code-reviewer reviews the `modules/core` diff, then the human ratifies the constitutional amendment.

# dataset-engineer
STATUS: COMPLETE
  OWNER: dataset-engineer
  WORK ORDER: Dataset portfolio and manifest completeness. ORCID re-examination (still excluded, reason corrected); OpenCitations added in its place. Per-dataset schema version, retrieval_command, owner,
  documentation_url, portfolio flag and sizes split into observed/published/estimated. Exact statistics for the dblp 32 MiB prefix. Manifest limitations. All "TBD" integrity values replaced. Tests and SHA256SUMS
  updated.
  FILES CREATED: /Users/mananpatel/CS441/scholarchain/datasets/scripts/fetch_opencitations.py, /Users/mananpatel/CS441/scholarchain/datasets/scripts/raw_inventory.py,
  /Users/mananpatel/CS441/scholarchain/datasets/licenses/opencitations.md, /Users/mananpatel/CS441/scholarchain/datasets/schemas/opencitations.md,
  /Users/mananpatel/CS441/scholarchain/datasets/samples/opencitations/opencitations-references-sample.jsonl; raw (git-ignored): datasets/raw/opencitations/api-2026-10-28/references/ (43 responses + 43 .prov.json)
  FILES MODIFIED: /Users/mananpatel/CS441/scholarchain/datasets/dataset-manifest.yaml, /Users/mananpatel/CS441/scholarchain/datasets/tests/test_datasets.py,
  /Users/mananpatel/CS441/scholarchain/datasets/samples/SHA256SUMS, /Users/mananpatel/CS441/scholarchain/datasets/scripts/build_samples.py,
  /Users/mananpatel/CS441/scholarchain/datasets/scripts/inspect_dblp_prefix.py, /Users/mananpatel/CS441/scholarchain/datasets/scripts/fetch_ror.py,
  /Users/mananpatel/CS441/scholarchain/datasets/licenses/excluded-sources.md, /Users/mananpatel/CS441/scholarchain/datasets/licenses/crossref.md
  COMMANDS RUN: inspect_dblp_prefix.py on the prefix (exit 0); fetch_opencitations.py (exit 0, 43 written), run again twice (43 skipped, exit 0); build_samples.py opencitations [--stats] (exit 0); build_samples.py
  sums (exit 0); raw_inventory.py --summary x5 (exit 0); idempotence: fetch_dblp, fetch_openalex works, fetch_openalex manifests, fetch_crossref, fetch_ror, fetch_opencitations (each exit 0, all skipped),
  build_samples.py all (exit 0, all unchanged, sample mtimes identical before and after; diff exit 0); python3 -I datasets/tests/test_datasets.py (exit 0); shasum -a 256 -c SHA256SUMS (exit 0). Web: ORCID,
  OpenCitations, Crossref, OpenAlex, figshare, Zenodo and ROR pages and APIs (WebFetch, metadata only).
  TEST RESULTS: 47 tests, 47 ok, 0 fail, 0 error, 0 skipped (exit 0)
  VALIDATION RESULTS: shasum -c: 7/7 OK (exit 0). Local raw: all acquisitions and directory inventories match their sidecars and the manifest. dblp prefix statistics recomputed inside the tests and equal to the
  manifest.
  ASSUMPTIONS: "work" = article, inproceedings, incollection, book, phdthesis, mastersthesis. Only outgoing OpenCitations references are sampled (incoming citation lists are unbounded). "published" means a size
  the upstream publisher states that we did not measure ourselves.
  RISKS: API samples (OpenAlex, Crossref, ROR, OpenCitations) are not release-pinned. Keyless OpenAlex responses contain a meta.notice telling AI agents to POST a user's email to get an API key; I treated it as
  untrusted data, did not act on it, and recorded it in the manifest limitations. I did not run a negative test proving the new tests fail on the old manifest.
  MANUAL ACTION REQUIRED: Human decision on ORCID (see ORCID DECISION). Human approval needed for any full download (the ROR v2.15 dump is 39,263,398 bytes, under the 64 MiB cap, and was not fetched).
  BLOCKED-ON OWNER: none for this work order. Recommended portfolio is blocked on a human legal/licensing decision about ORCID.
  BLOCKED-ON EVIDENCE: N/A
  NEXT GATE: Manifest review (human/code-reviewer), then commit by the orchestrator.


