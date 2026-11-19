import sbt._

import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.{FileVisitResult, Files, Path, SimpleFileVisitor}
import scala.util.matching.Regex

/** Source scan that keeps the batch loader out of the runtime modules. Owner: build-engineer.
  *
  * Why: storage depends on duckdb_jdbc and contains the batch loader package
  * `scholarchain.storage.loader`. rag compiles against both through storage, and services
  * excludes DuckDB from its classpath (`checkServicesRuntimeClasspath`). A reference from
  * rag or services to either would compile and then fail at runtime with
  * NoClassDefFoundError, so it is refused at source level here (`sbt checkRuntimeIsolation`,
  * part of `sbt check`).
  *
  * What it scans: every *.scala and *.java file under modules/rag and modules/services
  * (all source trees: main, test, it; target/ and dot-directories are skipped). Comments are
  * blanked before matching. String literals are kept, so a reflective name or JDBC URL counts.
  *
  * Refused (see `rules`):
  *   - `org.duckdb` anywhere (import, qualified reference, Class.forName string);
  *   - a `jdbc:duckdb` URL;
  *   - `storage.loader` with any or no prefix (covers `scholarchain.storage.loader`,
  *     `_root_.` prefixes and package-relative references);
  *   - an import selector naming `loader` from `scholarchain.storage` ({loader}, {loader => l});
  *   - a bare `loader.` reference in a file that wildcard-imports `scholarchain.storage`
  *     or is declared in package `scholarchain.storage`.
  *
  * Known limits: the scan is textual. It does not resolve types, so references through a
  * type alias or a value defined elsewhere, export clauses in another module, or names
  * assembled at runtime are not seen. A `"` inside `${...}` of an interpolated string can
  * confuse comment blanking for the rest of that line. Code review is the backstop.
  * `selfTest` (sbt checkRuntimeIsolationSelfTest) pins the behaviour with in-memory sources.
  */
object RuntimeIsolation {

  val scannedModules: Seq[String] = Seq("rag", "services")

  private final case class Rule(name: String, pattern: Regex)

  private val dot = """\s*\.\s*"""

  private val rules: Seq[Rule] = Seq(
    Rule("org.duckdb reference", ("""\borg""" + dot + """duckdb\b""").r),
    Rule("DuckDB JDBC URL", """jdbc:duckdb\b""".r),
    Rule("storage.loader reference", ("""\bstorage""" + dot + """loader\b""").r),
    Rule(
      "import selector names storage.loader",
      ("""\bscholarchain""" + dot + """storage""" + dot + """\{[^}]*\bloader\b""").r
    )
  )

  /** A file whose scope opens `scholarchain.storage`, so a bare `loader.` refers to the package. */
  private val opensStorage: Regex =
    ("""(?m)(\bimport\s+(_root_""" + dot + """)?scholarchain""" + dot + """storage""" + dot +
      """(\*|_)\s*(;|$))|(^\s*package\s+scholarchain""" + dot + """storage\b)""").r

  private val bareLoader: Regex = ("""(?<![\w.])loader""" + dot + """[\w{*]""").r

  /** Replaces comments (line, and nested block) with spaces, keeping newlines and string and
    * character literals, so line numbers stay correct.
    */
  def blankComments(text: String): String = {
    val out = new StringBuilder(text.length)
    val n = text.length
    var i = 0
    def blank(c: Char): Unit = out.append(if (c == '\n') '\n' else ' ')
    def at(k: Int): Char = if (k < n) text.charAt(k) else '\u0000'
    while (i < n) {
      val c = text.charAt(i)
      if (c == '/' && at(i + 1) == '/') {
        while (i < n && text.charAt(i) != '\n') { blank(text.charAt(i)); i += 1 }
      } else if (c == '/' && at(i + 1) == '*') {
        var depth = 1
        blank('/'); blank('*'); i += 2
        while (i < n && depth > 0) {
          if (at(i) == '/' && at(i + 1) == '*') { depth += 1; blank('/'); blank('*'); i += 2 }
          else if (at(i) == '*' && at(i + 1) == '/') { depth -= 1; blank('*'); blank('/'); i += 2 }
          else { blank(text.charAt(i)); i += 1 }
        }
      } else if (c == '"' && at(i + 1) == '"' && at(i + 2) == '"') {
        val end = text.indexOf("\"\"\"", i + 3)
        val stop = if (end < 0) n else end + 3
        out.append(text, i, stop); i = stop
      } else if (c == '"') {
        out.append(c); i += 1
        while (i < n && text.charAt(i) != '"' && text.charAt(i) != '\n') {
          if (text.charAt(i) == '\\' && i + 1 < n) { out.append(text, i, i + 2); i += 2 }
          else { out.append(text.charAt(i)); i += 1 }
        }
        if (i < n && text.charAt(i) == '"') { out.append('"'); i += 1 }
      } else if (c == '\'' && at(i + 1) == '\\' && at(i + 3) == '\'') {
        out.append(text, i, i + 4); i += 4
      } else if (c == '\'' && at(i + 1) != '\n' && at(i + 2) == '\'') {
        out.append(text, i, i + 3); i += 3
      } else { out.append(c); i += 1 }
    }
    out.toString
  }

  private def lineOf(text: String, offset: Int): Int =
    text.substring(0, offset).count(_ == '\n') + 1

  /** Violations in one file's text. `rel` is the path used in messages. */
  def fileViolations(rel: String, raw: String): Seq[String] = {
    val text = blankComments(raw)
    val direct = rules.flatMap { r =>
      r.pattern.findAllMatchIn(text).map(m => (lineOf(text, m.start), r.name))
    }
    val viaScope =
      if (opensStorage.findFirstIn(text).isDefined)
        bareLoader
          .findAllMatchIn(text)
          .map(m =>
            (lineOf(text, m.start), "loader. reference in a scope that opens scholarchain.storage")
          )
          .toSeq
      else Nil
    val lines = raw.split("\n", -1)
    (direct ++ viaScope).distinct.sortBy(_._1).map { case (line, why) =>
      s"$rel:$line: $why (batch loader and DuckDB are not available at runtime): " +
        lines.lift(line - 1).map(_.trim).getOrElse("")
    }
  }

  /** Source files scanned under modules/<m> for each scanned module. */
  def sources(base: File): Seq[Path] = {
    val found = Seq.newBuilder[Path]
    scannedModules
      .map(m => base.toPath.resolve("modules").resolve(m))
      .filter(Files.isDirectory(_))
      .foreach { dir =>
        Files.walkFileTree(
          dir,
          new SimpleFileVisitor[Path] {
            override def preVisitDirectory(d: Path, a: BasicFileAttributes): FileVisitResult = {
              val name = d.getFileName.toString
              if (d != dir && (name == "target" || name.startsWith(".")))
                FileVisitResult.SKIP_SUBTREE
              else FileVisitResult.CONTINUE
            }
            override def visitFile(f: Path, a: BasicFileAttributes): FileVisitResult = {
              val name = f.getFileName.toString
              if (a.isRegularFile && (name.endsWith(".scala") || name.endsWith(".java"))) found += f
              FileVisitResult.CONTINUE
            }
          }
        )
      }
    found.result().sortBy(_.toString)
  }

  def violations(base: File): Seq[String] = {
    val root = base.toPath.toAbsolutePath.normalize
    sources(base).flatMap(p =>
      fileViolations(root.relativize(p.toAbsolutePath.normalize).toString, IO.read(p.toFile))
    )
  }

  /** In-memory plants. Returns failed expectations; empty means the scanner catches every
    * planted reference and passes every clean sample. Nothing is written to disk.
    */
  def selfTest(): Seq[String] = {
    val q = "\""
    val mustFlag: Seq[(String, String)] = Seq(
      "import loader class" -> "package scholarchain.rag\nimport scholarchain.storage.loader.ParquetLoader\n",
      "import loader wildcard" -> "import scholarchain.storage.loader.*\n",
      "root-qualified import" -> "import _root_.scholarchain.storage.loader.X\n",
      "qualified reference" -> "val l = scholarchain.storage.loader.ParquetLoader(cfg)\n",
      "spaced qualified reference" -> "val l = scholarchain . storage\n  .loader.X\n",
      "selector import" -> "import scholarchain.storage.{dynamodb, loader}\n",
      "renaming selector import" -> "import scholarchain.storage.{loader => l}\n",
      "package-relative reference" -> "package scholarchain\nval x = storage.loader.X\n",
      "wildcard import then loader" -> "import scholarchain.storage.*\nval x = loader.ParquetLoader\n",
      "underscore wildcard then loader" -> "import scholarchain.storage._\nval x = loader.X\n",
      "storage package then loader" -> "package scholarchain.storage\nval x = loader.X\n",
      "duckdb import" -> "import org.duckdb.DuckDBConnection\n",
      "duckdb qualified" -> "val c: org.duckdb.DuckDBConnection = ???\n",
      "duckdb reflective name" -> s"Class.forName(${q}org.duckdb.DuckDBDriver$q)\n",
      "duckdb jdbc url" -> s"DriverManager.getConnection(${q}jdbc:duckdb:$q)\n",
      "string with slashes then duckdb" -> s"val u = $q//x$q; import org.duckdb.X\n",
      "java import" -> "import org.duckdb.DuckDBAppender;\n",
      "after nested block comment" -> "/* a /* b */ c */ import org.duckdb.X\n"
    )
    val mustPass: Seq[(String, String)] = Seq(
      "line comment" -> "// see org.duckdb and scholarchain.storage.loader\nval x = 1\n",
      "block comment" -> "/* org.duckdb\n scholarchain.storage.loader */\nval x = 1\n",
      "scaladoc" -> "/** Uses no storage.loader. */\ndef f = 1\n",
      "other storage package" -> "import scholarchain.storage.dynamodb.Reader\n",
      "selector without loader" -> "import scholarchain.storage.{dynamodb, s3}\n",
      "identifier containing loader" -> "val classLoader = getClass.getClassLoader\nval loaderName = 1\n",
      "loader. without storage scope" -> "import scholarchain.rag.*\nval x = loader.run()\n",
      "not duckdb" -> "import org.duckdbx.Y\nval s = storage.loaders\n"
    )
    val missed = mustFlag.collect {
      case (name, src) if fileViolations("plant.scala", src).isEmpty => s"not flagged: $name"
    }
    val wrong = mustPass.flatMap { case (name, src) =>
      fileViolations("clean.scala", src).map(v => s"false positive ($name): $v")
    }
    val lineCheck = {
      val v = fileViolations("p.scala", "val a = 1\n// org.duckdb\nimport org.duckdb.X\n")
      if (v.size == 1 && v.head.startsWith("p.scala:3:")) Nil
      else Seq(s"wrong line attribution: $v")
    }
    missed ++ wrong ++ lineCheck
  }
}
