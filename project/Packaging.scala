import sbt._
import sbt.Keys._
import sbtassembly.AssemblyPlugin.autoImport._
import sbtassembly.{MergeStrategy, PathList}

import scala.sys.process._

/** Assembly and local container packaging. Owner: build-engineer.
  *
  * Packaging only: no secrets, cloud endpoints, registries, or deployment steps.
  * Pushing images and deploying are owned by infra-engineer scripts and deploy-engineer.
  */
object Packaging {

  val dockerBuildLocal =
    taskKey[Unit]("Build the services image locally from packaging/services/Dockerfile (no push).")

  /** Fat-jar settings shared by job modules (hadoop, sparkAnalytics) and services.
    * Provided dependencies (Hadoop, Spark) are excluded by sbt-assembly automatically.
    */
  val assemblySettings: Seq[Setting[_]] = Seq(
    assembly / assemblyJarName := s"${name.value}-${version.value}.jar",
    assembly / test := {},
    assembly / assemblyMergeStrategy := {
      val fallback = (assembly / assemblyMergeStrategy).value

      {
        case "module-info.class" => MergeStrategy.discard
        case PathList("META-INF", "versions", _, "module-info.class") => MergeStrategy.discard
        case PathList("META-INF", "services", _*) => MergeStrategy.filterDistinctLines
        case "reference.conf" => MergeStrategy.concat
        case PathList("META-INF", file)
            if file.endsWith(".SF") || file.endsWith(".DSA") || file.endsWith(".RSA") =>
          MergeStrategy.discard
        case other => fallback(other)
      }
    }
  )

  /** Libraries excluded from every services classpath (and so from its assembly and
    * image). DuckDB is the batch loader's Parquet reader and bundles native libraries.
    */
  val servicesExcludedLibraries: Seq[ExclusionRule] = Seq(
    ExclusionRule("org.duckdb", "duckdb_jdbc")
  )

  /** Libraries storage carries only for human-run credential resolution (the batch loader
    * and the It suite), excluded from rag and services. STS lets the AWS SDK's default
    * credentials chain assume a role from a profile. The services runtime gets credentials
    * from its task role (container credentials provider), which does not need STS.
    */
  val storageOnlyCredentialLibraries: Seq[ExclusionRule] = Seq(
    ExclusionRule(Dependencies.awsSts.organization, Dependencies.awsSts.name)
  )

  private def pairs(rules: Seq[ExclusionRule]): Seq[(String, String)] =
    rules.map(r => r.organization -> r.name)

  /** (organization, name-or-"*") pairs that must not be on a runtime classpath. The
    * AWS SDK's Netty and Apache HTTP clients are excluded in project/Dependencies.scala,
    * and Testcontainers belongs to storage's DockerTest configuration only.
    */
  private val neverAtRuntime: Seq[(String, String)] =
    Dependencies.awsSdkUnusedHttpClients ++ Seq(
      "io.netty" -> "*",
      "org.testcontainers" -> "*"
    )

  /** Runtime-classpath rules per project id, checked by `checkServicesRuntimeClasspath`. */
  val forbiddenAtRuntime: Map[String, Seq[(String, String)]] = Map(
    "storage" -> neverAtRuntime,
    "rag" -> (neverAtRuntime ++ pairs(storageOnlyCredentialLibraries)),
    "services" -> (neverAtRuntime ++ pairs(servicesExcludedLibraries) ++
      pairs(storageOnlyCredentialLibraries))
  )

  /** Violations of `forbiddenAtRuntime` for one project's resolved runtime modules. */
  def runtimeViolations(project: String, modules: Seq[ModuleID]): Seq[String] = {
    val rules = forbiddenAtRuntime.getOrElse(project, Nil)
    modules.collect {
      case m if rules.exists { case (o, n) =>
            o == m.organization && (n == "*" || n == m.name)
          } =>
        s"$project runtime classpath contains ${m.organization}:${m.name}:${m.revision}"
    }.distinct
  }

  /** Self-test for `runtimeViolations`: each planted module must be reported exactly when
    * expected. Returns failure descriptions (empty when all hold). Run by
    * `checkServicesRuntimeClasspath` before it checks the resolved classpaths.
    */
  def runtimeViolationsSelfTest(): Seq[String] = {
    val sdk = "software.amazon.awssdk"
    def m(org: String, name: String): ModuleID = org % name % "self-test"
    val cases: Seq[(String, ModuleID, Boolean)] = Seq(
      ("services", m(sdk, "sts"), true),
      ("rag", m(sdk, "sts"), true),
      ("storage", m(sdk, "sts"), false),
      ("services", m("org.duckdb", "duckdb_jdbc"), true),
      ("rag", m("org.duckdb", "duckdb_jdbc"), false),
      ("services", m(sdk, "netty-nio-client"), true),
      ("storage", m("io.netty", "netty-handler"), true),
      ("storage", m("org.testcontainers", "testcontainers"), true),
      ("services", m(sdk, "s3"), false),
      ("services", m(sdk, "url-connection-client"), false)
    )
    cases.collect {
      case (p, m, expected) if runtimeViolations(p, Seq(m)).nonEmpty != expected =>
        val want = if (expected) "a violation" else "no violation"
        s"$p with ${m.organization}:${m.name}: expected $want"
    }
  }

  /** An image must be pinned by digest as <repo>:<tag>@sha256:<64 hex>. `key` names the
    * Versions.<key> the value came from (javaRuntimeImage, dynamodbLocalImage, ryukImage),
    * and `usedBy` names the task that needs it, for the error message.
    */
  def requirePinnedImage(key: String, image: String, usedBy: String): String = {
    if (!image.matches("""[^\s@]+:[^\s@]+@sha256:[0-9a-f]{64}"""))
      throw new sbt.internal.util.MessageOnlyException(
        s"Versions.$key '$image' is not pinned as <repo>:<tag>@sha256:<digest>. " +
          s"dependency-updater must pin the digest in project/Versions.scala before $usedBy can run."
      )
    image
  }

  /** Stages the assembled jar plus packaging/services/Dockerfile into a scratch context
    * under target/, then runs `docker build`. Local tag only. It never pushes.
    */
  val servicesDockerSettings: Seq[Setting[_]] = Seq(
    dockerBuildLocal := {
      val log = streams.value.log
      val image = requirePinnedImage("javaRuntimeImage", Versions.javaRuntimeImage, "dockerLocal")
      val jar = assembly.value
      val root = (ThisBuild / baseDirectory).value
      val dockerfile = root / "packaging" / "services" / "Dockerfile"
      if (!dockerfile.isFile) sys.error(s"missing $dockerfile")
      val context = target.value / "docker-local"
      IO.delete(context)
      IO.createDirectory(context)
      IO.copyFile(dockerfile, context / "Dockerfile")
      IO.copyFile(jar, context / "app.jar")
      val tag = s"scholarchain-${name.value}:${version.value}"
      val cmd = Seq(
        "docker",
        "build",
        "--pull=false",
        "--build-arg",
        s"JAVA_RUNTIME_IMAGE=$image",
        "--tag",
        tag,
        context.getAbsolutePath
      )
      log.info(s"dockerLocal: ${cmd.mkString(" ")}")
      val exit = Process(cmd, root).!(ProcessLogger(l => log.info(l), l => log.info(l)))
      if (exit != 0) sys.error(s"docker build failed with exit code $exit")
      log.info(s"dockerLocal: built local image $tag (not pushed)")
    }
  )
}
