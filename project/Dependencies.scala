import sbt._

/** Library coordinates. Owner: build-engineer.
  *
  * Coordinates only: every version is a reference to `Versions.<key>` in
  * project/Versions.scala, the approved dependency ledger owned by dependency-updater.
  * Scopes (Provided, Test, Runtime) are applied in build.sbt, not here.
  *
  * Adding a library needs both a coordinate here (build-engineer) and a version key in
  * Versions.scala (dependency-updater), routed by the orchestrator.
  */
object Dependencies {

  // ---- Serialization and configuration (the only libraries core may use) ----
  // The single JSON library for the whole codebase.
  val upickle: ModuleID = "com.lihaoyi" %% "upickle" % Versions.upickle
  // Java library, no Scala binary suffix.
  val typesafeConfig: ModuleID = "com.typesafe" % "config" % Versions.typesafeConfig

  // ---- Logging ----
  // API at compile scope in library modules. Implementation only at Runtime scope in
  // runnable modules.
  val slf4jApi: ModuleID = "org.slf4j" % "slf4j-api" % Versions.slf4j
  val logbackClassic: ModuleID = "ch.qos.logback" % "logback-classic" % Versions.logback

  // ---- Test (the single test framework) ----
  val munit: ModuleID = "org.scalameta" %% "munit" % Versions.munit

  // ---- Hadoop (Java API, shaded client; Provided because EMR supplies it) ----
  // The shaded client jars relocate Guava, Jackson, protobuf, etc. so they do not
  // conflict with application dependencies.
  val hadoopClientApi: ModuleID = "org.apache.hadoop" % "hadoop-client-api" % Versions.hadoop
  val hadoopClientRuntime: ModuleID =
    "org.apache.hadoop" % "hadoop-client-runtime" % Versions.hadoop

  // ---- Spark (Provided because EMR supplies it) ----
  // Spark publishes no Scala 3 artifacts. Scala 3 can consume the _2.13 artifacts
  // through the TASTy/2.13 pickle interop, so these are pinned to _2.13. Module code
  // should stay on the DataFrame/Column/Java APIs: Dataset encoders derived from
  // Scala 2 TypeTags (spark.implicits._) do not exist under Scala 3.
  val sparkSql: ModuleID =
    ("org.apache.spark" %% "spark-sql" % Versions.spark).cross(CrossVersion.for3Use2_13)
  val sparkGraphx: ModuleID =
    ("org.apache.spark" %% "spark-graphx" % Versions.spark).cross(CrossVersion.for3Use2_13)
}
