# Dependency update record: ledger bootstrap

- Date: 2026-10-26
- Owner: dependency-updater
- Type: initial ledger creation (no bumps, no downgrades)
- Source: build-engineer's proposed content, written verbatim to `project/Versions.scala`

## Ledger as created

| Key | Version | Notes |
| --- | --- | --- |
| sbt | 1.12.15 | Mirror of project/build.properties (build-engineer) |
| sbtScalafmt | 2.6.2 | Mirror of project/plugins.sbt |
| sbtAssembly | 2.5.0 | Mirror of project/plugins.sbt |
| scalafmt | 3.11.5 | Mirror of .scalafmt.conf |
| scala3 | 3.3.9 | 3.3 LTS line (kept for Spark `_2.13` interop via for3Use2_13) |
| javaRelease | 17 | |
| upickle | 4.4.3 | |
| typesafeConfig | 1.4.9 | |
| slf4j | 2.0.20 | |
| logback | 1.5.38 | |
| munit | 1.3.6 | |
| hadoop | 3.4.2 | hadoop-client-api / hadoop-client-runtime |
| spark | 4.1.3 | spark-sql / spark-graphx, `_2.13` |
| javaRuntimeImage | eclipse-temurin:17.0.20.1_1-jre-noble@sha256:4cce8205...8e82 | Digest-pinned; reportedly pushed 2026-10-26 (same day), not independently verified |

All values are exact pins: no ranges, no `+`, no `-SNAPSHOT`, no `latest.*`.

## Verification

| Command (repo root) | Exit |
| --- | --- |
| `sbt -batch -no-colors Test/compile` | 0 (all library coordinates resolved; 1 core test source compiled) |
| `sbt -batch -no-colors checkVersionLedger check` | 0 (mirrors match; module boundaries OK; scalafmt check OK; 1/1 test passed) |

## Advisory review: NOT PERFORMED

- The GitHub MCP server (advisory database) failed to connect for this session.
- osv-scanner and trivy are not installed; the build has no sbt dependency-check plugin.
- Direct HTTP queries (curl) are not in this agent's Bash allowlist.
- No claim of a clean vulnerability scan is made. Advisory status of every entry is UNKNOWN.

## Follow-ups

1. Rerun an advisory review once the GitHub MCP server or osv-scanner/trivy is available
   (priority: hadoop-client-runtime and spark-sql, which carry large shaded transitive trees).
2. Re-verify the `javaRuntimeImage` digest against Docker Hub before the first `dockerLocal`/deploy,
   since the tag was pushed the same day it was pinned.
3. Optional tooling request to build-engineer: an sbt vulnerability-scan plugin or a CI osv-scanner step.
