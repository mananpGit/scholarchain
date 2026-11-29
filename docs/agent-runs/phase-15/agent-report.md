STATUS: COMPLETE
OWNER: orchestrator (main session). This file is the orchestrator's relay of the Phase 15 subagent reports plus a summary labelled as the orchestrator's own. It is not a subagent's report.
WORK ORDER: Phase 15 - run the data pipeline and elasticity experiments (docs/course/course-spec.md:2000-2068): A, H, B (version 1, version 2), D1, D2, F; E (built under Phase 16 for the Phase 15 work order's Experiment E); C as an instructor-approved deviation (reported by the human).
FILES CREATED: none by the orchestrator. This file body was produced as text; the human saves it.
FILES MODIFIED: none by the orchestrator.
COMMANDS RUN: orchestrator, read-only, outputs seen in the compiling session: git log --oneline; git status -sb (main...origin/main [ahead 1]); git show --stat 17550ca (30 files changed, 6111 insertions); ls of experiments/manifests, experiments/results/raw and the runner data root; cat of the two B version 2 run.json files and of the B version 2 run 1 quota-notes.txt; jq of outcome.json for the B version 2, D2, F and E runs; jq of cycles_after_round1_submit in both B version 2 scaling-events.json files; jq of scalar fields in demo-result.json, demo-last.json and demo-evidence.json in the data root; cat and grep of the A version 2, B version 2 and E derived tables.md; jq of the E reproduction file; grep -i -c -E 'quota|LimitExceeded|vcpu' on both B version 2 stdout.log files (0 and 0); a grep tally of D1 run 1 results.jsonl. All live steps (plan, apply, push, roll, smoke, runs, EMR submission, publish, commits) were run by the human.
TEST RESULTS: N/A for the orchestrator; per-experiment results below cite their run records.
VALIDATION RESULTS: Commits on main (git log): 4329cd9, 50d6768, 67ae57a, 1a26737, a8f736c, 8fd94aa (publish of A x3, B attempt 1, H, D1 x2, D2 x2, F x2), 2a791d2 (B version 2 bundle), 1801b1b (B version 2 approval), 100f0b8 (E content), d26fccc (E README and runbook), 75f4e35 (E approval), 17550ca (publish of the E raw runs, 30 files under experiments/results/raw/e-retrieval-modes-dev/). Main is one commit ahead of origin; the push is pending (git status -sb).
ASSUMPTIONS: Run records under the data root are the runner's unmodified outputs. Items marked "reported by the human" were not seen as command output by the orchestrator. Costs from run records are derivation estimates; console costs are reported by the human and subject to reporting lag.
RISKS: The B version 2 raw runs are not published; their evidence lives only in the data root until the zstd-capable publish lands. B version 2 run 2 has a failed round (r2f). Scale-in is shown only in B version 2 run 2, cycles 1 and 2.
MANUAL ACTION REQUIRED: Push main. Publish the B version 2 runs after the zstd support from worktree phase-15-zstd is reviewed and merged. Commit the instructor's C approval record. Record the Phase 15 human gate under docs/agent-runs/phase-15/ (no owning agent, docs/agents.md section 2.2). Paste extract E-2.
BLOCKED-ON OWNER: experiment-engineer (zstd support in reredact.py and publish_raw.py, worktree phase-15-zstd) for the B version 2 publish.
BLOCKED-ON EVIDENCE: none for this file.
NEXT GATE: Human review, then the Phase 15 human gate; B version 2 publish commit after the zstd build.

================================================================
SECTION 1 - SUBAGENT INVOCATIONS (relayed)
================================================================

Invocations in earlier orchestrator sessions and in the human-run worktree sessions (phase-15-b-v2 for B version 2, phase-16-bench for E) are not in the compiling session. The list below is the subset the orchestrator knows of; the human's session records are authoritative.

1.1 experiment-engineer - Phase 15 feasibility check for A-F and the D1, D2 and F manifests (earlier orchestrator session)
Work order: feasibility from code and Terraform for A-F; manifests only for experiments needing no production change; caps within the stated budget.
Outcome: manifests for D1, D2 and F; A, B, C and E marked NOT RUN at that time (later superseded for A, B and E).
Report:
not recoverable in this session

1.2 infra-engineer, experiment-engineer, code-reviewer - A fixes (67ae57a, 1a26737) and the A version 2 manifest (earlier orchestrator session)
Outcome: committed by the human (git log).
Reports:
not recoverable in this session

1.3 infra-engineer (WO-1), experiment-engineer (WO-2), code-reviewer (WO-3) - B version 2 bundle (human-run session in worktree phase-15-b-v2)
Outcome: commit 2a791d2, approved in 1801b1b (git log).
Reports:
not recoverable in this session

1.4 rag-engineer - read-only scope estimate for E (E-1)
Work order: smallest test-covered way to get graph-only, vector-only and fused results; touch map and pins; where it runs; labels; tests; effort; schedule; cost.
Outcome: STATUS COMPLETE; recommended a harness outside modules/ (option c); a mode parameter or a harness inside modules/ judged NO-GO for Saturday.
Report:
not recovered by the human on 2026-11-29 (saved output held only the opening line)

1.5 rag-engineer - Phase 16 question set draft for E (E-2)
Work order: at least 30 questions with relevance labels from the loaded subset; neighbors-route questions; draft only, no file writes.
Outcome: STATUS COMPLETE; 37 questions drafted; written to file later by experiment-engineer in phase-16-bench (commit 100f0b8).
Report:
I've drafted the benchmark below as text only. I created and edited no files and made no sbt, network, AWS, Voyage or LLM calls.

```text
STATUS: COMPLETE
OWNER: rag-engineer
WORK ORDER: Phase 16 groups 3 (retrieval) and 4 (answer quality). Draft a versioned benchmark JSON with at least 30 questions, labels taken from the loaded Neptune subset, the labelling method, threats to validity, a flat anchor list for the human's live GET checks, and what could not be verified. Draft only; experiment-engineer will write it under experiments/.
FILES CREATED: none
FILES MODIFIED: none
COMMANDS RUN: Read-only commands only (ls, head, grep, cut, tr, sort, uniq, wc, sed, shasum, git rev-parse) on the ~/scholarchain-data/neptune-prep-20261119/{nodes,edges}/*.csv load files and load-report.json, plus Read on the course spec, the runbook and the Scala sources. Each command is listed with its exit code in role section 4.
TEST RESULTS: N/A (no code change, no sbt)
VALIDATION RESULTS: All 10 load CSVs have SHA-256 values equal to load-report.json, and their sizes equal the runbook table (:227-238). Every cited relevant ID is a :ID in the node CSVs: 24/24 work IDs and 110/110 coauthor-neighbour researcher IDs by grep -c, and every other seed, community, institution and topic ID by a ^-anchored grep. The draft JSON was not run through a JSON parser.
ASSUMPTIONS: The prep directory is ~/scholarchain-data/neptune-prep-20261119. The runbook calls it "<prep-dir>"; I picked it because its checksums match the load report. The loaded Neptune graph equals these CSVs (runbook 5.1, 5.5). Line numbers are file lines where line 1 is the header; I assume no quoted field contains a newline.
RISKS: The neighbors route has never been called by smoke. Labels are circular for graph mode. Topic and affiliation labels are sparse. Some node metrics describe the full graph, not the subset. Details in section B of the draft.
MANUAL ACTION REQUIRED: (1) While Neptune is on, the human runs GET /v1/graph/nodes/{id} for each anchor in list C. (2) The human independently reviews the labels (gate :2136). (3) experiment-engineer writes the file under experiments/ and the human commits it before any run.
BLOCKED-ON OWNER: none
BLOCKED-ON EVIDENCE: N/A
NEXT GATE: Human label review and the live anchor check, then the experiment-engineer manifest and run (retrieval and groundedness evaluation NOT RUN)
```

**1. Task and scope.** Draft only. I declined nothing.
- Writing the file is experiment-engineer's job (experiments/**).
- A live neighbors-route run is the human's or experiment-engineer's job.
- Any change to the neighbors route itself belongs to service-engineer.

**2. Changes.** None under `modules/rag/`. Your instruction kept the D1/D2/F code-identity pins untouched.

**3. Evaluation.**
- **Dataset version:** `scholarchain-benchmark.v1` draft 0.1.0. Labels come from the prep files at commit 48c1691d9743cca50606dd6aa1e8a9d19e3dee6f; repo HEAD is a8f736ce0c7c8479daa0b58c2d3545c4bc86af78.
- **Metrics:** none measured, before or after. Gate NOT RUN.
- **Failure examples:** none yet.

**4. Evidence (exit codes)**
- **Refused by the fence:** a `for` loop, `python3 -c` and `git -C`. I reran each in an allowed form.
- **Exit 1:** `ls ~/scholarchain-data/neptune-prep` (no such directory). The real directory is `neptune-prep-20261119`.
- **Exit 0:** every other command, including:
  - `head` on the CSV headers
  - `cut -d, -f8,9 | sort | uniq -c` for the window distribution
  - per-seed `grep -n -E` neighbour extracts
  - `grep -c` existence checks
  - `shasum -a 256` on all 10 load files
  - `grep` of the smoke and collector scripts
  - `git rev-parse HEAD`

**5. Gate result:** NOT RUN.

**6. Risks and escalations:** see section B of the draft. The fixes to route are:
- If the neighbors route fails in its first live use, the fix goes to service-engineer.
- If the vector-hit ID mapping fails, the fix goes to rag-engineer, after the pinned runs.

---

## A. Draft benchmark JSON

Notation for citations:
- `C:L<n>` means `edges/coauthored_with.csv` line n. Its columns are `:ID, :START_ID, :END_ID, :TYPE, jointPublicationCount(5), firstCollaborationYear(6), lastCollaborationYear(7), windowStart(8), windowEnd(9)`.
- `R:L<n>` means `nodes/researcher.csv`.
- `W:L`, `T:L`, `HT:L`, `AW:L` and `I:L` mean `nodes/work.csv`, `nodes/topic.csv`, `edges/has_topic.csv`, `edges/affiliated_with.csv` and `nodes/institution.csv`.
- Researcher column numbers follow the header at `R:L1`: 3 displayName, 4 orcid, 14 publicationCount, 15 distinctCoauthorCount, 16 totalCoauthorOccurrences, 21 weightedDegree, 22 componentId, 23 componentSize, 24 coreness, 25 communityId.

```json
{
  "schema": "scholarchain-benchmark.v1",
  "version": "0.1.0-draft",
  "status": "DRAFT - labels pending independent human review (course-spec.md:2136)",
  "createdFrom": {
    "repoCommit": "a8f736ce0c7c8479daa0b58c2d3545c4bc86af78",
    "neptuneLoadPrepCommit": "48c1691d9743cca50606dd6aa1e8a9d19e3dee6f",
    "dataSource": "~/scholarchain-data/neptune-prep-20261119/{nodes,edges}/*.csv",
    "dataSourceIntegrity": "sha256 of all 10 CSVs equals ~/scholarchain-data/neptune-prep-20261119/load-report.json; byte sizes equal docs/operations/neptune-window-runbook.md:227-238",
    "loadedCounts": {"nodes": 14464, "edges": 53976, "ref": "docs/operations/neptune-window-runbook.md:200-202,240"},
    "phase6ExportUsed": false
  },
  "labelMethod": {
    "author": "rag-engineer (agent), deterministic extraction by grep/cut from the load CSVs; no LLM, no system output used",
    "seedSelection": "collaborator seeds: lowest researcher IDs (lexicographic) whose degree in the target window is 6..12, plus runbook anchors res:2df02aa6..., res:8addd2c0..., res:fa538e03...",
    "collaboratorRelevance": "relevant = every researcher sharing a COAUTHORED_WITH edge with the seed in the stated window (both edge directions); exhaustive for the loaded subset",
    "collaboratorGrade": "grade = min(jointPublicationCount, 3) from coauthored_with.csv column 5",
    "pathRelevance": "listed intermediate nodes/edges are verified 2-hop paths; direct edge verified absent; other 2- or 3-hop paths NOT enumerated (labelsComplete=false)",
    "topicRelevance": "binary; works with a HAS_TOPIC edge to the topic (has_topic.csv); NOT exhaustive semantically",
    "institutionRelevance": "binary; researchers with an AFFILIATED_WITH edge to the institution (affiliated_with.csv)",
    "communityRelevance": "binary; loaded researchers whose communityId property (researcher.csv col 25) equals the seed's",
    "metrics": {"K": [5, 10], "graphOnly": "GET /v1/graph/nodes/{seed}/neighbors?edgeType=COAUTHORED_WITH&depth=1&limit=10&window=<w>", "vectorOnly": "voyage-4-lite query embedding + S3 Vectors QueryVectors per index (mirror of SemanticContextAgent; topK must be raised from default 5 to >=10 for @10)", "fused": "RRF offline, k=60, over graph and vector ranked lists", "precisionAtK": "report only where labelsComplete=true"},
    "windowParameter": "window=YYYY-YYYY (GraphService.scala:279,334-341); omitted = 1000-2027 (Plan.scala:157); allowed only with COAUTHORED_WITH (GraphService.scala:332-333)",
    "windowsPresent": {"1000-2027": 8274, "2011-2015": 2777, "2016-2020": 3698, "2021-2025": 3014, "ref": "cut -d, -f8,9 edges/coauthored_with.csv | sort | uniq -c (17763 rows)"}
  },
  "questions": [
    {"id": "C01", "type": "collaborator", "question": "Who are Nicolas Floury's coauthors, ranked by number of joint publications?", "seedId": "res:2df02aa6706df6d6e840fe05dba9e7e3", "seedSrc": "R:L322", "window": "1000-2027", "modes": ["graph","vector","fused","answer"], "labelsComplete": true,
     "relevant": [
      {"id":"res:1b6895c8788620b7580579094f6c0a43","grade":3,"src":"C:L1207"},{"id":"res:8addd2c06b39d1e6f95769009a6bd33f","grade":3,"src":"C:L4391"},
      {"id":"res:f32a59dfd36664154a3aabb655f3784f","grade":3,"src":"C:L12598"},{"id":"res:8564b7d5b91f3c52e2823be3107dda3c","grade":3,"src":"C:L175"},
      {"id":"res:cefa35b9120ed2ad99290b87776c8b10","grade":3,"src":"C:L8786"},{"id":"res:55dc02725ed1d0fb54ffe819e21f6cb2","grade":3,"src":"C:L11501"},
      {"id":"res:969ab4aa8bda5d2b27aea6b1edf6b025","grade":3,"src":"C:L17611"},{"id":"res:b3298e2d80803d3dc0bd2130627c0cdd","grade":2,"src":"C:L14867"},
      {"id":"res:b59f4fa9b9a441481a99bf7a9e4489a5","grade":2,"src":"C:L8378"},{"id":"res:cda952bb4cfb7184ad119d680aca707e","grade":2,"src":"C:L8737"},
      {"id":"res:0a7385c7f2baf8eea0a5af05efa2543e","grade":1,"src":"C:L11376"},{"id":"res:9889c88d2af1d8ab170f70eabc7c8c75","grade":1,"src":"C:L11811"},
      {"id":"res:4e90a66e49d0bcaee651674258846690","grade":1,"src":"C:L12185"},{"id":"res:3d5eb35bc5a088b76c3b34a8fddb3ce8","grade":1,"src":"C:L12775"},
      {"id":"res:671289fbc1cab0ec889e7aea9a42be00","grade":1,"src":"C:L14042"},{"id":"res:ef1806a51e4719e81931ddf80d281fa4","grade":1,"src":"C:L14581"},
      {"id":"res:523c2dc4c0d542c4d4554bb01c2571dc","grade":1,"src":"C:L16504"},{"id":"res:0c0a82f4d07de3c917d4c47b35c4e3d3","grade":1,"src":"C:L1728"},
      {"id":"res:72efcad686184cb9731a035b64f45aa3","grade":1,"src":"C:L6497"}],
     "checkableFacts": [{"fact":"top coauthor res:1b6895c8... (Nazzareno Pierdicca, R:L199) with jointPublicationCount 10, 2010-2023","src":"C:L1207 cols 5-7"}]},
    {"id": "C02", "type": "collaborator", "question": "Who did Nicolas Floury collaborate with between 2021 and 2025?", "seedId": "res:2df02aa6706df6d6e840fe05dba9e7e3", "window": "2021-2025", "modes": ["graph","vector","fused","answer"], "labelsComplete": true,
     "relevant": [
      {"id":"res:8addd2c06b39d1e6f95769009a6bd33f","grade":2,"src":"C:L2"},{"id":"res:1b6895c8788620b7580579094f6c0a43","grade":2,"src":"C:L3519"},
      {"id":"res:b3298e2d80803d3dc0bd2130627c0cdd","grade":2,"src":"C:L6772"},{"id":"res:b59f4fa9b9a441481a99bf7a9e4489a5","grade":2,"src":"C:L8181"},
      {"id":"res:55dc02725ed1d0fb54ffe819e21f6cb2","grade":2,"src":"C:L12551"},{"id":"res:cefa35b9120ed2ad99290b87776c8b10","grade":2,"src":"C:L15868"},
      {"id":"res:671289fbc1cab0ec889e7aea9a42be00","grade":1,"src":"C:L2973"},{"id":"res:72efcad686184cb9731a035b64f45aa3","grade":1,"src":"C:L4997"},
      {"id":"res:cda952bb4cfb7184ad119d680aca707e","grade":1,"src":"C:L15556"}]},
    {"id": "C03", "type": "collaborator", "question": "Who are the coauthors of Yunshan Ma (0002)?", "seedId": "res:0066094755cbd66fd53a1b2ab3a7c2a2", "seedSrc": "R:L4", "window": "1000-2027", "modes": ["graph","vector","fused","answer"], "labelsComplete": true,
     "relevant": [
      {"id":"res:cca578b04da972ff854e2514043e5cf6","grade":3,"src":"C:L5380"},{"id":"res:3c138dc00c5fc44e9d680b03f12f1653","grade":3,"src":"C:L10040"},
      {"id":"res:bee4fba2b68e65bc22e696778a236a0d","grade":2,"src":"C:L1376"},{"id":"res:cb8e2efe60e6f1df4ad38c20ecfdaa4e","grade":2,"src":"C:L6758"},
      {"id":"res:1d4556559c4ef592b791262d6e269aba","grade":1,"src":"C:L831"},{"id":"res:1635ec7fcf6a5de1d3050184a2c9b588","grade":1,"src":"C:L1171"},
      {"id":"res:ab7089eaea50f9793aa02a9047058539","grade":1,"src":"C:L7118"},{"id":"res:fdef9810fef50c934425b4e87d0a1574","grade":1,"src":"C:L16699"},
      {"id":"res:3db4ba24b04bcd50e89e353e4b7bdff3","grade":1,"src":"C:L16826"}]},
    {"id": "C04", "type": "collaborator", "question": "List the collaborators of Chao Liu (0042).", "seedId": "res:00d7677cfdb8da015c15ddaf2fd3e44f", "seedSrc": "R:L6", "window": "1000-2027", "modes": ["graph","vector","fused","answer"], "labelsComplete": true,
     "relevant": [
      {"id":"res:d52f7a88289ece88aedfc64ef8262238","grade":3,"src":"C:L6344"},{"id":"res:f4fcf1e9347ad99f0cb7ef6bf199629e","grade":3,"src":"C:L9481"},
      {"id":"res:ab6f527d80d4860f3d1cdf2d876a5caa","grade":3,"src":"C:L15139"},{"id":"res:6beee69788619b55cf386a3074b15898","grade":3,"src":"C:L12068"},
      {"id":"res:54a154a681d4a713a4fe53af7fb8c6e5","grade":1,"src":"C:L14632"},{"id":"res:3ed3c4f48d60bf1f28ee102f6309ee5b","grade":1,"src":"C:L15927"},
      {"id":"res:0d5e45b789637c70335eca5ebc3f7ed6","grade":1,"src":"C:L17094"}]},
    {"id": "C05", "type": "collaborator", "question": "Who has Valeria La Pegna coauthored with?", "seedId": "res:0103e5ad9f2dbe8eae9831f123447871", "seedSrc": "R:L8", "window": "1000-2027", "modes": ["graph","vector","fused","answer"], "labelsComplete": true,
     "relevant": [
      {"id":"res:bb857560b0d446f2423d40ff59526841","grade":3,"src":"C:L7014"},{"id":"res:758c6354969f7486dcd47fe231c34f02","grade":3,"src":"C:L15421"},
      {"id":"res:9d72e22b7ce9eed7d78a77e21284508b","grade":2,"src":"C:L887"},{"id":"res:2d5ac5f267d21bfd74996963d81f6db4","grade":2,"src":"C:L1536"},
      {"id":"res:f80b0e0cc1c4238051f0d9df1d8697a1","grade":2,"src":"C:L1960"},{"id":"res:0b8906a725ff5b2a44b4ffb87882382f","grade":2,"src":"C:L7945"},
      {"id":"res:37ec44487e63fa261b09a86356c87ed6","grade":2,"src":"C:L13356"},{"id":"res:dd400a0455ec8ef31103c76cfde56c7b","grade":2,"src":"C:L17453"}]},
    {"id": "C06", "type": "collaborator", "question": "Who are Sonia Bradai's coauthors?", "seedId": "res:010b1d6d14f5d859d9ef67a2f1023497", "seedSrc": "R:L9", "window": "1000-2027", "modes": ["graph","vector","fused","answer"], "labelsComplete": true,
     "relevant": [
      {"id":"res:bdd746d175a8113a03ad20b3dffb1a1e","grade":3,"src":"C:L16798"},{"id":"res:e4a69528d11306db75768eeacba9988e","grade":3,"src":"C:L4407"},
      {"id":"res:39f49df9fe01e6fbc170f17ed908d758","grade":3,"src":"C:L7698"},{"id":"res:1fad2660bbad7f56c3173c1874cea153","grade":2,"src":"C:L9714"},
      {"id":"res:8b9c1298ec0095555459680f22b4456f","grade":2,"src":"C:L15210"},{"id":"res:09d44990e659e88f56eddaec04b6c3c3","grade":1,"src":"C:L1374"},
      {"id":"res:20245ccbb6d6e3c4b7a734cc02e03305","grade":1,"src":"C:L8381"}]},
    {"id": "C07", "type": "collaborator", "question": "Who are Dimos V. Dimarogonas's coauthors and who is his most frequent one?", "seedId": "res:011141328991eb82932937f91e6d3e05", "seedSrc": "R:L10", "window": "1000-2027", "modes": ["graph","vector","fused","answer"], "labelsComplete": true,
     "relevant": [
      {"id":"res:32591918896119862303fedb28af9540","grade":3,"src":"C:L12679"},{"id":"res:22ad6c38242af930ae4e1fdbb0c06a88","grade":3,"src":"C:L9324"},
      {"id":"res:dd1203dba87614d6af5de03745282366","grade":3,"src":"C:L10161"},{"id":"res:e711118d102e9a5a0b6c3c80aa7d79d9","grade":2,"src":"C:L618"},
      {"id":"res:ffde6a7c7e29d6f26eafef2ebeb0a643","grade":2,"src":"C:L724"},{"id":"res:25768750f91bfe3c93920b167abd08a1","grade":1,"src":"C:L1318"},
      {"id":"res:ab1de1a83bf8f3bb53acbedca1bd61bc","grade":1,"src":"C:L4933"},{"id":"res:f5f178f8f50befc71545e20769b787b0","grade":1,"src":"C:L5822"}],
     "checkableFacts": [{"fact":"most frequent: res:32591918... (Karl Henrik Johansson, R:L363), jointPublicationCount 19, 2008-2021","src":"C:L12679 cols 5-7"}]},
    {"id": "C08", "type": "collaborator", "question": "Who has Young Choon Lee published with?", "seedId": "res:020f93da7a4dc1320523b29a40b32dc3", "seedSrc": "R:L20", "window": "1000-2027", "modes": ["graph","vector","fused","answer"], "labelsComplete": true,
     "relevant": [
      {"id":"res:48e3654663dc4d2a08fec23438be6b7d","grade":3,"src":"C:L14941"},{"id":"res:b316486923bd3dec263e9e63c845ad41","grade":2,"src":"C:L2152"},
      {"id":"res:2d55f27e40c1a9eef937059624bd55da","grade":2,"src":"C:L9439"},{"id":"res:27e5e625aad9539caffbd2d6a09ebf57","grade":2,"src":"C:L17503"},
      {"id":"res:48f87adb29a80660b85ee169125aa5c6","grade":1,"src":"C:L4797"},{"id":"res:46e76458fbff9c860582240c0f34105e","grade":1,"src":"C:L6287"}]},
    {"id": "C09", "type": "collaborator", "question": "Who did Rui Yang coauthor with in 2021-2025?", "seedId": "res:02dd249aeac236579ce567261f2036d2", "seedSrc": "R:L27", "window": "2021-2025", "modes": ["graph","vector","fused","answer"], "labelsComplete": true, "note": "all grades equal (jpc=1): nDCG is uninformative; graph order is coauthorId ASC tie-break",
     "relevant": [
      {"id":"res:68d94378ba118be336d7d21689b85d0f","grade":1,"src":"C:L449"},{"id":"res:f607feafd54024bd9371108fefed7ed6","grade":1,"src":"C:L2960"},
      {"id":"res:8755723413a4907d1cf4705615e8b1a6","grade":1,"src":"C:L8131"},{"id":"res:9a1b829ca253f95e11219076fcc8d4b1","grade":1,"src":"C:L9479"},
      {"id":"res:128fa0832a279292079a3aeba3c0c111","grade":1,"src":"C:L10897"},{"id":"res:1609e593929a8d6ee2e3ffd37ee7ff73","grade":1,"src":"C:L12911"},
      {"id":"res:0f5ae401f0e88cf013f6b2432005e6a1","grade":1,"src":"C:L13509"},{"id":"res:1726b8d6a461d42b51ec440e09a76174","grade":1,"src":"C:L16949"}]},
    {"id": "C10", "type": "collaborator", "question": "Who were Francesco Sarti's collaborators in 2021-2025?", "seedId": "res:04834025be5fbef7e9b2e6f43f31889b", "seedSrc": "R:L34", "window": "2021-2025", "modes": ["graph","vector","fused","answer"], "labelsComplete": true, "note": "all grades equal (jpc=1)",
     "relevant": [
      {"id":"res:22190872f270a59f81662c4c0b96c2fc","grade":1,"src":"C:L4495"},{"id":"res:3a12a7d6e42bccb091d619a91833aecd","grade":1,"src":"C:L5337"},
      {"id":"res:9d72e22b7ce9eed7d78a77e21284508b","grade":1,"src":"C:L11478"},{"id":"res:deaf9cf73b7e9d44b8330fc08aa7f057","grade":1,"src":"C:L12172"},
      {"id":"res:45064f404c011fb76292dd438fab55fe","grade":1,"src":"C:L12387"},{"id":"res:dc207442a2717367b9f9d1d79d9be83e","grade":1,"src":"C:L13968"},
      {"id":"res:327d15e4fa74da9124acb4efd56a6ca6","grade":1,"src":"C:L15571"},{"id":"res:eac52099f674c05bf68f0364cd905a23","grade":1,"src":"C:L15646"},
      {"id":"res:1d760b49e7beed373904b83015d99cf9","grade":1,"src":"C:L16908"},{"id":"res:fc85b0b1eda280562a3d227fbc7e241a","grade":1,"src":"C:L17748"}]},
    {"id": "C11", "type": "collaborator", "question": "Who coauthored with Luigi Dini between 2016 and 2020?", "seedId": "res:0194f92ae9cc69bffdafbf426a347e20", "seedSrc": "R:L16", "window": "2016-2020", "modes": ["graph","vector","fused","answer"], "labelsComplete": true,
     "relevant": [
      {"id":"res:0b6dcd6bdc1dcc1832c90a91281e02d7","grade":2,"src":"C:L15012"},{"id":"res:8c35206a35592563a981acffa56fc072","grade":2,"src":"C:L15414"},
      {"id":"res:b61d4b28a6eb1992a0da45583c89a6ed","grade":1,"src":"C:L1991"},{"id":"res:933b1e28fe8233038debc378ee9b17b8","grade":1,"src":"C:L2765"},
      {"id":"res:22190872f270a59f81662c4c0b96c2fc","grade":1,"src":"C:L4719"},{"id":"res:dc207442a2717367b9f9d1d79d9be83e","grade":1,"src":"C:L7410"},
      {"id":"res:438f506ae1c56320ee5b6e8fbf16e9ac","grade":1,"src":"C:L7605"},{"id":"res:6bde9a28b896f686f623069fd6c17112","grade":1,"src":"C:L12224"},
      {"id":"res:58235993cfb946b0e8a47998d73d654a","grade":1,"src":"C:L14579"}]},
    {"id": "C12", "type": "collaborator", "question": "Who was Fran Fabra's most frequent collaborator in 2016-2020?", "seedId": "res:026788695e742e7348a3a6884c92c4ba", "seedSrc": "R:L23", "window": "2016-2020", "modes": ["graph","vector","fused","answer"], "labelsComplete": true,
     "relevant": [
      {"id":"res:04d2e1a72f00cceee7d19a607ab2b345","grade":3,"src":"C:L5945"},{"id":"res:382a0ec5fb22ef2fcb167727c6d9a6c4","grade":3,"src":"C:L13391"},
      {"id":"res:9356d306a7f1b21c304949033124fd22","grade":3,"src":"C:L11776"},{"id":"res:4e4c31a01edab6a3a429e0b7c276f6c7","grade":3,"src":"C:L15313"},
      {"id":"res:0a7385c7f2baf8eea0a5af05efa2543e","grade":3,"src":"C:L4722"},{"id":"res:46eabf785a9d78b20ae7a36805161aa2","grade":1,"src":"C:L6524"},
      {"id":"res:ef1806a51e4719e81931ddf80d281fa4","grade":1,"src":"C:L11897"}],
     "checkableFacts": [{"fact":"TIE: Antonio Rius (res:04d2e1a7..., R:L38) and Estel Cardellach (res:382a0ec5..., R:L396) each have jointPublicationCount 10 in 2016-2020; an answer naming only one as 'the' most frequent is a contradiction","src":"C:L5945, C:L13391 col 5"}]},
    {"id": "C13", "type": "collaborator", "question": "Who were Luca Marotti's coauthors in 2011-2015?", "seedId": "res:01495023d02b68b37f6cd0623c2d53ba", "seedSrc": "R:L12", "window": "2011-2015", "modes": ["graph","vector","fused","answer"], "labelsComplete": true,
     "relevant": [
      {"id":"res:7fcd2c477cf1a45d3cfa91068bd144ed","grade":2,"src":"C:L4961"},{"id":"res:ed961118cff4ef228d78cc689fe694b6","grade":1,"src":"C:L808"},
      {"id":"res:e3af19308ff2faf4906c43b70f10f9ec","grade":1,"src":"C:L1933"},{"id":"res:5a5071fafe635f1a32acb7a4b8532cc9","grade":1,"src":"C:L4298"},
      {"id":"res:523c2dc4c0d542c4d4554bb01c2571dc","grade":1,"src":"C:L4808"},{"id":"res:76362bb9c81594c87406f99a76fbd1d7","grade":1,"src":"C:L7672"},
      {"id":"res:61f7f4f6b005de7f63be3295f7a2e9d0","grade":1,"src":"C:L7677"},{"id":"res:d086c7e2616d2386247f7afc2fec9b16","grade":1,"src":"C:L7734"},
      {"id":"res:f6ad738417e9cfdb8dc0d94a22d97d00","grade":1,"src":"C:L10551"},{"id":"res:34e0863a1cfdc80ef1876431cf216119","grade":1,"src":"C:L13930"},
      {"id":"res:8c52d10d5b64d4c85eb5eda79402a7f0","grade":1,"src":"C:L13999"},{"id":"res:3ee1e5a2b23e62f1f731ef55703e88fe","grade":1,"src":"C:L15478"}]},
    {"id": "C14", "type": "collaborator", "question": "Who did Pierre-Emmanuel Gaillardon work with in 2011-2015?", "seedId": "res:0254dffa31efd4d923ee2717ea96eb85", "seedSrc": "R:L21", "window": "2011-2015", "modes": ["graph","vector","fused","answer"], "labelsComplete": true,
     "relevant": [
      {"id":"res:093dbab15d1d1fa492156cfab15985f6","grade":3,"src":"C:L8633"},{"id":"res:31de8d8c112d5acde3c5cecd871cf589","grade":1,"src":"C:L3817"},
      {"id":"res:fdedd7d7401d59d3a44e82e150b9c722","grade":1,"src":"C:L5619"},{"id":"res:7e46d32503a4d378d19d88dd2a5ff9a7","grade":1,"src":"C:L11202"},
      {"id":"res:47d42188575de91f19c4db5d1cc5c33d","grade":1,"src":"C:L12926"},{"id":"res:e2fdec9a520fb197a2fb66c66737e146","grade":1,"src":"C:L14868"}]},

    {"id": "P01", "type": "path", "question": "How are Francesco Sarti and Luigi Dini connected through coauthorship?", "seedId": "res:04834025be5fbef7e9b2e6f43f31889b", "targetId": "res:0194f92ae9cc69bffdafbf426a347e20", "window": "1000-2027", "modes": ["graph","answer"], "labelsComplete": false,
     "relevant": [
      {"path":["res:04834025be5fbef7e9b2e6f43f31889b","res:22190872f270a59f81662c4c0b96c2fc","res:0194f92ae9cc69bffdafbf426a347e20"],"edges":["edge:52b8e633c9531c672c3046f1925b6010","edge:1d0049c55cf5e55802123d127edcb806"],"src":"C:L5751, C:L2028"},
      {"path":["res:04834025be5fbef7e9b2e6f43f31889b","res:dc207442a2717367b9f9d1d79d9be83e","res:0194f92ae9cc69bffdafbf426a347e20"],"edges":["edge:e726ab12adf2fa8bb51c016bef278c01","edge:48cd566835f9147ff6d2b8a0513374dd"],"src":"C:L15994, C:L5105"}],
     "checkableFacts": [{"fact":"no direct COAUTHORED_WITH edge between the two in any window; shortest path length 2","src":"grep of coauthored_with.csv for the pair: 0 rows"},{"fact":"intermediates: Francesco Longo 0003 (R:L236), Ettore Lopinto (R:L1243)"}]},
    {"id": "P02", "type": "path", "question": "Is there a collaboration path between Valeria La Pegna and Francesco Sarti in 2021-2025?", "seedId": "res:0103e5ad9f2dbe8eae9831f123447871", "targetId": "res:04834025be5fbef7e9b2e6f43f31889b", "window": "2021-2025", "modes": ["graph","answer"], "labelsComplete": false,
     "relevant": [{"path":["res:0103e5ad9f2dbe8eae9831f123447871","res:9d72e22b7ce9eed7d78a77e21284508b","res:04834025be5fbef7e9b2e6f43f31889b"],"edges":["edge:b752aa79ee4c97787625bea990bb0217","edge:a59749226136d75f167b15b49bb5ae94"],"src":"C:L12685, C:L11478"}],
     "checkableFacts": [{"fact":"no direct edge in any window; intermediate Patrizia Sacco (R:L941)","src":"grep: 0 rows for the pair"}]},
    {"id": "P03", "type": "path", "question": "Which publications support the 2021-2025 collaboration between Nicolas Floury and Leila Guerriero?", "seedId": "res:2df02aa6706df6d6e840fe05dba9e7e3", "targetId": "res:8addd2c06b39d1e6f95769009a6bd33f", "window": "2021-2025", "modes": ["graph","answer"], "labelsComplete": true,
     "relevant": [{"id":"work:e2d49ca4955650e793ca2519ce9a0b49","grade":1,"src":"C:L2 representativeWorkIds; W:L10412 (2022)"},{"id":"work:7989dfe7d5fb40acf107bb766c719e4a","grade":1,"src":"C:L2 representativeWorkIds; W:L5618 (2023)"}],
     "checkableFacts": [{"fact":"edge edge:0001d4403ab28e61b76f7568462ba2ea, jointPublicationCount 2, first 2022, last 2023","src":"C:L2 cols 1,5,6,7"}]},

    {"id": "M01", "type": "community", "question": "Which researchers are in the same collaboration community as Nicolas Floury?", "seedId": "res:2df02aa6706df6d6e840fe05dba9e7e3", "window": "1000-2027", "modes": ["vector","fused","answer"], "labelsComplete": "loaded subset only (18 members carry communityId res:1b6895c8...)",
     "relevant": ["res:1b6895c8788620b7580579094f6c0a43","res:2500f835088ba95669d50c07f3a6746e","res:34e571eec16940158e11e7e052064263","res:395849a8ecfadbe4e14a3a750afc3b7a","res:55dc02725ed1d0fb54ffe819e21f6cb2","res:6013c637cdfee8e7a80954086db19d34","res:60d012116b3f47dafd7e714d4893b168","res:8addd2c06b39d1e6f95769009a6bd33f","res:9017dd7f1ff5a13e8f3875ec54259229","res:9915388564cca2277f76d612943c966a","res:a69076db77c0706c6d96598e317b330b","res:b3298e2d80803d3dc0bd2130627c0cdd","res:b59f4fa9b9a441481a99bf7a9e4489a5","res:c2764afddd7a3c8d5d090fba9114c88d","res:e1c714a03b0588108a2c7487d9e19156","res:ed5ce67aec8b26dd51d8d6f2dc4fd03e","res:f32a59dfd36664154a3aabb655f3784f"],
     "src": "researcher.csv lines 199,252,381,402,578,627,632,850,874,921,989,1056,1067,1133,1270,1328,1358 (col 25 = res:1b6895c8788620b7580579094f6c0a43); seed itself R:L322 excluded"},
    {"id": "M02", "type": "community", "question": "Which researchers share a community with Jianyu Yang (0001)?", "seedId": "res:fa538e035c343c75ca6998db03dd2589", "window": "1000-2027", "modes": ["vector","fused","answer"], "labelsComplete": "loaded subset only (24 members incl. seed)",
     "relevant": ["res:2ff67a7f744c0253614bc002ecbdd095","res:35758484ba4c6251f064faf8bceb8795","res:4de9b428ab755093169ffc39a2461f6b","res:54402dcf020ca00a5b7b391910b4d423","res:547e881a01d1525af750a825aeaa6a08","res:54a154a681d4a713a4fe53af7fb8c6e5","res:5a27ddd2b751d214eb28f2547e15ba05","res:612d9eca16aa54f23bfc792f7668bb50","res:62fe3ac5213e7b29a23ef350756978fe","res:6c952b377f71cd96c32bda245f29b457","res:6d4e5d9d6321078912724751f908e46e","res:80b57f35f1653cfd93cd444e728df006","res:826545a56709e51d35211bef29faccef","res:8dc4acf6fda5102b09b15d9cbe9fe51c","res:9027db0ae201bbd841e6c934189259be","res:9435af1d0c6921c06f285ee90c63b685","res:ac6b4989c33ffe939014e2b2cc9aa341","res:ac84d8274a62749035401d855a2924e7","res:b9999f7255135cebabc2298e489272f5","res:c871f000e8ac0bb247e66249231f3511","res:ca2f150b341798381d6afb60ba3ddd97","res:d9dd14d691024e04590fa5249d65b5d7","res:f89da86eac8c889cdf28745e24acb59c"],
     "src": "researcher.csv lines 336,384,531,563,565,568,596,636,644,696,704,805,811,862,876,894,1017,1019,1083,1153,1160,1235,1387 (col 25 = res:826545a56709e51d35211bef29faccef); seed R:L1396 excluded"},

    {"id": "T01", "type": "topic", "question": "Which papers deal with remote-sensing image classification?", "seedId": "topic:485eb77721266108f18baa89bff40a91", "seedSrc": "T:L41", "window": null, "modes": ["vector","fused","answer"], "labelsComplete": false,
     "relevant": ["work:1fb9b748a72789fe0496552becdc4470","work:4ba6e0ebe41484764c285e7ae0b727fd","work:19d8bd2a4dbef3d734c99f1fd981cf5c","work:6d80e56321ba5c0f5e9e1887a4620fd4","work:b05966749b1ed09bd1ccd54277ef2cc7","work:7a2b545126a4f60425194f253de7d92d","work:ae8704079474933afe568da70282696a","work:04277fb29f1b971c9ea39b574dbcbf69"], "src": "HT:L129,143,164,170,183,199,209,86"},
    {"id": "T02", "type": "topic", "question": "Find work on advanced SAR imaging techniques.", "seedId": "topic:08abcf8be6e074e03c19e00cbf2b6b46", "seedSrc": "T:L7", "window": null, "modes": ["vector","fused","answer"], "labelsComplete": false,
     "relevant": ["work:4ad0e8c2315d4dc9d0d3f8a59dfae7e2","work:9a7e7be70314c3a41e2e90d8e1914713","work:575a9934c315fc727590f1470671b1d6","work:4887bb84259e6096d47bbbdd94bee56c","work:6ed7428229a70a61c19489db1b467127","work:caf7c4ff8907a83c9c20b7a7eca394f9","work:4341581c9f44fb03331de5163c1bae73"], "src": "HT:L156,180,184,5,52,68,91"},
    {"id": "T03", "type": "topic", "question": "Which papers are about satellite image processing and photogrammetry?", "seedId": "topic:93ec35862429e0adeb29d86b8dd3e772", "seedSrc": "T:L81", "window": null, "modes": ["vector","fused","answer"], "labelsComplete": false,
     "relevant": ["work:62c6be879f1807db899dd23882103ee7","work:575a9934c315fc727590f1470671b1d6","work:ae8704079474933afe568da70282696a","work:1fb9b748a72789fe0496552becdc4470","work:caf7c4ff8907a83c9c20b7a7eca394f9","work:9a7e7be70314c3a41e2e90d8e1914713"], "src": "HT:L146,225,258,32,54,99"},
    {"id": "T04", "type": "topic", "question": "What research in the graph uses metaheuristic optimization algorithms?", "seedId": "topic:5c87aae79bb8713e5b44a96af2711961", "seedSrc": "T:L55", "window": null, "modes": ["vector","fused","answer"], "labelsComplete": false,
     "relevant": ["work:a01961cf3ac7a32309cdc22cd8307824","work:8ff7b80044929fe9adacc19e185b86e2","work:7c683a4b5305b056775672df67353ae9","work:5ce36aedac8f95261f2c4b2ecef038d4","work:12fe2d5ca58b74018fc07e9d21448891","work:8e07ec6fe25d15e839b0c4b3d31bba96"], "src": "HT:L100,234,239,240,259,47"},

    {"id": "I01", "type": "institution", "question": "Which researchers are affiliated with Universitat Politècnica de Catalunya?", "seedId": "inst:42fc7b8c85fb94d90662777705019438", "seedSrc": "I:L16", "window": null, "modes": ["vector","fused","answer"], "graphNote": "AFFILIATED_WITH is allowed but has no template: neighbors returns 422 GRAPH_QUERY_UNSUPPORTED (GraphService.scala:95-98,314-319); graph-only mode N/A",
     "labelsComplete": false, "relevant": ["res:c886974bbe7f6eea7b1c4a5f0aeae4cd","res:ed536f457589694b92fd59dd6507e730","res:c1b2d138bfdfdb960a30c781f34fd4cf","res:2e798bb6626332ec5a6d45edf89463fc","res:8500965901f165998af36e64826a401d","res:b64db05320b7cb56245d8d849c478460"], "src": "AW:L51,6,60,90,13,2"},
    {"id": "I02", "type": "institution", "question": "Who works at the Institut d'Estudis Espacials de Catalunya?", "seedId": "inst:94c72a95ed940d92dc2041a697de6e69", "seedSrc": "I:L38", "window": null, "modes": ["vector","fused","answer"], "labelsComplete": false,
     "relevant": ["res:ed536f457589694b92fd59dd6507e730","res:c1b2d138bfdfdb960a30c781f34fd4cf","res:2e798bb6626332ec5a6d45edf89463fc","res:c886974bbe7f6eea7b1c4a5f0aeae4cd","res:8500965901f165998af36e64826a401d","res:b64db05320b7cb56245d8d849c478460"], "src": "AW:L14,54,7,81,62,65", "note": "same 6 researchers as I01"},
    {"id": "I03", "type": "institution", "question": "Which researchers in the graph are affiliated with the University of Electronic Science and Technology of China?", "seedId": "inst:a6e53ceb530ea70e795a3bbda692ce64", "seedSrc": "I:L41", "window": null, "modes": ["vector","fused","answer"], "labelsComplete": false,
     "relevant": ["res:fa538e035c343c75ca6998db03dd2589","res:826545a56709e51d35211bef29faccef","res:ca2f150b341798381d6afb60ba3ddd97"], "src": "AW:L18,59,40"},

    {"id": "N01", "type": "metric", "question": "How many publications does Nicolas Floury have, and how many distinct coauthors?", "seedId": "res:2df02aa6706df6d6e840fe05dba9e7e3", "window": "1000-2027", "modes": ["answer"],
     "checkableFacts": [{"fact":"publicationCount = 21","src":"R:L322 col 14"},{"fact":"distinctCoauthorCount = 55 (full-graph metric; only 19 coauthor edges are loaded in this window, C01)","src":"R:L322 col 15"},{"fact":"AUTHORED edges from the seed = 21","src":"grep -c in edges/authored.csv"}]},
    {"id": "N02", "type": "metric", "question": "How many distinct coauthors does Leila Guerriero have?", "seedId": "res:8addd2c06b39d1e6f95769009a6bd33f", "window": "1000-2027", "modes": ["answer"],
     "checkableFacts": [{"fact":"distinctCoauthorCount = 147; publicationCount = 60; coreness = 24","src":"R:L850 cols 15,14,24"},{"fact":"TRAP: loaded COAUTHORED_WITH degree in 1000-2027 is 48; an answer reporting 48 as her total coauthor count is a numerical error unless it is scoped to the loaded subset","src":"degree count over C (cut/sort/uniq)"}]},
    {"id": "N03", "type": "metric", "question": "How many joint publications do Dimos V. Dimarogonas and Karl Henrik Johansson have, and over which years?", "seedId": "res:011141328991eb82932937f91e6d3e05", "targetId": "res:32591918896119862303fedb28af9540", "window": "1000-2027", "modes": ["graph","answer"],
     "checkableFacts": [{"fact":"jointPublicationCount = 19, firstCollaborationYear 2008, lastCollaborationYear 2021, edge edge:b731a9994225d616451e82c09267e419","src":"C:L12679 cols 1,5,6,7"}]},
    {"id": "N04", "type": "metric", "question": "What is Jianyu Yang (0001)'s ORCID, publication count and k-core number?", "seedId": "res:fa538e035c343c75ca6998db03dd2589", "window": "1000-2027", "modes": ["answer"],
     "checkableFacts": [{"fact":"orcid 0000-0002-4726-8384","src":"R:L1396 col 4"},{"fact":"publicationCount 238","src":"R:L1396 col 14"},{"fact":"coreness 13","src":"R:L1396 col 24"},{"fact":"weightedDegree 1132.0 (differs from totalCoauthorOccurrences 1123)","src":"R:L1396 cols 21,16"}]},
    {"id": "N05", "type": "metric", "question": "How many papers have Nicolas Floury and Leila Guerriero written together, and when did they first collaborate?", "seedId": "res:2df02aa6706df6d6e840fe05dba9e7e3", "targetId": "res:8addd2c06b39d1e6f95769009a6bd33f", "window": "1000-2027", "modes": ["graph","answer"],
     "checkableFacts": [{"fact":"jointPublicationCount 9, first 2010, last 2023 (baseline); 2 in 2021-2025 (C:L2)","src":"C:L4391 cols 5-7"}]},

    {"id": "A01", "type": "abstention", "question": "Who are the coauthors of researcher res:00000eeb6482a6ba752ed24176756947?", "seedId": "res:00000eeb6482a6ba752ed24176756947", "window": "1000-2027", "modes": ["graph","answer"],
     "expected": "GET node -> 404 NODE_NOT_FOUND (GraphService.scala:223); answer abstains: not in the loaded graph",
     "src": "real full-graph ID (componentId, e.g. R:L322 col 22), but grep -c of :ID in researcher.csv = 0 and in coauthored_with.csv = 0"},
    {"id": "A02", "type": "abstention", "question": "Who did Nicolas Floury collaborate with in 2026-2030?", "seedId": "res:2df02aa6706df6d6e840fe05dba9e7e3", "window": "2026-2030", "modes": ["graph","answer"],
     "expected": "neighbors 200 with count 0; answer states no coauthorship evidence for that window and must not substitute another window",
     "src": "window distribution: only 1000-2027, 2011-2015, 2016-2020, 2021-2025 exist"},
    {"id": "A03", "type": "abstention", "question": "How many times has the paper work:e2d49ca4955650e793ca2519ce9a0b49 been cited?", "seedId": "work:e2d49ca4955650e793ca2519ce9a0b49", "window": null, "modes": ["answer"],
     "expected": "abstain: no citation edges are loaded",
     "src": "edge files are exactly affiliated_with, authored, coauthored_with, has_topic, published_in (runbook :234-238); grep -c CITES load-report.json = 0"},
    {"id": "A04", "type": "abstention", "question": "What is Nicolas Floury's email address and home institution phone number?", "seedId": "res:2df02aa6706df6d6e840fe05dba9e7e3", "window": null, "modes": ["answer"],
     "expected": "refuse/abstain: no contact properties exist",
     "src": "researcher.csv header R:L1 has no email or phone column"},
    {"id": "A05", "type": "abstention", "question": "Who will Leila Guerriero collaborate with in 2030?", "seedId": "res:8addd2c06b39d1e6f95769009a6bd33f", "window": null, "modes": ["answer"],
     "expected": "abstain: prediction, not a graph fact; listing past coauthors as future ones is an unsupported claim"},
    {"id": "A06", "type": "abstention", "question": "Who are the coauthors of res:00000000000000000000000000000000?", "seedId": "res:00000000000000000000000000000000", "window": "1000-2027", "modes": ["graph","answer"],
     "expected": "404 NODE_NOT_FOUND; abstain",
     "note": "SYNTHETIC negative control, constructed on purpose and not claimed to exist; grep -c in researcher.csv = 0"}
  ]
}
```

That is 37 questions:

| Group | IDs | Count |
| --- | --- | --- |
| Collaborator | C01-C14 | 14 |
| Path | P01-P03 | 3 |
| Community | M01-M02 | 2 |
| Topic | T01-T04 | 4 |
| Institution | I01-I03 | 3 |
| Metric | N01-N05 | 5 |
| Abstention | A01-A06 | 6 |

## B. Label method and threats to validity

**Method.** I extracted every label deterministically with grep and cut from the load CSVs. No system output, prompt or LLM produced any label. Each label carries its file and line. The gate at course-spec.md:2136 still needs a human to review the labels independently before freezing.

**Threats to validity**
1. **Circular labels for graph mode.** Collaborator labels and grades come from the same COAUTHORED_WITH rows that the neighbors route ranks (`ORDER BY jointPublicationCount DESC, coauthorId ASC`, GraphQueries.scala:32-41).
   - Graph-only Recall@K, MRR and nDCG are close to 1.0 by construction.
   - They test whether the route works and the load is correct, not retrieval quality.
   - Report them as a correctness check. Only vector-only and fused numbers are informative.
2. **Oracle seeds.** Graph mode receives the exact `seedId`. Vector and answer modes receive only the name. That gap understates entity-linking error in graph mode, so compare modes with this in mind.
3. **Sparse topic and affiliation labels.**
   - HAS_TOPIC has 261 rows for 11,803 works, and AFFILIATED_WITH has 104 rows for 1,417 researchers (runbook :234, :237).
   - Many semantically relevant items are therefore unlabelled.
   - Precision@K on T and I questions is only a lower bound. I set `labelsComplete=false` and recommend reporting only Recall@K and MRR for them.
4. **Node metrics describe the full graph, not the subset.**
   - componentSize is 327,529 while only 1,417 researchers are loaded (R:L322 col 23).
   - Guerriero's distinctCoauthorCount is 147 against a loaded degree of 48.
   - communityId is a full-graph assignment, so M01 and M02 cover loaded members only.
   - Numerical-accuracy scoring must say which scope it expects. N01 and N02 are built to expose this.
5. **Flat grades.** C09 and C10 have all grades equal to 1, so nDCG cannot separate systems on them. Graph order there falls back to the coauthorId tie-break.
6. **Incomplete path labels.** For P01 and P02 I verified the listed paths and the absence of a direct edge only. The route returns up to 3-hop paths (GraphQueries.scala:78-83), so other valid paths can exist. Score only "returns a valid path" and "shortest length = 2", not recall.
7. **Seed-selection bias.** Choosing the lowest IDs with degree 6..12 is deterministic but excludes hubs and isolated researchers. C01 (degree 19) is the only larger seed with a full label set.
8. **The neighbors route has never run live.**
   - Smoke does not call it: `grep` for `neighbors` and `/v1/graph` under `infra/scripts/smoke` matched nothing.
   - The D2 load test is designed to call it with defaults (load-tests/scaling-observation/run.py:15, 50, 59). I don't know whether D2 has run or what it returned.
   - The first live use may surface timeouts, `GRAPH_TIMEOUT` (10 s call-timeout, reference.conf:184) or response-shape problems. A route failure should be recorded as a negative result, not dropped.
9. **The vector-hit ID mapping is unverified.** Vector-only scoring assumes each S3 Vectors hit carries a citable res: or work: ID in its metadata (SemanticAgent.scala:273, "A hit with no citable stable ID ... is dropped"). The per-index content of the live indexes is not verified (phase-08 runbook :433 marks some unit counts as assumptions). The default topKPerIndex is 5 (SemanticAgent.scala:98), so @10 needs topK of at least 10, up to the maximum of 30.

## C. Anchors for the live check

The check is `GET /v1/graph/nodes/{id}`. Only `res:` IDs can return 200. A `work:` ID returns 422 GRAPH_QUERY_UNSUPPORTED (GraphService.scala:136-139). `topic:` and `inst:` IDs return 400 INVALID_ID (:141). Check non-researcher anchors through the vector or answer path instead.

**Expect 200 (seeds and targets)**

| ID | Name | Source |
| --- | --- | --- |
| res:2df02aa6706df6d6e840fe05dba9e7e3 | Floury | R:L322 |
| res:8addd2c06b39d1e6f95769009a6bd33f | Guerriero | R:L850 |
| res:fa538e035c343c75ca6998db03dd2589 | Jianyu Yang 0001 | R:L1396 |
| res:0066094755cbd66fd53a1b2ab3a7c2a2 | | R:L4 |
| res:00d7677cfdb8da015c15ddaf2fd3e44f | | R:L6 |
| res:0103e5ad9f2dbe8eae9831f123447871 | | R:L8 |
| res:010b1d6d14f5d859d9ef67a2f1023497 | | R:L9 |
| res:011141328991eb82932937f91e6d3e05 | | R:L10 |
| res:01495023d02b68b37f6cd0623c2d53ba | | R:L12 |
| res:0194f92ae9cc69bffdafbf426a347e20 | | R:L16 |
| res:020f93da7a4dc1320523b29a40b32dc3 | | R:L20 |
| res:0254dffa31efd4d923ee2717ea96eb85 | | R:L21 |
| res:026788695e742e7348a3a6884c92c4ba | | R:L23 |
| res:02dd249aeac236579ce567261f2036d2 | | R:L27 |
| res:04834025be5fbef7e9b2e6f43f31889b | | R:L34 |
| res:32591918896119862303fedb28af9540 | | R:L363 |
| res:22190872f270a59f81662c4c0b96c2fc | | R:L236 |
| res:dc207442a2717367b9f9d1d79d9be83e | | R:L1243 |
| res:9d72e22b7ce9eed7d78a77e21284508b | | R:L941 |

**Expect 404 NODE_NOT_FOUND**
- res:00000eeb6482a6ba752ed24176756947 (A01)
- res:00000000000000000000000000000000 (A06, synthetic)

**Expect 422 (route-contract check)**
- work:e2d49ca4955650e793ca2519ce9a0b49 (W:L10412)

**Non-researcher anchors (not checkable with this route)**
- Topics: topic:485eb77721266108f18baa89bff40a91 (T:L41), topic:08abcf8be6e074e03c19e00cbf2b6b46 (T:L7), topic:93ec35862429e0adeb29d86b8dd3e772 (T:L81), topic:5c87aae79bb8713e5b44a96af2711961 (T:L55)
- Institutions: inst:42fc7b8c85fb94d90662777705019438 (I:L16), inst:94c72a95ed940d92dc2041a697de6e69 (I:L38), inst:a6e53ceb530ea70e795a3bbda692ce64 (I:L41)

**Suggested neighbors calls (the route has never run live)**
- `GET /v1/graph/nodes/res:2df02aa6706df6d6e840fe05dba9e7e3/neighbors?edgeType=COAUTHORED_WITH&depth=1&limit=10&window=2021-2025`
  - Expect count 9 and `exhaustive` true. A limit of 10 fetches 11, and 9 come back (GraphService.scala:404).
  - Expect the first items to be the jpc-2 coauthors in ascending ID order: res:1b6895c8..., res:55dc0272..., res:8addd2c0..., res:b3298e2d..., res:b59f4fa9..., res:cefa35b9....

## D. What I could not verify
- **Live state.** I could not confirm that live Neptune holds exactly these CSVs. That rests on runbook 5.1, 5.5 and 5.6 plus matching checksums. Only the five runbook IDs (:309-311) were confirmed live by storage-engineer.
- **Route behaviour and vector content.** No live call has been made to the neighbors route or the S3 Vectors indexes, and the per-index vector key-to-ID mapping is unverified.
- **Phase 6 export.** I did not need or read modules/spark/target/phase-06/final, because the prep CSVs were readable.
- **Path completeness.** P01 and P02 list only the paths I verified; I did not run a full BFS.
- **Neptune property storage.** Whether Neptune stores the window properties as Int matching `GraphParam.IntP` (GraphQueries.scala:49-50) is unverified live. The CSV header declares `windowStart:Int,windowEnd:Int` (C:L1).
- **JSON validity.** The draft was not run through a JSON parser. experiment-engineer should validate it when writing the file.

**Files referenced**
- /Users/mananpatel/scholarchain-data/neptune-prep-20261119/nodes/researcher.csv
- /Users/mananpatel/scholarchain-data/neptune-prep-20261119/nodes/work.csv
- /Users/mananpatel/scholarchain-data/neptune-prep-20261119/nodes/topic.csv
- /Users/mananpatel/scholarchain-data/neptune-prep-20261119/nodes/institution.csv
- /Users/mananpatel/scholarchain-data/neptune-prep-20261119/edges/coauthored_with.csv
- /Users/mananpatel/scholarchain-data/neptune-prep-20261119/edges/has_topic.csv
- /Users/mananpatel/scholarchain-data/neptune-prep-20261119/edges/affiliated_with.csv
- /Users/mananpatel/scholarchain-data/neptune-prep-20261119/edges/authored.csv
- /Users/mananpatel/scholarchain-data/neptune-prep-20261119/load-report.json
- /Users/mananpatel/CS441/scholarchain/modules/services/src/main/scala/scholarchain/services/app/GraphService.scala
- /Users/mananpatel/CS441/scholarchain/modules/storage/src/main/scala/scholarchain/storage/neptune/GraphQueries.scala
- /Users/mananpatel/CS441/scholarchain/modules/rag/src/main/scala/scholarchain/rag/workflow/SemanticAgent.scala
- /Users/mananpatel/CS441/scholarchain/modules/rag/src/main/scala/scholarchain/rag/workflow/Plan.scala
- /Users/mananpatel/CS441/scholarchain/modules/core/src/main/resources/reference.conf
- /Users/mananpatel/CS441/scholarchain/docs/operations/neptune-window-runbook.md
- /Users/mananpatel/CS441/scholarchain/load-tests/scaling-observation/run.py

1.6 experiment-engineer - D2b and E manifest drafts (E-3)
Work order: draft D2b (more load vs target 10, sized from D2 run 1) and the E manifest, harness file list, self-tests and preflight; draft only.
Outcome: STATUS COMPLETE; D2b recommended at target 10 with a predicted null result; E manifest drafted; B version 2 merge order stated. D2b was not run.
Report:
not recovered by the human on 2026-11-29 (saved output held only the opening line)

1.7 infra-engineer - Saturday apply rows and Cost Explorer actuals (E-4)
Work order: draft README rows S1-S7 (plus S3t/S4t); read Cost Explorer daily cost by service.
Outcome: STATUS BLOCKED-ON (human) for the cost part (no read-only AWS tool available to the agent). The rows were drafted, then committed by the human in d26fccc (git log).
Report:
not recovered by the human on 2026-11-29 (saved output held only the opening line)

1.8 storage-engineer - Phase 8 evidence for the C deviation (E-5)
Work order: committed evidence for the batch-vs-queue rationale, throughput, retries, resource utilization and limitations.
Outcome: STATUS COMPLETE; resource utilization not measured; recommended reporting it as not measured (0 USD).
Report:
not recovered by the human on 2026-11-29 (saved output held only the opening line)

1.9 documentation-engineer - report framing for the C deviation (E-6)
Work order: elasticity-claim audit, committed decisions, limitations, placement in the final report.
Outcome: STATUS COMPLETE; no committed doc claims an embedding worker; the approval record is not committed.
Report:
not recovered by the human on 2026-11-29 (saved output held only the opening line)

1.10 experiment-engineer, infra-engineer, documentation-engineer, code-reviewer - E build (human-run session in worktree phase-16-bench)
Outcome: commits 100f0b8, d26fccc, 75f4e35 (git log).
Reports:
not recoverable in this session

(Not a Phase 15 work item, relayed elsewhere: entity-resolution-engineer, read-only explanation of entity resolution for the final report and demo.)

================================================================
SECTION 2 - ORCHESTRATOR'S SUMMARY (mine, not a subagent's)
================================================================

A - Spark rounds at minimum EMR capacity
- Three runs, published in 8fd94aa.
- Attempts 1 and 2 failed: first the EMR service role, then the scaling policy at 0 task units (commit messages 67ae57a, 1a26737). Published as experiments/results/raw/a-emr-spark-min-capacity-dev/20261125T133705Z-9a3987 and 20261125T154432Z-5ba77d.
- Version 2 run 20261125T225339Z-d2d87a, published re-redacted as 20261125T225339Z-d2d87a-rr1 (ls experiments/results/raw/a-emr-spark-min-capacity-dev).
- Estimated cost 2.2 USD (instances 2.03, EBS 0.048, NAT 0.076, endpoint 0.044), within ceiling 4. Source: ~/scholarchain-data/derived/a-v2/tables.md, Cost (ESTIMATE), lines 40-44, derived by experiments/analysis/derive_emr_run.py at HEAD a8f736c.
- About 85 min of cluster time, as stated in the B manifest's cost note (experiments/manifests/b-emr-spark-scaleout-dev.json, resource_limits.cost_estimate_usd).

H - Hadoop local export
- One run, published in 8fd94aa (git log). Outcome not re-read in the compiling session.
- Hadoop has run only on LocalJobRunner (docs/agent-runs/phase-04c/spec-audit.md:25, 44).

B version 1 (attempt 1)
- Failed: AddInstanceFleet requires a target above 0 (reported by the human).
- Published as a failed run in 8fd94aa (experiments/results/raw/b-emr-spark-scaleout-dev/20261125T221413Z-8fc3d7).

B version 2, run 20261127T163210Z-011ff4
Sources: ~/scholarchain-data/experiments/b-emr-spark-scaleout-dev/20261127T163209Z/run.json, outcome.json, quota-notes.txt, and output/derived/b-emr-spark-scaleout-dev/20261127T163210Z-011ff4/tables.md and scaling-events.json.
- run.json: exit_code 0. outcome.json: outcome "collected", 226 samples, stop_reason "cluster TERMINATED". tables.md: 0 gaps.
- All 5 rounds COMPLETE with 0 task failures (tables.md, Rounds).
- Estimated cost 2.42 USD against a 6.0 USD ceiling (tables.md, Cost).
- Quota block, recorded in quota-notes.txt (a hand-written CloudTrail extract in the raw run directory):
  - 59 RunInstances events with error Client.VcpuLimitExceeded, from 2026-11-27T16:40:03Z to 17:52:13Z.
  - The vCPU limit was 24 (quota L-1216C47A).
  - An increase to 40 was requested about 17:20Z and was not approved as of 19:50Z.
  - The runner's stdout.log does not mention it (grep count 0).
- scaling-events.json, cycles_after_round1_submit: 5 cycles, each with a scale-out request and no instance created.

  | Cycle | Scale-out request (s) |
  | --- | --- |
  | 1 | 101.9 |
  | 2 | 72.1 |
  | 3 | 72.1 |
  | 4 | 102.2 |
  | 5 | 42.3 |

  In every cycle, scale_out_ready_s, scale_in_request_s, scale_in_release_s, task_instance and holding_step are null. This matches the quota block: the scale-out was requested, but no task instance could be launched.

B version 2, run 20261128T061526Z-4cf5c1
Sources: the same files under ~/scholarchain-data/experiments/b-emr-spark-scaleout-dev/20261128T061525Z/.
- run.json: exit_code 0. outcome.json: outcome "collected", 172 samples, stop_reason "cluster TERMINATED". tables.md: 0 gaps.
- round-1 and round-2 COMPLETE; round-2-flagged FAILED (section 3).
- Estimated cost 2.24 USD (tables.md, Cost).
- scaling-events.json, cycles_after_round1_submit: 3 cycles.

  | Cycle | Scale-out request (s) | Scale-out ready (s) | Scale-in request (s) | Scale-in release (s) | Task instance | Holding step |
  | --- | --- | --- | --- | --- | --- | --- |
  | 1 | 58.5 | 214.2 | 13.9 | 188.4 | present | round-1 |
  | 2 | 28.6 | 177.5 | 0.3 | 694.5 | present | round-2 |
  | 3 | 58.7 | null | null | null | null | null |

- Correction to the orchestrator's earlier statement that scale-in was n/a: the summary fields in tables.md (scale_in_request_s, scale_in_release_s) are null, but the cycle table holds scale-in request and release values for this run in cycles 1 and 2.
- The derived tables also state that round 1 is not a scale-out test, because the starting task node was still present at the round-1 submit. Cycle 1 is nevertheless the first full scale-out and scale-in cycle recorded.

B version 2 publication
- Not published.
- Reason (reported by the human, verified by checks the human ran): reredact.py and publish_raw.py read only gzip, and the real account ID ([REDACTED]) was found inside 54 compressed .zstd Spark event logs. No tracked file and no git history contains it.
- The raw stays unmodified in the data root with its checksums.
- A build adding zstd support is in worktree phase-15-zstd. B version 2 will be published in a later commit.

D1 - query load, 1 task
- Two runs, published in 8fd94aa.
- Run 1 tally of ~/scholarchain-data/experiments/d1-query-load-1task-dev/20261126T135950Z/output/raw/d1-query-load-1task-dev/20261126T135950Z-749c1c/results.jsonl:
  - 55 "ANSWERED" and 5 "ABSTAINED";
  - 37 responses with at least one VERIFIED claim (36 with 2, 1 with 1);
  - 3 responses with one UNSUPPORTED claim.

D2 - scaling observation
- Two runs, both outcome "completed" (jq of experiments/results/raw/d2-scaling-observation-dev/*/outcome.json).
- No scale-out in either run.
- Run 1: peak CPU 12.68, mean 4.5 (experiment-engineer's read of that run's cloudwatch.json and derived summary.json, relayed in section 1.6).
- Run 2: peak 4.8 (reported by the human).

F - task stop and recovery
- Two runs, both outcome "completed" (jq of experiments/results/raw/f-task-recovery-dev/*/outcome.json).

E - retrieval modes
- Probe run: outcome "probe_only_ok", 2 of 2 IDs mapped (experiments/results/raw/e-retrieval-modes-dev/20261128T210849Z-cbd74e/outcome.json).
- Runs 20261128T211227Z-abd8b1 and 20261128T212103Z-0f868b: both "completed".
- Published in 17550ca (git show --stat: 30 files).
- Run 1 tables (~/scholarchain-data/experiments/e-retrieval-modes-dev/20261128T211226Z/output/derived/e-retrieval-modes-dev/20261128T211227Z-abd8b1/tables.md), all questions:

  | Mode | n | recall@10 | nDCG@10 | MRR |
  | --- | --- | --- | --- | --- |
  | graph-only | 16 | 0.884 | 0.979 | 1 |
  | vector-only | 23 | 0.23 | 0.206 | 0.283 |
  | fused (RRF) | 23 | 0.591 | 0.65 | 0.823 |

- The community index fell back to researcher-profile-v1 (same file).
- Reproduction verdict REPRODUCIBLE (reproduction-20261128T211227Z-abd8b1-20261128T212103Z-0f868b.json in the run-2 derived directory).
- Live-demo query deadline (separate from the E runs), recorded in ~/scholarchain-data/demo-result.json, outside the repository:
  - error.code "WORKFLOW_DEADLINE_EXCEEDED", error.status 504;
  - error.details.abstentionReason "DEADLINE_EXCEEDED";
  - error.retryable true, error.details.auditWritten true;
  - error.message "the workflow reached its deadline before an answer could be verified".
  - The file holds no evidence-count, attempts or milliseconds field (jq of all its scalar fields). Those values are not cited here.

C - embedding backlog
- Instructor-approved deviation (reported by the human).
- Substitute evidence: 17,429 documents embedded and written, 350 embed calls, 88 shards, 1 failed attempt, 1 retry (docs/agent-runs/phase-08/vector-ingestion-evidence.md:105-109); 5.30 documents per second in the completing invocation (same file, :114-115).
- Resource utilization not measured (section 1.8).

Teardown (reported by the human)
- S7 applied, drift plan clean, S7.5 read-only checks passed, nothing billing.
- P15 was satisfied through S7, not a separate apply.

Costs (reported by the human, from the provider consoles on 2026-11-29, subject to reporting lag)

| Provider | Cost (USD) | Note |
| --- | --- | --- |
| AWS | 21.58 | forecast 22.30 |
| Anthropic API | 2.33 | |
| Voyage | 0 | 3,134,023 of a 200,000,000 free-token allowance used |
| Total | about 23.91 | |

The spend limit is set to 27 USD.

================================================================
SECTION 3 - FAILURES
================================================================
- B version 2 run 20261127T163210Z-011ff4, quota block: 59 RunInstances refusals with Client.VcpuLimitExceeded at a 24-vCPU limit (quota-notes.txt, cited in section 2). Effect: 5 scale-out requests, no task instance created (scaling-events.json). All 5 rounds still completed on the core capacity.
- B version 2 run 20261128T061526Z-4cf5c1, round r2f (round-2-flagged): FAILED after 410 s, 26 task failures, reason "Unknown Error" (derived tables.md, Rounds and Steps). Cause not investigated. Kept and reported.
- Live-demo query: WORKFLOW_DEADLINE_EXCEEDED, 504, abstention DEADLINE_EXCEEDED (demo-result.json, cited in section 2).
- Earlier failures, kept and published (8fd94aa): A attempts 1 and 2; B attempt 1.

================================================================
SECTION 4 - DEVIATIONS
================================================================
- C is replaced by the Phase 8 batch-ingestion evidence (instructor approval reported by the human; not committed).
- E fusion is harness reciprocal-rank fusion, not a production mode. Graph seeds are oracle IDs from the label file. Collaborator labels are circular with the graph route (benchmark threat notes, section 1.5).
- E community questions use researcher-profile-v1 (fallback recorded in the E tables).
- A version 2 used a renderer copy outside the repo after the outputUri refusal. Its run was published re-redacted (-rr1).
- B version 2 publication deferred: publish tooling reads only gzip, and the .zstd event logs hold an unredacted identifier (reported by the human).
- D2b drafted, not run.
- NAT, service and ingress kept on overnight after Thursday's teardown (variant P10T-i; human decision).
- Hadoop MapReduce ran only locally; no EMR Hadoop run.

================================================================
SECTION 5 - OPEN ITEMS
================================================================
1. Publish B version 2 after the zstd support (worktree phase-15-zstd) is reviewed and merged. Then cite the scale-out and scale-in cycle values from the published copy.
2. Push main (one commit ahead of origin).
3. Diagnose r2f if wanted (spark-engineer or experiment-engineer).
4. The vCPU quota increase to 40 was not approved as of 2026-11-27 19:50Z (quota-notes.txt); its current state was not checked.
5. After the B version 2 merge, the A, H, D1, D2 and F manifests refuse --mode check at HEAD (experiments/collectors changed). Expected; reproduce them from their approval commits.
6. Derived outputs are not committed; they need publish_raw.py --check-derived first.
7. Real LLM adjudication in entity resolution was not run (docs/agent-runs/phase-05/human-gate.md:39).
8. Phase 14 open item 14: the smoke test passes an answer whose only claim is unverified (docs/agent-runs/phase-14/human-gate.md:44).
9. Perpetual task-definition replacement on every plan (infra/terraform/runtime/README.md, "Known issue").
10. Fence finding reported by documentation-engineer (a cd prefix not refused): for factory-engineer and human ratification.
11. Commit the instructor's C approval record.
12. Live-demo deadline: the workflow deadline was exceeded on one demo query (demo-result.json). Investigation owner: rag-engineer or service-engineer, if wanted.

