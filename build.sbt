// ScholarChain sbt build. Owner: build-engineer (docs/agents.md).
//
// ===================================================================================
// Environment-variable input surface
// -----------------------------------------------------------------------------------
// This build definition (build.sbt and project/*.scala) reads NO environment
// variables. Its behaviour depends only on the files in the repository and on the JDK
// running sbt, which must be Java 17 or newer (checked at load time).
//
// Outside the build definition, and not interpreted by it:
//   JAVA_HOME, SBT_OPTS, JAVA_OPTS, SBT_HOME  read by the sbt runner script to choose
//                                             the JVM and launcher options.
//   DOCKER_HOST, DOCKER_CONTEXT, DOCKER_CONFIG read by the docker CLI that `dockerLocal`
//                                             invokes. Local build only, never pushed.
// Forked test JVMs inherit the caller's environment unchanged. Tests under src/test must
// not need AWS credentials. Tests that do belong under src/it (configuration It), which
// `check` does not run.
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
// Aliases:
//   sbt fmt          format all Scala and sbt sources
//   sbt check        definition of done (see `checkSteps` below)
//   sbt packageJobs  fat jars for the EMR batch jobs (Hadoop and Spark are Provided)
//   sbt dockerLocal  build the services image locally (no push, digest-pinned base)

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
lazy val checkVersionLedgerSelfTest =
  taskKey[Unit]("Fail if the version-ledger scanner mis-flags timestamps or misses real versions.")
lazy val checkVersionLedger =
  taskKey[Unit](
    "Fail if version mirrors drift from project/Versions.scala or build files contain version literals."
  )

// Integration tests (may need AWS or other external services). Sources: src/it/scala.
// Not part of `check`. Run explicitly with `sbt It/test`.
lazy val It = config("it").extend(Test)

lazy val itSettings: Seq[Setting[_]] =
  inConfig(It)(Defaults.testSettings) ++
    org.scalafmt.sbt.ScalafmtPlugin.scalafmtConfigSettings(It) ++
    Seq(It / fork := true, It / javaOptions ++= JvmOptions.testBase)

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

lazy val storage = module("storage", "storage")
  .dependsOn(core)
  .settings(libraryDependencies += Dependencies.slf4jApi)

lazy val rag = module("rag", "rag")
  .dependsOn(core, storage)
  .settings(libraryDependencies += Dependencies.slf4jApi)

// Runtime composition. The logging implementation is Runtime-scoped here only.
lazy val services = module("services", "services")
  .dependsOn(core, storage, rag)
  .settings(Packaging.assemblySettings, Packaging.servicesDockerSettings)
  .settings(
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
  .settings(commonSettings, jdkInternalsTestSettings)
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
  "scalafmtSbtCheck",
  "scalafmtCheckAll",
  "It/scalafmtCheck",
  "Test/compile",
  "It/compile",
  // Runs all Test-configuration suites (unit and contract tests that do not need AWS),
  // then stamps .claude/.last-test-run only if they pass.
  "markTestRun"
)

addCommandAlias("fmt", "; scalafmtSbt; scalafmtAll; It/scalafmt")
addCommandAlias("check", checkSteps.mkString("; ", "; ", ""))
addCommandAlias("packageJobs", "; hadoop/assembly; sparkAnalytics/assembly")
addCommandAlias("dockerLocal", "; services/dockerBuildLocal")
