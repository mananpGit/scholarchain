package scholarchain.tests.hadoop

import munit.FunSuite
import org.apache.hadoop.conf.Configuration
import org.apache.hadoop.fs.Path as HPath
import org.apache.hadoop.mapreduce.TaskAttemptID
import org.apache.hadoop.mapreduce.lib.input.FileSplit
import org.apache.hadoop.mapreduce.task.TaskAttemptContextImpl
import scholarchain.core.model.*
import scholarchain.core.wire.Wire
import scholarchain.hadoop.common.*
import scholarchain.hadoop.dblp.{DblpRecordValue, DblpXmlInputFormat, DblpXmlRecordReader}
import scholarchain.hadoop.jobs.{DblpExtractMapper, NormalizeReducer, SourceNormalizeMapper}
import scholarchain.hadoop.pipeline.*
import scholarchain.hadoop.testsupport.{Fixtures, LocalHadoop}
import upickle.default.read

import java.nio.charset.Charset
import java.nio.charset.StandardCharsets.{ISO_8859_1, UTF_8}
import java.nio.file.{Files, Path, Paths, StandardCopyOption}
import java.util.concurrent.atomic.{AtomicBoolean, AtomicInteger}
import scala.concurrent.ExecutionContext

/** What a finished chain or job wrote, read back from its files and its sidecar. */
object Out:
  def dir(r: JobResult, output: String): Path =
    Paths.get(java.net.URI.create(s"${r.outputUri}/$output"))

  def lines(r: JobResult, output: String): Vector[String] = LocalHadoop.partLines(dir(r, output))

  def counter(r: JobResult, group: String, name: String): Long =
    r.provenance.counters.find(c => c.group == group && c.name == name).fold(0L)(_.value)

  def scholar(r: JobResult, name: String): Long = counter(r, Counters.Group, name)

  def reasonCount(r: JobResult, reason: String): Long =
    counter(r, Counters.RejectedByReason, reason)

  def rejects(r: JobResult): Vector[RejectedRecord] =
    lines(r, Outputs.RejectedDir).map(Wire.decode[RejectedRecord](_).toOption.get)

  def decoded[A: scholarchain.core.wire.RecordContract](r: JobResult, output: String): Vector[A] =
    lines(r, output).map(l =>
      Wire.decode[A](l).fold(e => throw AssertionError(s"$output: $e in $l"), identity)
    )

  def works(r: JobResult): Vector[WorkRecord] = decoded[WorkRecord](r, Outputs.Works)
  def mentions(r: JobResult): Vector[AuthorMention] = decoded[AuthorMention](r, Outputs.Mentions)

  /** Every output line's decoder: a core contract, or this module's internal record reader. */
  private def contract[A: scholarchain.core.wire.RecordContract]: String => Option[String] =
    l => Wire.decode[A](l).left.toOption.map(_.mkString("; "))

  private def internal[A: upickle.default.Reader]: String => Option[String] =
    l =>
      try
        read[A](l)
        None
      catch case scala.util.control.NonFatal(e) => Some(e.toString)

  val Decoders: Map[String, String => Option[String]] = Map(
    Outputs.Works -> contract[WorkRecord],
    Outputs.Mentions -> contract[AuthorMention],
    Outputs.Venues -> contract[Venue],
    Outputs.Institutions -> contract[Institution],
    Outputs.Topics -> contract[Topic],
    Outputs.Identifiers -> contract[ExactIdentifierEntry],
    Outputs.Attributes -> contract[SourceAttributeRecord],
    Outputs.Abstracts -> contract[AbstractTextRecord],
    Outputs.MentionInstitutions -> contract[MentionInstitutionRecord],
    Outputs.Citations -> contract[GraphEdge],
    Outputs.Entries -> contract[ExactIdentifierEntry],
    Outputs.Claimed -> internal[ClaimedEntry],
    Outputs.ExactMatches -> contract[ExactIdentifierMatch],
    Outputs.Members -> internal[BlockMember],
    Outputs.BlockKeys -> contract[BlockingKeyRecord],
    Outputs.ReadyBlocks -> internal[KeyedMember],
    Outputs.OversizeBlocks -> contract[OversizeBlock],
    Outputs.FallbackInput -> internal[KeyedMember],
    Outputs.KeyedPairs -> internal[KeyedPair],
    Outputs.Candidates -> contract[MatchCandidate],
    Outputs.Teams -> contract[MentionTeamRecord],
    Outputs.AuthorPapers -> contract[AuthorPaperRecord],
    Outputs.Pairs -> contract[MentionPairCandidate],
    "work" -> contract[WorkRecord],
    "author-mention" -> contract[AuthorMention],
    "team" -> contract[MentionTeamRecord],
    "author-paper" -> contract[AuthorPaperRecord],
    "pair-candidate" -> contract[MentionPairCandidate],
    "topic" -> contract[Topic],
    "institution" -> contract[Institution],
    "venue" -> contract[Venue],
    "citation" -> contract[GraphEdge],
    "enrichment-attribute" -> contract[SourceAttributeRecord],
    "enrichment-abstract" -> contract[AbstractTextRecord],
    "enrichment-mention-institution" -> contract[MentionInstitutionRecord]
  )

  /** A line with everything that names a run taken out, so runs under different parameters compare
    * on the facts they state. Identifiers and values stay.
    */
  def logicalLine(line: String): String =
    def strip(v: ujson.Value): ujson.Value = v match
      case o: ujson.Obj =>
        ujson.Obj.from(
          o.value.toSeq
            .filterNot((k, _) =>
              Set("provenance", "runId", "membersUri", "abstractTextRef").contains(k)
            )
            .sortBy(_._1)
            .map((k, x) => k -> strip(x))
        )
      case a: ujson.Arr => ujson.Arr.from(a.value.map(strip))
      case other => other
    ujson.write(strip(ujson.read(line)))

  /** `(stage, dataset, output)` to the sorted logical lines of that output, in all parts. */
  def logicalView(results: Seq[JobResult]): Map[(String, String, String), Vector[String]] =
    results.flatMap { r =>
      (r.outputs ++ (if r.provenance.rejectedRecordUris.nonEmpty then Seq(Outputs.RejectedDir)
                     else Nil)).map { o =>
        (r.stage, r.datasetId, o) -> lines(r, o).map(logicalLine).sorted
      }
    }.toMap

/** A finished chain. */
final case class Chain(results: Seq[JobResult]):
  def find(stage: String, dataset: String = ""): Option[JobResult] =
    results.find(r => r.stage == stage && (dataset.isEmpty || r.datasetId == dataset))
  def apply(stage: String, dataset: String = ""): JobResult =
    find(stage, dataset).getOrElse(
      throw AssertionError(
        s"no job $stage $dataset; ran ${results.map(r => r.stage -> r.datasetId)}"
      )
    )

/** Common fixtures, real-job runners, and the invariants every adversarial case must keep. */
trait AdversarialSuite extends FunSuite:
  private[hadoop] lazy val scratch: Path = Fixtures.tempDir(getClass.getSimpleName)
  private val counter = new AtomicInteger()
  private val anyFailed = new AtomicBoolean(false)

  private[hadoop] def anyTestFailed: Boolean = anyFailed.get

  /** A whole chain under a loaded machine can pass munit's default of 30 seconds. */
  override def munitTimeout: scala.concurrent.duration.Duration =
    scala.concurrent.duration.Duration(5, "min")

  /** Last, so it sees each test's final outcome after munit's own transforms. munit 1.x applies
    * `munitTimeout` inside the registered body, so a timeout reaches this transform as a failure.
    */
  override def munitTestTransforms: List[TestTransform] =
    super.munitTestTransforms :+ new TestTransform(
      "record failure",
      AdversarialSuite.recordingFailure(_, anyFailed)(using munitExecutionContext)
    )

  /** Per-test setup for a subclass. munit runs it outside the test body, so the body transform does
    * not see its failure; the final `beforeEach` records it.
    */
  protected def beforeEachTest(context: munit.BeforeEach): Unit = ()

  /** Per-test teardown for a subclass, recorded like `beforeEachTest`. */
  protected def afterEachTest(context: munit.AfterEach): Unit = ()

  /** Suite fixtures for a subclass. Their per-test failures are recorded like `beforeEachTest`. */
  protected def suiteFixtures: Seq[munit.AnyFixture[?]] = Nil

  final override def beforeEach(context: munit.BeforeEach): Unit =
    AdversarialSuite.recording(anyFailed)(beforeEachTest(context))(using munitExecutionContext)
    ()

  final override def afterEach(context: munit.AfterEach): Unit =
    AdversarialSuite.recording(anyFailed)(afterEachTest(context))(using munitExecutionContext)
    ()

  final override def munitFixtures: Seq[munit.AnyFixture[?]] =
    (super.munitFixtures ++ suiteFixtures).map(
      AdversarialSuite.RecordingFixture(_, anyFailed)(using munitExecutionContext)
    )

  /** A failed suite keeps its scratch, so a job's `_failures/<attempt>` traces stay on disk. */
  override def afterAll(): Unit =
    AdversarialSuite
      .finishScratch(scratch, anyFailed.get)
      .foreach(p => System.err.println(s"${getClass.getSimpleName}: kept scratch $p"))
    super.afterAll()

  protected def fresh(name: String): Path =
    val p = scratch.resolve(f"${counter.incrementAndGet()}%03d-$name")
    Files.createDirectories(p)
    p

  protected def write(
      dir: Path,
      name: String,
      text: String,
      charset: Charset = ISO_8859_1
  ): Path =
    val p = dir.resolve(name)
    Files.write(p, text.getBytes(charset))
    p

  /** A dblp document around the given records. */
  protected def dblp(records: String*): String =
    "<dblp>\n" + records.mkString("\n") + "\n</dblp>\n"

  protected def art(
      key: String,
      title: String = "A Title.",
      year: String = "2020",
      authors: Seq[String] = Seq("Ann Lee"),
      mdate: String = "2020-01-01",
      tag: String = "article",
      extra: String = ""
  ): String =
    val a = authors.map(n => s"<author>$n</author>").mkString
    s"""<$tag mdate="$mdate" key="$key">$a<title>$title</title><year>$year</year>$extra</$tag>"""

  /** Hand-written minimal manifest facts, for a job run outside the chain. */
  private val soloManifest =
    ManifestInfo(
      "adversarial",
      Fixtures.Manifest,
      PipelineConfig.Selected.map(id => id -> s"$id-snapshot").toMap
    )

  private def baseArgs(
      root: Path,
      inputs: Map[String, Seq[Path]],
      extra: Seq[String]
  ): Seq[String] =
    // The driver refuses a repeated argument, so a flag in `extra` replaces its default here.
    val defaults = Seq(
      "--output-root" -> LocalHadoop.uri(root),
      "--manifest" -> LocalHadoop.uri(AdversarialSuite.manifest),
      "--git-commit" -> Fixtures.Commit,
      "--git-dirty" -> "true",
      "--reducers" -> "2"
    ).filterNot((flag, _) => extra.contains(flag))
    // These suites generate their inputs, and no manifest lists a generated file. The checked route
    // is covered through the driver by InputVerificationThroughDriverSuite, which does not use this.
    defaults.flatMap((flag, value) => Seq(flag, value)) ++ Seq("--unverified-inputs") ++
      inputs.toSeq.sortBy(_._1).flatMap { (id, paths) =>
        Seq("--input", s"$id=${paths.map(LocalHadoop.uri).mkString(",")}")
      } ++ extra

  protected def conf(base: Path, sortMb: Int = 4): Configuration =
    LocalHadoop.conf(base.resolve("scratch"), sortMb)

  private def parsed(root: Path, inputs: Map[String, Seq[Path]], extra: Seq[String]) =
    PipelineConfig
      .parse(baseArgs(root, inputs, extra))
      .fold(m => throw IllegalArgumentException(m), identity)

  /** The whole chain J01 to J09, through LocalJobRunner. */
  protected def chain(
      base: Path,
      inputs: Map[String, Seq[Path]],
      extra: Seq[String] = Nil,
      configuration: Option[Configuration] = None,
      rootName: String = "pipeline"
  ): Chain =
    val root = base.resolve(rootName)
    Chain(
      PipelineDriver.runChain(
        configuration.getOrElse(conf(base)),
        parsed(root, inputs, extra)
      )
    )

  /** Only J01: a real job with the real input format, mapper, shuffle, and reducer. */
  protected def j01(
      base: Path,
      input: Path,
      extra: Seq[String] = Nil,
      configuration: Option[Configuration] = None
  ): JobResult =
    val config = parsed(base.resolve("pipeline"), Map("dblp" -> Seq(input)), extra)
    new JobRunner(configuration.getOrElse(conf(base)), config, soloManifest).run(
      JobSpec(
        "J01-DblpExtract",
        "dblp",
        "dblp-snapshot",
        Seq(LocalHadoop.uri(input)),
        Nil,
        classOf[DblpXmlInputFormat],
        classOf[DblpExtractMapper],
        classOf[NormalizeReducer],
        extraConfiguration = Map(ConfKeys.Encoding -> config.dblpEncoding)
      )
    )

  /** Only J02 of one dataset. */
  protected def j02(
      base: Path,
      dataset: String,
      input: Path,
      extra: Seq[String] = Nil,
      configuration: Option[Configuration] = None
  ): JobResult =
    val config = parsed(base.resolve("pipeline"), Map(dataset -> Seq(input)), extra)
    new JobRunner(configuration.getOrElse(conf(base)), config, soloManifest).run(
      JobSpec(
        "J02-SourceNormalize",
        dataset,
        s"$dataset-snapshot",
        Seq(LocalHadoop.uri(input)),
        Nil,
        JobInputs.Text,
        classOf[SourceNormalizeMapper],
        classOf[NormalizeReducer]
      )
    )

  /** Runs a chain to a root, moves it aside so a later run writes the same URIs, and returns the
    * checksum of every file it wrote.
    */
  protected def chainChecksums(
      base: Path,
      runName: String,
      inputs: Map[String, Seq[Path]],
      extra: Seq[String] = Nil,
      configuration: Option[Configuration] = None
  ): Map[String, String] =
    val root = base.resolve("pipeline")
    PipelineDriver.runChain(
      configuration.getOrElse(LocalHadoop.conf(base.resolve(s"scratch-$runName"), 4)),
      parsed(root, inputs, extra)
    )
    val keep = base.resolve(s"kept-$runName")
    Files.move(root, keep, StandardCopyOption.ATOMIC_MOVE)
    LocalHadoop.checksums(keep)

  /** A configuration whose input formats split a file at every `bytes`-th byte. */
  protected def splitting(base: Path, bytes: Long, sortMb: Int = 2): Configuration =
    val c = conf(base, sortMb)
    c.setLong("mapreduce.input.fileinputformat.split.maxsize", bytes)
    c.setLong("mapreduce.input.fileinputformat.split.minsize", 1L)
    c.setLong("fs.local.block.size", bytes)
    c

  /** What the real record reader returns for one split of a file: `(offset, status, xml)`. */
  protected def readSplit(
      path: Path,
      start: Long,
      length: Long,
      configuration: Configuration
  ): Vector[(Long, String, String)] =
    val reader = new DblpXmlRecordReader
    reader.initialize(
      new FileSplit(new HPath(LocalHadoop.uri(path)), start, length, Array.empty[String]),
      new TaskAttemptContextImpl(configuration, new TaskAttemptID())
    )
    try
      Iterator
        .continually(reader.nextKeyValue())
        .takeWhile(identity)
        .map { _ =>
          val d = DblpRecordValue.decode(reader.getCurrentValue.toString)
          (reader.getCurrentKey.get, d.status, d.xml)
        }
        .toVector
    finally reader.close()

  /** Every split point of a file: the two halves hold each whole-file record exactly once. */
  protected def assertEverySplitPointKeepsRecords(path: Path, sample: Int = 1): Unit =
    val c = new Configuration(false)
    c.addResource("core-default.xml")
    c.set("fs.defaultFS", "file:///")
    c.setInt(ConfKeys.MaxPrologBytes, 1 << 14)
    val size = Files.size(path)
    val whole = readSplit(path, 0, size, c)
    (0L to size by sample.toLong).foreach { split =>
      val left = readSplit(path, 0, split, c)
      val right = readSplit(path, split, size - split, c)
      assertEquals(left ++ right, whole, s"split at byte $split")
    }

  /** The invariants of every job of a run: accounting, contracts, counters, and sidecars. */
  protected def assertInvariants(results: Seq[JobResult]): Unit =
    results.foreach { r =>
      val label = s"${r.stage} ${r.datasetId}"
      val input = Out.scholar(r, Counters.Input)
      val accepted = Out.scholar(r, Counters.Accepted)
      val rejected = Out.scholar(r, Counters.Rejected)
      val field = Out.scholar(r, Counters.RejectedField)
      val duplicate = Out.scholar(r, Counters.Duplicate)
      r.stage match
        case "J09-GraphCandidateExport" =>
          assertEquals(input, accepted + rejected + duplicate, s"$label accounting")
        case "J05b-BlockingKey" =>
          assertEquals(input, accepted + field, s"$label accounting")
        case _ => assertEquals(input, accepted + rejected, s"$label accounting")
      assertEquals(
        input,
        Out.counter(r, "hadoop.task", "MAP_INPUT_RECORDS"),
        s"$label INPUT is the map input"
      )

      // Every output line decodes, and the counter states its true line count.
      r.outputs.foreach { o =>
        val decode = Out.Decoders.getOrElse(o, throw AssertionError(s"$label: unknown output $o"))
        val ls = Out.lines(r, o)
        ls.foreach(l => assertEquals(decode(l), None, s"$label $o: $l"))
        assertEquals(
          ls.size.toLong,
          Out.counter(r, Counters.OutputRecords, o),
          s"$label $o line count"
        )
      }
      val rejectLines = Out.lines(r, Outputs.RejectedDir)
      rejectLines.foreach { l =>
        val decoded = Wire.decode[RejectedRecord](l)
        assert(decoded.isRight, s"$label rejected: $decoded in $l")
      }
      assertEquals(
        rejectLines.size.toLong,
        rejected + field,
        s"$label rejected lines = REJECTED + REJECTED_FIELD"
      )
      assertEquals(
        rejectLines.size.toLong,
        Out.counter(r, Counters.OutputRecords, Outputs.Rejected),
        s"$label rejected line counter"
      )
      assertEquals(
        r.provenance.counters.collect {
          case c if c.group == Counters.RejectedByReason => c.value
        }.sum,
        rejected + field,
        s"$label per-reason counters"
      )

      // The sidecars exist, decode, and agree with the counters.
      val root = Paths.get(java.net.URI.create(r.outputUri))
      def sidecar(p: Path): Provenance =
        assert(Files.exists(p), s"$label has no sidecar at $p")
        Wire
          .decode[Provenance](new String(Files.readAllBytes(p), UTF_8))
          .fold(e => throw AssertionError(s"$label $p: $e"), identity)
      val own = sidecar(root.resolve(JobRunner.JobSidecar))
      assertEquals(own.runId, r.provenance.runId, label)
      assertEquals(own.stage, r.stage, label)
      assertEquals(own.gitCommit, Fixtures.Commit, label)
      assertEquals(own.inputRecordCount, input, s"$label sidecar input count")
      assertEquals(own.rejectedRecordCount, rejected, s"$label sidecar rejected count")
      assert(own.manifestChecksum.exists(_.startsWith("sha256:")), label)
      assert(own.inputUris.nonEmpty, label)
      Counters.Required.foreach(n =>
        assert(own.counters.exists(c => c.group == Counters.Group && c.name == n), s"$label $n")
      )
      r.outputs.foreach(o => sidecar(root.resolve(o).resolve(JobRunner.JobSidecar)))
      if rejectLines.nonEmpty then
        assert(own.rejectedRecordUris.nonEmpty, s"$label names its rejected files")
        sidecar(root.resolve(Outputs.RejectedDir).resolve(JobRunner.JobSidecar))
      assert(Files.exists(root.resolve(JobRunner.ParameterFile)), s"$label parameters")
    }

object AdversarialSuite:
  /** The test with its outcome unchanged, setting `failed` when that outcome is a failure. */
  def recordingFailure(t: munit.Test, failed: AtomicBoolean)(using ExecutionContext): munit.Test =
    t.withBodyMap(_.transform { r =>
      if r.isFailure then failed.set(true)
      r
    })

  /** Runs a hook, setting `failed` when it throws or returns a failed Future, and rethrows. */
  def recording(failed: AtomicBoolean)(hook: => Any)(using ExecutionContext): Any =
    try
      hook match
        case f: scala.concurrent.Future[?] =>
          f.transform { r =>
            if r.isFailure then failed.set(true)
            r
          }
        case other => other
    catch
      case e: Throwable =>
        failed.set(true)
        throw e

  /** A fixture whose per-test hooks are recorded by `recording`. */
  final class RecordingFixture[T](inner: munit.AnyFixture[T], failed: AtomicBoolean)(using
      ExecutionContext
  ) extends munit.AnyFixture[T](inner.fixtureName):
    def apply(): T = inner()
    override def beforeAll(): Any = inner.beforeAll()
    override def beforeEach(context: munit.BeforeEach): Any =
      recording(failed)(inner.beforeEach(context))
    override def afterEach(context: munit.AfterEach): Any =
      recording(failed)(inner.afterEach(context))
    override def afterAll(): Any = inner.afterAll()

  /** Deletes `dir` when no test failed. Otherwise keeps it and returns it. */
  def finishScratch(dir: Path, anyFailed: Boolean): Option[Path] =
    if anyFailed then Some(dir)
    else
      LocalHadoop.deleteTree(dir)
      None

  /** The repository's manifest, found from the forked test JVM's working directory. */
  val manifest: Path =
    Iterator
      .iterate(Paths.get("").toAbsolutePath)(_.getParent)
      .takeWhile(_ != null)
      .map(_.resolve("datasets/dataset-manifest.yaml"))
      .find(p => Files.exists(p))
      .getOrElse(throw IllegalStateException("datasets/dataset-manifest.yaml not found"))
