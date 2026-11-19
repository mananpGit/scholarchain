package scholarchain.storage.loader

import scholarchain.core.model.TimeWindow
import scholarchain.storage.StorageError
import scholarchain.storage.orThrow
import scholarchain.storage.testkit.{FixtureExport, FixtureIds}

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.{Files, Path, StandardCopyOption}
import java.sql.DriverManager
import scala.jdk.CollectionConverters.*
import scala.util.Using

/** The DuckDB reader over real Parquet written from the fixtures, and the Parquet codec gate
  * (CVE-2026-111497): footer-only inspection of private copies, scan of exactly those copies.
  */
class ParquetExportReaderSuite extends munit.FunSuite:
  private val Baseline = TimeWindow(1000, 2027)

  private def withExport(codec: String)(body: (Path, ParquetExportReader) => Unit): Unit =
    val dir = Files.createTempDirectory("phase6-export")
    val m = FixtureExport.build(dir, codec)
    val reader =
      ParquetExportReader
        .open(ExportRoot.parse(dir.toString).orThrow, m, Files.createTempDirectory("tmp-root"))
        .orThrow
    try body(dir, reader)
    finally reader.close()

  private def runDirs(tempRoot: Path): Seq[Path] =
    Using.resource(Files.list(tempRoot))(
      _.iterator.asScala.filter(_.getFileName.toString.startsWith("scholarchain-parquet-")).toSeq
    )

  private def duck(sql: String): Unit =
    Class.forName("org.duckdb.DuckDBDriver")
    Using.resource(DriverManager.getConnection("jdbc:duckdb:"))(c =>
      Using.resource(c.createStatement())(_.execute(sql))
    )

  private def workPartition(dir: Path): Path =
    dir.resolve(
      "primary-refined/work/includeProbabilisticMerges=false/windowStart=1000/windowEnd=2027"
    )

  private def parquetFiles(p: Path): Seq[Path] =
    Using.resource(Files.list(p))(
      _.iterator.asScala.filter(_.toString.endsWith(".parquet")).toSeq.sorted
    )

  test(
    "snappy export: codec gate accepts, rows keep arrays, structs, nulls and partition columns"
  ) {
    withExport("snappy") { (_, r) =>
      val works = r.rows("work", Seq(Baseline)).orThrow
      assertEquals(works.size, 8)
      val w1 = works.find(_.getStr("workId").contains(FixtureIds.work("w1").value)).get
      assertEquals(w1.getStr("title"), Some("Graphs, \"Quoted\" Titles, and Commas"))
      assertEquals(w1.getStrs("venueIds"), Seq(FixtureIds.ven("v1").value))
      assertEquals(w1("sourceRecords").arr.head("sourceWorkKey").str, "conf/x/wsrc1")
      assertEquals(w1.getInt("windowStart"), Some(1000))
      assertEquals(w1.getBool("includeProbabilisticMerges"), Some(false))
      val w2 = works.find(_.getStr("workId").contains(FixtureIds.work("w2").value)).get
      assertEquals(w2.getInt("year"), None, "null year stays null")
      assert(r.rowScans >= 1)
      assert(r.rejectedFiles.isEmpty)
    }
  }

  test("unwindowed tables are read from the baseline filing window only") {
    withExport("snappy") { (_, r) =>
      val all = r.rows("researcher", Seq(TimeWindow(2016, 2020))).orThrow
      assertEquals(all.size, 7)
    }
  }

  test("windowed tables are read per requested window, and filters push down") {
    withExport("snappy") { (_, r) =>
      val w = TimeWindow(2016, 2020)
      val rows = r.rows("coauthor_edge", Seq(w)).orThrow
      assert(rows.forall(_.getInt("windowStart").contains(2016)))
      val alice = FixtureIds.res("alice").value
      val filtered =
        r.rows(
          "coauthor_edge",
          Seq(w),
          Some(RowFilter.AnyIn(Seq("lowResearcherId", "highResearcherId"), Set(alice)))
        ).orThrow
      assert(filtered.nonEmpty)
      assert(
        filtered.forall(o =>
          o.getStr("lowResearcherId").contains(alice) || o
            .getStr("highResearcherId")
            .contains(alice)
        )
      )
    }
  }

  test("top-K is bounded in DuckDB and breaks ties by ID") {
    withExport("snappy") { (_, r) =>
      val top =
        r.topK("researcher_metrics", Baseline, "distinctCoauthorCount", "researcherId", 1).orThrow
      assertEquals(top.flatMap(_.getStr("researcherId")), Seq(FixtureIds.res("gina").value))
      assertEquals(
        r.topK("researcher_metrics", Baseline, "distinctCoauthorCount", "researcherId", 0),
        Right(Nil)
      )
    }
  }

  test("brotli export is refused from the footers alone, before any row scan") {
    withExport("brotli") { (_, r) =>
      r.rows("work", Seq(Baseline)) match
        case Left(StorageError.InputFailure(_, msg)) =>
          assert(msg.contains("BROTLI"), msg)
          assert(msg.contains("CVE-2026-111497"), msg)
        case other => fail(s"expected refusal, got $other")
      assertEquals(r.rowScans, 0, "no read_parquet row scan may run")
      assertEquals(r.rejectedFiles.size, 1)
      assert(r.rejectedFiles.head.reasons.head.startsWith("disallowed-codec: BROTLI"))
      assertEquals(r.describe("work", Seq(Baseline)).isLeft, true)
      assertEquals(r.rowScans, 0)
    }
  }

  test("a mixed-codec partition (snappy plus one brotli file) is refused as a whole") {
    withExport("snappy") { (dir, r) =>
      val part = workPartition(dir)
      val snappy = parquetFiles(part).head
      duck(
        s"COPY (SELECT * FROM read_parquet('$snappy')) TO '${part.resolve("zz-brotli.parquet")}' (FORMAT parquet, COMPRESSION brotli)"
      )
      assert(r.rows("work", Seq(Baseline)).isLeft)
      assertEquals(r.rowScans, 0)
      assertEquals(
        r.rejectedFiles.map(_.key).toSeq,
        Seq(
          "primary-refined/work/includeProbabilisticMerges=false/windowStart=1000/windowEnd=2027/zz-brotli.parquet"
        ),
        "only the brotli file is named, by its export-relative path"
      )
    }
  }

  test("a file with a single BROTLI column chunk is refused") {
    withExport("snappy") { (dir, r) =>
      val p = workPartition(dir).resolve("one-column.parquet")
      duck(s"COPY (SELECT 'x' AS workId) TO '$p' (FORMAT parquet, COMPRESSION brotli)")
      assert(r.rows("work", Seq(Baseline)).isLeft)
      assertEquals(r.rowScans, 0)
    }
  }

  test(
    "a BROTLI file with corrupted data pages is refused by the footer check without decompressing"
  ) {
    withExport("snappy") { (dir, r) =>
      val p = workPartition(dir).resolve("corrupt-brotli.parquet")
      duck(
        s"COPY (SELECT range::VARCHAR AS workId FROM range(2000)) TO '$p' (FORMAT parquet, COMPRESSION brotli)"
      )
      val bytes = Files.readAllBytes(p)
      val footerLen =
        ByteBuffer.wrap(bytes, bytes.length - 8, 4).order(ByteOrder.LITTLE_ENDIAN).getInt
      val dataEnd = bytes.length - 8 - footerLen
      assert(dataEnd > 8, "the file has a data region before the footer")
      (4 until dataEnd).foreach(i =>
        bytes(i) = 0xff.toByte
      ) // every page header and page is garbage
      Files.write(p, bytes)
      r.rows("work", Seq(Baseline)) match
        case Left(StorageError.InputFailure(_, msg)) =>
          assert(
            msg.contains("disallowed Parquet codec (BROTLI)"),
            s"a codec refusal, not a decode error: $msg"
          )
        case other => fail(s"expected refusal, got $other")
      assertEquals(r.rowScans, 0)
    }
  }

  test("a file swapped after the check is never read; no file stays trusted between reads") {
    withExport("snappy") { (dir, r) =>
      val part = workPartition(dir)
      val original = parquetFiles(part).head
      val brotli = Files.createTempDirectory("swap").resolve("b.parquet")
      // Different data (one row), so reading the swapped file would show up in the result.
      duck(
        s"COPY (SELECT * FROM read_parquet('$original') LIMIT 1) TO '$brotli' (FORMAT parquet, COMPRESSION brotli)"
      )
      r.afterCheck = () => Files.copy(brotli, original, StandardCopyOption.REPLACE_EXISTING)
      val rows = r.rows("work", Seq(Baseline)).orThrow
      assertEquals(rows.size, 8, "the scan read the checked private copy, not the swapped file")
      assertEquals(r.rejectedFiles.size, 0)
      r.afterCheck = () => ()
      assert(
        r.rows("work", Seq(Baseline)).isLeft,
        "the next read re-checks and refuses the swapped file"
      )
      assertEquals(r.rejectedFiles.size, 1)
    }
  }

  test("a copy that fails partway deletes the run directory and every partial copy") {
    val dir = Files.createTempDirectory("phase6-export")
    val m = FixtureExport.build(dir)
    val tmp = Files.createTempDirectory("tmp-root")
    val r = ParquetExportReader.open(ExportRoot.parse(dir.toString).orThrow, m, tmp).orThrow
    val rels = r.files("coauthor_edge", Seq(Baseline, TimeWindow(2016, 2020))).orThrow
    assert(rels.size >= 2)
    val last = dir.resolve(rels.last)
    val perms = Files.getPosixFilePermissions(last)
    Files.setPosixFilePermissions(last, java.util.Set.of())
    try
      r.rows("coauthor_edge", Seq(Baseline, TimeWindow(2016, 2020))) match
        case Left(StorageError.InputFailure(_, msg)) => assert(msg.contains("copy failed"), msg)
        case other => fail(s"expected a copy failure, got $other")
      assertEquals(runDirs(tmp), Nil, "no partial copy is left behind")
      assertEquals(r.rowScans, 0)
    finally
      Files.setPosixFilePermissions(last, perms)
      r.close()
  }

  test(
    "stale scholarchain-parquet-* directories of this user are removed on open; fresh ones stay"
  ) {
    val tmp = Files.createTempDirectory("tmp-root")
    val old = Files.createDirectories(tmp.resolve("scholarchain-parquet-old"))
    Files.write(old.resolve("x.parquet"), Array[Byte](1, 2))
    val fresh = Files.createDirectories(tmp.resolve("scholarchain-parquet-fresh"))
    val other = Files.createDirectories(tmp.resolve("something-else"))
    val threeDays = java.nio.file.attribute.FileTime
      .fromMillis(System.currentTimeMillis() - 3L * 24 * 3600 * 1000)
    Files.setLastModifiedTime(old, threeDays)
    Files.setLastModifiedTime(other, threeDays)
    val m = FixtureExport.manifest(Files.createTempDirectory("m"))
    val r = ParquetExportReader
      .open(ExportRoot.parse(Files.createTempDirectory("e").toString).orThrow, m, tmp)
      .orThrow
    try
      assert(!Files.exists(old))
      assert(Files.exists(fresh) && Files.exists(other))
    finally r.close()
  }

  test("a file read twice in one run is copied once, and re-verified before each scan") {
    withExport("snappy") { (_, r) =>
      val n = r.files("coauthor_edge", Seq(Baseline)).orThrow.size
      r.rows("coauthor_edge", Seq(Baseline)).orThrow
      r.rows("coauthor_edge", Seq(Baseline)).orThrow
      assertEquals(r.copiesMade, n, "the second read reused the checked copy")
      assertEquals(r.rowScans, 2)
    }
  }

  test("a private copy changed after the check is refused; no row of it is scanned") {
    withExport("snappy") { (_, r) =>
      val rel = r.files("work", Seq(Baseline)).orThrow.head
      r.rows("work", Seq(Baseline)).orThrow
      val scans = r.rowScans
      r.afterCheck = () => Files.write(r.cachedCopy(rel).get, Array[Byte](0, 1, 2, 3))
      r.rows("work", Seq(Baseline)) match
        case Left(StorageError.InputFailure(_, msg)) =>
          assert(msg.contains("changed after the codec check"), msg)
        case other => fail(s"expected refusal, got $other")
      assertEquals(r.rowScans, scans)
    }
  }

  test("a run directory deleted by another process is recreated owner-only (0700) and reused") {
    val dir = Files.createTempDirectory("phase6-export")
    val m = FixtureExport.build(dir)
    val tmp = Files.createTempDirectory("tmp-root")
    val r = ParquetExportReader.open(ExportRoot.parse(dir.toString).orThrow, m, tmp).orThrow
    try
      val first = r.rows("venue", Seq(Baseline)).orThrow
      val Seq(old) = runDirs(tmp): @unchecked
      // Another process's stale cleanup removes the whole directory while the reader is open.
      Using.resource(Files.walk(old))(
        _.iterator.asScala.toSeq.sortBy(-_.getNameCount).foreach(Files.delete)
      )
      assertEquals(runDirs(tmp), Nil)
      assertEquals(r.rows("venue", Seq(Baseline)).orThrow, first, "the next read succeeds")
      val Seq(fresh) = runDirs(tmp): @unchecked
      assertEquals(
        java.nio.file.attribute.PosixFilePermissions.toString(Files.getPosixFilePermissions(fresh)),
        "rwx------"
      )
      val age = System.currentTimeMillis() - Files.getLastModifiedTime(fresh).toMillis
      assert(age < ParquetExportReader.StaleAfter.toMillis, s"in use, not stale: $age ms")
    finally r.close()
  }

  test("close deletes the run directory") {
    val dir = Files.createTempDirectory("phase6-export")
    val m = FixtureExport.build(dir)
    val tmp = Files.createTempDirectory("tmp-root")
    val r = ParquetExportReader.open(ExportRoot.parse(dir.toString).orThrow, m, tmp).orThrow
    r.rows("venue", Seq(Baseline)).orThrow
    assertEquals(runDirs(tmp).size, 1)
    r.close()
    assertEquals(runDirs(tmp), Nil)
  }

  test("rows carry their file and row index (_file, _row) for input accounting") {
    withExport("snappy") { (_, r) =>
      val rows = r.rows("researcher", Seq(Baseline)).orThrow
      assert(
        rows.forall(o =>
          o.getStr("_file").exists(_.startsWith("primary-refined/researcher/")) && o
            .getLong("_row")
            .isDefined
        )
      )
      assertEquals(rows.map(o => (o.getStr("_file"), o.getLong("_row"))).distinct.size, rows.size)
      assert(rows.forall(o => !o.value.contains("filename")))
    }
  }

  test("the codec allowlist is SNAPPY and UNCOMPRESSED only") {
    assertEquals(ParquetExportReader.AllowedCodecs, Set("SNAPPY", "UNCOMPRESSED"))
    withExport("uncompressed") { (_, r) =>
      assertEquals(r.rows("venue", Seq(Baseline)).orThrow.size, 1)
    }
    withExport("zstd") { (_, r) =>
      assert(r.rows("venue", Seq(Baseline)).isLeft)
      assertEquals(r.rowScans, 0)
    }
  }

  test("export roots: a local directory only; s3 URIs, '..' and quotes are refused") {
    Seq(
      "s3://example-phase6-bucket/scholarchain/phase-06/stage-b/a01/round-4/export",
      "s3a://example-phase6-bucket/scholarchain/phase-06/export/",
      "https://example.com/x"
    ).foreach { u =>
      ExportRoot.parse(u) match
        case Left(StorageError.InputFailure(_, msg)) => assert(msg.contains("aws s3 sync"), msg)
        case other => fail(s"$u: expected refusal, got $other")
    }
    val d = Files.createTempDirectory("root")
    Files.createDirectories(d.resolve("a"))
    assert(ExportRoot.parse(d.toString).isRight)
    assert(ExportRoot.parse(s"$d/a/../a").isLeft, "'..' segments are refused")
    assert(ExportRoot.parse("/definitely/not/a/dir").isLeft)
    assert(ExportRoot.parse("/tmp/it's").isLeft)
  }

  test("the reader installs and loads no DuckDB extension") {
    val src = new String(
      Files.readAllBytes(
        Seq(
          "modules/storage/src/main/scala/scholarchain/storage/loader/ParquetExportReader.scala",
          "src/main/scala/scholarchain/storage/loader/ParquetExportReader.scala"
        ).map(java.nio.file.Paths.get(_)).find(Files.exists(_)).get
      ),
      "UTF-8"
    )
    assert(!src.contains("INSTALL ") && !src.contains("LOAD httpfs") && !src.contains("LOAD aws"))
    assert(src.contains("autoinstall_known_extensions = false"))
  }
