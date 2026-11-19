# Dependency update record: Phase 7 storage libraries (new ledger keys)

- Date: 2026-11-17
- Owner: dependency-updater
- Work order: Phase 7, step 1a. Add version keys for human-approved new libraries needed by `modules/storage`.
- Type: new keys only. No existing value changed, no downgrades.
- Follow-up owner: build-engineer adds the coordinates in `project/Dependencies.scala` and references `Versions.<key>` (routed by the orchestrator).

## Keys added to `project/Versions.scala`

| Key | Version | Library (coordinates for build-engineer) | Published to Maven Central (Last-Modified) | Age on 2026-11-17 |
| --- | --- | --- | --- | --- |
| `awsSdkV2` | 2.57.8 | `software.amazon.awssdk` : `s3`, `dynamodb`, `s3vectors`, `neptunedata`, `apache-client` or `url-connection-client`, optional `bom` (all share this version) | 2026-10-30 | 18 days |
| `duckdbJdbc` | 2.0.0.1 | `org.duckdb:duckdb_jdbc` | 2026-10-31 | 17 days |
| `testcontainers` | 2.0.5 | `org.testcontainers:testcontainers` (Test or It scope only; DynamoDB Local container tests outside `sbt check`) | 2026-04-20 | about 7 months |

## Selection rule and reasons

The rule: use the latest stable, non-milestone release that is at least 14 days old (published on or before 2026-11-03) and works with Java 17 and Scala 3.3.x.

- AWS SDK v2: the latest release is 2.59.3, published 2026-11-17 (same day), so it is too new. Publication dates of the candidates:
  2.59.0 = 11-12, 2.58.0 = 11-11, 2.57.13 = 11-10, 2.57.10 = 11-05, **2.57.9 = 11-04 (13 days, fails the rule)**, **2.57.8 = 10-30 (chosen)**, 2.57.7 = 10-29, 2.57.5 = 10-27, 2.57.4 = 10-26, 2.57.3 = 10-22, 2.57.2 = 10-21.
  The S3 Vectors client (`s3vectors`) has been published since 2.32.0. The first listed version in its maven-metadata.xml is 2.32.0.
- DuckDB JDBC: latest `<release>` is 2.0.0.1 (2026-10-31). It is not a pre-release, and the previous release is 2.0.0.0. 2.0.0.x is a new major line, but it is the first pin of this library, so no upgrade is involved.
- Testcontainers: latest `<release>` is 2.0.5 (2026-04-20). The metadata has no newer version and no RC after it.

## Verification evidence

How I got the data: `curl` is not in this agent's fence allowlist, and the github MCP server was disconnected. All data came from session-only `sbt` `set` commands (no file changes) that resolved through Coursier from repo1.maven.org. I then read Coursier's cache under `~/Library/Caches/Coursier/v1/https/repo1.maven.org/maven2/`. Coursier keeps the server Last-Modified time as the file mtime. The cached metadata mtimes (2026-04-20, 2026-10-31) differ from the download time (2026-11-17 18:23), which confirms this.

| Command (repo root) | Exit | Result |
| --- | --- | --- |
| `sbt -batch 'set libraryDependencies ++= Seq(<s3vectors, neptunedata, duckdb_jdbc, testcontainers> % "latest.release")' 'show update'` | 0 | latest = s3vectors 2.59.3, neptunedata 2.59.3, duckdb_jdbc 2.0.0.1, testcontainers 2.0.5 |
| `sbt -batch 'set libraryDependencies := Seq(s3vectors % <v> intransitive())' update` for v in 2.59.0, 2.58.0, 2.57.13, 2.57.10, 2.57.9, 2.57.8, 2.57.7, 2.57.5, 2.57.4, 2.57.3, 2.57.2 | 0 | pom mtimes as listed above (`ls -lT`) |
| `sbt -batch 'set libraryDependencies := Seq(s3, dynamodb, s3vectors, neptunedata, apache-client, url-connection-client, bom pomOnly() @ 2.57.8, duckdb_jdbc 2.0.0.1, testcontainers 2.0.5)' 'show update'` | 0 | all resolved at the requested versions. `bom-2.57.8.pom` was fetched and lists `s3vectors` and `neptunedata` |
| `sbt 'project core' 'set libraryDependencies ++= <same set>' consoleQuick` with `Class.forName` for `DuckDBDriver`, `GenericContainer`, `S3VectorsClient`, `NeptunedataClient`, `DynamoDbClient`, `S3Client`, `ApacheHttpClient`, `UrlConnectionHttpClient` | 0 | JVM 17.0.20 and Scala 3.3.9 (core project). All 8 classes loaded with no `UnsupportedClassVersionError`, so the bytecode works on Java 17 |

Non-SDK transitive dependencies seen in the resolved set (Compile classpath, before build-engineer's scoping): jackson-annotations 2.20, docker-java 3.7.1 (api, transport, transport-zerodep), commons-codec 1.19.0, commons-io 2.20.0, commons-logging 1.2, netty 4.1.138.Final, jna 5.18.1, commons-compress 1.28.0, commons-lang3 3.18.0, httpclient5 5.6.4, httpcore5 5.4.3, httpclient 4.5.13, httpcore 4.4.16, reactive-streams 1.0.4, duct-tape 1.0.8, annotations 17.0.0, slf4j-api 1.7.36. The build's pinned `slf4j` 2.0.20 will evict slf4j-api 1.7.36 once the libraries are wired. build-engineer should confirm this.

## Gate: `sbt check` after the ledger edit

| Command (repo root) | Exit | Result |
| --- | --- | --- |
| `sbt -batch -no-colors check` | 0 | `[success] Total time: 771 s`. Test summaries: 71, 361, 543, 153, and 186 passed, 0 failed. markTestRun wrote `.last-test-run`. `checkVersionLedger` is one of the alias steps and did not fail on the three unused keys. |

Caveat: when the check ran, the working tree also had uncommitted changes in `modules/core/**` that another agent made (not dependency-updater). The PASS covers the tree as a whole, including those changes.

## Advisory review, first pass: NOT PERFORMED by the agent (superseded; see "Advisory review" below and the human's manual lookups of 2026-11-19)

Kept for the record, with the status line below updated on 2026-11-19. The follow-up section "Advisory review" below replaces it.

- The github MCP server (GitHub Advisory Database) was disconnected for this session.
- osv-scanner and trivy are not installed (`which` found neither). The build has no sbt dependency-check plugin.
- `curl` (for example to the OSV API) is outside this agent's Bash allowlist.
- I make no claim of a clean scan. The first-pass status (UNKNOWN for all three libraries and their transitive dependencies) is superseded by the "Advisory review (2026-11-17)" section below and by manual lookups performed by the human (not by the agent) on 2026-11-19: OSV, searched by full coordinate, returned no results for `software.amazon.awssdk:sts` 2.57.8, `software.amazon.awssdk:sdk-core` 2.57.8, and `commons-logging:commons-logging` 1.2, and the GitHub Advisory Database returned none for `sts`. Positive control: the same OSV search returns advisories for `org.apache.logging.log4j:log4j-core`, so the empty results are real. Other `software.amazon.awssdk` modules at 2.57.8 were NOT searched individually, and no per-artifact claim is made for them.
- Priority items for a later scan: netty 4.1.138.Final, httpclient 4.5.13 / httpcore 4.4.16 (Apache client), commons-compress 1.28.0 and docker-java 3.7.1 (Testcontainers, test scope only), and the native library bundled in duckdb_jdbc.

## Follow-up 1 (2026-11-17): image pin keys

| Key | Value | Status |
| --- | --- | --- |
| `dynamodbLocalImage` | `amazon/dynamodb-local:3.3.2@sha256:6ada631ec7aa5fc83446855eb17233e3dad184fec47477e8140c6c569cfe0c86` | Added to `project/Versions.scala`. Digest pending human verification with `docker buildx imagetools inspect`. |
| `ryukImage` | `testcontainers/ryuk:0.14.0@sha256:7c1a8a9a47c780ed0f983770a662f80deb115d95cce3e2daa3d12115b8cd28f0` | Added to `project/Versions.scala` (follow-up 2, see below). Digest pending human verification with `docker buildx imagetools inspect`. |

`dynamodbLocalImage` details (from the work order):

- OCI image index, pushed 2026-10-15, 33 days old on 2026-11-17, so it meets the 14-day rule. `latest` pointed to the same digest when the data was read.
- Per-architecture digests: amd64 `sha256:bc216b4351fab2299ed73511118405721ecc6e26d9a231344b08dc3e8bdddcaf`, arm64 `sha256:446231fef0b932e294c58f308f83ba8a582eb87837c3d4a45b25a7994c623c93`.
- Source: https://hub.docker.com/v2/repositories/amazon/dynamodb-local/tags?page_size=25
- Requested by build-engineer: `build.sbt` has a `TODO(human, dependency-updater)` for a `dynamodbLocalImage` key. build-engineer then passes it to the DockerTest JVM as `-Dscholarchain.storage.dynamodbLocalImage=<value>`.

`ryukImage` details (from the work order):

- Manifest list, pushed 2025-09-26. It is the default ryuk image hardcoded in testcontainers 2.0.5 (`RyukContainer.java`: `super("testcontainers/ryuk:0.14.0")`).
- Source: https://hub.docker.com/v2/repositories/testcontainers/ryuk/tags?page_size=25
- Follow-up 2 (2026-11-17): key added. The orchestrator relayed the human's direct instruction in this session, quoted verbatim: "Pin the Testcontainers ryuk image the same way as DynamoDB Local (tag + digest in project/Versions.scala)." The orchestrator also stated that build-engineer will wire it next, by setting `TESTCONTAINERS_RYUK_CONTAINER_IMAGE` for the forked DockerTest JVM. That is the matching request the paragraph below was waiting for. The digest is still **pending human verification** with `docker buildx imagetools inspect`.
- First-pass reason it was held back (superseded): the ledger rule says no new key without a matching build-engineer request. The build does not reference ryuk anywhere, and no build-engineer request exists for it (`git grep -i ryuk` and a grep of `project/`, `build.sbt`, and `modules/storage` found nothing in build or source files). A key that nothing reads would not pin anything, because testcontainers only uses a different ryuk image when it is configured to (for example through `ryuk.container.image` in `testcontainers.properties` or the environment), and that wiring is build-engineer's. Once build-engineer asks for the key and says how it will be used, dependency-updater adds it with the value above.

Where the digests came from: a research agent read the Docker Hub API through a summarizing fetch tool. dependency-updater did not fetch them again and ran no docker command, because the human has no Docker daemon yet and the work order says not to run docker. Both digests are **pending human verification** with:

```text
docker buildx imagetools inspect amazon/dynamodb-local:3.3.2
docker buildx imagetools inspect testcontainers/ryuk:0.14.0
```

The index digest and the amd64 and arm64 entries must match the values above. If they differ, do not use the key. Send the difference back to dependency-updater.

`checkVersionLedger`: `project/VersionLedger.scala` exempts `project/Versions.scala` from the literal scan, and only checks mirrors (sbt, scalafmt, plugins). It does not inspect image strings in the ledger, so it treats the new key exactly as it treats `javaRuntimeImage`. The digest-shape check for images is `Packaging.requirePinnedImage` (`<repo>:<tag>@sha256:<64 hex>`). The new value has that shape, but only `javaRuntimeImage` goes through that check today. build-engineer should apply the same check to `dynamodbLocalImage` when it wires the key.

### Gate: `sbt check` after follow-up 1

| Command (repo root) | Exit | Result |
| --- | --- | --- |
| `sbt -batch -no-colors check` | 1 | `checkModuleBoundaries`, `checkVersionLedgerSelfTest` ("scanner expectations hold"), `checkVersionLedger` ("mirrors match project/Versions.scala; 221 build/source files free of version literals"), and `checkServicesRuntimeClasspath` all passed. The run then failed at `storage / Compile / scalafmtCheck`: "2 files must be formatted", namely `modules/storage/src/main/scala/scholarchain/storage/retry/RetryPolicy.scala` and `modules/storage/src/main/scala/scholarchain/storage/ports/GraphReader.scala`. No tests ran. |

Gate result: FAIL. The failure is in storage-engineer's untracked, in-progress sources under `modules/storage/src/main/scala/scholarchain/`, not in the ledger. The log also showed "waiting for lock on ~/.ivy2/.sbt.ivy.lock", which means another sbt process was running at the same time. dependency-updater did not touch those files. `sbt check` must be re-run on the final tree once storage-engineer has formatted them.

### Gate: ledger checks after follow-up 2 (`ryukImage`)

The orchestrator asked me not to run the full `sbt check` for this follow-up, because the storage scalafmt failure above is outside dependency-updater's territory. I ran only the ledger checks.

| Command (repo root) | Exit | Result |
| --- | --- | --- |
| `sbt -batch -no-colors checkVersionLedgerSelfTest checkVersionLedger` | 0 | "checkVersionLedgerSelfTest: scanner expectations hold". "checkVersionLedger: mirrors match project/Versions.scala; 227 build/source files free of version literals". The file count went from 221 to 227 because other agents added source files between the two runs. |

Gate result for follow-up 2: ledger checks PASS. Full `sbt check`: NOT RUN, and still owed on the final tree.

## Advisory review (2026-11-17)

Source and method: the findings below were supplied by the orchestrator in the work order. They come from a research pass that read OSV.dev and the GitHub Advisory Database by web fetch on 2026-11-17. No scanner tool (osv-scanner, trivy, sbt dependency-check) was run. dependency-updater did not fetch these pages again in this session: the github MCP server failed to connect, and `curl` is outside this agent's allowlist. This is a manual advisory review, not a lockfile scan.

The resolved set covered is the one in `project/Dependencies.scala` today. The AWS SDK service coordinates exclude `netty-nio-client`, `apache-client`, and `apache5-client`, so netty and Apache HttpClient, priority items in the first pass, are no longer on the classpath. build-engineer should confirm this with the resolved `update` report.

### NOT AFFECTED: no advisories found

- `software.amazon.awssdk` 2.57.8: `s3`, `dynamodb`, `s3vectors`, `neptunedata`, `url-connection-client`, `sdk-core`, `auth`, `regions`, `http-auth-aws`, `third-party-jackson-core`. The only SDK v2 advisory, GHSA-443w-3rq3-5m5h, covers the `cloudfront` module, versions 2.18.33 to 2.41.29. That module is not used, and 2.57.8 is outside that range anyway.
- Testcontainers (DockerTest configuration only): `testcontainers` 2.0.5, `docker-java-api`, `docker-java-transport`, and `docker-java-transport-zerodep` 3.7.1, `commons-codec` 1.19.0, `jackson-annotations` 2.20, `jna` 5.18.1, `duct-tape` 1.0.8, `hamcrest-core` 1.3, `reactive-streams` 1.0.4, `slf4j-api` 2.0.20, `org.jetbrains:annotations` 17.0.0.

### NOT AFFECTED: fixed before our version

| Library | Our version | Advisory | Fixed in |
| --- | --- | --- | --- |
| commons-compress | 1.28.0 | CVE-2024-26308, CVE-2024-25710 (latest listed) | 1.26.0 |
| commons-io | 2.20.0 | CVE-2024-47554 | 2.14.0 |
| commons-lang3 | 3.18.0 | CVE-2025-48924 | 3.18.0 |
| junit | 4.13.2 | CVE-2020-15250 | 4.13.1 |

### Formerly UNKNOWN: closed by the human's manual lookups (2026-11-19)

All lookups in this subsection were performed manually by the human on 2026-11-19, not by the agent. dependency-updater did not run or observe them and records the human's stated results only. Positive control: the same OSV search returns advisories for `org.apache.logging.log4j:log4j-core`, so the empty results below are real.

- AWS SDK v2 core modules: `software.amazon.awssdk:sdk-core` 2.57.8: no results on OSV (searched by full coordinate). The other core modules (`aws-core`, `utils`, `http-client-spi`, `protocols`, `checksums`, `identity-spi`, and the rest of the transitive SDK modules at 2.57.8) were NOT searched individually, and no per-artifact claim is made for them. The repository-level security page (https://github.com/aws/aws-sdk-java-v2/security) lists only the cloudfront advisory.
- `commons-logging:commons-logging` 1.2, which was in the first-pass transitive list: no results on OSV (searched by full coordinate). Whether it is still on the classpath after the HTTP client exclusions has not been confirmed.

### AFFECTED per OSV, not fixed upstream, mitigated: duckdb_jdbc 2.0.0.1 (DuckDB engine 2.0.0)

- Advisory: CVE-2026-111497 (GitHub: GHSA-9v8h-qqgm-4m35). A Brotli decoder out-of-bounds write, CVSS4 9.2. OSV lists `duckdb/duckdb` as introduced 0, last affected 2.0.0 (commit `d54cbbe3df17e8e5ce68312f483b4155836112aa`).
- No fix exists. Maven Central's latest release is 2.0.0.1. The latest 1.x, 1.5.6.0, is also in the affected range, so a downgrade would not help, and none was made.
- Mitigation, being added by storage-engineer (not verified by dependency-updater): the loader reads only the trusted ScholarChain Spark export, which uses Spark's default snappy codec. It checks the Parquet footer codecs and refuses any BROTLI-compressed input before decompressing anything. code-reviewer should confirm that the check runs before DuckDB decompresses anything, and that a test covers it.
- Earlier DuckDB advisories, not affected: CVE-2025-64429 (fixed in 1.4.2) and CVE-2024-41672 (fixed in 1.1.0).
- Residual risk: the duckdb-aws extension advisory GHSA-g2r8-97m7-62w9 / CVE-2026-58139 applies only if that extension is loaded. The loader should read local files and not load the extension (no `INSTALL aws` / `LOAD aws`, no auto-loading for `s3://` paths).
- Action: watch for a DuckDB release that fixes the Brotli CVE, and bump `duckdbJdbc` once it meets the 14-day rule.
- Packaging note: DuckDB is kept out of the services runtime classpath and assembly (`checkServicesRuntimeClasspath`), so the exposure is limited to the batch loader.

### Sources

- https://osv.dev/vulnerability/CVE-2026-111497
- https://github.com/advisories/GHSA-9v8h-qqgm-4m35
- https://github.com/aws/aws-sdk-java-v2/security
- https://github.com/advisories/GHSA-443w-3rq3-5m5h
- https://repo1.maven.org/maven2/org/duckdb/duckdb_jdbc/maven-metadata.xml
- the per-artifact OSV list pages for the libraries above

## Follow-ups

1. build-engineer: add the coordinates in `project/Dependencies.scala` using `Versions.awsSdkV2`, `Versions.duckdbJdbc`, and `Versions.testcontainers`. Keep Testcontainers in Test or It scope. Choose one HTTP client module, or both, and decide whether to use the BOM.
2. Run an advisory review (osv-scanner or trivy fs on the resolved lockfile, or the GitHub advisory tools) before Phase 7 merges.
3. AWS SDK v2 releases nearly every day. Re-pin in a later batch as needed, using the same 14-day rule.
4. Human: verify both image digests with `docker buildx imagetools inspect` once Docker is available.
5. build-engineer: pass `Versions.dynamodbLocalImage` to the DockerTest JVM and remove the TODO in `build.sbt` (as a `-Dscholarchain.storage.dynamodbLocalImage` system property). Wire `Versions.ryukImage` as `TESTCONTAINERS_RYUK_CONTAINER_IMAGE` in the forked DockerTest JVM's environment. Apply the pinned-image shape check to both keys.
6. storage-engineer: format the two storage files that fail scalafmtCheck. Then re-run `sbt check`.
7. storage-engineer and code-reviewer: confirm the Parquet-footer BROTLI refusal and its test, and that the duckdb-aws extension is never loaded.
8. Re-run the advisory review with a real scanner (osv-scanner or trivy fs) when one is available. Watch for a DuckDB release that fixes CVE-2026-111497.

## Follow-up 3 (2026-11-18): `software.amazon.awssdk:sts` 2.57.8 (no ledger change)

- Work order: Phase 7 follow-up, requested by the human and relayed by the orchestrator. build-engineer adds the STS client so profiles that assume a role can resolve credentials.
- Reason: the human's real `sbt storage/It/test` run failed with "To use assumed roles in the 'scholarchain-it' profile, the 'sts' service module must be on the class path". The SDK's default credentials chain (`ProfileCredentialsProvider`) loads `sts` reflectively for `role_arn` + `source_profile` / `credential_source` profiles.
- Ledger: no change. `sts` uses the existing key `Versions.awsSdkV2` = 2.57.8, the same as every other SDK artifact. `project/Versions.scala` was not edited.
- Artifact actually added by build-engineer (checked in `project/Dependencies.scala` and `build.sbt` at the end of this follow-up): `software.amazon.awssdk:sts:2.57.8` only, as `Dependencies.awsSts = awsSdk("sts")`, with the same three HTTP-client exclusions (netty-nio-client, apache-client, apache5-client). **`sso` and `ssooidc` were not added.** build-engineer's comment says the profiles in use assume roles and do not use SSO. If an SSO profile (`sso_session` / `sso_start_url`) is used later, `sso` and `ssooidc` 2.57.8 need their own advisory pass. A session-only resolution (below) showed they add only their own two jars.
- Scope: `storage` `Runtime` (`libraryDependencies += Dependencies.awsSts % Runtime`). That puts it on `storage/runMain` (the human-run batch loader) and on storage Test, It, and DockerTest, but not on storage Compile. rag and services exclude it (`Packaging.storageOnlyCredentialLibraries`), and `checkServicesRuntimeClasspath` enforces this ("no STS in rag or services").

### Transitive additions

The `sts` 2.57.8 POM declares the compile dependencies `aws-query-protocol`, `protocol-core`, `profiles`, `retries`, and `http-auth-aws`, plus the SDK parent's common modules. All of them were already on the storage classpath at 2.57.8. Its `iam`, `commons-io`, `commons-lang3`, junit, and mockito entries are `test` scope and do not resolve. **Net new jars: `sts-2.57.8.jar` only.**

| Command (repo root, read-only) | Exit | Result |
| --- | --- | --- |
| `sbt -batch -no-colors 'export storage/It/dependencyClasspath' 'set storage/libraryDependencies ++= Seq("sts","sso","ssooidc") ... % "it"' 'export storage/It/dependencyClasspath'` (session-only `set`, run before build-engineer's wiring landed) | 0 | 56 jars before and 59 after. The diff is `sso-2.57.8.jar`, `ssooidc-2.57.8.jar`, and `sts-2.57.8.jar`, and nothing else |
| `sbt -batch -no-colors 'export storage/It/dependencyClasspath' 'export storage/Runtime/dependencyClasspath' 'export storage/Compile/dependencyClasspath' 'export services/Runtime/fullClasspath' 'export rag/Runtime/fullClasspath'` (wired tree) | 0 | storage It is the 56-jar baseline plus `sts-2.57.8.jar` only. `sts-2.57.8.jar` is on storage It and storage Runtime, and absent from storage Compile, services Runtime, and rag Runtime |
| `grep` of the Coursier-cached `software/amazon/awssdk/sts/2.57.8/sts-2.57.8.pom` | 0 | Dependency list and scopes as above. The POM's Last-Modified is 2026-10-30, the same release as the other 2.57.8 artifacts |

### Advisory review for `sts` 2.57.8: no known advisories (manual lookup by the human, 2026-11-19)

- **Result (manual, performed by the human, not by the agent):** Checked by hand by the human on 2026-11-19: GitHub Advisory Database (ecosystem:maven query for software.amazon.awssdk:sts): 0 advisories. OSV (Maven): no results. Status: no known advisories. dependency-updater did not run or observe these lookups and records the human's stated result only.
- The github MCP server failed to connect in this session (CONNECTION_CLOSED). The agent fence refused `gh api` ("command not in this agent's Bash allowlist"). `curl` is outside the allowlist, and osv-scanner, trivy, and an sbt dependency-check plugin are not available. **No advisory lookup was performed by the agent for `sts`; the clean result above is the human's manual result.**
- Context, not a finding: the earlier review above found only GHSA-443w-3rq3-5m5h for SDK v2, and it affects the `cloudfront` module only. That review did not check `sts` individually.
- There are no new transitive artifacts, so `sts` itself is the only new item to look up.
- Lookups for the human (done by the human on 2026-11-19; result above):

```text
https://github.com/advisories?query=ecosystem%3Amaven+software.amazon.awssdk%3Asts
gh api -X GET /advisories -f ecosystem=maven -f affects=software.amazon.awssdk:sts
https://osv.dev/list?ecosystem=Maven&q=software.amazon.awssdk%3Asts
curl -s -d '{"package":{"ecosystem":"Maven","name":"software.amazon.awssdk:sts"},"version":"2.57.8"}' https://api.osv.dev/v1/query
```

If `sso` and `ssooidc` are ever added, run the same lookups for `software.amazon.awssdk:sso` and `software.amazon.awssdk:ssooidc`.

### Gate: `sbt check` after follow-up 3

| Command (repo root) | Exit | Result |
| --- | --- | --- |
| `sbt -batch -no-colors check` | 0 | `[success] Total time: 989 s`. `checkServicesRuntimeClasspath: self-test passed; no DuckDB in services; no STS in rag or services; ...`. Test summaries: 600, 361, 149, 153, 186, and 71 passed, 0 failed. markTestRun wrote `.last-test-run`. |

Caveat: the working tree has uncommitted changes from other agents (core, storage, build, infra). The PASS covers that tree as a whole. build-engineer's `sts` wiring was in place when the check ran, because the log shows the STS clause of `checkServicesRuntimeClasspath`.

Gate result: `sbt check` PASS. Advisory review: no known advisories for `sts` 2.57.8 (manual lookup by the human, 2026-11-19; agent tooling unavailable). Remaining advisories for `sts`: none.

### Follow-ups from follow-up 3

9. Done 2026-11-19 (human, manual): `sts` advisory lookups run by the human; GitHub Advisory Database 0 advisories, OSV no results. No hit to send back.
10. Done 2026-11-19 (human, manual): the bounded AWS integration suite was re-run on the final tree by the human (not by the agent) on 2026-11-19 at 10:11 AM, with the result 3 passed, 1 skipped (Neptune). dependency-updater did not run or observe this run and records the human's stated result only.
