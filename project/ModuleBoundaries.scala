import sbt._
import sbt.internal.BuildDependencies

/** Module dependency boundaries from CLAUDE.md ("Module dependency boundaries").
  * Owner: build-engineer.
  *
  * Allowed inter-project classpath edges are listed explicitly, and any edge not listed
  * fails the build. The check runs at project load (Global / onLoad in build.sbt) and
  * again as `checkModuleBoundaries`, which is part of `sbt check`.
  *
  * Changing this table changes the architecture. It must match CLAUDE.md, which is a
  * constitutional file owned by factory-engineer.
  */
object ModuleBoundaries {

  /** sbt project id -> project ids it may depend on (any configuration). */
  val allowedEdges: Map[String, Set[String]] = Map(
    "core" -> Set.empty,
    "hadoop" -> Set("core"),
    "entityResolution" -> Set("core"),
    "sparkAnalytics" -> Set("core", "entityResolution"),
    "storage" -> Set("core"),
    "rag" -> Set("core", "storage"),
    "services" -> Set("core", "storage", "rag"),
    // Root aggregates only. It has no classpath edges.
    "scholarchain" -> Set.empty
  )

  /** Projects that may depend on any module, but only from their Test configuration. */
  val testScopeOnlyProjects: Set[String] = Set("tests")

  /** Projects nothing may depend on (in addition to those absent from every allow set). */
  val leaves: Set[String] = Set("tests", "services", "hadoop", "sparkAnalytics")

  /** Libraries core may declare: Scala stdlib plus approved serialization/config
    * libraries. munit is allowed in Test scope only.
    */
  private val coreCompileLibraries: Set[(String, String)] = Set(
    "com.lihaoyi" -> "upickle",
    "com.typesafe" -> "config"
  )
  private val coreTestLibraries: Set[(String, String)] = Set("org.scalameta" -> "munit")

  /** Left-hand (depending) configurations of an sbt configuration mapping string such as
    * "test->compile;test->test". None means the default "compile->compile".
    */
  private def fromConfigs(mapping: Option[String]): Seq[String] =
    mapping match {
      case None => Seq("compile")
      case Some(m) =>
        m.split(";").toSeq.map(_.trim).filter(_.nonEmpty).flatMap { part =>
          part.split("->").head.split(",").map(_.trim).filter(_.nonEmpty)
        }
    }

  def edgeViolations(deps: BuildDependencies): Seq[String] =
    deps.classpath.toSeq
      .sortBy(_._1.project)
      .flatMap { case (fromRef, edges) =>
        val from = fromRef.project
        edges.flatMap { dep =>
          val to = dep.project.project
          val confs = fromConfigs(dep.configuration)
          if (leaves(to) && !(testScopeOnlyProjects(from) && to != "tests"))
            Some(s"forbidden edge $from -> $to: nothing may depend on $to")
          else if (testScopeOnlyProjects(from)) {
            if (confs.forall(_ == "test")) None
            else
              Some(
                s"forbidden edge $from -> $to with mapping " +
                  s"'${dep.configuration.getOrElse("compile")}': $from may depend on modules from its Test configuration only"
              )
          } else
            allowedEdges.get(from) match {
              case None =>
                Some(
                  s"project '$from' is not registered in project/ModuleBoundaries.scala; " +
                    "new projects need an ownership decision first"
                )
              case Some(ok) if ok(to) => None
              case Some(ok) =>
                Some(
                  s"forbidden edge $from -> $to (CLAUDE.md allows $from -> ${if (ok.isEmpty) "nothing"
                    else ok.toSeq.sorted.mkString(", ")})"
                )
            }
        }
      }

  def unregisteredProjects(ids: Seq[String]): Seq[String] =
    ids
      .filterNot(id => allowedEdges.contains(id) || testScopeOnlyProjects(id))
      .map(id => s"project '$id' is not registered in project/ModuleBoundaries.scala")

  def coreLibraryViolations(libs: Seq[ModuleID]): Seq[String] =
    libs.flatMap { m =>
      val key = m.organization -> m.name
      val isTest = m.configurations.exists(_.split(",").map(_.trim).forall(_ == "test"))
      if (m.organization == "org.scala-lang") None
      else if (coreCompileLibraries(key)) None
      else if (coreTestLibraries(key) && isTest) None
      else
        Some(
          s"core may not depend on ${m.organization}:${m.name} " +
            s"(configuration ${m.configurations.getOrElse("compile")}); core is a leaf limited to " +
            "the Scala stdlib and approved serialization/config libraries"
        )
    }

  def failIfAny(what: String, violations: Seq[String]): Unit =
    if (violations.nonEmpty)
      throw new sbt.internal.util.MessageOnlyException(
        s"$what: ${violations.size} violation(s) of the CLAUDE.md module boundaries:\n" +
          violations.map("  - " + _).mkString("\n")
      )
}
