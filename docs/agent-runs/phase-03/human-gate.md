# Summary
So the given work order was used for this phase. It ran doing what was required.

There were more changes after initial work order run due to some finds I found in my review when I read the manifest yaml.

Used Claude to generate report on what was achieved from the regular work order. Then in another web chat session asked Claude
what was missing from course README spec and generated report.

# Found out what was missing and used generated prompt to work on:
1. MatchOutcome: ACCEPTED, REJECTED, UNRESOLVED, CONFLICT, written on the wire exactly as those strings. Update AuthorshipRecord and every test that used the old values.
2. VerificationStatus: VERIFIED, PARTIALLY_SUPPORTED, UNSUPPORTED, CONFLICTING, written on the wire exactly as those strings.
3. ResearcherMetrics: replace the generic metrics list with named fields: researcherId, publicationCount, distinctCoauthorCount, totalCoauthorOccurrences, averageCoauthorsPerPaper, maximumCoauthorsOnOnePaper, maximumTeamWorkIds (the work IDs responsible for the maximum), weightedDegree, componentId (string), communityId (optional string), bridgeScore (optional), coreness (optional), and the window as start year and end year. Keep MetricValue only if something else uses it.
4. CoauthorEdge: add jointPublicationCount, firstCollaborationYear, lastCollaborationYear and representativeWorkIds (a capped, deterministic selection: earliest year, then lowest ID; the cap comes from configuration, default 5). The full supporting work list is not stored on the edge; state in your report how it will be stored and pointed to by edge ID.
5. The coauthor edge ID must be a hash of the canonical ordered researcher IDs, the graph window and the policy version. Add a policy version parameter, show the formula and a worked example, and test that the same pair in two windows gets different IDs and the same pair in both orders gets the same ID.
6. Add a chunk or profile ID: a hash of entity ID, source version, document type, ordinal when needed, and text hash. Show a worked example.
7. Graph model: add node types AuthorMention, TextChunk and DatasetSnapshot, and edge types RESOLVES_TO, DERIVED_FROM and SUPPORTED_BY. Name the coauthor edge type COAUTHORED_WITH on the wire. Add a properties map to GraphEdge so COAUTHORED_WITH can carry jointPublicationCount, firstCollaborationYear, lastCollaborationYear and a pointer to its supporting works.
8. AnswerClaim: add claimId and an optional uncertainty; keep confidence as an extra.
9. WorkRecord: add normalizedTitle, optional arxivId and optional abstractTextRef. EvidenceItem: add optional workId, optional sourceUri and optional chunkId.
10. Provenance: do not apply any change. Propose a slimmer per-record version that includes a source record pointer, with the full run manifest stored once by run ID, and list what would change.
11. SourceType: add a value for every dataset in the specification's table that the manifest includes or may include (arXiv, OpenCitations, Semantic Scholar), so a later dataset does not require another change to core.
12. MatchDecision: add the record and its codec, with a golden JSON file and tests. Include the specification fields (sourceId, targetId, features as a map of string to double, decision as MatchOutcome, confidence, reasonCodes, policyVersion, runId) and the fields the specification says every decision must preserve: rulesFired, an optional model or prompt version, and a timestamp. The timestamp must not feed into any ID or hash. Reuse the shared confidence validator, and add tests for a confidence outside 0 to 1, a missing run ID, and a CONFLICT decision that carries reason codes. Update the comment in Enums.scala that says the record is owned by entity-resolution. In your report, quote any other place in modules/core that says so, and quote the exact text in CLAUDE.md that conflicts. Do not edit CLAUDE.md.
13. List every remaining deviation from the specification in your report, including that authors are held as separate AuthorMention records.

Then:

1. ORCID: the exclusion was on the API terms, but the Public Data File is CC0, so license is not a blocker. Re-examine it with the real constraint. Quote the public data file terms and URL, state its size and how a bounded subset could be obtained (for example only the ORCID iDs that appear in the existing DBLP and OpenAlex samples), and say whether that is feasible without a full download. If feasible, add ORCID as a dataset: a bounded fetcher, a small sample, schema notes, tests and a full manifest entry. If it is not feasible, add arXiv or OpenCitations instead with the same deliverables and the license evidence. If you cannot verify a term, write "unverified".
2. Give dblp, openalex and crossref a schema version. Give every dataset its own retrieval command and owning agent. Record observed sizes where you have them.
3. Run the prefix statistics for the 32 MiB DBLP prefix and record in the manifest: counts by record type, the number of complete works, and the number of works with two or more authors. Do not estimate.
4. In the manifest limitations: the 32 MiB prefix and committed samples are smoke-test sizes; the prefix is biased toward the records that come first; list which sizes are estimates.
5. For every dataset, add a documentation URL, replace any "TBD-at-acquisition" integrity record with a real checksum where you have a file, and otherwise state exactly when it will be filled and by which script. Expand the ror limitations. ROR is not in the specification's dataset table: keep it only as an extra and mark it as outside the required portfolio. If you add a dataset whose source type does not exist in core, list the source type value needed in your report; do not edit modules/core.


## After fixing above - I pasted this from Claude to summarize what the repairs were
I ran the code-reviewer agent that gave the 'M' finds which gave REQUEST_CHANGES. The second review returned 
REQUEST_CHANGES (findings F1 to F10). The agents fixed them in a repair round. Then a third review returned REQUEST_CHANGES with 
minor findings (N1 to N6). A final polish round fixed N1 to N3. The fourth review returned APPROVE with one minor finding (N7).

Changes made because of the reviews:
- Decode errors in Wire.scala dropped the real cause. Fixed.
- Weak tests were tightened (F5), the build record now checks the script hash (F7), the ROR
  download guard got tests (N1), and the per-researcher and per-edge URIs got tests (N3).
- The manifest header and DTD URL labels were corrected (F2, N2).

Also during this phase:
- MatchDecision was first put in the wrong module. It was moved to modules/core, which needed
  amendment am-2 (CLAUDE.md, docs/agents.md, five agent files). I ratified am-2 and restarted
  Claude Code so new changes are looked into.
- The build-engineer fixed the version ledger scanner, which flagged timestamps as versions.
- The OpenAlex response contained a notice telling AI agents to POST an email. The agent treated
  it as untrusted data and recorded it in the manifest limitations.

## Test results (my own runs)
- sbt check: 319 tests passed, 0 failed (sbt-check-final.txt)
- dataset tests: 80 passed (dataset-tests-final.txt)
- I reproduced the coauthor edge ID myself with shasum -a 256 and it matched the test.
- Test counts: core 280 at the original run, 318 after repairs, 319 after polish. Dataset 47, 76, 80.
- Both test outputs were captured at 1:43 PM on Oct 29 and do not record which tree they ran on. Review 4 checked that no source file was newer than them, and I ran git status before committing.

## Evidence
Review reports: review-report-0.md (M1-M6, m1-m7), review-report.md (F1 to F10), review-report-1b.md (N1 to N6), 
review-report-2.md (Approved)

The last 3 reviews ran in the same Claude Code session; the reviewer agent started with fresh
context each time, and I read the report files myself.
The original agent-report.md is truncated and out of date (280 tests, says Wire.scala unchanged).
I am keeping it as it is and this file is the correction.

## Accepted risks
- ORCID is excluded because the Public Data File is about 237 GB (it is CC0, so license is not the
  problem). OpenCitations is used instead. I will ask the instructor.
- Hook filenames differ from the course table (same behavior). 
- The coauthor edge ID leaves out source evidence. Reasons are in the code comments.
- Minor review findings accepted, not fixed: F8, F10, N4, N5, N7.
- The samples contain real researcher names and ORCIDs. They are CC0 and I accept that.
- The DBLP DTD is not downloaded or checksummed yet. Phase 4 will do it.
- Raw data is local only and git-ignored. Tests that need it skip on a fresh clone.
- OpenAlex, Crossref, ROR and OpenCitations samples came from live API calls, so rerunning gives
  different data.
- docs/agents.md still says docs/agent-runs has no owner while README says the human owns it. This
  is why the validator warns. Fix later with a factory-engineer amendment.
- uv is not installed, so the aws-api, aws-docs, github and terraform MCP servers did not connect.
- No vulnerability scan has been run yet, and the EMR version check is still due.

# Manual Edits
No manual edits to code, fixtures or data. All of those came from prompts constructed from the course spec. Only the paperwork (human-gate.md, prompt.md, commit.txt) was written by hand.

## Accepted
Phase 3 is accepted. Any review details can be found in the review-report md files.


## Decisions made during this phase

1. **Spark dependency on entity-resolution retained.** The original reason (Spark reading MatchDecision through entity-resolution's codecs) no longer applies, because the record now lives in modules/core. It stays because Phase 6 consumes entity-resolution's accepted link tables, which may need that module's types. To be re-checked in Phase 6: if sparkAnalytics imports nothing from entityResolution, the build edge and the spark-engineer rule will be dropped by a build-engineer change.

2. **Provenance change accepted (M6).** The first Phase 3 instruction said not to change Provenance. Later, the run ID was changed to include a configuration hash, and Provenance gained a required configHash field (v2) so validation can recompute the run ID. I reviewed this and accept it as a consequence of the run ID decision.

3. **SUPPORTED_BY endpoint overlap kept.** SUPPORTED_BY now accepts researcher, venue and topic to work, which resemble AUTHORED, PUBLISHED_IN (reversed) and HAS_TOPIC. Decision: keep them. SUPPORTED_BY means evidence for a claim about the target; the structural edges remain authoritative for membership. This is documented for the Phase 7 storage work so the loader does not write the same fact two ways.

4. **Two validator warnings accepted.** The validator warns that docs/agent-runs/README.md and docs/agent-runs/phase-01.md have no owner. docs/agent-runs/** is intentionally human-owned, and the validator hard-codes those paths as unowned. phase-01.md does not exist; the folder layout is phase-NN/.

5. **samples-build.json.** datasets/build-records/samples-build.json records the git commit and a dirty flag at build time. It was written while Phase 3 was uncommitted, so it says dirty: true. It is committed once and not rebuilt unless the samples change.

6. **Amendment am-2 ratified.** On 2026-10-29 I ratified the correction of MatchDecision ownership (record, enum, decision ID and codec in modules/core owned by domain-engineer; policy, features, thresholds and LLM adjudication schema owned by entity-resolution-engineer) and of the manifest path (datasets/dataset-manifest.yaml, the specification's name). No agent's permissions changed. My prompt is saved as amendment-am2.md.

7. **Deviations from the specification accepted.**
  - Graph edge ID: the spec says to hash edge type, endpoints, policy version and source evidence. We leave out source evidence, because the spec's own coauthor-edge rule has none and evidence in the ID would break IDs whenever a supporting work is added. Documented in StableIds.scala; reviewed and accepted (review-report-1b.md item 8, review-report-2.md item 8).
  - Run ID: runId does not validate configHash or gitCommit (review m6). Not a spec departure; deferred to a later pass (see Deferred cleanups).

## Deferred cleanups (accepted, not blockers)
m3 to m7 from the review 0: ROR result count filed as observed, ROR fetcher MD5 optional for a full dump, the email test covering only four domains, runId input validation beyond the new checks, and a missing dblp justification. To be done with a later dataset-engineer or domain-engineer pass.

Clarification: m3 also covers the Crossref data-file DOI (10.13003/nggf-vt1j), which is not marked unverified in the manifest. m4 and N7 are the same issue (fetch_ror.py --expect-md5 optional for --full; the documented command always passes it). None of these affects a gate item. To be fixed in Phase 4: require --expect-md5 with --full, and mark the Crossref DOI unverified.

## Disclosures
- The original domain-engineer report was cut off by a safeguard stop. Several safeguard stops occurred during this phase.
- The follow-up runs were relayed through the orchestrator session.
- review-report-0.md is the orchestrator's relay of the first review, not the reviewer's own text. review-report.md, review-report-1b.md and review-report-2.md are the reviewer's own reports.

