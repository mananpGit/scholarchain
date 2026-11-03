package scholarchain.hadoop.common

import org.apache.hadoop.conf.Configuration
import org.apache.hadoop.fs.Path
import org.apache.hadoop.io.{NullWritable, Text}
import org.apache.hadoop.mapreduce.lib.output.MultipleOutputs
import org.apache.hadoop.mapreduce.{Mapper, Reducer}
import scholarchain.core.ids.StableHash
import scholarchain.core.wire.Wire

import java.nio.charset.StandardCharsets.UTF_8
import java.security.MessageDigest
import scala.util.Using
import scala.util.control.NonFatal

/** Counter names of the pipeline. Every job reports every name in [[Counters.Required]].
  *
  * `INPUT` and `ACCEPTED` count input records of the job, so that they balance. Every job has
  * `INPUT = ACCEPTED + REJECTED`, with these exact exceptions and notes:
  *   - J09: `INPUT = ACCEPTED + REJECTED + DUPLICATE`, as a repeat is neither kept nor refused.
  *   - J05b: `INPUT = ACCEPTED + REJECTED_FIELD`, as a member with no key is refused field-level.
  *   - J01 and J02 count a superseded duplicate under both `DUPLICATE` and `REJECTED`.
  *   - J03, J04a, and J06b count `DUPLICATE` inside `ACCEPTED`: a repeat is a valid input.
  *   - J04b and J06b refuse a group, not an input record, so that refusal is `REJECTED_FIELD`.
  *
  * What a job wrote is in the `scholarchain.output` group.
  */
object Counters:
  val Group = "scholarchain"
  val RejectedByReason = "scholarchain.rejected"
  val OutputRecords = "scholarchain.output"
  val Detail = "scholarchain.detail"

  val Input = "INPUT"
  val Accepted = "ACCEPTED"
  val Rejected = "REJECTED"
  val RejectedField = "REJECTED_FIELD"
  val Duplicate = "DUPLICATE"
  val Conflict = "CONFLICT"
  val OversizeBlock = "OVERSIZE_BLOCK"
  val OversizeAuthorTeam = "OVERSIZE_AUTHOR_TEAM"
  val EmittedPair = "EMITTED_PAIR"
  val MissingKey = "MISSING_KEY"
  val SchemaFailure = "SCHEMA_FAILURE"

  val Required: Seq[String] = Seq(
    Input,
    Accepted,
    Rejected,
    RejectedField,
    Duplicate,
    Conflict,
    OversizeBlock,
    OversizeAuthorTeam,
    EmittedPair,
    MissingKey,
    SchemaFailure
  )

/** Stable hex digests used for shuffle tiebreaks and for hashed block keys. */
object Digests:
  /** SHA-256 of the UTF-8 of `s`. UTF-8 cannot hold a lone surrogate (Java writes `?`), which would
    * give distinct strings one digest, so such a string is hashed as a 0xFF byte followed by its raw
    * UTF-16 code units, written out by hand. No UTF-8 text holds that byte, so the two forms cannot
    * meet, and the digest of well-formed text does not change.
    */
  def sha256Hex(s: String): String =
    val lone =
      s.codePoints().anyMatch(cp => cp >= Character.MIN_SURROGATE && cp <= Character.MAX_SURROGATE)
    if !lone then StableHash.textSha256(s).stripPrefix("sha256:")
    else
      val bytes = new Array[Byte](1 + 2 * s.length)
      bytes(0) = 0xff.toByte
      s.indices.foreach { i =>
        bytes(1 + 2 * i) = (s.charAt(i) >> 8).toByte
        bytes(2 + 2 * i) = s.charAt(i).toByte
      }
      MessageDigest.getInstance("SHA-256").digest(bytes).map(b => f"${b & 0xff}%02x").mkString

/** Records why a task failed, where the driver can read it, because `job.getStatus` holds only `NA`
  * for a LocalJobRunner task failure, and task logs are not at hand. The file is under the job's own
  * unfinished output, so it never joins a valid output.
  */
object TaskFailures:
  val Dir = "_failures"

  def record(conf: Configuration, attempt: String, failure: Throwable): Unit =
    Option(conf.get(ConfKeys.OutputUri)).foreach { output =>
      try
        val path = new Path(new Path(output, Dir), attempt)
        val text = new java.io.StringWriter()
        failure.printStackTrace(new java.io.PrintWriter(text, true))
        Using.resource(path.getFileSystem(conf).create(path, true))(
          _.write(text.toString.getBytes(UTF_8))
        )
      catch case NonFatal(_) => () // The task is already failing; its cause must still propagate.
    }

  /** The first line of each recorded failure, in attempt order. */
  def read(conf: Configuration, output: String): Seq[String] =
    val dir = new Path(output, Dir)
    val fs = dir.getFileSystem(conf)
    if !fs.exists(dir) then Nil
    else
      fs.listStatus(dir).toSeq.map(_.getPath).sortBy(_.getName).map { p =>
        val text = Using.resource(fs.open(p))(in => new String(in.readAllBytes(), UTF_8))
        text.linesIterator.nextOption().getOrElse("")
      }

/** Decoding of a line that a mapper of this job already validated. A failure here is a bug and must
  * fail the task, never drop the record.
  */
object Strict:
  def decode[A](line: String)(using c: scholarchain.core.wire.RecordContract[A]): A =
    Wire.decode[A](line) match
      case Right(a) => a
      case Left(errors) =>
        throw IllegalStateException(
          s"${c.recordType} failed re-validation: ${errors.mkString("; ")}"
        )

/** Builds the reject record and its shuffle key. Pure, so mappers and reducers share one form. */
object Rejects:
  /** Rejected-record shuffle kind. */
  val Kind = "X"

  final case class Rejection(reason: RejectReason, detail: String, scope: RejectScope)

  def record(reason: RejectReason, detail: String): Rejection =
    Rejection(reason, detail, RejectScope.Record)

  def field(reason: RejectReason, detail: String): Rejection =
    Rejection(reason, detail, RejectScope.Field)

  /** Up to `n` chars of `s`, cut before a surrogate pair rather than through it, because a lone
    * surrogate does not survive encoding to UTF-8: it silently becomes `?`.
    */
  def safeTake(s: String, n: Int): String =
    if s.length <= n then s
    else if n > 0 && Character.isHighSurrogate(s.charAt(n - 1)) then s.substring(0, n - 1)
    else s.substring(0, n)

  /** `partial` is for a record of which only a preview exists: its checksum, of all its bytes, then
    * comes from the reader, and `raw` is only the preview.
    */
  def build(
      run: RunContext,
      rejection: Rejection,
      sourceUri: String,
      offset: Long,
      raw: String,
      partialChecksum: Option[String] = None
  ): RejectedRecord =
    RejectedRecord(
      HadoopRecords.V1.current,
      run.stage,
      run.runId,
      run.datasetId,
      sourceUri,
      offset,
      rejection.reason.wire,
      rejection.scope.wire,
      rejection.detail,
      partialChecksum.getOrElse(StableHash.textSha256(raw)),
      safeTake(raw, RejectedRecord.MaxRawChars),
      partialChecksum.isDefined || raw.length > RejectedRecord.MaxRawChars
    )

  /** Group `X|<scope>|<reason>|<uri>|<offset>`: rejects stay in source order inside a partition. */
  def shuffleKey(r: RejectedRecord): String =
    val offset = f"${r.sourceOffset}%020d"
    ShuffleKey(
      s"$Kind|${r.scope}|${r.reason}|${r.sourceUri}|$offset",
      Digests.sha256Hex(Wire.encode(r))
    )

  def scopeAndReason(key: String): (String, String) =
    val parts = ShuffleKey.group(key).split("\\|", 4)
    (parts(1), parts(2))

/** Base of every mapper: output `(Text, Text)` with [[ShuffleKey]] keys, and shared rejects.
  *
  * Fields are per task instance. Nothing here is shared between tasks, and no job uses an `object`
  * with mutable state, because LocalJobRunner runs its tasks in one JVM.
  */
abstract class PipelineMapper[KI, VI] extends Mapper[KI, VI, Text, Text]:
  protected var run: RunContext = scala.compiletime.uninitialized
  private val outKey = new Text()
  private val outValue = new Text()

  override protected def setup(context: Mapper[KI, VI, Text, Text]#Context): Unit =
    run = RunContext.fromConf(context.getConfiguration)
    Counters.Required.foreach(n => context.getCounter(Counters.Group, n).increment(0L))
    initialize(context)

  override def run(context: Mapper[KI, VI, Text, Text]#Context): Unit =
    try super.run(context)
    catch
      case e: Throwable =>
        TaskFailures.record(context.getConfiguration, context.getTaskAttemptID.toString, e)
        throw e

  protected def initialize(context: Mapper[KI, VI, Text, Text]#Context): Unit = ()

  protected def count(
      context: Mapper[KI, VI, Text, Text]#Context,
      name: String,
      n: Long = 1
  ): Unit =
    context.getCounter(Counters.Group, name).increment(n)

  protected def detail(
      context: Mapper[KI, VI, Text, Text]#Context,
      name: String,
      n: Long = 1
  ): Unit =
    context.getCounter(Counters.Detail, name).increment(n)

  protected def emit(
      context: Mapper[KI, VI, Text, Text]#Context,
      group: String,
      sort: String,
      payload: String
  ): Unit =
    outKey.set(ShuffleKey(group, sort))
    outValue.set(payload)
    context.write(outKey, outValue)

  protected def emitReject(
      context: Mapper[KI, VI, Text, Text]#Context,
      rejection: Rejects.Rejection,
      sourceUri: String,
      offset: Long,
      raw: String,
      partialChecksum: Option[String] = None
  ): Unit =
    val r = Rejects.build(run, rejection, sourceUri, offset, raw, partialChecksum)
    outKey.set(Rejects.shuffleKey(r))
    outValue.set(Wire.encode(r))
    context.write(outKey, outValue)

/** Base of every reducer. Writes named outputs under `<output>/<name>/part-r-*`, and owns the
  * `X` branch: rejects are counted once, here, when they are written.
  */
abstract class PipelineReducer extends Reducer[Text, Text, NullWritable, Text]:
  protected var run: RunContext = scala.compiletime.uninitialized
  private var outputs: MultipleOutputs[NullWritable, Text] = scala.compiletime.uninitialized
  private val outValue = new Text()

  override protected def setup(context: Reducer[Text, Text, NullWritable, Text]#Context): Unit =
    run = RunContext.fromConf(context.getConfiguration)
    outputs = new MultipleOutputs[NullWritable, Text](context)
    Counters.Required.foreach(n => context.getCounter(Counters.Group, n).increment(0L))
    initialize(context)

  override def run(context: Reducer[Text, Text, NullWritable, Text]#Context): Unit =
    try super.run(context)
    catch
      case e: Throwable =>
        TaskFailures.record(context.getConfiguration, context.getTaskAttemptID.toString, e)
        throw e

  protected def initialize(context: Reducer[Text, Text, NullWritable, Text]#Context): Unit = ()

  /** A branch other than rejects. `key` is mutated by Hadoop as `values` advances. */
  protected def reduceGroup(
      kind: String,
      key: Text,
      values: java.lang.Iterable[Text],
      context: Reducer[Text, Text, NullWritable, Text]#Context
  ): Unit

  protected def finish(context: Reducer[Text, Text, NullWritable, Text]#Context): Unit = ()

  override protected def reduce(
      key: Text,
      values: java.lang.Iterable[Text],
      context: Reducer[Text, Text, NullWritable, Text]#Context
  ): Unit =
    val kind = ShuffleKey.kind(key.toString)
    if kind == Rejects.Kind then writeRejects(key, values, context)
    else reduceGroup(kind, key, values, context)

  override protected def cleanup(context: Reducer[Text, Text, NullWritable, Text]#Context): Unit =
    finish(context)
    outputs.close()

  private def writeRejects(
      key: Text,
      values: java.lang.Iterable[Text],
      context: Reducer[Text, Text, NullWritable, Text]#Context
  ): Unit =
    val (scope, reason) = Rejects.scopeAndReason(key.toString)
    val it = values.iterator
    while it.hasNext do
      writeRaw(Outputs.Rejected, it.next().toString, context)
      countReject(scope, reason, context)

  /** A reject that a mapper already built, which applies only if its record survives. */
  protected def writeBuiltReject(
      line: String,
      context: Reducer[Text, Text, NullWritable, Text]#Context
  ): Unit =
    val r = Strict.decode[RejectedRecord](line)
    writeRaw(Outputs.Rejected, line, context)
    countReject(r.scope, r.reason, context)

  /** A reject produced inside a reducer (for example a superseded duplicate). */
  protected def rejectHere(
      rejection: Rejects.Rejection,
      sourceUri: String,
      offset: Long,
      raw: String,
      context: Reducer[Text, Text, NullWritable, Text]#Context
  ): Unit =
    val r = Rejects.build(run, rejection, sourceUri, offset, raw)
    writeRaw(Outputs.Rejected, Wire.encode(r), context)
    countReject(r.scope, r.reason, context)

  private def countReject(
      scope: String,
      reason: String,
      context: Reducer[Text, Text, NullWritable, Text]#Context
  ): Unit =
    val total =
      if scope == RejectScope.Record.wire then Counters.Rejected else Counters.RejectedField
    context.getCounter(Counters.Group, total).increment(1L)
    context.getCounter(Counters.RejectedByReason, reason).increment(1L)
    if reason == RejectReason.MissingKey.wire then
      context.getCounter(Counters.Group, Counters.MissingKey).increment(1L)
    if reason == RejectReason.SchemaFailure.wire then
      context.getCounter(Counters.Group, Counters.SchemaFailure).increment(1L)

  protected def write(
      name: String,
      line: String,
      context: Reducer[Text, Text, NullWritable, Text]#Context
  ): Unit =
    writeRaw(name, line, context)

  private def writeRaw(
      name: String,
      line: String,
      context: Reducer[Text, Text, NullWritable, Text]#Context
  ): Unit =
    outValue.set(line)
    outputs.write(Outputs.Named, NullWritable.get, outValue, s"${Outputs.dir(name)}/part")
    context.getCounter(Counters.OutputRecords, name).increment(1L)

  protected def count(
      context: Reducer[Text, Text, NullWritable, Text]#Context,
      name: String,
      n: Long = 1
  ): Unit = context.getCounter(Counters.Group, name).increment(n)

  protected def detail(
      context: Reducer[Text, Text, NullWritable, Text]#Context,
      name: String,
      n: Long = 1
  ): Unit = context.getCounter(Counters.Detail, name).increment(n)

  /** Largest-value metrics cannot be summed as counters across tasks, so each reducer writes its
    * own maximum to `stats/` and the driver merges them into the job's sidecar.
    */
  protected def writeMetric(
      metric: String,
      value: Long,
      context: Reducer[Text, Text, NullWritable, Text]#Context
  ): Unit =
    if value > 0 then
      val line = ujson.write(ujson.Obj("metric" -> metric, "value" -> ujson.Num(value.toDouble)))
      outValue.set(line)
      outputs.write(Outputs.Named, NullWritable.get, outValue, s"${Outputs.Stats}/part")

/** Output directory names. Rejected output is versioned in its path. */
object Outputs:
  val Named = "out"
  val Rejected = "rejected"
  val RejectedDir = "rejected/v1"
  val Stats = "stats"

  val Works = "works"
  val Mentions = "mentions"
  val Venues = "venues"
  val Institutions = "institutions"
  val Topics = "topics"
  val Identifiers = "identifiers"
  val Attributes = "attributes"
  val Abstracts = "abstracts"
  val MentionInstitutions = "mention-institutions"
  val Citations = "citations"
  val Entries = "entries"
  val Claimed = "claimed-entries"
  val ExactMatches = "exact-matches"
  val Members = "members"
  val BlockKeys = "block-keys"
  val ReadyBlocks = "ready-blocks"
  val OversizeBlocks = "oversize-blocks"
  val FallbackInput = "fallback-input"
  val KeyedPairs = "keyed-pairs"
  val Candidates = "match-candidates"
  val Teams = "teams"
  val AuthorPapers = "author-papers"
  val Pairs = "pair-candidates"

  /** Enrichment of J01's and J02's surviving records, which their second phase consolidates. It
    * does not outlive the job, so no other stage ever reads it.
    */
  val EnrichmentPending = "enrichment-pending"

  /** A surviving record's payload lines with these names are not output records. */
  val PendingLine = "~enrichment"
  val FieldRejectLine = "~field-reject"
  val DetailLine = "~detail"

  def dir(name: String): String = if name == Rejected then RejectedDir else name
