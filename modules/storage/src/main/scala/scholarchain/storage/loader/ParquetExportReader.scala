package scholarchain.storage.loader

import scholarchain.core.model.TimeWindow
import scholarchain.storage.{Sha256, StorageError}
import scholarchain.storage.phase6.{ExportManifest, ExportTable}
import scholarchain.storage.provenance.Rejection

import java.nio.file.attribute.PosixFilePermissions
import java.nio.file.{FileSystems, Files, Path, Paths, StandardCopyOption}
import java.sql.{Connection, DriverManager}
import scala.collection.mutable
import scala.jdk.CollectionConverters.*
import scala.util.Using
import scala.util.control.NonFatal

/** The trusted location of the Phase 6 export: a local directory synced (by a human, with
  * `aws s3 sync`) from the Round 4 export prefix. Nothing else is read: there is no S3 path, no
  * DuckDB extension is installed or loaded, and no general-purpose Parquet ingestion exists.
  */
final case class ExportRoot private (dir: Path):
  def render: String = dir.toString

object ExportRoot:
  /** Accepts an existing local directory. Refuses an `s3://` or `s3a://` URI (sync it first),
    * quote characters, and any `..` segment.
    */
  def parse(root: String): Either[StorageError, ExportRoot] =
    if root == null || root.isBlank then Left(StorageError.InputFailure("export root", "missing"))
    else if root.startsWith("s3://") || root.startsWith("s3a://") || root.contains("://") then
      Left(
        StorageError.InputFailure(
          root,
          "the loader reads a local directory only; run `aws s3 sync` of the needed partitions " +
            "first (STORAGE-DESIGN.md, \"Sync list\")"
        )
      )
    else if root.contains("'") then
      Left(StorageError.InputFailure(root, "quote characters are not allowed"))
    else if root.split("[/\\\\]").contains("..") then
      Left(StorageError.InputFailure(root, "'..' segments are not allowed"))
    else
      val p = Paths.get(root).toAbsolutePath.normalize
      if !Files.isDirectory(p) then
        Left(StorageError.InputFailure(root, "local export directory does not exist"))
      else Right(ExportRoot(p))

/** A row filter on string columns, evaluated in DuckDB against a temporary value table. */
enum RowFilter:
  /** At least one of `columns` holds a value in `values`. */
  case AnyIn(columns: Seq[String], values: Set[String])

  /** Every one of `columns` holds a value in `values`. */
  case AllIn(columns: Seq[String], values: Set[String])

/** Reads tables of the Phase 6 export with DuckDB. Loader-only: DuckDB is excluded from the
  * services classpath, and no runtime package references this package.
  *
  * Security gate (CVE-2026-111497, Brotli decoder out-of-bounds write in DuckDB up to and including
  * 2.0.0, no fixed release). For every read:
  *   1. each input file is copied, once per run, into this reader's private temporary directory
  *      (`scholarchain-parquet-*`, owner-only permissions), keeping its partition path; the copy's
  *      size and SHA-256 are recorded;
  *   2. the footers of new copies are inspected with `parquet_metadata(...)`, which reads metadata
  *      only and decompresses no page; if any column chunk of any copy uses a codec outside
  *      [[ParquetExportReader.AllowedCodecs]], the whole input is refused with a rejected-file
  *      record, the copies are deleted, and no row scan runs;
  *   3. immediately before every scan, each copy's size and SHA-256 are re-verified against the
  *      recorded values (a mismatch refuses the read), and the scan reads exactly those copies.
  * A copy is reused by later reads of the same run (coauthor_edge is read once per hop) only while
  * the original's size and modification time are unchanged; otherwise it is copied and checked
  * again. So the bytes scanned are always bytes that passed the check.
  *
  * Cleanup: a failed or partial copy deletes the run directory; `close()` deletes it; a JVM
  * shutdown hook deletes it if `close()` never runs; and `open` deletes stale
  * `scholarchain-parquet-*` directories of this user older than [[ParquetExportReader.StaleAfter]].
  */
final class ParquetExportReader private (
    conn: Connection,
    root: ExportRoot,
    manifest: ExportManifest,
    tempRoot: Path
) extends AutoCloseable:
  private var tempTables = 0

  private final case class Copied(
      copy: Path,
      size: Long,
      sha256: String,
      origSize: Long,
      origMtime: Long
  )
  private val copies = mutable.Map.empty[String, Copied]
  private var runDir: Option[Path] = None

  /** Number of files copied so far (a reused copy does not count). */
  var copiesMade: Int = 0

  private val hook = new Thread(() => runDir.foreach(ParquetExportReader.deleteTree))
  Runtime.getRuntime.addShutdownHook(hook)

  /** The current private copy of a file (tests use it to tamper with a checked copy). */
  private[loader] def cachedCopy(rel: String): Option[Path] = copies.get(rel).map(_.copy)

  private[loader] def tempDirectory: Option[Path] = runDir

  /** Number of row-scanning queries (`read_parquet`) run so far. Tests assert it stays 0 when the
    * codec gate refuses an input.
    */
  var rowScans: Int = 0

  /** Test hook, run after the footer check and before the scan of the same read. */
  private[loader] var afterCheck: () => Unit = () => ()

  /** Rejected-file records produced by the codec gate. */
  val rejectedFiles: mutable.ArrayBuffer[Rejection] = mutable.ArrayBuffer.empty

  def close(): Unit =
    try conn.close()
    finally
      dropRunDir()
      try Runtime.getRuntime.removeShutdownHook(hook)
      catch case _: IllegalStateException => () // already shutting down

  private def dropRunDir(): Unit =
    runDir.foreach(ParquetExportReader.deleteTree)
    runDir = None
    copies.clear()

  /** The run directory, owner-only (0700). If it vanished (for example another process's stale
    * cleanup removed it), the cached copies are forgotten and a fresh 0700 directory is created;
    * subdirectories are never created with the umask default in its place.
    */
  private def ensureRunDir(): Path =
    runDir.filterNot(Files.isDirectory(_)).foreach { _ =>
      runDir = None
      copies.clear()
    }
    runDir.getOrElse {
      Files.createDirectories(tempRoot)
      val d =
        if FileSystems.getDefault.supportedFileAttributeViews.contains("posix") then
          Files.createTempDirectory(
            tempRoot,
            ParquetExportReader.TempPrefix,
            PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------"))
          )
        else Files.createTempDirectory(tempRoot, ParquetExportReader.TempPrefix)
      runDir = Some(d)
      d
    }

  private val Ident = "^[A-Za-z][A-Za-z0-9_]*$".r
  private def ident(s: String): String =
    require(Ident.matches(s), s"invalid identifier $s"); s

  private def quote(path: String): String =
    require(!path.contains("'"), s"quote in path $path"); s"'$path'"

  private def partitionRel(table: ExportTable, w: TimeWindow): String =
    val m = manifest.primaryIncludesProbabilisticMerges
    s"${manifest.primaryRole}/${ident(table.name)}/includeProbabilisticMerges=$m/windowStart=${w.startYear}/windowEnd=${w.endYear}"

  /** The Parquet files (paths relative to the root) of the table's partitions for these windows.
    * An unwindowed table is read from the baseline filing window only (manifest `loaderRules`).
    */
  def files(tableName: String, windows: Seq[TimeWindow]): Either[StorageError, Seq[String]] =
    manifest.table(tableName).flatMap { t =>
      val ws = if t.windowed then windows.distinct else Seq(ParquetExportReader.FilingWindow)
      try
        Right(ws.flatMap { w =>
          val rel = partitionRel(t, w)
          val p = root.dir.resolve(rel)
          if !Files.isDirectory(p) then Nil
          else
            Using.resource(Files.list(p))(
              _.iterator.asScala
                .filter(f => Files.isRegularFile(f) && f.getFileName.toString.endsWith(".parquet"))
                .map(f => s"$rel/${f.getFileName}")
                .toSeq
                .sorted
            )
        })
      catch
        case NonFatal(e) => Left(StorageError.InputFailure(tableName, String.valueOf(e.getMessage)))
    }

  /** Marks the run directory as in use, so no stale cleanup (here or in another process) removes
    * it: called before copying, before each scan and after each scan.
    */
  private def touch(): Unit =
    runDir.foreach { d =>
      try
        Files.setLastModifiedTime(
          d,
          java.nio.file.attribute.FileTime.fromMillis(System.currentTimeMillis())
        )
      catch case NonFatal(_) => ()
    }

  private def origStamp(rel: String): (Long, Long) =
    val p = root.dir.resolve(rel)
    (Files.size(p), Files.getLastModifiedTime(p).toMillis)

  /** Copies the files that have no valid copy yet. Returns the newly copied entries (unchecked).
    * Any failure deletes the whole run directory, including partial copies.
    */
  private def refreshCopies(rels: Seq[String]): Seq[(String, Copied)] =
    try
      val dir = ensureRunDir()
      touch()
      rels.flatMap { rel =>
        val (size, mtime) = origStamp(rel)
        copies.get(rel) match
          case Some(c)
              if c.origSize == size && c.origMtime == mtime && Files.isRegularFile(c.copy) =>
            None
          case _ =>
            copies.remove(rel)
            val target = dir.resolve(rel)
            Files.createDirectories(target.getParent)
            Files.copy(root.dir.resolve(rel), target, StandardCopyOption.REPLACE_EXISTING)
            copiesMade += 1
            Some(rel -> Copied(target, Files.size(target), Sha256.ofFile(target), size, mtime))
      }
    catch
      case NonFatal(e) =>
        dropRunDir()
        throw e

  /** The codec gate on the given absolute paths. Reads only Parquet footers. */
  private def checkCodecs(
      source: String,
      paths: Seq[String],
      display: String => String
  ): Either[StorageError, Unit] =
    try
      val list = paths.map(quote).mkString("[", ", ", "]")
      val codecs = query(
        s"SELECT file_name, upper(CAST(compression AS VARCHAR)) FROM parquet_metadata($list) GROUP BY ALL"
      )(r => (r.getString(1), r.getString(2)))
      val bad = codecs.filterNot((_, c) => ParquetExportReader.AllowedCodecs(c))
      if bad.isEmpty then Right(())
      else
        val byFile = bad.groupBy(_._1).toSeq.sortBy(_._1)
        byFile.foreach { (f, cs) =>
          rejectedFiles += Rejection(
            s"parquet-codec-gate:$source",
            display(f),
            Seq(
              s"disallowed-codec: ${cs.map(_._2).distinct.sorted.mkString(",")} (allowed ${ParquetExportReader.AllowedCodecs.toList.sorted
                  .mkString(",")}; CVE-2026-111497)"
            )
          )
        }
        Left(
          StorageError.InputFailure(
            source,
            s"refused: ${byFile.size} file(s) use a disallowed Parquet codec " +
              s"(${bad.map(_._2).distinct.sorted.mkString(",")}); see CVE-2026-111497. No row data was read."
          )
        )
    catch
      case NonFatal(e) =>
        Left(StorageError.InputFailure(source, s"footer check failed: ${e.getMessage}"))

  /** Copy, check, then run `use` on the checked copies; the copies are always deleted. */
  private def withCheckedCopies[A](source: String, rels: Seq[String])(
      use: Seq[String] => Either[StorageError, A]
  ): Either[StorageError, A] =
    val fresh =
      try Right(refreshCopies(rels))
      catch
        case NonFatal(e) => Left(StorageError.InputFailure(source, s"copy failed: ${e.getMessage}"))
    fresh.flatMap { newOnes =>
      val toRel = newOnes.map((r, c) => c.copy.toString -> r).toMap
      val checked =
        if newOnes.isEmpty then Right(())
        else checkCodecs(source, newOnes.map(_._2.copy.toString), f => toRel.getOrElse(f, f))
      checked match
        case Left(e) =>
          newOnes.foreach((_, c) => Files.deleteIfExists(c.copy))
          Left(e)
        case Right(()) =>
          copies ++= newOnes
          afterCheck()
          // Re-verify every copy right before the scan: the bytes scanned are the bytes checked.
          val changed = rels.filterNot { r =>
            copies
              .get(r)
              .exists(c =>
                Files.isRegularFile(c.copy) && Files.size(c.copy) == c.size && Sha256.ofFile(
                  c.copy
                ) == c.sha256
              )
          }
          if changed.nonEmpty then
            changed.foreach(r => copies.remove(r).foreach(c => Files.deleteIfExists(c.copy)))
            Left(
              StorageError.InputFailure(
                source,
                s"refused: ${changed.size} private copy(ies) changed after the codec check (${changed.mkString(", ")}); no row data was read"
              )
            )
          else
            touch()
            try use(rels.map(r => copies(r).copy.toString))
            finally touch()
    }

  /** Copy path to export-relative path, for row provenance. */
  private def relIndex: Map[String, String] = copies.map((rel, c) => c.copy.toString -> rel).toMap

  /** Replaces DuckDB's `filename`/`file_row_number` with `_file` (export-relative) and `_row`. */
  private def withRowId(index: Map[String, String])(o: ujson.Obj): ujson.Obj =
    val f = o.value.remove("filename").collect { case ujson.Str(s) => index.getOrElse(s, s) }
    val n = o.value.remove("file_row_number")
    f.foreach(v => o("_file") = v)
    n.foreach(v => o("_row") = v)
    o

  /** Every row of the table in the given windows, as JSON objects (arrays, structs and nulls
    * preserved; partition columns included), optionally filtered.
    */
  def rows(
      tableName: String,
      windows: Seq[TimeWindow],
      filter: Option[RowFilter] = None
  ): Either[StorageError, Seq[ujson.Obj]] =
    files(tableName, windows).flatMap { rels =>
      if rels.isEmpty then Right(Nil)
      else withCheckedCopies(tableName, rels)(scan(tableName, _, filter))
    }

  private def scan(
      tableName: String,
      fs: Seq[String],
      filter: Option[RowFilter]
  ): Either[StorageError, Seq[ujson.Obj]] =
    try
      val where = filter.map { f =>
        val tmp = valueTable(f match
          case RowFilter.AnyIn(_, v) => v
          case RowFilter.AllIn(_, v) => v)
        val (cols, op) = f match
          case RowFilter.AnyIn(c, _) => (c, " OR ")
          case RowFilter.AllIn(c, _) => (c, " AND ")
        cols.map(c => s"t.${ident(c)} IN (SELECT v FROM $tmp)").mkString(" WHERE (", op, ")")
      }
      val list = fs.map(quote).mkString("[", ", ", "]")
      val sql =
        s"SELECT CAST(to_json(t) AS VARCHAR) FROM read_parquet($list, ${ParquetExportReader.ReadOptions}) t" +
          where.getOrElse("")
      rowScans += 1
      val index = relIndex
      Right(query(sql)(r => withRowId(index)(ujson.read(r.getString(1)).obj)))
    catch
      case NonFatal(e) => Left(StorageError.InputFailure(tableName, String.valueOf(e.getMessage)))

  /** The top `k` rows of one table and window by `orderColumn` descending (nulls last), ties by
    * `tieColumn` ascending; optionally only rows whose boolean `flagColumn` is true. Bounded in
    * DuckDB, so a large partition is never materialised.
    */
  def topK(
      tableName: String,
      window: TimeWindow,
      orderColumn: String,
      tieColumn: String,
      k: Int,
      flagColumn: Option[String] = None
  ): Either[StorageError, Seq[ujson.Obj]] =
    if k <= 0 then Right(Nil)
    else
      files(tableName, Seq(window)).flatMap { rels =>
        if rels.isEmpty then Right(Nil)
        else
          withCheckedCopies(tableName, rels) { copies =>
            try
              val where = flagColumn.map(f => s" WHERE t.${ident(f)} = true").getOrElse("")
              val sql =
                s"SELECT CAST(to_json(t) AS VARCHAR) FROM read_parquet(${copies.map(quote).mkString("[", ", ", "]")}, " +
                  s"${ParquetExportReader.ReadOptions}) t$where " +
                  s"ORDER BY t.${ident(orderColumn)} DESC NULLS LAST, t.${ident(tieColumn)} ASC LIMIT ${k.toInt}"
              rowScans += 1
              val index = relIndex
              Right(query(sql)(r => withRowId(index)(ujson.read(r.getString(1)).obj)))
            catch
              case NonFatal(e) =>
                Left(StorageError.InputFailure(tableName, String.valueOf(e.getMessage)))
          }
      }

  private def valueTable(values: Set[String]): String =
    tempTables += 1
    val name = s"filter_values_$tempTables"
    Using.resource(conn.createStatement())(
      _.execute(s"CREATE TEMP TABLE $name (v VARCHAR PRIMARY KEY)")
    )
    Using.resource(conn.prepareStatement(s"INSERT INTO $name VALUES (?)")) { ps =>
      values.toSeq.sorted.foreach { v =>
        ps.setString(1, v)
        ps.addBatch()
      }
      if values.nonEmpty then ps.executeBatch()
    }
    name

  /** Column names and DuckDB types of the table's files (footers only, after the codec gate). */
  def describe(
      tableName: String,
      windows: Seq[TimeWindow]
  ): Either[StorageError, Map[String, String]] =
    files(tableName, windows).flatMap { rels =>
      if rels.isEmpty then Right(Map.empty)
      else
        withCheckedCopies(tableName, rels) { copies =>
          try
            Right(
              query(
                s"SELECT name, type FROM parquet_schema(${copies.map(quote).mkString("[", ", ", "]")}) WHERE num_children IS NULL OR num_children = 0"
              )(r => r.getString(1) -> r.getString(2)).toMap
            )
          catch
            case NonFatal(e) =>
              Left(StorageError.InputFailure(tableName, String.valueOf(e.getMessage)))
        }
    }

  private def query[A](sql: String)(f: java.sql.ResultSet => A): Seq[A] =
    Using.resource(conn.createStatement()) { st =>
      Using.resource(st.executeQuery(sql)) { rs =>
        val out = Vector.newBuilder[A]
        while rs.next() do out += f(rs)
        out.result()
      }
    }

object ParquetExportReader:
  /** Codecs the loader will decompress. Spark's default Parquet codec is snappy, and modules/spark
    * configures none, so the export uses SNAPPY. ZSTD and GZIP are not needed and stay refused until
    * a reviewed change adds them. BROTLI is always refused (CVE-2026-111497).
    */
  val AllowedCodecs: Set[String] = Set("SNAPPY", "UNCOMPRESSED")

  /** Unwindowed tables are filed under the baseline window (manifest `unwindowedFacts`). */
  val FilingWindow: TimeWindow = TimeWindow(1000, 2027)

  /** `read_parquet` options: hive partition columns typed, plus each row's file and row index
    * (renamed `_file` and `_row` in the returned JSON) for input accounting.
    */
  private[loader] val ReadOptions: String =
    "hive_partitioning = true, filename = true, file_row_number = true, " +
      "hive_types = {'includeProbabilisticMerges': BOOLEAN, 'windowStart': INTEGER, 'windowEnd': INTEGER}"

  val TempPrefix: String = "scholarchain-parquet-"

  /** A `scholarchain-parquet-*` directory not touched for this long is stale (its run died). */
  val StaleAfter: java.time.Duration = java.time.Duration.ofHours(24)

  def defaultTempRoot: Path = Paths.get(System.getProperty("java.io.tmpdir"))

  private[loader] def deleteTree(dir: Path): Unit =
    try
      if Files.exists(dir) then
        Using.resource(Files.walk(dir))(
          _.iterator.asScala.toSeq.reverse.foreach(p => Files.deleteIfExists(p))
        )
    catch case NonFatal(_) => ()

  /** Deletes `scholarchain-parquet-*` directories under `tempRoot` that this OS user owns and that
    * were last modified more than `staleAfter` ago (an active reader touches its directory on every
    * read). Returns the deleted directories.
    */
  def cleanupStale(tempRoot: Path, staleAfter: java.time.Duration = StaleAfter): Seq[Path] =
    if !Files.isDirectory(tempRoot) then Nil
    else
      val me = System.getProperty("user.name")
      val cutoff = System.currentTimeMillis() - staleAfter.toMillis
      val stale = Using.resource(Files.list(tempRoot))(
        _.iterator.asScala
          .filter(p => p.getFileName.toString.startsWith(TempPrefix) && Files.isDirectory(p))
          .filter(p =>
            scala.util.Try(Files.getOwner(p).getName == me).getOrElse(false) &&
              scala.util.Try(Files.getLastModifiedTime(p).toMillis < cutoff).getOrElse(false)
          )
          .toSeq
      )
      stale.foreach(deleteTree)
      stale

  /** Opens an in-memory DuckDB connection. No extension is installed or loaded. Private copies go
    * under `tempRoot` (default `java.io.tmpdir`); stale ones there are cleaned up first.
    */
  def open(
      root: ExportRoot,
      manifest: ExportManifest,
      tempRoot: Path = defaultTempRoot
  ): Either[StorageError, ParquetExportReader] =
    try
      Class.forName("org.duckdb.DuckDBDriver")
      cleanupStale(tempRoot)
      val conn = DriverManager.getConnection("jdbc:duckdb:")
      Using.resource(conn.createStatement())(_.execute("SET autoinstall_known_extensions = false"))
      Using.resource(conn.createStatement())(_.execute("SET autoload_known_extensions = false"))
      Right(ParquetExportReader(conn, root, manifest, tempRoot))
    catch
      case NonFatal(e) => Left(StorageError.InputFailure(root.render, s"DuckDB: ${e.getMessage}"))
