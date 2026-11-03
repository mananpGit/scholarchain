# ScholarChain

ScholarChain is a Scala 3 scholarly-knowledge pipeline and Graph-RAG service on AWS. Hadoop MapReduce parses and normalises bibliographic datasets. Entity resolution then links authors, papers, venues, and institutions. Spark builds the citation and collaboration graph, computes graph analytics, and generates evidence paths. Storage adapters load the results into S3, Amazon Neptune, DynamoDB, S3 Vectors, and optionally OpenSearch. A retrieval-augmented generation layer answers questions with cited, verifiable evidence, and a REST service exposes it.

## Module dependency boundaries

Allowed compile-time edges are listed below. Anything not listed is forbidden, and the build (owned by build-engineer) must make forbidden edges fail.

| Module | May depend on | Why |
| --- | --- | --- |
| `modules/core` | nothing (Scala stdlib and approved serialization/config libraries only) | Shared domain records, stable identifiers, serialization and configuration contracts. It must stay a leaf so every module can use it. |
| `modules/hadoop` | core | MapReduce parsing emits core records. |
| `modules/entity-resolution` | core | Scoring features and match decisions work on core records and `MatchCandidate` artifacts. **[proposed: am-3, pending human ratification]** |
| `modules/spark` | core, entity-resolution | Graph construction applies match decisions. The `MatchDecision` record, `MatchOutcome` enum, decision ID, and codec are a shared contract in core (owned by domain-engineer), so spark reads decisions through core's type and codec and does not redefine them. |
| `modules/storage` | core | Loaders and adapters persist core records and graph outputs. |
| `modules/rag` | core, storage | Retrieval fusion reads Neptune, S3 Vectors, DynamoDB, and OpenSearch only through storage's adapter interfaces. rag never builds its own AWS clients. |
| `modules/services` | core, storage, rag | Runtime composition: REST routes, health checks, and wiring of the runtime modules. |

- Nothing depends on `modules/services`.
- Nothing depends on `modules/hadoop` or `modules/spark`. They are batch leaves that run locally or on EMR, and they exchange data with other stages only through versioned S3 artifacts typed by core contracts, never through compile-time edges.
- `services` does not depend on hadoop, spark, or entity-resolution, because batch algorithms are not part of the runtime.
- Exception: the cross-module test project under `tests/` (owned by test-engineer) may depend on any module in Test scope only. Nothing depends on `tests/`.

## Definition of done

- `sbt check` is the repository definition of done. build-engineer defines it as a command alias that runs at least formatting verification, compilation of all modules, and all tests. No change is done until `sbt check` passes on the final tree.
- Until `build.sbt` exists, no source change can be done. Report such work as UNVERIFIED. The Stop hook enforces this (see `.claude/hooks/test-stop.sh`).
- Every behaviour change ships with a feature test in the owning module's test tree that fails without the change and passes with it. Test-only or refactor-only changes say so explicitly.
- Never delete, skip, or weaken a test to make `sbt check` pass. Route the failure to the owning agent.

## Ownership

- One owner per artifact. Every path in the repository has at most one owning agent, as defined in `docs/agents.md` and enforced by `.claude/hooks/agent-fence.sh`. An agent writes only inside its territory. Out-of-territory work is declined and routed through the orchestrator to the owner.
- If ownership is unclear, escalate. Do not guess and do not write.
- The orchestrator (the main session) routes work and does not author artifacts.

## Provenance

- Every data transformation records its provenance. That means the input dataset identifier and manifest version or checksum, the job or stage name, the git commit, the input and output URIs, and record counts for input, output, and rejected records, including Hadoop counters and rejected-record files where applicable. Outputs without provenance are not valid inputs to the next stage.
- Every runtime claim is grounded. A RAG answer cites the evidence bundle and source records it relies on, and claim verification rejects unsupported claims.
- Every agent report states its evidence: the commands run, the exit codes, and the paths of the artefacts examined. Nobody invents results or numbers.

## Secrets

- Secrets reach the application only through AWS Secrets Manager at runtime, or through approved local placeholders. Approved placeholders are non-secret values such as `CHANGE_ME` in a module's `reference.conf`, or optional environment substitutions, with no real values committed.
- Agents never read, print, or write `.env*` files, credentials, key material, Terraform state, or secret stores. Deny rules and hooks enforce this.

## Infrastructure and cloud

- All AWS infrastructure is defined in Terraform under `infra/terraform/` (owned by infra-engineer).
- Direct cloud-console or ad-hoc CLI mutation is forbidden as an implementation path. Agents inspect AWS read-only.
- `terraform apply` and `terraform destroy` are never run by any agent. A human runs approved applies outside Claude Code. Force pushes are denied. Destructive S3, DynamoDB, Neptune, S3 Vectors, ECR, KMS, and EMR operations are denied.

## Conventions

- Scala 3 and sbt. scalafmt formatting uses `.scalafmt.conf` (owned by build-engineer), and the post-edit hook applies it when present.
- Module layout is `modules/<name>/src/{main,test}/scala` plus `src/it` where integration tests need it.
- Agent role rules live in `.claude/agents/`. Shared project memory lives here and in `docs/agents.md`. One-run task details belong in the invocation prompt or slash-command arguments, never in these files.

@docs/agents.md
