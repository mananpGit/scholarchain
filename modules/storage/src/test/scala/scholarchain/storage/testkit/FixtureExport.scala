package scholarchain.storage.testkit

import scholarchain.storage.phase6.ExportManifest
import scholarchain.storage.orThrow

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path}
import java.sql.DriverManager
import scala.util.Using

/** Builds a local Phase 6 export from the committed fixture rows: each `rows/<table>.jsonl` is
  * token-resolved, typed with the fixture manifest's Spark column types, and written by DuckDB as
  * hive-partitioned Parquet (`<root>/primary-refined/<table>/includeProbabilisticMerges=false/
  * windowStart=<s>/windowEnd=<e>/<file>.parquet`), the layout of the real export. The production
  * reader therefore reads real Parquet, with arrays, structs, nulls, and partition columns.
  */
object FixtureExport:
  val Tables: Seq[String] = Seq(
    "researcher",
    "work",
    "venue",
    "topic",
    "institution",
    "authored",
    "coauthor_edge",
    "published_in",
    "has_topic",
    "affiliated_with",
    "resolves_to",
    "work_member",
    "coauthor_supporting_work",
    "researcher_metrics",
    "researcher_community",
    "benchmark_pair",
    "path_hop"
  )

  def resource(path: String): String =
    Using.resource(getClass.getResourceAsStream(path)) { in =>
      require(in != null, s"missing test resource $path")
      new String(in.readAllBytes(), UTF_8)
    }

  /** Writes the fixture manifest to `dir/export-manifest.json` and returns its path. */
  def writeManifest(dir: Path): Path =
    Files.createDirectories(dir)
    val p = dir.resolve("export-manifest.json")
    Files.write(p, resource("/fixtures/phase6/export-manifest.json").getBytes(UTF_8))
    p

  def manifest(dir: Path): ExportManifest = ExportManifest.read(writeManifest(dir)).orThrow

  /** Spark SQL type text to a DuckDB type. */
  def duckType(spark: String): String =
    val t = spark.trim
    if t.startsWith("array<") && t.endsWith(">") then duckType(t.substring(6, t.length - 1)) + "[]"
    else if t.startsWith("struct<") && t.endsWith(">") then
      splitTop(t.substring(7, t.length - 1))
        .map { f =>
          val i = f.indexOf(':')
          s"${f.substring(0, i)} ${duckType(f.substring(i + 1))}"
        }
        .mkString("STRUCT(", ", ", ")")
    else
      t match
        case "string" => "VARCHAR"
        case "bigint" => "BIGINT"
        case "int" => "INTEGER"
        case "boolean" => "BOOLEAN"
        case "double" => "DOUBLE"
        case other => throw AssertionError(s"unmapped Spark type $other")

  private def splitTop(s: String): Seq[String] =
    val out = Seq.newBuilder[String]
    var depth = 0
    val cur = new StringBuilder
    s.foreach {
      case '<' => depth += 1; cur.append('<')
      case '>' => depth -= 1; cur.append('>')
      case ',' if depth == 0 => out += cur.toString; cur.clear()
      case c => cur.append(c)
    }
    if cur.nonEmpty then out += cur.toString
    out.result()

  /** Builds the export under `root` with the given Parquet codec (default snappy, as Spark). */
  def build(
      root: Path,
      codec: String = "snappy",
      tables: Seq[String] = Tables,
      edits: Map[String, String => String] = Map.empty
  ): ExportManifest =
    val m = manifest(root.resolve("_manifest"))
    val scratch = Files.createDirectories(root.resolve("_rows"))
    Class.forName("org.duckdb.DuckDBDriver")
    Using.resource(DriverManager.getConnection("jdbc:duckdb:")) { conn =>
      Using.resource(conn.createStatement()) { st =>
        tables.foreach { t =>
          val table = m.tables(t)
          val json = scratch.resolve(s"$t.jsonl")
          val original = resource(s"/fixtures/phase6/rows/$t.jsonl")
          val raw =
            edits.get(t).fold(original)(_(original)) // test variants, before token resolution
          Files.write(json, FixtureIds.resolve(raw).getBytes(UTF_8))
          val cols =
            table.columns.map((n, tpe) => s"'$n': '${duckType(tpe)}'").mkString("{", ", ", "}")
          val out = root.resolve(s"primary-refined/$t")
          Files.createDirectories(out.getParent)
          st.execute(
            s"COPY (SELECT * FROM read_json('$json', format = 'newline_delimited', columns = $cols)) " +
              s"TO '$out' (FORMAT parquet, COMPRESSION $codec, PARTITION_BY (includeProbabilisticMerges, windowStart, windowEnd))"
          )
        }
      }
    }
    m
