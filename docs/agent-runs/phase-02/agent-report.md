STATUS: COMPLETE
  OWNER: build-engineer
  WORK ORDER: Phase 2 follow-up, step 1, report only. I read the current build tree and reported on it under the §8 contract, covering items a to e. No files were modified. Nothing was written under
  `docs/agent-runs/**`.
  FILES CREATED: none
  FILES MODIFIED: none
  COMMANDS RUN:
  - `cd /Users/mananpatel/CS441/scholarchain && ls -la project packaging/services modules && git status --short`: exit 0. Everything is still untracked (`.gitignore`, `.scalafmt.conf`, `build.sbt`, `modules/`,
  `packaging/`, `project/`, `records/`).
  - `find .../records .../modules -type f`: exit 0. Output is in `/Users/mananpatel/.claude/projects/-Users-mananpatel-CS441-scholarchain/68d8542e-579e-45dd-b8c4-eccab2977dd0/tool-results/bds43ebbu.txt`.
  - `which trivy grype osv-scanner dependency-check syft docker`: exit 1. Only `/usr/local/bin/docker` was found. The other five were "not found".
  - `grep -rniE "dependency-check|dependencycheck|snyk|osv|sbt-dependency" project build.sbt --include=*.scala --include=*.sbt` (unquoted): zsh rejected it with "no matches found: --include=*.scala", so the
  command never ran.
  - The same grep with quoted globs and `--exclude-dir=target`: no output, meaning no matches. The tool did not show the exit code.
  - Blocked by agent-fence and not executed: a `for` loop over the scanner names, `docker manifest inspect --verbose eclipse-temurin:17.0.20.1_1-jre-noble`, and `git -C ... status --short`.
  - I did not run `sbt` in this step.

  TEST RESULTS: NOT RUN in this step. `sbt check` would write `target/` and stamp `.claude/.last-test-run`, and this step forbids file changes. The only evidence of an earlier pass is in other files, not a fresh
  run:
  - `records/dependency-updates/2026-10-26-ledger-bootstrap.md` lines 33-34 record `sbt -batch -no-colors checkVersionLedger check` with exit 0 and "1/1 test passed".
  - The file `modules/core/target/test-reports/TEST-scholarchain.core.BuildSmokeSuite.xml` exists. I did not read its contents.

  VALIDATION RESULTS: Static reading only.
  - The module edges in `build.sbt` match CLAUDE.md (see section 3 below).
  - The drift check for decision (1) is confirmed for the four mirror values. It has a gap in `plugins.sbt` (item e).

  ASSUMPTIONS:
  - a. **Dependency vulnerability scanning: not run.** No scan has ever been run. What is missing:
    - No scanner is installed. `which` found no trivy, grype, osv-scanner, dependency-check, or syft.
    - The build has no dependency-check plugin. `project/plugins.sbt` contains only sbt-scalafmt, sbt-assembly, and `addDependencyTreePlugin`, and the grep for scanner plugins found nothing.
    - The github MCP was down. The ledger record (line 38) says it "failed to connect for this session" and marks advisory status UNKNOWN for every entry.
  - b. **Base image:**
    - `project/Versions.scala` line 17 is `eclipse-temurin:17.0.20.1_1-jre-noble@sha256:4cce82053312c6ae24fd3068fbebf78c8c8ef898a8d64bc9c11fc4456a1b8e82`.
    - Where it came from: the ledger record (line 6) says dependency-updater wrote my proposed content "verbatim". Line 25 says the digest was "reportedly pushed 2026-10-26 (same day), not independently verified".
  No file records how the digest was originally resolved.
    - **The digest is not verified against the registry.** My `docker manifest inspect` was blocked by the fence.
    - `Packaging.requirePinnedImage` (`project/Packaging.scala` lines 41-48) only checks the format `<repo>:<tag>@sha256:<64 hex>`. It does not prove the digest exists or matches the tag.
  - c. **Spark under Scala 3** (from `project/Dependencies.scala` lines 36-44 and `Versions.scala`):
    - spark-sql and spark-graphx are `%%` with `.cross(CrossVersion.for3Use2_13)`, so they resolve to `_2.13` artifacts. They are `Provided` in `sparkAnalytics` and `Test` in `tests`.
    - No `spark.implicits._` and no TypeTag-derived `Dataset` encoders, because they do not exist under Scala 3. Module code should use the DataFrame, Row, Column, and Java APIs. This is a code convention for
  spark-engineer, documented in the comment; the build does not enforce it.
    - Stay on the Scala 3.3 LTS line. `Versions.scala3 = "3.3.9"`, and the ledger note says it is kept there for `_2.13` interop.
    - scala-library 2.13 on the job classpath: Scala 3's runtime depends on scala-library 2.13, and EMR's Spark ships its own 2.13 scala-library. `Packaging.assemblySettings` does not exclude Scala from the fat
  jar, so the jar bundles its own copy. I did not check whether that version matches the cluster's.
    - EMR Spark 4.x on Java 17: not verified. I have no evidence of which EMR release, if any, ships Spark 4.1.3, or which Java it runs. Someone needs to check this read-only via aws-docs (spark-engineer or
  infra-engineer).
    - `ThisBuild / evictionErrorLevel := Level.Error` (build.sbt line 54) fails on incompatible evictions. The comment says it also catches `_3`/`_2.13` duplicates of the same library.
  - d. **Hadoop JVM flags** (`project/JvmOptions.scala`):
    - `jdkInternalsOpens` (lines 10-28):
      - `-XX:+IgnoreUnrecognizedVMOptions`
      - `--add-opens=java.base/` followed by each of: `java.lang`, `java.lang.invoke`, `java.lang.reflect`, `java.io`, `java.net`, `java.nio`, `java.util`, `java.util.concurrent`, `java.util.concurrent.atomic`,
  `jdk.internal.ref`, `sun.nio.ch`, `sun.nio.cs`, `sun.security.action`, `sun.util.calendar`. Every one ends in `=ALL-UNNAMED`.
      - `-Djdk.reflect.useDirectMethodHandle=false`
      - `-Dio.netty.tryReflectionSetAccessible=true`
    - Where they apply: `jdkInternalsTestSettings` (build.sbt lines 85-88) adds them to `Test / javaOptions` and `It / javaOptions` of `hadoop` (line 107), `sparkAnalytics` (line 123), and `tests` (line 155) only.
  They take effect because `Test / fork := true` (line 80) and `It / fork := true` (line 76) are set.
    - `testBase` (lines 31-36: `-Duser.timezone=UTC -Duser.language=en -Duser.country=US -Dfile.encoding=UTF-8`) applies to the Test and It configurations of every module and of `tests` (lines 76 and 81), and to
  the root project's It configuration (via `itSettings`).
    - Neither set is applied to `run`, to assembled jars, or to the runtime on EMR or in the container.
  - e. **Decision (1):** the drift check is confirmed for mirror drift, with one gap. Details are in section 2 under "Drift check".

  RISKS:
  - **Decision (1) condition is only partly met:** an extra `addSbtPlugin` with a literal version in `plugins.sbt` would pass the drift check undetected (details in section 2).
  - **Weak literal detection:** the literal check is line-based and only matches `%` followed by a quoted string starting with a digit. These forms would get past it:
    - a version string bound to a `val` first, then used as `% v`
    - a version split across lines
    - interpolated or parenthesized versions
    - any `*.sbt` or `*.scala` file below `project/` or `modules/` (`listFiles` is not recursive)
  - Vulnerability status of every dependency is unknown (item a).
  - The base image digest is unverified (item b).
  - Item c: the Scala 2.13 library version may differ between the fat jar and the cluster, and EMR support for Spark 4.1.3 on Java 17 is unverified.
  - `-XX:+IgnoreUnrecognizedVMOptions` would also silently swallow a mistyped flag.
  - `JvmOptions.scala` says the "spark-submit/EMR launch path applies them itself". That is not verified for Hadoop MapReduce tasks on Java 17.
  - `check` compiles the It sources (`It/compile`) but does not run integration tests. This is by design (build.sbt lines 15-17) and treats "all tests" as the Test configuration.

  MANUAL ACTION REQUIRED:
  - Resolve the base image digest against Docker Hub, or approve a fence allowlist entry for read-only `docker manifest inspect` or `docker buildx imagetools inspect`.
  - Provide a scanner (osv-scanner or trivy), a working github MCP, or approval for build-engineer to add an sbt vulnerability-scan plugin. Adding the plugin also needs a version key from dependency-updater.

  BLOCKED-ON OWNER: N/A for this step. Follow-ups to route:
  - dependency-updater: digest re-verification and the advisory review.
  - spark-engineer or infra-engineer: confirm the EMR Spark 4.x and Java 17 combination.
  - factory-engineer: wire `.claude/.last-test-run` into `test-stop.sh` and `docs/agents.md`, per decision (2).

  BLOCKED-ON EVIDENCE: agent-fence blocked `docker manifest inspect --verbose eclipse-temurin:17.0.20.1_1-jre-noble` and `git -C ... status --short` with "command not in this agent's Bash allowlist". Ledger record
  lines 36-41 say the advisory review was not performed.
  NEXT GATE:
  1. build-engineer step 2 (if routed): close the `plugins.sbt` gap so any `addSbtPlugin` with a literal version that is not a registered mirror fails `checkVersionLedger`. Include a test showing it fails without
  the fix.
  2. Then `sbt check` on the final tree.
  3. Then code-reviewer.





  STATUS: COMPLETE
  OWNER: build-engineer
  WORK ORDER: Phase 2, step 3. Part A: close the gaps in the version-ledger drift check and prove it with negative probes. Part B: show `sbt check` under JDK 17 with the marker moving T0 → T1, a failing run that
  leaves T1 alone, and T1 → T2 after cleanup.
  FILES CREATED: none in the repository. Scratch only: probe copies under /private/tmp/claude-501/-Users-mananpatel-CS441-scholarchain/68d8542e-579e-45dd-b8c4-eccab2977dd0/scratchpad/ (probe-base, p1-plugin-real …
  p7-stray-plugin) and logs (check1.log, check-fail.log, check2.log, p1.log–p7.log, pb.log). The failing suite was created and then deleted.
  FILES MODIFIED: /Users/mananpatel/CS441/scholarchain/project/VersionLedger.scala, /Users/mananpatel/CS441/scholarchain/build.sbt, /Users/mananpatel/CS441/scholarchain/project/plugins.sbt (comment only). The sbt
  run wrote /Users/mananpatel/CS441/scholarchain/.claude/.last-test-run, the ratified marker.
  COMMANDS RUN: see section 4. Every sbt exit code was captured with `; echo "exit=$?"`, with no pipe in front of it.
  TEST RESULTS: Pass run: `Passed: Total 1, Failed 0, Errors 0, Passed 1` (BuildSmokeSuite), exit 0. Failing run: `Failed: Total 2, Failed 1, Errors 0, Passed 1`, exit 1. Final run: `Passed: Total 1 …`, exit 0.
  VALIDATION RESULTS: The positive control passed `checkVersionLedger` (exit 0). All 7 negative probes failed it (exit 1) with the expected violation. `scalafmtSbtCheck` passes, and so does `sbt check` on the
  final tree.
  ASSUMPTIONS:
  - The four facts below are not re-verified in this step. Step 1's exact wording isn't in my context, so I've restated them from the current files:
    - Vulnerability scan: not run.
    - Base image: `eclipse-temurin:17.0.20.1_1-jre-noble@sha256:4cce82053312c6ae24fd3068fbebf78c8c8ef898a8d64bc9c11fc4456a1b8e82` (Versions.javaRuntimeImage). Digest not verified against registry.
    - Spark: there are no Scala 3 Spark artifacts. The build uses the `_2.13` artifacts via `CrossVersion.for3Use2_13`. Module code must stay on the DataFrame/Column/Java APIs, because `spark.implicits._` /
  TypeTag-derived Dataset encoders don't exist under Scala 3.
    - Hadoop/Spark JVM flags: forked tests in hadoop, sparkAnalytics and tests get `JvmOptions.jdkInternalsOpens`. That's `-XX:+IgnoreUnrecognizedVMOptions`, `--add-opens` for java.lang, java.lang.invoke,
  java.lang.reflect, java.io, java.net, java.nio, java.util, java.util.concurrent(.atomic), jdk.internal.ref, sun.nio.ch, sun.nio.cs, sun.security.action and sun.util.calendar, plus
  `-Djdk.reflect.useDirectMethodHandle=false` and `-Dio.netty.tryReflectionSetAccessible=true`. Every forked test JVM also gets UTC, en_US and UTF-8.
  - The project's own artifact version (`ThisBuild / version := "0.1.0"`) isn't a dependency version, so the scan masks it.
  RISKS:
  - The same four facts as above: no vulnerability scan was run, the digest is not verified against the registry, the Spark Scala 3 API limits apply, and the JDK-internals flags only cover local forked tests.
  - The scan now also covers module application sources (coordinate and `"org:name:1.2"` string patterns only). A module test fixture holding a string like `"a:b:1.0"` will fail `check`. If that happens, the
  module owner should raise it so I can adjust the pattern.
  - Comments are scanned, so a commented-out plugin declaration or `% "1.x"` in a build file fails the check.
  - A Metals-generated `project/metals.sbt` (gitignored) fails the check because it adds an unregistered plugin. This is deliberate, but it will hit Metals users.
  - Forked MUnit output still has ANSI colour codes despite `-no-colors`. This is cosmetic.
  MANUAL ACTION REQUIRED: Human review of the coverage limits listed in section 2, to confirm the approval condition ("drift check still fails on any other mismatch") is met to their satisfaction.
  BLOCKED-ON OWNER: none
  BLOCKED-ON EVIDENCE: N/A
  NEXT GATE: code-reviewer review of VersionLedger.scala and build.sbt, then the orchestrator commits.
