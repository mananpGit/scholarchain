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

  /** The image must be pinned by digest. The value comes from Versions.javaRuntimeImage. */
  def requirePinnedImage(image: String): String = {
    if (!image.matches("""[^\s@]+:[^\s@]+@sha256:[0-9a-f]{64}"""))
      throw new sbt.internal.util.MessageOnlyException(
        s"Versions.javaRuntimeImage '$image' is not pinned as <repo>:<tag>@sha256:<digest>. " +
          "dependency-updater must pin the digest in project/Versions.scala before dockerLocal can run."
      )
    image
  }

  /** Stages the assembled jar plus packaging/services/Dockerfile into a scratch context
    * under target/, then runs `docker build`. Local tag only. It never pushes.
    */
  val servicesDockerSettings: Seq[Setting[_]] = Seq(
    dockerBuildLocal := {
      val log = streams.value.log
      val image = requirePinnedImage(Versions.javaRuntimeImage)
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
