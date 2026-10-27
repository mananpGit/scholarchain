Use the factory-engineer agent to create the complete ScholarChain agent system from the authority matrix in the course project specification.
  Create:
  1. CLAUDE.md
  - Identify ScholarChain as a Scala 3, Hadoop, Spark, AWS, Graph-RAG project.
  - Define module dependency boundaries.
  - Define sbt check as the repository definition of done.
  - State the one-owner-per-artifact rule.
  - Require feature tests for every behavior change.
  - Require provenance for every data transformation and runtime claim.
  - Require secrets only through Secrets Manager or approved local placeholders.
  - Require all AWS infrastructure through Terraform.
  - Forbid direct cloud-console mutation as an implementation path.
  - Import docs/agents.md.
  2. docs/agents.md
  - Transcribe the complete artifact ownership table for all required agents.
  - Add a lifecycle-to-agent routing table.
  - Add escalation rules for constitutional changes, data destruction, security changes, Terraform apply, deployment, expensive scale changes, and ambiguous ownership.
  - State that subagents do not invoke one another and that all routing passes through the orchestrator.
  3. All remaining .claude/agents/*.md files
  - Use precise routing descriptions in the vocabulary of this project.
  - Use the narrowest practical tools field.
  - Give code-reviewer no Edit or Write tool.
  - Give infra-engineer authoring and read-only cloud inspection tools but no apply or live deployment authority.
  - Give deploy-engineer execution authority only through approved scripts and approved environments.
  - Give test-engineer write access only to test territories.
  - Require each agent to decline and route out-of-scope work.
  - Include a structured report contract.
  4. .claude/settings.json and hooks
  - PostToolUse formatter for Scala writes.
  - PreToolUse dangerous-command guard.
  - Stop hook requiring current tests after source changes.
  - Agent-file validation hook or script.
  - Explicit allow and deny lists.
  - Deny reads of secrets and .env files.
  - Deny terraform apply and destroy.
  - Deny force push.
  - Deny destructive S3, DynamoDB, Neptune, S3 Vectors, ECR, KMS, and EMR commands.
  5. .mcp.json
  - GitHub access.
  - AWS API inspection with no unrestricted write authority.
  - Terraform documentation or provider inspection.
  - AWS documentation access where available.
  - Document every server's trust boundary and environment variables.
  6. .claude/commands
  - deploy, rollback, incident, run-pipeline, and experiment commands.
  - Every command must name the responsible agent and gates.
  7. docs/agent-runs/README.md
  - Define the phase evidence format.
  - State that hidden model reasoning is not stored.
  Do not create build files or application source.
  Validate every JSON file with a parser, every shell script with bash -n, all hook executable bits, all agent frontmatter, unique agent names, ownership completeness, routing collisions, routing orphans, and
  reviewer tool fences.
  Present the complete diff, per-file authority justification, audit results, validation output, and post-ratification probe instructions. Stop for human ratification. 
  
  Human Input - Ratification 
  This matrix is directly from the course specification use this for your work in this phase.
  The text is formated with Agent | Creates and owns | Must not do | Primary gate 
  Note that \* refers to * and so for example modules/core/\*\* is modules/core/**
  
  The Authority Matrix from course project specification:
  AUTHORITY MATRIX am-1 (Agent | Creates and owns | Must not do | Primary gate) factory-engineer | CLAUDE.md, docs/agents.md, .claude/\*\*, .mcp.json | Application, data, build, infrastructure, or deployment
  work | Human constitutional ratification and code review build-engineer | build.sbt, project/\*, .scalafmt.conf, local compose files, packaging, .gitignore | Application source, version-only maintenance,
  Terraform, deployment | sbt check and code review domain-engineer | modules/core/\*\*, shared domain records, stable identifiers, serialization contracts, and configuration contracts | Dataset retrieval,
  distributed jobs, storage adapters, service routes, infrastructure | Contract tests, sbt check, and code review dataset-engineer | datasets/\*\*, dataset manifest, download and sampling scripts, schema notes,
  license records | Hadoop analytics, Spark analytics, entity-match policy | Dataset validation tests and manifest review hadoop-engineer | modules/hadoop/\*\*, MapReduce jobs, Hadoop integration tests,
  counters, rejected-record formats | Spark jobs, storage clients, service APIs | Local or EMR sample run and deterministic output checks entity-resolution-engineer | modules/entity-resolution/\*\*, blocking
  keys, match features, thresholds, calibration tools, match decision schemas | Graph analytics, API synthesis, infrastructure | Gold-set evaluation and match-policy review spark-engineer | modules/spark/\*\*,
  graph construction, graph analytics, evidence-path generation | Hadoop parser ownership, runtime API, Terraform | Spark tests, sample run, output invariants storage-engineer | modules/storage/\*\*, loaders and
  adapters for S3, Neptune, DynamoDB, S3 Vectors, optional OpenSearch | Terraform, answer synthesis, runtime HTTP routes | Contract tests and bounded load test rag-engineer | modules/rag/\*\*, query plans,
  retrieval fusion, evidence bundles, prompts, claim verification | HTTP transport, cloud deployment, dataset acquisition | Retrieval and groundedness evaluation service-engineer | modules/services/\*\*, REST
  models, routes, health checks, runtime composition | Hadoop and Spark algorithms, Terraform, agent constitution | API tests and sbt check test-engineer | Adversarial and cross-module tests under tests/\*\* and
  designated test source trees | Production implementation | Exact pass and fail report; no production edits code-reviewer | No implementation artifacts; review reports only | Any write or edit | Read-only
  verified verdict infra-engineer | infra/terraform/\*\*, deployment, smoke-test, reproduction, cleanup scripts, and optional GitHub workflows | terraform apply, live deployment, application source | Format,
  validate, plan, script syntax checks, security scan, human approval deploy-engineer | Deployment execution reports and release records | Authoring Terraform or deployment scripts | Approved plan, clean tree,
  smoke tests, rollback gate experiment-engineer | experiments/\*\*, load-tests/\*\*, experiment manifests, raw result collectors | Altering production algorithms to improve reported results | Reproducible run
  and immutable raw results documentation-engineer | README.md, docs/\*\* except docs/agents.md, docs/agent-runs/\*\*, and docs/incidents/\*\*, plus the final report, diagrams, and demo script | Inventing
  results or changing implementation | Link check, command replay, evidence review incident-responder | docs/incidents/\*\*, diagnosis reports, approved rollback and bounded recovery actions | Schema changes,
  destructive data repair, infrastructure authorship | Human escalation for data, security, or destructive actions dependency-updater | Version values in the approved dependency ledger and dependency update
  reports | Build structure, application features, major upgrades without approval | sbt check, vulnerability review, code review

