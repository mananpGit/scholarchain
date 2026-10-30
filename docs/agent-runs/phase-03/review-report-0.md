I've started the code-reviewer agent on a read-only review of the Phase 3 changes. It's running in the background now.
  It can't run commands, so I gave it the list of changed and new files and a summary of the diff to build.sbt, project/VersionLedger.scala and .gitignore. It has your 11 checks in your order. I also asked it to
  look at two things:
  - docs/agents.md names the manifest datasets/manifest.yaml, but the file in the repo is datasets/dataset-manifest.yaml.
  - Whether anything was written to docs/agent-runs/phase-03/. Under docs/agents.md §2.2 that folder has no owner, so no agent should write there.
  
  Anything that needs a command, like whether the tests pass or whether sbt check passes, it will mark CANNOT VERIFY rather than assume.
  I'll pass on its findings and its APPROVE or REQUEST_CHANGES verdict when it finishes.                                                                                                        
✻ Waiting for 1 background agent to finish
⏺ Agent "Read-only Phase 3 review" finished · 6m 9s
⏺ The code-reviewer's verdict is REQUEST_CHANGES. There is one blocking issue, six major ones and seven minor ones. It edited nothing and ran no commands; it used only Read, Grep and Glob.
  Blocking and major findings
  ID: B1
  Severity: blocking                        
  Where: modules/core/.../model/MatchDecision.scala:10-13, Enums.scala:40-41
  Problem: MatchDecision and its codec now live in core. But CLAUDE.md and docs/agents.md still make entity-resolution the owner of the match-decision schema, so one artifact has two owners. The change you   
  directed
  in human-gate.md item 12 has not been ratified.                         
  Owner: factory-engineer amends the rules, then you ratify
  ────────────────────────────────────────                                
  ID: M1
  Severity: major  
  Where: Enums.scala:170-172, 202-213; GraphModelSuite.scala:76-89        
  Problem: SUPPORTED_BY edges start from runtime IDs (clm:, evd:) that no node type uses, so a loader would write edges with no start node. The edge also requires batch provenance that a runtime answer doesn't
  have; the test passes only by attaching the Hadoop fixture's provenance. And claimId doesn't hash the question or the evidence bundle, so the same claim in two different answers gets the same edge ID.      
  Owner: domain-engineer, with input from rag-engineer and storage-engineer  
  ────────────────────────────────────────                                
  ID: M2
  Severity: major  
  Where: Bibliographic.scala:533, 601-613                                 
  Problem: maximumTeamWorkIds has no cap. When maximumCoauthorsOnOnePaper = 0, every solo paper qualifies and all of them are listed, which risks DynamoDB's 400 KB item limit. representativeWorkIds is capped at
  100
  with a pointer to the full list; this field isn't, and no test covers it. 
  Owner: domain-engineer
  ────────────────────────────────────────                                
  ID: M3
  Severity: major
  Where: dslib.py:196-203, fetch_dblp.py:98-100 (same in every fetcher)   
  Problem: Dataset provenance records no git commit or script version. The local raw sidecars say "DBLP"/"OPENALEX", but the current scripts write lowercase, so the raw files came from an older, unrecorded script
  revision.
  Owner: dataset-engineer
  ────────────────────────────────────────
  ID: M4
  Severity: major
  Where: dataset-manifest.yaml:391; fetch_openalex.py:134-153
  Problem: The manifest says snapshot mode checks each file's size against content_length. The code uses size only to decide whether to skip a download and never checks a file afterwards. It also overwrites an
  existing raw file whose size differs, breaking the write-once rule. Paths from the upstream manifest are only kept inside datasets/, not inside RAW_DIR.
  Owner: dataset-engineer
  ────────────────────────────────────────
  ID: M5
  Severity: major
  Where: docs/agents.md:21,44, .claude/commands/run-pipeline.md:22, validate-agents.sh:192, hadoop-engineer.md:17, dataset-engineer.md:3,13,17
  Problem: All of these point to datasets/manifest.yaml, but the file is dataset-manifest.yaml. So the /run-pipeline "Inputs pinned" check and hadoop-engineer's instructions refer to a file that doesn't exist.
  Ownership isn't affected.
  Owner: factory-engineer (fix the references) or dataset-engineer (rename the file); you choose
  ────────────────────────────────────────
  ID: M6
  Severity: major
  Where: SchemaVersions.scala:53-69; Provenance.scala:46,140-142
  Problem: Provenance gained a configHash field and moved to v2, and every record that embeds it moved up a version. human-gate.md:18 (item 10) says "Provenance: do not apply any change", and the reviewer found no
  
  recorded instruction overriding it.
  Owner: You decide; domain-engineer acts on it
  Minor findings
  - m1, golden files (WireContractSuite.scala:67-76): they were dumped from the encoder, so they would have locked in any bug present at the time. Several IDs were never checked independently: r2, citedWork, the
    AUTHORED edge, the evidence IDs, the bundle and m0. CoauthorEdgeSuite.scala:182-192 uses graphEdgeId to check itself. (domain-engineer)
  - m2, v1 test (SchemaVersionSuite): Retired.decodeAs only changes the version number on a current payload. A note says v1 was "never committed", but golden/v1/Venue.json is about to be. (domain-engineer)
  - m3, unbacked manifest values: the ROR result count 143297 is filed under "observed", and the Crossref data file DOI 10.13003/nggf-vt1j is not marked unverified. Neither has a backing file. (dataset-engineer)
  - m4, ROR fetcher (fetch_ror.py:64,71): it saves the file under the name content, and --expect-md5 is optional, so a full dump can be stored without an MD5 check. (dataset-engineer)
  - m5, email check (test_datasets.py:570): it only matches gmail, yahoo, outlook and hotmail addresses. (dataset-engineer)
  - m6, run ID (StableIds.scala:247-287): runId doesn't validate configHash or gitCommit, and the config hash depends on numbers being written one exact way. (domain-engineer)
  - m7, manifest: the dblp entry has no justification field. (dataset-engineer)
  Your 11 checks
  1. Unbacked manifest values: license terms are backed by datasets/licenses/*.md. Upstream sizes and counts are filed under published, which the manifest defines as "not measured by us", so they count as labelled
     unverified. The two exceptions are m3. The "observed" raw values match the local raw files, but those files are git-ignored, so nothing in the repo will back them after commit.
  2. Required fields: PASS. All 5 datasets have all 17 fields under the manifest's own names. The set is DBLP plus OpenAlex, Crossref and OpenCitations, with ROR not counted. The manifest path mismatch is M5.
  3. ID formulas: PASS.
     - The coauthor edge ID hashes the canonical pair, the start and end years, and the policy version.
     - The chunk ID hashes the entity, source version, document type, ordinal and the text's sha256.
     - The run ID includes the config hash and no timestamp.
     - A pair is ordered by plain string comparison of the two researcher IDs, and self-pairs are rejected.
  4. Validation checks: a named test exists for each of the six cases: missing provenance, confidence range, schema version, malformed IDs, pair order and time window. None was run.
  5. Default downloads: no fetcher downloads a full corpus by default. Full pulls need --full plus an exact --confirm-bytes, or aren't automated at all. The 32 MiB dblp prefix is fetched without a prompt, but that
     is documented.
  6. Personal data and secrets: none hardcoded. mailto and api_key come from the environment and are redacted in logs.
  7. Weak tests: see m1 and m2. One test was deliberately reversed: the v1 Venue golden now expects rejection.
  8. SUPPORTED_BY and the team-work cap: both problems confirmed (M1, M2).
  9. v1 retirement: dropping v1 is defensible if no v1 data exists, and the v1 Venue rejection test is right to keep. Whether the Provenance change behind it was authorized is M6.
  10. VersionLedger exemption: PASS by reading. It only applies when the whole quoted string is an ISO date or time. Date-shaped versions such as org:lib:2026-10-27 are still flagged, and no real coordinate can
      slip through.
  11. Phase 3 gate:
  ┌─────────────────────────────────────────────────┬─────────────────────────────────────────────────────────────────────────┐
  │                    Gate item                    │                                 Result                                  │
  ├─────────────────────────────────────────────────┼─────────────────────────────────────────────────────────────────────────┤
  │ Every record has provenance                     │ PASS by reading (the dataset sidecars lack a commit, M3); tests not run │
  ├─────────────────────────────────────────────────┼─────────────────────────────────────────────────────────────────────────┤
  │ Wire-format contract tests pass                 │ CANNOT VERIFY                                                           │
  ├─────────────────────────────────────────────────┼─────────────────────────────────────────────────────────────────────────┤
  │ Dataset manifest validation passes              │ CANNOT VERIFY                                                           │
  ├─────────────────────────────────────────────────┼─────────────────────────────────────────────────────────────────────────┤
  │ Sample scripts don't silently fetch large files │ PASS by reading, with M4 and m4                                         │
  ├─────────────────────────────────────────────────┼─────────────────────────────────────────────────────────────────────────┤
  │ Pair-ordering and time-window tests pass        │ CANNOT VERIFY (the tests exist)                                         │
  ├─────────────────────────────────────────────────┼─────────────────────────────────────────────────────────────────────────┤
  │ No license, identifier or source invented       │ PASS except m3                                                          │
  └─────────────────────────────────────────────────┴─────────────────────────────────────────────────────────────────────────┘
  The reviewer found a check.log from an earlier session in a scratchpad folder, but it predates the checkVersionLedgerSelfTest step, so it says nothing about the current tree. It also noted that
  docs/agent-runs/phase-03/ has no owner but was written to. If you wrote it, that's outside the agent rules, but it needs your decision before it's committed.
  Decisions for you
  1. B1: should MatchDecision stay in core? If yes, the rules need an amendment you ratify.
  2. M6: did you authorize the Provenance configHash change, given human-gate.md item 10 says not to change Provenance?
  3. M5: which manifest name to keep: manifest.yaml or dataset-manifest.yaml.
  4. M1: the SUPPORTED_BY design.
  Before the review is re-run, the owners fix their findings and the gate needs fresh output from sbt check and python3 -I datasets/tests/test_datasets.py. I can run both now if you approve.


