STATUS: COMPLETE
  OWNER: documentation-engineer
  WORK ORDER: Human-authorised edit to reports/final-report.md section 26 only. Add the author's reasons, cited as "Author's decision, Phase 17" and kept apart from Project record citations. Replace the matching
  "rationale not recorded" entries, keeping existing project-record and course-requirement text. Update the "What it does not explain" paragraph and the Status column.
  FILES CREATED: none
  FILES MODIFIED: /Users/mananpatel/CS441/scholarchain/reports/final-report.md (section 26 only, lines 274-315; the Appendix now starts at line 317)
  COMMANDS RUN: sed -n 225p infra/terraform/runtime/variables.tf (exit 0; shows `variable "enable_pipeline_orchestration" {`); sed -n 24p docs/agent-runs/phase-15/human-gate.md (exit 0; shows "Voyage 0 USD
  (3,134,023 tokens used, 196,865,977 remaining of a 200,000,000 free allowance, inferred)"); grep -n over reports/final-report.md (exit 0); ls infra/terraform/runtime/variables.tf (exit 0)
  TEST RESULTS: N/A (documentation only)
  VALIDATION RESULTS: Manual link check, no tool: the one new link target, infra/terraform/runtime/variables.tf, exists. The GATE15 link was already checked. Sections 1-25, the Appendix, and all other files are
  unchanged.
  ASSUMPTIONS: (1) The human's combined reason for Hadoop, EMR, and Spark ("batch blocking and graph-analysis stages (Phases 4 and 6)") is fitted per row: Hadoop gets blocking (Phase 4), Spark gets graph analysis
  (Phase 6), and EMR gets both plus "EMR provides the managed clusters for them". (2) For claude-sonnet-5-5 and us-east-2, the author's own wording says "no further reason recorded", so those rows keep "rationale
  not recorded" beyond the approval or decision.
  RISKS: Sections 11, 12, 13, and 23 still say "rationale not recorded" for ECS Fargate and the two models. They were not edited, as instructed. The new section 26 paragraph says that those sections predate the
  author's reasons and that the table is the authoritative per-technology record.
  MANUAL ACTION REQUIRED: Human decides whether sections 13 and 23 should later be aligned with section 26 (a separate authorisation).
  BLOCKED-ON OWNER: none
  BLOCKED-ON EVIDENCE: none
  NEXT GATE: code-reviewer re-review, then the human Phase 17 gate
  ## Changed lines in section 26, before and after

  **Line 274 (intro, end of the paragraph)**
  - Before: "...so that their numbers and order are unchanged. Two kinds of reason are kept apart:"
  - After: "...so that their numbers and order are unchanged. Three kinds of reason are kept apart:"

  **Line 277 (bullet added)**
  - After: "- **Author's decision, Phase 17**: a reason the human author gave in Phase 17 for this report. It is the author's statement and is not recorded elsewhere in the repository."

  **Line 280 (first sentence)**
  - Before: "Where no project record gives a reason, the cell says "rationale not recorded"."
  - After: "Where neither a project record nor the author gives a reason, the cell says "rationale not recorded"."

  **Line 282 (table header)**
  - Before: "| Technology | Project-recorded rationale with citation | ..."
  - After: "| Technology | Project-recorded rationale with citation (and, marked separately, the author's decision, Phase 17) | ..."

  **Line 284 (Hadoop MapReduce)**
  - Before: "rationale not recorded for choosing it. Recorded decision on where it runs: ..."
  - After: "**Author's decision, Phase 17:** required by the course specification for the batch blocking stage (Phase 4). Project record: no other reason for choosing it. Recorded decision on where it runs: ..."
  - The rest of the row is unchanged.

  **Line 285 (Amazon EMR)**
  - Before: "rationale not recorded. Recorded operating decision: "EMR (Phase 15): approved per run" (...)"
  - After: "**Author's decision, Phase 17:** required by the course specification for the batch blocking and graph-analysis stages (Phases 4 and 6); EMR provides the managed clusters for them. Project record:
  recorded operating decision: "EMR (Phase 15): approved per run" (...)"

  **Line 286 (Apache Spark)**
  - Before: "rationale not recorded"
  - After: "**Author's decision, Phase 17:** required by the course specification for the graph-analysis stage (Phase 6). Project record: no other reason recorded."

  **Line 287 (Amazon Neptune)**
  - Before: "...Reason for choosing Neptune over another graph store: rationale not recorded."
  - After: "...Project record: no reason for choosing Neptune over another graph store. **Author's decision, Phase 17:** relationship traversal for collaborator paths."

  **Line 288 (Amazon DynamoDB)**
  - Before: "...Reason for choosing DynamoDB: rationale not recorded."
  - After: "...Project record: no reason for choosing DynamoDB. **Author's decision, Phase 17:** key-value state and audit records."

  **Line 289 (Amazon S3)**
  - Before: "...Reason for choosing S3: rationale not recorded."
  - After: "...Project record: no reason for choosing S3. **Author's decision, Phase 17:** durable dataset and output storage."

  **Line 290 (Amazon S3 Vectors)**
  - Before: "...Reason for choosing S3 Vectors: rationale not recorded."
  - After: "...Project record: no reason for choosing S3 Vectors. **Author's decision, Phase 17:** managed vector search without running a search cluster (see the recorded OpenSearch reasons in the OpenSearch
  row)."

  **Line 293 (Amazon ECS Fargate)**
  - Before: "rationale not recorded. Recorded decision on its *shape*: ..."
  - After: "**Author's decision, Phase 17:** serverless containers, so no cluster or node management, and a task role per service. Project record: recorded decision on its *shape*: ..."
  - The rest of the row is unchanged.

  **Line 295 (AWS Step Functions and SQS)**
  - Rationale cell, before: "rationale not recorded. Defined behind the gate `enable_pipeline_orchestration` (runtime README line 17)."
  - Rationale cell, after: "Project record: defined in Terraform behind the gate `enable_pipeline_orchestration` (infra/terraform/runtime/variables.tf line 225; runtime README line 17). **Author's decision, Phase
  17:** to orchestrate the bounded batch pipeline (state machine) with a work queue and a dead-letter queue."
  - Status, before: "Defined; starting it is human-only (docs/agents.md section 4)"
  - Status, after: "Defined; starting it is human-only (docs/agents.md section 4). No record shows them applied in any window (author's statement)."

  **Line 296 (Terraform)**
  - Before: "rationale not recorded. CLAUDE.md line 50 states a rule (...), not a reason."
  - After: "**Author's decision, Phase 17:** infrastructure as code with human-reviewed plans (am-4), so every apply is reproducible and reviewable. Project record: CLAUDE.md line 50 states a rule (...), not a
  reason."

  **Line 297 (Docker image and Amazon ECR)**
  - Before: "rationale not recorded for the products. Recorded reason for pinning: ..."
  - After: "**Author's decision, Phase 17:** container images pinned by digest, so deployments are reproducible. Project record: recorded reason for pinning: ..."

  **Line 298 (Scala 3 and sbt)**
  - Before: "rationale not recorded. CLAUDE.md line 56 states the convention, not a reason."
  - After: "**Author's decision, Phase 17:** one JVM language across Hadoop, Spark and the services, with a single build and a module-boundary check. Project record: CLAUDE.md line 56 states the convention, not a
  reason."

  **Line 301 (generation model `claude-sonnet-5-5`)**
  - Before: "rationale not recorded. Recorded **approval**, not a reason: "the professor approved Voyage and the Anthropic API" (GATE08 line 24)"
  - After: "Project record: recorded **approval**, not a reason: "the professor approved Voyage and the Anthropic API" (GATE08 line 24). **Author's decision, Phase 17:** instructor-approved Anthropic API (GATE08
  line 24); no further reason recorded. Beyond the approval: rationale not recorded."

  **Line 302 (embedding model `voyage-4-lite`)**
  - Before: "rationale not recorded. Same approval, not a reason (GATE08 line 24). 1024 dimensions, cosine (...)."
  - After: "Project record: the same approval, not a reason (GATE08 line 24). **Author's decision, Phase 17:** instructor-approved (GATE08 line 24); usage stayed inside the free tier: 3,134,023 tokens of a
  200,000,000 allowance, 0 USD, per GATE15 line 24, which marks the allowance as "inferred". 1024 dimensions, cosine (...)."

  **Line 303 (AWS Secrets Manager)**
  - Before: "rationale not recorded. CLAUDE.md line 45 states a rule."
  - After: "**Author's decision, Phase 17:** API keys stay out of code, environment files and the repository. Project record: CLAUDE.md line 45 states a rule."

  **Line 304 (Region us-east-2)**
  - Before: "rationale not recorded. The record says only "human decision: us-east-2" (infra/terraform/storage/variables.tf line 2)."
  - After: "Project record: "human decision: us-east-2" (infra/terraform/storage/variables.tf line 2). **Author's decision, Phase 17:** human decision (storage/variables.tf line 2); no further reason recorded.
  Beyond the decision itself: rationale not recorded."

  **Lines 308-315 (paragraph replaced)**
  - Before: "**What it does not explain.** For most products the only recorded basis is the course's required technology stack (SPEC lines 409-431). The project record holds no reason for Hadoop MapReduce, EMR,
  Spark, Terraform, Scala 3 and sbt, uPickle and MUnit, Step Functions and SQS, Docker and ECR as products, Secrets Manager, ECS Fargate, the generation model, the embedding model, or the Region. For the two
  models, the record holds the instructor's approval, which is not a reason. SPEC line 2890 is therefore only partly met (sections 13 and 23), and a rationale from the human is pending."
  - After: "**What it does not explain, and the author's reasons.** For most products the only repository-recorded basis is the course's required technology stack (SPEC lines 409-431). The repository records no
  reason for Hadoop MapReduce, EMR, Spark, Terraform, Scala 3 and sbt, uPickle and MUnit, Step Functions and SQS, Docker and ECR as products, Secrets Manager, ECS Fargate, the generation model, the embedding
  model, or the Region. It also records no reason for choosing Neptune, DynamoDB, S3, or S3 Vectors as products. In Phase 17 the author gave reasons for most of these, marked "Author's decision, Phase 17" in the
  table. They are the author's statements and are not recorded elsewhere in the repository.
    What still has no reason:
    - uPickle and MUnit: rationale not recorded.
    - The generation model `claude-sonnet-5-5`: only the instructor's approval is recorded, which is not a reason. Beyond it, rationale not recorded.
    - The Region us-east-2: only "human decision" is recorded. Beyond it, rationale not recorded.

    Sections 13 and 23 were written before the author's reasons were added, and they were not changed. The authoritative per-technology record is this table."

  **Unchanged in section 26:** the OpenSearch, DuckDB, API Gateway, and Claude Code subagents and hooks rows, the "What the record explains" paragraph, and every course-requirement cell.

  ## Still "rationale not recorded" in section 26
  - uPickle (JSON) and MUnit (tests): no reason at all.
  - Generation model `claude-sonnet-5-5`: no reason beyond the instructor's approval.
  - Region us-east-2: no reason beyond "human decision".

  ## New citations used in this edit
  - infra/terraform/runtime/variables.tf line 225 (verified).
  - docs/agent-runs/phase-15/human-gate.md line 24 (verified: 3,134,023 tokens, 200,000,000 allowance, 0 USD, "inferred").
  - docs/agent-runs/phase-08/human-gate.md line 24 (verified earlier).
  - infra/terraform/storage/variables.tf line 2 (verified earlier).
  - The am-4 reference is already in the report (section 5).

  ## Gate result
  PASS for the link check and evidence review. Command replay: NOT RUN, because no commands were documented in this edit.