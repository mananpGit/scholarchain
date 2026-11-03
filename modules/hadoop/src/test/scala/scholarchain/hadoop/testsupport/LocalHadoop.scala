package scholarchain.hadoop.testsupport

import org.apache.hadoop.conf.Configuration
import scholarchain.core.model.Provenance
import scholarchain.hadoop.normalize.{NormalizeContext, YearPolicy}

import java.nio.file.{Files, Path, Paths}
import java.security.MessageDigest
import scala.jdk.CollectionConverters.*
import scala.util.Using

/** LocalJobRunner configuration and file helpers for tests and the bounded run. */
object LocalHadoop:
  /** Real Hadoop job submission through LocalJobRunner, with all scratch space under `scratch`. */
  def conf(scratch: Path, sortMb: Int = 32): Configuration =
    val c = new Configuration(false)
    c.addResource("core-default.xml")
    c.addResource("mapred-default.xml")
    c.set("fs.defaultFS", "file:///")
    c.set("mapreduce.framework.name", "local")
    c.set("hadoop.tmp.dir", scratch.resolve("tmp").toString)
    c.set("mapreduce.cluster.local.dir", scratch.resolve("local").toString)
    c.set("mapreduce.jobtracker.staging.root.dir", scratch.resolve("staging").toString)
    c.setInt("mapreduce.task.io.sort.mb", sortMb)
    c.setInt("mapreduce.local.map.tasks.maximum", 2)
    c.setInt("mapreduce.local.reduce.tasks.maximum", 2)
    // The client polls for completion every 5 seconds by default, which dominates a small job.
    c.setInt("mapreduce.client.completion.pollinterval", 50)
    c.setInt("mapreduce.client.progressmonitor.pollinterval", 50)
    c

  def uri(p: Path): String = "file://" + p.toAbsolutePath.normalize.toString

  def deleteTree(p: Path): Unit =
    if Files.exists(p) then
      Using.resource(Files.walk(p)) { s =>
        s.iterator.asScala.toVector.reverse.foreach(Files.delete)
      }

  private def visibleFile(p: Path): Boolean =
    val name = p.getFileName.toString
    Files.isRegularFile(p) && !name.endsWith(".crc")

  /** Streams, because a part file of the raw-data run can exceed what one array holds. */
  def sha256(p: Path): String =
    val digest = MessageDigest.getInstance("SHA-256")
    Using.resource(Files.newInputStream(p)) { in =>
      val buffer = new Array[Byte](1 << 20)
      var n = in.read(buffer)
      while n >= 0 do
        digest.update(buffer, 0, n)
        n = in.read(buffer)
    }
    digest.digest().map(b => f"${b & 0xff}%02x").mkString

  /** Relative path to SHA-256 for every file of a tree, except Hadoop's `.crc` side files. */
  def checksums(root: Path): Map[String, String] =
    Using.resource(Files.walk(root)) { s =>
      s.iterator.asScala
        .filter(visibleFile)
        .map(f => root.relativize(f).toString -> sha256(f))
        .toMap
    }

  /** The lines of every `part-*` file in a directory, in partition order. */
  def partLines(dir: Path): Vector[String] =
    if !Files.exists(dir) then Vector.empty
    else
      Using.resource(Files.list(dir)) { s =>
        s.iterator.asScala
          .filter(_.getFileName.toString.startsWith("part-"))
          .toVector
          .sortBy(_.getFileName.toString)
          .flatMap(p => Files.readAllLines(p).asScala)
      }

  def findTree(root: Path, name: String): Vector[Path] =
    Using.resource(Files.walk(root)) { s =>
      s.iterator.asScala
        .filter(p => Files.isDirectory(p) && p.getFileName.toString == name)
        .toVector
        .sortBy(_.toString)
    }

object Fixtures:
  val Commit: String = "a" * 40
  val Manifest: String = "sha256:" + "b" * 64
  val ConfigHash: String = "sha256:" + "c" * 64
  val OutputUri: String = "file:///tmp/scholarchain-test/out"

  def provenance(dataset: String = "dblp", stage: String = "test"): Provenance =
    Provenance
      .create(
        dataset,
        Some("manifest-1"),
        Some(Manifest),
        ConfigHash,
        stage,
        Commit,
        Seq("file:///tmp/scholarchain-test/in"),
        Seq(OutputUri),
        1L,
        1L,
        0L,
        Nil,
        Nil
      )
      .fold(e => throw IllegalStateException(e.toString), identity)

  def context(dataset: String = "dblp"): NormalizeContext =
    NormalizeContext(provenance(dataset), YearPolicy(1000, 2027), OutputUri)

  def tempDir(name: String): Path =
    val base = Paths.get("target", "test-scratch")
    Files.createDirectories(base)
    Files.createTempDirectory(base.toAbsolutePath, name)
