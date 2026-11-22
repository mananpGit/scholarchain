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

  // ---- AWS SDK for Java v2 (storage adapters and loaders) ----
  // Every service client declares apache-client and netty-nio-client as runtime
  // dependencies. ScholarChain uses one synchronous HTTP implementation,
  // url-connection-client (JDK HttpURLConnection, no third-party HTTP stack), so the
  // other two are excluded on each service coordinate. Per-coordinate exclusions travel
  // with storage's module descriptor, so rag, services and tests inherit them.
  // No BOM: sbt does not import Maven BOMs, and every artifact below already shares
  // Versions.awsSdkV2.
  private val awsSdkOrg = "software.amazon.awssdk"

  /** HTTP implementations that are not used. Excluding them keeps Netty and Apache
    * HttpClient off the classpath and leaves the SDK exactly one implementation to load.
    */
  val awsSdkUnusedHttpClients: Seq[(String, String)] = Seq(
    awsSdkOrg -> "netty-nio-client",
    awsSdkOrg -> "apache-client",
    awsSdkOrg -> "apache5-client"
  )

  private def awsSdk(artifact: String): ModuleID =
    awsSdkUnusedHttpClients.foldLeft(awsSdkOrg % artifact % Versions.awsSdkV2) {
      case (m, (org, name)) => m.exclude(org, name)
    }

  val awsS3: ModuleID = awsSdk("s3")
  val awsDynamoDb: ModuleID = awsSdk("dynamodb")
  val awsS3Vectors: ModuleID = awsSdk("s3vectors")
  val awsNeptuneData: ModuleID = awsSdk("neptunedata")
  // Secrets Manager: storage's runtime secret sources (for example the LLM API key).
  // Declared on storage only; rag and services reach it only through storage's adapters.
  val awsSecretsManager: ModuleID = awsSdk("secretsmanager")
  val awsUrlConnectionClient: ModuleID = awsSdkOrg % "url-connection-client" % Versions.awsSdkV2

  val awsSdkStorage: Seq[ModuleID] =
    Seq(
      awsS3,
      awsDynamoDb,
      awsS3Vectors,
      awsNeptuneData,
      awsSecretsManager,
      awsUrlConnectionClient
    )

  // STS: the SDK's default credentials chain (ProfileCredentialsProvider) loads it
  // reflectively to resolve profiles that assume a role (role_arn + source_profile, or
  // credential_source) and fails without it. No code references it. build.sbt adds it to
  // storage at Runtime scope only (batch loader via storage/runMain, storage Test, It and
  // DockerTest) and excludes it from rag and services; `checkServicesRuntimeClasspath`
  // enforces that. SSO profiles (sso_session / sso_start_url) would also need "sso" and
  // "ssooidc"; they are not added because the profiles in use assume roles, not SSO.
  val awsSts: ModuleID = awsSdk("sts")

  // ---- DuckDB (batch loader only: reads the Spark Parquet export without Hadoop) ----
  // Bundles native libraries for several platforms. build.sbt keeps it out of the
  // services runtime classpath and assembly; see `checkServicesRuntimeClasspath`.
  val duckdbJdbc: ModuleID = "org.duckdb" % "duckdb_jdbc" % Versions.duckdbJdbc

  // ---- Testcontainers (storage DockerTest configuration only, never Test or Compile) ----
  val testcontainers: ModuleID = "org.testcontainers" % "testcontainers" % Versions.testcontainers
}
