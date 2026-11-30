STATUS: COMPLETE
  OWNER: code-reviewer
  WORK ORDER: Final read-only pass, time-boxed. Scope: reports/final-report.md lines 5, 36, 52, 124, 138, 159, 167, 189, 248 and section 26 (lines 272-315), plus docs/demo-script.md lines 74 and 86.
  FILES CREATED: none
  FILES MODIFIED: none
  COMMANDS RUN: none (no shell; Read and Grep only)
  TEST RESULTS: tests not verified by reviewer (not in scope)
  VALIDATION RESULTS: (a) Every project-record and spec citation in section 26 resolves and says what its row claims. (b) No "Author's decision, Phase 17" text is presented as a repository record. (c) Both nit
  fixes are correct. (d) Lines 5, 138, 159, 167, 248 and 315 agree with section 26, including the three remaining unrecorded items. (e) The identifier scan of reports/*.md and docs/demo-script.md found 0 matches,
  and no raw rows appear.
  ASSUMPTIONS: none beyond the scope given
  RISKS: low; two wording nits (F1, F2)
  MANUAL ACTION REQUIRED: The human confirms that the "Author's decision, Phase 17" statements in section 26 are their own words. They are sourced only to the session. TODO_EMAIL still needs filling.
  BLOCKED-ON OWNER: none
  BLOCKED-ON EVIDENCE: N/A
  NEXT GATE: human gate and commit

  ## Verdict
  APPROVE WITH NITS.

  ## (a) Section 26 citations: all resolve
  **Spec rows.** All match the required technology table at course-spec.md:409-431:
  - 411: Claude Code
  - 412-413: Scala 3, sbt
  - 414-415: uPickle recommended; ScalaTest or MUnit
  - 416: S3
  - 417: Hadoop on EMR
  - 418: Spark on EMR
  - 419: Neptune
  - 420: DynamoDB
  - 421: S3 Vectors
  - 422: OpenSearch, optional
  - 423: Bedrock or an instructor-approved endpoint
  - 424: "ECS Fargate by default"
  - 425: "where asynchronous work is needed"
  - 426: Terraform
  - 428: "ECR with immutable Git SHA tags"
  - 429: Secrets Manager

  The other spec quotes also resolve: 896, 994, 1115, 1257, 1442 and 1756.

  **Project-record citations:**
  - modules/hadoop/README.md:30-32 contains the quote "because no rule yet maps an object URI to a manifest entry".
  - infra/terraform/runtime/README.md:
    - line 72: "EMR (Phase 15): approved per run"
    - lines 68-70: "torn down the same day; never overnight"
    - line 78: the single-task invariant
    - lines 88-90: "with more than one task, requests reach different state"
    - line 48: "for TLS and throttling"
    - line 54: "would need an NLB ... (hourly cost)"
    - line 17: enable_pipeline_orchestration
  - GATE06:9 records the EMR runs.
  - GATE15:31 records the Neptune deletion and GATE15:32 "ran only locally".
  - GATE15:24 has 3,134,023 tokens of a 200,000,000 allowance, marked "inferred".
  - GATE08:24 holds the approval.
  - GATE10:20-21 holds the single-instance decision.
  - modules/storage/STORAGE-DESIGN.md:
    - line 13: S3 is the source of truth for batch artifacts
    - line 14: Neptune projection
    - line 15: DynamoDB role
    - line 16: S3 Vectors role
    - line 1429: "DynamoDB holds no names and has no index by metric value"
    - line 445: 1024 dimensions, cosine
    - line 446: the ENHANCED reason
    - lines 683-690: the OpenSearch reasons
    - lines 36-38: DuckDB kept off the services classpath
  - project/Dependencies.scala:
    - line 98: "batch loader only: reads the Spark Parquet export without Hadoop"
    - lines 16 and 27: upickle and munit
  - infra/terraform/runtime/variables.tf:225 is `enable_pipeline_orchestration`.
  - CLAUDE.md line 45 is the secrets rule, line 50 the Terraform rule, and line 56 "Scala 3 and sbt". Each is a rule or convention, as the rows say.
  - packaging/services/Dockerfile:14 contains the quote "No default base image is given on purpose, so an unpinned base can never be used."
  - infra/terraform/storage/variables.tf:2 contains "human decision: us-east-2".
  - docs/agents.md:137 has "one place the one-writer audit", and line 148 has "guardrail against mistakes, not a security boundary".
  - OpenSearchWiring.scala:5-23 was verified in the earlier passes.

  ## (b) Author's decisions vs. repository records
  - Lines 277 and 308 define "Author's decision, Phase 17" as the author's statement, "not recorded elsewhere in the repository".
  - Every such cell is bold-labelled and kept apart from the "Project record:" text.
  - No author statement carries a file citation as if it were a record.

  ## (c) Nit fixes
    - Line 21 ties the quota failure to `...011ff4`.
    - Line 24 says the quota "blocked B version 2 run 1", with the increase requested on 2026-11-27.
    - Line 25 names run 1 (quota) and run 2 (r2f).
    - The statement "The gate never writes 'run 2' next to a run ID" is accurate. VERIFIED.
  - **demo-script.md:86.** It is marked "inferred, not shown by a repo file". The basis, build.sbt:555-557 (markTestRun), was verified in the first pass. VERIFIED.

  ## (d) Agreement between the cross-references and section 26
  - Line 5 defines "rationale not recorded" to include the author's statement, and points to section 26. Consistent.
  - Line 36 is the table-of-contents entry for section 26. Consistent.
  - Line 138 says voyage-4-lite has the instructor's approval and the author's free-tier reason, which matches row 302.
  - Line 159 says claude-sonnet-5-5 has the approval only and "beyond that approval, rationale not recorded", which matches row 301 and line 312.
  - Line 167 gives the Fargate author's reason (matches row 293) and names the same three remaining items as lines 311-313.
  - Line 248 names the same three items. See F1 for a wording nit.
  - Line 315 says sections 11, 12, 13 and 23 point to section 26. Lines 138 (section 11), 159 (12), 167 (13) and 248 (23) all do. Consistent.

  ## Findings (all minor or nit, documentation-engineer)
  - **F1 (nit), final-report.md:248 against :280 and :284-286.** Line 248 says a rationale "is now given for every major technology except" the three items. But the "Author's decision" cells for Hadoop MapReduce,
  EMR and Spark give only "required by the course specification", and line 280 says a course requirement "is a requirement, not a project decision". Line 308 says the author gave reasons for "most" technologies,
  which is more accurate than "every ... except". Suggested fix: either align line 248 with line 308, or note that for these three rows the author's reason is the course requirement.
  - **F2 (nit), final-report.md:301 and :304.** The "Author's decision, Phase 17" cells for claude-sonnet-5-5 and Region contain no author reason. They restate the repository approval or decision (GATE08 line 24;
  storage/variables.tf line 2). This is not a misattribution, but the bold label suggests an author reason exists. Consider "Author's decision, Phase 17: none beyond the record."
  - No blocking or major findings.

  ## Claims not traceable to a file (these lines only)
  **Author's decisions in section 26.** Each of these is sourced to a human statement in session:
  1. final-report.md:284: Hadoop MapReduce is "required by the course specification for the batch blocking stage (Phase 4)".
  2. final-report.md:285: EMR is required by the course specification "for the batch blocking and graph-analysis stages (Phases 4 and 6); EMR provides the managed clusters for them".
  3. final-report.md:286: Spark is required by the course specification "for the graph-analysis stage (Phase 6)".
  4. final-report.md:287: Neptune: "relationship traversal for collaborator paths".
  5. final-report.md:288: DynamoDB: "key-value state and audit records".
  6. final-report.md:289: S3: "durable dataset and output storage".
  7. final-report.md:290: S3 Vectors: "managed vector search without running a search cluster".
  8. final-report.md:293 (and :167): ECS Fargate: "serverless containers, so no cluster or node management, and a task role per service".
  9. final-report.md:295: Step Functions and SQS: "to orchestrate the bounded batch pipeline (state machine) with a work queue and a dead-letter queue". Also on :295: "No record shows them applied in any window
  (author's statement)", a negative factual claim the row itself labels as the author's.
  10. final-report.md:296: Terraform: "infrastructure as code with human-reviewed plans (am-4), so every apply is reproducible and reviewable".
  11. final-report.md:297: Docker and ECR: "container images pinned by digest, so deployments are reproducible".
  12. final-report.md:298: Scala 3 and sbt: "one JVM language across Hadoop, Spark and the services, with a single build and a module-boundary check".
  13. final-report.md:302 (and :138): the voyage-4-lite reason is the free tier. The supporting usage figures trace to GATE15:24; the choice of that as the reason is the author's.
  14. final-report.md:303: Secrets Manager: "API keys stay out of code, environment files and the repository".

  **Other statements in scope:**
  15. final-report.md:159: "All lines were checked with grep on the repository at `d68c7db`" is documentation-engineer's statement, with no file behind it. I verified the cited lines independently in the
  confirmation pass.
  16. demo-script.md:86: that both suites ran in the Phase 17 sbt check is inferred, and the line says so. It rests on the session-only sbt log (sourced to session statement, no repo file).

  Everything else in the scoped lines traces to a repository file.

  ## What I did not check
  - Lines outside the scope given.
  - Anchor slugs for the `#26-technology-choices` link.
  - Whether the human actually gave each author's statement. That can only be confirmed by the human.