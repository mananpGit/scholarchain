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

  /** Git state of the build tree. `sha` is the full 40-hex commit of HEAD. `dirty` is true
    * when `git status --porcelain` prints anything (modified, staged, or untracked
    * non-ignored files), the same test infra/scripts/deploy/deploy.sh applies.
    */
  final case class GitState(sha: String, dirty: Boolean)

  /** Tags, OCI labels, and optional target platform for one local image build. */
  final case class DockerPlan(
      tags: Seq[String],
      labels: Seq[(String, String)],
      platform: Option[String]
  )

  /** sbt JVM system property selecting the target platform, for example
    * `sbt -Dscholarchain.docker.platform=linux/arm64 dockerLocal`. Unset means the host.
    */
  val platformProperty = "scholarchain.docker.platform"

  val supportedPlatforms: Seq[String] = Seq("linux/amd64", "linux/arm64")

  private val fullShaPattern = "[0-9a-f]{40}"

  private def refuse(message: String): Nothing =
    throw new sbt.internal.util.MessageOnlyException(message)

  /** The requested platform. None (host platform) when the property is unset or blank. */
  def requestedPlatform(props: collection.Map[String, String]): Option[String] =
    props.get(platformProperty).map(_.trim).filter(_.nonEmpty).map { p =>
      if (!supportedPlatforms.contains(p))
        refuse(
          s"-D$platformProperty='$p' is not supported; use one of ${supportedPlatforms.mkString(", ")}"
        )
      p
    }

  /** Tag and label plan. A clean tree gets `<image>:<version>` and `<image>:<sha>`, labelled
    * `org.opencontainers.image.revision=<sha>`. A dirty tree never gets a SHA-named tag: it
    * gets `<image>:<version>` only, its revision label is `<sha>-dirty`, and
    * `scholarchain.git.dirty=true`, so neither a tag nor a label can pass for the commit.
    */
  def dockerPlan(
      image: String,
      version: String,
      git: GitState,
      platform: Option[String]
  ): DockerPlan = {
    if (!git.sha.matches(fullShaPattern))
      refuse(s"dockerLocal: git HEAD '${git.sha}' is not a full 40-character SHA")
    val versionTag = s"$image:$version"
    val revision = if (git.dirty) s"${git.sha}-dirty" else git.sha
    val tags = if (git.dirty) Seq(versionTag) else Seq(versionTag, s"$image:${git.sha}")
    val labels = Seq(
      "org.opencontainers.image.revision" -> revision,
      "org.opencontainers.image.version" -> version,
      "scholarchain.git.dirty" -> git.dirty.toString
    )
    DockerPlan(tags, labels, platform)
  }

  /** The `docker build` argument list for a plan. Local only: no push, no registry. */
  def dockerBuildCommand(baseImage: String, plan: DockerPlan, context: String): Seq[String] =
    Seq("docker", "build", "--pull=false") ++
      plan.platform.toSeq.flatMap(p => Seq("--platform", p)) ++
      Seq("--build-arg", s"JAVA_RUNTIME_IMAGE=$baseImage") ++
      plan.labels.flatMap { case (k, v) => Seq("--label", s"$k=$v") } ++
      plan.tags.flatMap(t => Seq("--tag", t)) ++
      Seq(context)

  /** Self-test for the tag, label, platform, and command logic. Returns failure
    * descriptions (empty when all hold). Run by `checkDockerPlanSelfTest` in `check`.
    */
  def dockerPlanSelfTest(): Seq[String] = {
    val failures = Seq.newBuilder[String]
    def expect(ok: Boolean, what: String): Unit = if (!ok) failures += what
    def refuses(body: => Any): Boolean =
      scala.util
        .Try(body)
        .failed
        .toOption
        .exists(_.isInstanceOf[sbt.internal.util.MessageOnlyException])
    val sha = "0123456789abcdef" * 2 + "01234567"
    val img = "scholarchain-scholarchain-services"
    val ver = "selftest"
    val clean = dockerPlan(img, ver, GitState(sha, dirty = false), None)
    expect(clean.tags == Seq(s"$img:$ver", s"$img:$sha"), s"clean tags: ${clean.tags}")
    expect(
      clean.labels.toMap == Map(
        "org.opencontainers.image.revision" -> sha,
        "org.opencontainers.image.version" -> ver,
        "scholarchain.git.dirty" -> "false"
      ),
      s"clean labels: ${clean.labels}"
    )
    val dirty = dockerPlan(img, ver, GitState(sha, dirty = true), None)
    expect(dirty.tags == Seq(s"$img:$ver"), s"dirty tags: ${dirty.tags}")
    expect(!dirty.tags.exists(_.contains(sha)), "dirty build carries a SHA-named tag")
    expect(
      dirty.labels.toMap.get("org.opencontainers.image.revision").contains(s"$sha-dirty"),
      s"dirty revision label: ${dirty.labels}"
    )
    expect(
      dirty.labels.toMap.get("scholarchain.git.dirty").contains("true"),
      "dirty build not labelled scholarchain.git.dirty=true"
    )
    expect(refuses(dockerPlan(img, ver, GitState(sha.take(7), false), None)), "short SHA accepted")
    expect(refuses(dockerPlan(img, ver, GitState("", false), None)), "empty SHA accepted")
    expect(
      refuses(dockerPlan(img, ver, GitState(sha.toUpperCase, false), None)),
      "non-canonical SHA accepted"
    )
    expect(requestedPlatform(Map.empty).isEmpty, "unset platform is not the host default")
    expect(requestedPlatform(Map(platformProperty -> " ")).isEmpty, "blank platform not ignored")
    expect(
      requestedPlatform(Map(platformProperty -> "linux/arm64")).contains("linux/arm64"),
      "linux/arm64 not accepted"
    )
    expect(
      refuses(requestedPlatform(Map(platformProperty -> "windows/amd64"))),
      "unsupported platform accepted"
    )
    expect(
      refuses(requestedPlatform(Map(platformProperty -> "linux/arm64 --push"))),
      "platform with extra words accepted"
    )
    val armCmd = dockerBuildCommand("base", clean.copy(platform = Some("linux/arm64")), "/ctx")
    val hostCmd = dockerBuildCommand("base", clean, "/ctx")
    expect(armCmd.containsSlice(Seq("--platform", "linux/arm64")), s"platform not passed: $armCmd")
    expect(!hostCmd.contains("--platform"), s"host build passes --platform: $hostCmd")
    expect(hostCmd.containsSlice(Seq("--tag", s"$img:$ver")), s"version tag missing: $hostCmd")
    expect(hostCmd.containsSlice(Seq("--tag", s"$img:$sha")), s"SHA tag missing: $hostCmd")
    expect(
      hostCmd.containsSlice(Seq("--label", s"org.opencontainers.image.revision=$sha")),
      s"revision label missing: $hostCmd"
    )
    expect(
      !(armCmd ++ hostCmd).exists(a => a == "--push" || a.startsWith("--output")),
      "command can push"
    )
    expect(hostCmd.last == "/ctx", s"context is not the last argument: $hostCmd")
    failures.result()
  }

  /** Reads HEAD and the dirty flag with git in `root`. Fails if git or HEAD is unavailable,
    * because every image must be traceable to a commit.
    */
  def gitState(root: File): GitState = {
    def run(args: String*): String = {
      val out = new StringBuilder
      val err = new StringBuilder
      val exit = scala.util
        .Try(
          Process(args, root).!(ProcessLogger(l => out.append(l).append('\n'), l => err.append(l)))
        )
        .getOrElse(-1)
      if (exit != 0)
        refuse(s"dockerLocal: '${args.mkString(" ")}' failed (exit $exit): ${err.toString.trim}")
      out.toString
    }
    val sha = run("git", "rev-parse", "--verify", "HEAD").trim
    val dirty = run("git", "--no-optional-locks", "status", "--porcelain").trim.nonEmpty
    GitState(sha, dirty)
  }

  /** Stages the assembled jar plus packaging/services/Dockerfile into a scratch context
    * under target/, then runs `docker build` with the tags and labels from `dockerPlan`.
    * Local tags only. It never pushes, logs in, or names a registry.
    */
  val servicesDockerSettings: Seq[Setting[_]] = Seq(
    dockerBuildLocal := {
      val log = streams.value.log
      val image = requirePinnedImage("javaRuntimeImage", Versions.javaRuntimeImage, "dockerLocal")
      val platform = requestedPlatform(sys.props)
      val jar = assembly.value
      val root = (ThisBuild / baseDirectory).value
      val git = gitState(root)
      val plan = dockerPlan(s"scholarchain-${name.value}", version.value, git, platform)
      if (git.dirty)
        log.warn(
          s"dockerLocal: the working tree is dirty, so the image is NOT tagged with ${git.sha}. " +
            s"It is labelled revision=${git.sha}-dirty. Commit or stash to get a SHA tag."
        )
      val dockerfile = root / "packaging" / "services" / "Dockerfile"
      if (!dockerfile.isFile) sys.error(s"missing $dockerfile")
      val context = target.value / "docker-local"
      IO.delete(context)
      IO.createDirectory(context)
      IO.copyFile(dockerfile, context / "Dockerfile")
      IO.copyFile(jar, context / "app.jar")
      val cmd = dockerBuildCommand(image, plan, context.getAbsolutePath)
      log.info(s"dockerLocal: ${cmd.mkString(" ")}")
      val exit = Process(cmd, root).!(ProcessLogger(l => log.info(l), l => log.info(l)))
      if (exit != 0) sys.error(s"docker build failed with exit code $exit")
      log.info(
        s"dockerLocal: built local image ${plan.tags.mkString(", ")} " +
          s"(platform ${platform.getOrElse("host")}, not pushed)"
      )
    }
  )
}
