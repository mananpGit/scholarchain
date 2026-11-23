// ScholarChain sbt build. Owner: build-engineer (docs/agents.md).
//
// ===================================================================================
// Environment-variable input surface
// -----------------------------------------------------------------------------------
// This build definition (build.sbt and project/*.scala) reads exactly TWO environment
// variables, and only inside a task (never at load time). Neither carries credentials:
//   SCHOLARCHAIN_STORAGE_IT     opt-in gate for the storage AWS integration suite
//                               (storage/It/test). Only the value "1" enables it. See
//                               `storageItSettings`.
//   SCHOLARCHAIN_TESTS_AWS_IT   opt-in gate for the cross-module AWS suites
//                               (tests/It/test). Only the value "1" enables it. See
//                               `testsItSettings`.
// It also reads, inside the storage It javaOptions task only, two sbt JVM system
// properties and forwards each to the forked storage It JVM only when it is set
// (ItGate.storageForwardedProperties):
//   scholarchain.it.vectorIndex, scholarchain.it.allowLiveIndexWrites
// Inside the services dockerBuildLocal task only (alias `dockerLocal`), it reads the sbt
// JVM system property scholarchain.docker.platform (linux/amd64 or linux/arm64; unset
// builds for the host) and runs `git rev-parse --verify HEAD` and
// `git status --porcelain` to tag and label the image by commit (Packaging.dockerPlan).
// Otherwise its behaviour depends only on the files in the repository and on the JDK
// running sbt, which must be Java 17 or newer (checked at load time).
//
// Outside the build definition, and not interpreted by it:
//   JAVA_HOME, SBT_OPTS, JAVA_OPTS, SBT_HOME  read by the sbt runner script to choose
//                                             the JVM and launcher options.
//   DOCKER_HOST, DOCKER_CONTEXT, DOCKER_CONFIG read by the docker CLI that `dockerLocal`
//                                             invokes. Local build only, never pushed.
// Forked test JVMs inherit the caller's environment. The build adds one variable to it,
// for the forked storage/DockerTest JVM only (it sets, never reads, this variable):
//   TESTCONTAINERS_RYUK_CONTAINER_IMAGE = Versions.ryukImage
// Tests under src/test must
// not need AWS credentials. Tests that do belong under src/it (configuration It), which
// `check` compiles and format-checks but does not run. The AWS SDK in a forked It JVM
// finds credentials through its default provider chain (AWS_PROFILE, SSO cache, etc.);
// the build never names a profile, key, region, or endpoint.
//
// Opt-in suites (none runs in `check`; a human runs them):
//   SCHOLARCHAIN_STORAGE_IT=1 AWS_PROFILE=<profile> sbt storage/It/test
//       Bounded AWS integration suite. Sources: modules/storage/src/it/scala.
//       Optional -Dscholarchain.it.vectorIndex=<name> and
//       -Dscholarchain.it.allowLiveIndexWrites=true on the sbt command line are forwarded.
//   SCHOLARCHAIN_TESTS_AWS_IT=1 AWS_PROFILE=<profile> sbt tests/It/test
//       Cross-module AWS suites (test-engineer). Sources: tests/src/it/scala.
//   sbt storage/DockerTest/test
//       DynamoDB Local through Testcontainers. Sources: modules/storage/src/docker-test/scala.
//       Suites skip themselves when no Docker daemon is reachable.
//       Images are digest-pinned in project/Versions.scala and shape-checked by
//       Packaging.requirePinnedImage when the forked JVM's options are computed:
//         Versions.dynamodbLocalImage  -> -Dscholarchain.storage.dynamodbLocalImage
//         Versions.ryukImage           -> env TESTCONTAINERS_RYUK_CONTAINER_IMAGE
//       Before relying on them, a human verifies each digest against the registry:
//         docker buildx imagetools inspect amazon/dynamodb-local:3.3.2
//         docker buildx imagetools inspect testcontainers/ryuk:0.14.0
// See `storageItSettings` and `storageDockerTestSettings` for the gates.
//
// Adding an environment-variable input requires documenting it here first.
// ===================================================================================
//
// Versions: every version is a Versions.<key> reference to project/Versions.scala, the
// ledger owned by dependency-updater. The only literal mirrors (build.properties,
// .scalafmt.conf, the registered plugins in plugins.sbt) are checked against the ledger
// by `checkVersionLedger`, which also fails on unregistered plugins and on version
// literals in any *.sbt/*.scala file in the tree. Coverage and known limits are listed in
// project/VersionLedger.scala.
//
// Module boundaries: project/ModuleBoundaries.scala encodes the CLAUDE.md table.
// Forbidden edges fail at project load and in `checkModuleBoundaries`.
//
// Runtime isolation: project/RuntimeIsolation.scala. `checkRuntimeIsolation` fails if any
// rag or services source references the batch loader (`scholarchain.storage.loader`) or
// DuckDB (`org.duckdb`, `jdbc:duckdb`). Both are on rag's compile classpath through storage
// but are not available at runtime. `checkRuntimeIsolationSelfTest` plants references in
// memory and fails if any is missed. `checkImagePins` shape-checks every image pin.
//
// Aliases:
//   sbt fmt          format all Scala and sbt sources
//   sbt check        definition of done (see `checkSteps` below)
//   sbt packageJobs  fat jars for the EMR batch jobs (Hadoop and Spark are Provided)
//   sbt dockerLocal  build the services image locally (no push, digest-pinned base).
//                    Tags scholarchain-scholarchain-services:<version> always, plus
//                    :<full git SHA> only for a clean tree. Labels
//                    org.opencontainers.image.revision (<sha>, or <sha>-dirty) and
//                    org.opencontainers.image.version. For Fargate ARM64 from any host:
//                    sbt -Dscholarchain.docker.platform=linux/arm64 dockerLocal

// ---- Build-wide settings ----------------------------------------------------------

ThisBuild / organization := "scholarchain"
ThisBuild / version := "0.1.0"
ThisBuild / scalaVersion := Versions.scala3
ThisBuild / scalacOptions ++= Seq(
  "-release",
  Versions.javaRelease,
  "-encoding",
  "UTF-8",
  "-deprecation",
  "-feature",
  "-unchecked"
)
ThisBuild / javacOptions ++= Seq("--release", Versions.javaRelease, "-encoding", "UTF-8")
ThisBuild / versionScheme := Some("early-semver")

// Fail fast on missing version declarations, conflicting cross-version suffixes
// (e.g. a _3 and a _2.13 copy of the same library), and incompatible evictions.
ThisBuild / evictionErrorLevel := Level.Error

// ---- Custom tasks -----------------------------------------------------------------

lazy val markTestRun =
  taskKey[Unit](
    "Run every Test-configuration suite in the build and, only if all pass, stamp .claude/.last-test-run."
  )
lazy val checkModuleBoundaries =
  taskKey[Unit]("Fail if any inter-module edge or core library violates the CLAUDE.md boundaries.")
lazy val checkServicesRuntimeClasspath =
  taskKey[Unit](
    "Fail if DuckDB reaches the services runtime classpath, STS reaches rag or services, or Netty, Apache HTTP or Testcontainers reach a runtime classpath."
  )
lazy val checkRuntimeIsolation =
  taskKey[Unit](
    "Fail if any rag or services source references scholarchain.storage.loader or org.duckdb."
  )
lazy val checkRuntimeIsolationSelfTest =
  taskKey[Unit]("Fail if the runtime-isolation scanner misses an in-memory planted reference.")
lazy val checkImagePins =
  taskKey[Unit](
    "Fail if any image pin in project/Versions.scala is not <repo>:<tag>@sha256:<64 hex>."
  )
lazy val checkItGateSelfTest =
  taskKey[Unit](
    "Fail if the It gate predicate or property forwarding misbehaves, or a closed It gate has no filter."
  )
lazy val checkDockerPlanSelfTest =
  taskKey[Unit](
    "Fail if dockerLocal's SHA tag, dirty-tree, OCI label, or platform logic misbehaves."
  )
lazy val checkVersionLedgerSelfTest =
  taskKey[Unit]("Fail if the version-ledger scanner mis-flags timestamps or misses real versions.")
lazy val checkVersionLedger =
  taskKey[Unit](
    "Fail if version mirrors drift from project/Versions.scala or build files contain version literals."
  )

// Integration tests (may need AWS or other external services). Sources: src/it/scala.
// Not part of `check` (which only compiles them). `sbt It/test` from the root runs only the
// gated configurations whose variable is "1" (storage: SCHOLARCHAIN_STORAGE_IT,
// tests: SCHOLARCHAIN_TESTS_AWS_IT); see `itGateSettings`.
lazy val It = config("it").extend(Test)

lazy val itSettings: Seq[Setting[_]] =
  inConfig(It)(Defaults.testSettings) ++
    org.scalafmt.sbt.ScalafmtPlugin.scalafmtConfigSettings(It) ++
    Seq(It / fork := true, It / javaOptions ++= JvmOptions.testBase)

// ---- Storage opt-in suites (outside `check` for running; formatted and compiled by it) --

// (a) Bounded AWS integration suite: configuration It of `storage`.
// Gate: the environment variable SCHOLARCHAIN_STORAGE_IT, read when the task runs.
//   - Unless it is exactly "1", sbt filters out every storage It suite, so
//     `sbt storage/It/test` runs nothing, makes no AWS call, and exits 0.
//   - The forked It JVM always receives -Dscholarchain.storage.it.enabled=true|false.
//     Storage suites must also check that property (munit `assume`), so a suite started
//     outside sbt (for example from an IDE) without the property skips instead of
//     calling AWS. The property is the shared mechanism; the filter is the backstop.
// Credentials come only from the AWS SDK default provider chain in the inherited
// environment (AWS_PROFILE, AWS_REGION). The build sets none of them.
// The storage It JVM also receives scholarchain.it.vectorIndex and
// scholarchain.it.allowLiveIndexWrites, each only when set on the sbt command line.
lazy val storageItProperty = "scholarchain.storage.it.enabled"

def storageItEnabled: Boolean = ItGate.enabled(sys.env, ItGate.storageEnvVar)

/** Build-level It gate: unless `envVar` is exactly "1" when the task runs, every It suite of
  * the project is filtered out (it runs nothing and exits 0). Forked It JVMs inherit the
  * caller's environment, so an enabled run still sees the variable and AWS_PROFILE.
  */
def itGateSettings(label: String, envVar: String): Seq[Setting[_]] = Seq(
  It / testOptions := {
    val base = (It / testOptions).value
    val log = streams.value.log
    if (ItGate.enabled(sys.env, envVar)) base
    else {
      log.info(s"$label/It: $envVar is not 1; skipping all AWS integration suites")
      base :+ Tests.Filter(_ => false)
    }
  }
)

lazy val storageItSettings: Seq[Setting[_]] =
  itGateSettings("storage", ItGate.storageEnvVar) ++ Seq(
    It / javaOptions += s"-D$storageItProperty=$storageItEnabled",
    It / javaOptions ++= ItGate.forwardedProperties(
      sys.props,
      ItGate.storageForwardedProperties
    )
  )

// tests/It (cross-module AWS suites, test-engineer): gated by SCHOLARCHAIN_TESTS_AWS_IT.
// Second layer behind the in-suite guard in
// tests/src/test/scala/scholarchain/tests/aws/AwsGuardedSuite.scala, which reads the same
// variable in the forked JVM.
lazy val testsItSettings: Seq[Setting[_]] = itGateSettings("tests", ItGate.testsEnvVar)

// (b) DynamoDB Local container suite: configuration DockerTest of `storage`, sources in
// src/docker-test/scala, run with `sbt storage/DockerTest/test`. Testcontainers is on
// this configuration's classpath only. Suites skip themselves when no Docker daemon is
// reachable (munit `assume(DockerClientFactory.instance().isDockerAvailable())`), so a
// stopped daemon is a skip, not a failure.
// Image pins (values in project/Versions.scala, owned by dependency-updater):
//   - DynamoDB Local: passed as -Dscholarchain.storage.dynamodbLocalImage=<pin>.
//   - Ryuk (Testcontainers' reaper): passed as TESTCONTAINERS_RYUK_CONTAINER_IMAGE=<pin>.
//     Testcontainers 2.0.5 reads that variable for property ryuk.container.image before
//     ~/.testcontainers.properties and a classpath testcontainers.properties.
// Both are checked with Packaging.requirePinnedImage inside the tasks, so a malformed pin
// fails `storage/DockerTest/test` (and `show storage/DockerTest/javaOptions|envVars`),
// not project load. Whether the @sha256 digest survives Testcontainers' image
// substitution has not been verified against a running Docker daemon.
lazy val DockerTest = config("docker-test").extend(Test)

lazy val storageDockerTestSettings: Seq[Setting[_]] =
  inConfig(DockerTest)(Defaults.testSettings) ++
    org.scalafmt.sbt.ScalafmtPlugin.scalafmtConfigSettings(DockerTest) ++
    Seq(
      DockerTest / fork := true,
      // JvmOptions.testBase is inherited from Test / javaOptions (DockerTest extends Test),
      // so it is not appended again here.
      DockerTest / javaOptions += {
        val image = Packaging.requirePinnedImage(
          "dynamodbLocalImage",
          Versions.dynamodbLocalImage,
          "storage/DockerTest/test"
        )
        s"-Dscholarchain.storage.dynamodbLocalImage=$image"
      },
      DockerTest / envVars ++= Map(
        "TESTCONTAINERS_RYUK_CONTAINER_IMAGE" -> Packaging.requirePinnedImage(
          "ryukImage",
          Versions.ryukImage,
          "storage/DockerTest/test"
        )
      ),
      libraryDependencies += Dependencies.testcontainers % DockerTest
    )

lazy val commonSettings: Seq[Setting[_]] = itSettings ++ Seq(
  libraryDependencies += Dependencies.munit % Test,
  Test / fork := true,
  Test / javaOptions ++= JvmOptions.testBase
)

/** Settings for modules whose tests start Hadoop or Spark in-process on JDK 17. */
lazy val jdkInternalsTestSettings: Seq[Setting[_]] = Seq(
  Test / javaOptions ++= JvmOptions.jdkInternalsOpens,
  It / javaOptions ++= JvmOptions.jdkInternalsOpens
)

def module(id: String, dir: String): Project =
  Project(id, file("modules") / dir)
    .configs(It)
    .settings(commonSettings)
    .settings(name := s"scholarchain-$dir")

// ---- Modules (edges must match CLAUDE.md; see project/ModuleBoundaries.scala) --------

// Leaf: Scala stdlib plus approved serialization/config libraries only.
lazy val core = module("core", "core")
  .settings(
    libraryDependencies ++= Seq(Dependencies.upickle, Dependencies.typesafeConfig)
  )

// Batch leaf (EMR). Hadoop is Provided by the cluster.
lazy val hadoop = module("hadoop", "hadoop")
  .dependsOn(core)
  .settings(jdkInternalsTestSettings, Packaging.assemblySettings)
  .settings(
    libraryDependencies ++= Seq(
      Dependencies.hadoopClientApi % Provided,
      Dependencies.hadoopClientRuntime % Provided
    )
  )

lazy val entityResolution = module("entityResolution", "entity-resolution")
  .dependsOn(core)
  .settings(libraryDependencies += Dependencies.slf4jApi)

// Batch leaf (EMR). Spark is Provided by the cluster and uses _2.13 artifacts (see
// project/Dependencies.scala).
lazy val sparkAnalytics = module("sparkAnalytics", "spark")
  .dependsOn(core, entityResolution)
  .settings(jdkInternalsTestSettings, Packaging.assemblySettings)
  .settings(
    libraryDependencies ++= Seq(
      Dependencies.sparkSql % Provided,
      Dependencies.sparkGraphx % Provided
    )
  )

// AWS SDK clients (one sync HTTP client, url-connection-client) and DuckDB for the batch
// loader. slf4j-api 2.x is declared here so it evicts the 1.7.x that the SDK and
// Testcontainers request transitively.
lazy val storage = module("storage", "storage")
  .dependsOn(core)
  .configs(DockerTest)
  .settings(storageItSettings, storageDockerTestSettings)
  .settings(
    libraryDependencies ++= Seq(Dependencies.slf4jApi, Dependencies.duckdbJdbc) ++
      Dependencies.awsSdkStorage,
    // STS at Runtime only: the SDK loads it reflectively to assume a role from a profile
    // (role_arn + source_profile). Runtime scope puts it on `storage/runMain` (the human-run
    // batch loader, scholarchain.storage.loader.*) and on storage Test, It and DockerTest,
    // but not on storage's compile classpath, so no storage code can reference it.
    // rag and services exclude it (Packaging.storageOnlyCredentialLibraries).
    libraryDependencies += Dependencies.awsSts % Runtime
  )

// rag never builds AWS clients, so storage's credential-only libraries (STS) are excluded.
lazy val rag = module("rag", "rag")
  .dependsOn(core, storage)
  .settings(
    excludeDependencies ++= Packaging.storageOnlyCredentialLibraries,
    libraryDependencies += Dependencies.slf4jApi
  )

// Runtime composition. The logging implementation is Runtime-scoped here only.
// The runtime only reads stores. DuckDB (batch loader, large native library) is excluded
// from every services classpath, so it is not in the assembly or the Docker image.
// Storage code reachable from services must therefore never touch DuckDB classes.
// `checkServicesRuntimeClasspath` (part of `check`) enforces the exclusion.
lazy val services = module("services", "services")
  .dependsOn(core, storage, rag)
  .settings(Packaging.assemblySettings, Packaging.servicesDockerSettings)
  .settings(
    excludeDependencies ++= Packaging.servicesExcludedLibraries ++
      Packaging.storageOnlyCredentialLibraries,
    libraryDependencies ++= Seq(
      Dependencies.slf4jApi,
      Dependencies.logbackClassic % Runtime
    )
  )

// Cross-module and adversarial tests (owned by test-engineer). Test scope only.
// Provided cluster libraries are not inherited through project edges, so they are
// added here in Test scope.
lazy val tests = Project("tests", file("tests"))
  .configs(It)
  .settings(commonSettings, jdkInternalsTestSettings, testsItSettings)
  .settings(
    name := "scholarchain-tests",
    publish / skip := true,
    libraryDependencies ++= Seq(
      Dependencies.hadoopClientApi % Test,
      Dependencies.hadoopClientRuntime % Test,
      Dependencies.sparkSql % Test,
      Dependencies.sparkGraphx % Test
    )
  )
  .dependsOn(
    core % "test->compile;test->test",
    hadoop % "test->compile;test->test",
    entityResolution % "test->compile;test->test",
    sparkAnalytics % "test->compile;test->test",
    storage % "test->compile;test->test",
    rag % "test->compile;test->test",
    services % "test->compile;test->test"
  )

// ---- Root (aggregation only) --------------------------------------------------------

lazy val allProjects: Seq[ProjectReference] =
  Seq(core, hadoop, entityResolution, sparkAnalytics, storage, rag, services, tests)

lazy val root = Project("scholarchain", file("."))
  .aggregate(allProjects: _*)
  .configs(It)
  .settings(itSettings)
  .settings(
    name := "scholarchain",
    publish / skip := true,
    checkModuleBoundaries := {
      val ids = loadedBuild.value.allProjectRefs.map(_._1.project)
      ModuleBoundaries.failIfAny(
        "checkModuleBoundaries",
        ModuleBoundaries.unregisteredProjects(ids) ++
          ModuleBoundaries.edgeViolations(buildDependencies.value) ++
          ModuleBoundaries.coreLibraryViolations((core / libraryDependencies).value)
      )
      streams.value.log.info(s"checkModuleBoundaries: ${ids.size} projects, all edges allowed")
    },
    checkServicesRuntimeClasspath := {
      val selfTestFailures = Packaging.runtimeViolationsSelfTest()
      if (selfTestFailures.nonEmpty)
        throw new sbt.internal.util.MessageOnlyException(
          s"checkServicesRuntimeClasspath self-test: ${selfTestFailures.size} failure(s):\n" +
            selfTestFailures.map("  - " + _).mkString("\n")
        )
      def mods(cp: Classpath): Seq[ModuleID] = cp.flatMap(_.get(moduleID.key))
      val resolved = Seq(
        "storage" -> mods((storage / Runtime / dependencyClasspath).value),
        "rag" -> mods((rag / Runtime / dependencyClasspath).value),
        "services" -> mods((services / Runtime / dependencyClasspath).value)
      )
      val problems = resolved.flatMap { case (p, ms) => Packaging.runtimeViolations(p, ms) }
      if (problems.nonEmpty)
        throw new sbt.internal.util.MessageOnlyException(
          s"checkServicesRuntimeClasspath: ${problems.size} violation(s):\n" +
            problems.map("  - " + _).mkString("\n")
        )
      streams.value.log.info(
        "checkServicesRuntimeClasspath: self-test passed; no DuckDB in services; no STS in " +
          "rag or services; no Netty, Apache HTTP or " +
          "Testcontainers in storage, rag or services runtime classpaths"
      )
    },
    checkRuntimeIsolationSelfTest := {
      val failures = RuntimeIsolation.selfTest()
      if (failures.nonEmpty)
        throw new sbt.internal.util.MessageOnlyException(
          s"checkRuntimeIsolationSelfTest: ${failures.size} failure(s):\n" +
            failures.map("  - " + _).mkString("\n")
        )
      streams.value.log.info("checkRuntimeIsolationSelfTest: every planted reference is caught")
    },
    checkRuntimeIsolation := {
      val base = (ThisBuild / baseDirectory).value
      val violations = RuntimeIsolation.violations(base)
      if (violations.nonEmpty)
        throw new sbt.internal.util.MessageOnlyException(
          s"checkRuntimeIsolation: ${violations.size} violation(s):\n" +
            violations.map("  - " + _).mkString("\n")
        )
      streams.value.log.info(
        s"checkRuntimeIsolation: ${RuntimeIsolation.sources(base).size} rag/services source " +
          "file(s) free of scholarchain.storage.loader and org.duckdb references"
      )
    },
    checkImagePins := {
      val pins = Seq(
        ("javaRuntimeImage", Versions.javaRuntimeImage, "dockerLocal"),
        ("dynamodbLocalImage", Versions.dynamodbLocalImage, "storage/DockerTest/test"),
        ("ryukImage", Versions.ryukImage, "storage/DockerTest/test")
      )
      pins.foreach { case (key, image, usedBy) => Packaging.requirePinnedImage(key, image, usedBy) }
      streams.value.log.info(
        s"checkImagePins: ${pins.map(_._1).mkString(", ")} pinned as <repo>:<tag>@sha256:<digest>"
      )
    },
    checkItGateSelfTest := {
      val failures = Seq.newBuilder[String]
      failures ++= ItGate.selfTest()
      // Wiring: with a gate closed in this sbt JVM, the project's It options must carry a
      // filter that rejects a suite name. With the gate open, no wiring check is made.
      val gated = Seq(
        ("storage", ItGate.storageEnvVar, (storage / It / testOptions).value),
        ("tests", ItGate.testsEnvVar, (tests / It / testOptions).value)
      )
      gated.foreach { case (p, envVar, opts) =>
        if (!ItGate.enabled(sys.env, envVar)) {
          val filters = opts.collect { case f: Tests.Filter => f.filterTest }
          if (!filters.exists(f => !f("scholarchain.probe.AnyItSuite")))
            failures += s"$p/It: $envVar is not 1 but no Tests.Filter rejects suites"
        }
      }
      val all = failures.result()
      if (all.nonEmpty)
        throw new sbt.internal.util.MessageOnlyException(
          s"checkItGateSelfTest: ${all.size} failure(s):\n" + all.map("  - " + _).mkString("\n")
        )
      streams.value.log.info(
        "checkItGateSelfTest: predicate and forwarding hold; closed It gates filter all suites"
      )
    },
    checkDockerPlanSelfTest := {
      val failures = Packaging.dockerPlanSelfTest()
      if (failures.nonEmpty)
        throw new sbt.internal.util.MessageOnlyException(
          s"checkDockerPlanSelfTest: ${failures.size} failure(s):\n" +
            failures.map("  - " + _).mkString("\n")
        )
      streams.value.log.info(
        "checkDockerPlanSelfTest: clean trees get version and SHA tags; dirty trees get no " +
          "SHA tag and a <sha>-dirty revision label; platform values are validated"
      )
    },
    checkVersionLedgerSelfTest := {
      val failures = VersionLedger.selfTest()
      if (failures.nonEmpty)
        throw new sbt.internal.util.MessageOnlyException(
          s"checkVersionLedgerSelfTest: ${failures.size} failure(s):\n" +
            failures.map("  - " + _).mkString("\n")
        )
      streams.value.log.info("checkVersionLedgerSelfTest: scanner expectations hold")
    },
    checkVersionLedger := {
      val base = (ThisBuild / baseDirectory).value
      val violations = VersionLedger.violations(base)
      if (violations.nonEmpty)
        throw new sbt.internal.util.MessageOnlyException(
          s"checkVersionLedger: ${violations.size} violation(s):\n" +
            violations.map("  - " + _).mkString("\n")
        )
      streams.value.log.info(
        s"checkVersionLedger: mirrors match project/Versions.scala; " +
          s"${VersionLedger.scannedFileCount(base)} build/source files free of version literals"
      )
    },
    markTestRun := {
      // Every Test suite in every project. If any fails, this task fails and the stamp
      // is not written.
      val _ = (Test / test).all(ScopeFilter(inAnyProject, inConfigurations(Test))).value
      val stamp = (ThisBuild / baseDirectory).value / ".claude" / ".last-test-run"
      IO.write(stamp, java.time.Instant.now().toString + "\n")
      streams.value.log.info(s"markTestRun: all tests passed; wrote ${stamp.getName}")
    }
  )

// ---- Load-time guards ---------------------------------------------------------------

Global / onLoad := {
  val edgeProblems = ModuleBoundaries.edgeViolations(buildDependencies.value)
  val previous = (Global / onLoad).value
  previous.andThen { state =>
    val spec = sys.props.getOrElse("java.specification.version", "0")
    val major = scala.util.Try(spec.stripPrefix("1.").takeWhile(_.isDigit).toInt).getOrElse(0)
    if (major < Versions.javaRelease.toInt)
      throw new sbt.internal.util.MessageOnlyException(
        s"ScholarChain needs JDK ${Versions.javaRelease}+ to run sbt; found $spec"
      )
    ModuleBoundaries.failIfAny("project load", edgeProblems)
    state
  }
}

// ---- Aliases ------------------------------------------------------------------------

lazy val checkSteps: Seq[String] = Seq(
  "checkModuleBoundaries",
  "checkVersionLedgerSelfTest",
  "checkVersionLedger",
  "checkItGateSelfTest",
  "checkImagePins",
  "checkDockerPlanSelfTest",
  "checkRuntimeIsolationSelfTest",
  "checkRuntimeIsolation",
  "checkServicesRuntimeClasspath",
  "scalafmtSbtCheck",
  "scalafmtCheckAll",
  "It/scalafmtCheck",
  "storage/DockerTest/scalafmtCheck",
  "Test/compile",
  // Opt-in suites are compiled (so they cannot rot) but never run here.
  "It/compile",
  "storage/DockerTest/compile",
  // Runs all Test-configuration suites (unit and contract tests that do not need AWS),
  // then stamps .claude/.last-test-run only if they pass.
  "markTestRun"
)

addCommandAlias("fmt", "; scalafmtSbt; scalafmtAll; It/scalafmt; storage/DockerTest/scalafmt")
addCommandAlias("check", checkSteps.mkString("; ", "; ", ""))
addCommandAlias("packageJobs", "; hadoop/assembly; sparkAnalytics/assembly")
addCommandAlias("dockerLocal", "; services/dockerBuildLocal")
