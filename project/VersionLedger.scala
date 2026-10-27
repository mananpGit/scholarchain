import sbt._

import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.{FileVisitResult, Files, Path, SimpleFileVisitor}
import java.util.regex.Pattern
import scala.util.matching.Regex

/** Keeps project/Versions.scala (owned by dependency-updater) the single source of
  * approved versions. Owner: build-engineer.
  *
  * Approved mirror exception (human-approved): sbt mechanics need version literals in
  * exactly three places, and each must equal its ledger key:
  *   - project/build.properties  `sbt.version`        -> Versions.sbt
  *   - .scalafmt.conf            `version`            -> Versions.scalafmt
  *   - project/plugins.sbt       registered plugins   -> see `pluginMirrors`
  * Each mirror must appear exactly once. Any other version literal anywhere fails.
  *
  * What `violations` checks:
  *   1. Mirrors: present exactly once and equal to the ledger value.
  *   2. project/plugins.sbt: every `addSbtPlugin` must be the canonical form
  *      addSbtPlugin("org" % "name" % "<literal>") of a registered mirror. Unregistered
  *      or non-canonical plugin declarations fail. After the registered mirrors are
  *      masked out, the rest of the file gets the full literal scan (rule 4).
  *   3. `addSbtPlugin` in any other *.sbt file fails (plugins are declared in one place).
  *   4. Literal scan of every *.sbt and *.scala file (and *.java under project) found by walking
  *      the repository root recursively (see `skipDir`). Patterns:
  *        - coordinate: a `%`, `%%` or `%%%` followed by a quoted string whose first
  *          character is a digit (all scanned files);
  *        - ivy string: a quoted "org:name:<digit>..." string (all scanned files);
  *        - bare version: a quoted string shaped like 1.2 or 1.2.3-RC1 (build-definition
  *          files only: every *.sbt, and *.scala or *.java under project/).
  *      The only file exempt from the scan is project/Versions.scala itself. The only
  *      masked line is the build's own artifact version (`ThisBuild / version := ...`),
  *      which is not a dependency version.
  *   5. A .scalafmt.conf anywhere other than the root fails, and so does an
  *      `sbt.version` override in .sbtopts or .jvmopts.
  *
  * Known limits (documented in build.sbt as well):
  *   - project/project/ (meta-meta build) is excluded from the walk, as are target/,
  *     .git/, .bsp/, .bloop/, .metals/, .idea/, .vscode/ and node_modules/.
  *   - The scan is textual. A version assembled at runtime (string concatenation,
  *     interpolation of non-literal parts, reading a file or environment variable) is
  *     not detected. Code review is the backstop.
  *   - Bare version strings in module application sources (modules/, tests/) are not
  *     flagged, because test data and domain values legitimately look like versions.
  *     Coordinate and ivy-string patterns are still flagged there.
  *   - SBT_OPTS / JAVA_OPTS / -Dsbt.version on the command line are outside the tree.
  *   - A Metals-generated project/metals.sbt adds an unregistered plugin and therefore
  *     fails this check; that is intended, since it changes the build's plugins.
  */
object VersionLedger {

  final case class PluginMirror(
      organization: String,
      name: String,
      ledgerKey: String,
      ledgerValue: String
  )

  /** The registered plugin mirrors. Adding one is a build-engineer change plus a
    * dependency-updater ledger key, routed by the orchestrator.
    */
  val pluginMirrors: Seq[PluginMirror] = Seq(
    PluginMirror("org.scalameta", "sbt-scalafmt", "sbtScalafmt", Versions.sbtScalafmt),
    PluginMirror("com.eed3si9n", "sbt-assembly", "sbtAssembly", Versions.sbtAssembly)
  )

  private def read(f: File): Option[String] = if (f.isFile) Some(IO.read(f)) else None

  private def lineOf(text: String, offset: Int): Int =
    text.substring(0, offset).count(_ == '\n') + 1

  private def mirror(
      file: String,
      found: Seq[String],
      ledgerKey: String,
      ledgerValue: String
  ): Seq[String] =
    if (found.isEmpty)
      Seq(s"$file: could not find the mirrored version for Versions.$ledgerKey")
    else if (found.size > 1)
      Seq(
        s"$file: ${found.size} declarations mirror Versions.$ledgerKey " +
          s"(${found.mkString(", ")}); exactly one is allowed"
      )
    else if (found.head != ledgerValue)
      Seq(s"$file has ${found.head} but Versions.$ledgerKey is $ledgerValue")
    else Nil

  // ---- plugins.sbt ----------------------------------------------------------------

  private val addSbtPluginToken: Regex = """addSbtPlugin\b""".r

  /** addSbtPlugin("org" % "name" % "version"), the only accepted form. */
  private val canonicalPlugin: Regex =
    """addSbtPlugin\s*\(\s*"([^"]*)"\s*%\s*"([^"]*)"\s*%\s*"([^"]*)"\s*\)""".r

  private final case class PluginDecl(start: Int, end: Int, org: String, name: String, v: String)

  private def pluginDecls(text: String): Seq[PluginDecl] =
    canonicalPlugin
      .findAllMatchIn(text)
      .map(m => PluginDecl(m.start, m.end, m.group(1), m.group(2), m.group(3)))
      .toSeq

  /** Replaces the given spans with spaces, keeping newlines so line numbers stay valid. */
  private def mask(text: String, spans: Seq[(Int, Int)]): String = {
    val chars = text.toCharArray
    spans.foreach { case (s, e) =>
      (s until e).foreach(i => if (chars(i) != '\n') chars(i) = ' ')
    }
    new String(chars)
  }

  private def pluginViolations(rel: String, text: String): (Seq[String], String) = {
    val decls = pluginDecls(text)
    val canonicalStarts = decls.map(_.start).toSet
    val nonCanonical = addSbtPluginToken
      .findAllMatchIn(text)
      .filterNot(m => canonicalStarts(m.start))
      .map { m =>
        s"$rel:${lineOf(text, m.start)}: addSbtPlugin is not in the canonical form " +
          "addSbtPlugin(\"<org>\" % \"<name>\" % \"<version>\") of a registered mirror"
      }
      .toSeq
    val unregistered = decls.collect {
      case d if !pluginMirrors.exists(p => p.organization == d.org && p.name == d.name) =>
        s"$rel:${lineOf(text, d.start)}: unregistered plugin ${d.org}:${d.name}:${d.v}; " +
          "only registered mirrors (VersionLedger.pluginMirrors) may carry version literals"
    }
    val mirrors = pluginMirrors.flatMap { p =>
      val found = decls.filter(d => d.org == p.organization && d.name == p.name).map(_.v)
      mirror(rel, found, p.ledgerKey, p.ledgerValue)
    }
    (nonCanonical ++ unregistered ++ mirrors, mask(text, decls.map(d => d.start -> d.end)))
  }

  // ---- other mirrors --------------------------------------------------------------

  private def otherMirrorViolations(base: File): Seq[String] = {
    val props = read(base / "project" / "build.properties").getOrElse("")
    val fmt = read(base / ".scalafmt.conf").getOrElse("")
    val sbtOverrides = Seq(".sbtopts", ".jvmopts").flatMap { n =>
      read(base / n).toSeq.flatMap { t =>
        if (t.contains("sbt.version"))
          Seq(s"$n overrides sbt.version; only project/build.properties may set it")
        else Nil
      }
    }
    mirror(
      "project/build.properties",
      """(?m)^\s*sbt\.version\s*[=:]\s*(\S+)\s*$""".r.findAllMatchIn(props).map(_.group(1)).toSeq,
      "sbt",
      Versions.sbt
    ) ++ mirror(
      ".scalafmt.conf",
      """(?m)^\s*version\s*[=:]\s*"?([^"\s]+)"?\s*$""".r.findAllMatchIn(fmt).map(_.group(1)).toSeq,
      "scalafmt",
      Versions.scalafmt
    ) ++ sbtOverrides
  }

  // ---- repository walk ------------------------------------------------------------

  private val skippedDirNames: Set[String] =
    Set("target", ".git", ".bsp", ".bloop", ".metals", ".idea", ".vscode", "node_modules")

  /** Every *.sbt, *.scala and *.java file under `base`, plus nested .scalafmt.conf files. */
  private def walk(base: File): (Seq[Path], Seq[Path]) = {
    val root = base.toPath.toAbsolutePath.normalize
    val metaMeta = root.resolve("project").resolve("project")
    val sources = Seq.newBuilder[Path]
    val fmtConfs = Seq.newBuilder[Path]
    Files.walkFileTree(
      root,
      new SimpleFileVisitor[Path] {
        override def preVisitDirectory(d: Path, a: BasicFileAttributes): FileVisitResult = {
          val n = d.normalize
          if (n != root && (skippedDirNames(n.getFileName.toString) || n == metaMeta))
            FileVisitResult.SKIP_SUBTREE
          else FileVisitResult.CONTINUE
        }
        override def visitFile(f: Path, a: BasicFileAttributes): FileVisitResult = {
          val name = f.getFileName.toString
          if (a.isRegularFile) {
            if (name.endsWith(".sbt") || name.endsWith(".scala") || name.endsWith(".java"))
              sources += f
            else if (name == ".scalafmt.conf" && f.getParent.normalize != root)
              fmtConfs += f
          }
          FileVisitResult.CONTINUE
        }
      }
    )
    (sources.result().sortBy(_.toString), fmtConfs.result().sortBy(_.toString))
  }

  // ---- literal patterns -----------------------------------------------------------

  private val coordinateLiteral: Regex = "%{1,3}\\s*(?:s|f|raw)?\"{1,3}[0-9]".r
  private val ivyStringLiteral: Regex = "\"[^\"\\s:$]+:[^\"\\s:$]+:[0-9][^\"\\s]*\"".r
  private val bareVersionLiteral: Regex =
    "\"[vV]?[0-9]+\\.[0-9]+(?:\\.[0-9]+)*(?:[-+.][0-9A-Za-z.+-]*)?\"".r
  private val ownArtifactVersion: Regex =
    "(?m)^\\s*(?:ThisBuild\\s*/\\s*)?version\\s*:=\\s*\"[^\"]*\"".r

  private def scanLines(rel: String, text: String, patterns: Seq[Regex]): Seq[String] =
    text.split("\n", -1).toSeq.zipWithIndex.collect {
      case (line, i) if patterns.exists(_.findFirstIn(line).isDefined) =>
        s"$rel:${i + 1}: version literal outside the ledger; use Versions.<key>: ${line.trim}"
    }

  def violations(base: File): Seq[String] = {
    val root = base.toPath.toAbsolutePath.normalize
    val ledger = root.resolve("project").resolve("Versions.scala")
    val pluginsFile = root.resolve("project").resolve("plugins.sbt")
    val projectDir = root.resolve("project")
    val (sources, fmtConfs) = walk(base)

    val nestedFmt = fmtConfs.map { p =>
      s"${root.relativize(p)}: only the root .scalafmt.conf is allowed (it mirrors Versions.scalafmt)"
    }

    val pluginsText = read(pluginsFile.toFile)
    val (pluginProblems, maskedPlugins) =
      pluginsText.map(t => pluginViolations("project/plugins.sbt", t)).getOrElse((Nil, ""))

    val scanned = sources.filterNot(_ == ledger).flatMap { p =>
      val rel = root.relativize(p).toString
      val name = p.getFileName.toString
      val isSbt = name.endsWith(".sbt")
      val isBuildDefinition = isSbt || p.startsWith(projectDir)
      val raw = if (p == pluginsFile) maskedPlugins else IO.read(p.toFile)
      val text =
        if (isBuildDefinition)
          mask(raw, ownArtifactVersion.findAllMatchIn(raw).map(m => m.start -> m.end).toSeq)
        else raw
      val strayPlugins =
        if (isSbt && p != pluginsFile)
          addSbtPluginToken
            .findAllMatchIn(text)
            .map { m =>
              s"$rel:${lineOf(text, m.start)}: addSbtPlugin outside project/plugins.sbt"
            }
            .toSeq
        else Nil
      val patterns =
        if (isBuildDefinition) Seq(coordinateLiteral, ivyStringLiteral, bareVersionLiteral)
        else Seq(coordinateLiteral, ivyStringLiteral)
      strayPlugins ++ scanLines(rel, text, patterns)
    }

    otherMirrorViolations(base) ++ pluginProblems ++ nestedFmt ++ scanned
  }

  /** Number of files the literal scan covered, for the task log. */
  def scannedFileCount(base: File): Int = {
    val ledger = base.toPath.toAbsolutePath.normalize.resolve("project").resolve("Versions.scala")
    walk(base)._1.count(_ != ledger)
  }
}
