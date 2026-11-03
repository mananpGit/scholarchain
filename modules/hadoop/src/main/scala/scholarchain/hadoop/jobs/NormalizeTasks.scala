package scholarchain.hadoop.jobs

import org.apache.hadoop.io.{LongWritable, NullWritable, Text}
import org.apache.hadoop.mapreduce.lib.input.FileSplit
import org.apache.hadoop.mapreduce.{Mapper, Reducer}
import scholarchain.core.wire.Wire
import scholarchain.hadoop.common.*
import scholarchain.hadoop.dblp.{DblpRecordParser, DblpRecordValue, DblpXmlInputFormat}
import scholarchain.hadoop.normalize.*

/** Absolute URI text for a Hadoop path: `file:/a` becomes `file:///a`, as core's URI rule needs. */
object Uris:
  def of(path: org.apache.hadoop.fs.Path): String =
    val s = path.toString
    if s.matches("^[a-z][a-z0-9+.-]*:/[^/].*") then
      val i = s.indexOf(':')
      s.substring(0, i) + "://" + s.substring(i + 1)
    else s

/** Mapper side shared by J01 and J02. One group per source record, `R|<dedupe key>`, whose value holds
  * everything that record contributes. So a superseded version contributes nothing.
  *
  * The sort is the record's rank, then a hash of its raw source text, then where it came from. All
  * three are source facts, so the winner among tied versions does not depend on the reducers, the
  * commit, or any other part of the run.
  */
abstract class NormalizingMapper[VI] extends PipelineMapper[LongWritable, VI]:
  protected var sourceUri: String = scala.compiletime.uninitialized
  protected var normalizeContext: NormalizeContext = scala.compiletime.uninitialized

  override protected def initialize(context: Mapper[LongWritable, VI, Text, Text]#Context): Unit =
    sourceUri = Uris.of(context.getInputSplit.asInstanceOf[FileSplit].getPath)
    val conf = context.getConfiguration
    normalizeContext = NormalizeContext(
      run.provenance(),
      YearPolicy(conf.getInt(ConfKeys.YearMin, 1000), conf.getInt(ConfKeys.YearMax, 9999)),
      run.outputUri
    )

  protected def publish(
      context: Mapper[LongWritable, VI, Text, Text]#Context,
      result: Norm.Result,
      offset: Long,
      raw: String
  ): Unit =
    result match
      case Left(rejection) => emitReject(context, rejection, sourceUri, offset, raw)
      case Right(bundle) =>
        val group = s"R|${bundle.dedupeKey}"
        if !ShuffleKey.clean(group) || bundle.enrichment.exists(e => !ShuffleKey.clean(e.id)) then
          emitReject(
            context,
            Rejects.record(RejectReason.SchemaFailure, "a key holds a control character"),
            sourceUri,
            offset,
            raw
          )
        else
          val fieldRejects = bundle.fieldRejects.map { r =>
            Outputs.FieldRejectLine -> Wire.encode(
              Rejects.build(run, r, sourceUri, offset, raw)
            )
          }
          val pending = bundle.enrichment.map { e =>
            Outputs.PendingLine -> ujson.write(ujson.Arr(e.output, e.id, e.rank, e.json))
          }
          val details = bundle.details.map(Outputs.DetailLine -> _)
          val payload =
            BundlePayload.encode(
              sourceUri,
              offset,
              raw,
              bundle.primary ++ fieldRejects ++ pending ++ details
            )
          val sort = s"${bundle.dedupeRank}\u0001${Digests.sha256Hex(raw)}\u0001$sourceUri\u0001" +
            f"$offset%020d"
          emit(context, group, sort, payload)

/** J01. Input: complete dblp records from [[scholarchain.hadoop.dblp.DblpXmlInputFormat]]. */
final class DblpExtractMapper extends NormalizingMapper[Text]:
  private var parser: DblpRecordParser = scala.compiletime.uninitialized
  private var maxRecord: Int = 0

  override protected def initialize(context: Mapper[LongWritable, Text, Text, Text]#Context): Unit =
    super.initialize(context)
    parser = new DblpRecordParser
    maxRecord = context.getConfiguration
      .getInt(ConfKeys.MaxRecordBytes, DblpXmlInputFormat.DefaultMaxRecordBytes)

  override protected def map(
      key: LongWritable,
      value: Text,
      context: Mapper[LongWritable, Text, Text, Text]#Context
  ): Unit =
    count(context, Counters.Input)
    val d = DblpRecordValue.decode(value.toString)
    val offset = key.get
    d.status match
      case DblpRecordValue.TooLarge =>
        emitReject(
          context,
          Rejects.record(
            RejectReason.RecordTooLarge,
            s"record of ${d.rawBytes} bytes is over the limit of $maxRecord bytes"
          ),
          sourceUri,
          offset,
          d.xml,
          Some(d.rawSha256)
        )
      case DblpRecordValue.Truncated =>
        publish(
          context,
          Left(
            Rejects.record(
              RejectReason.TruncatedRecord,
              "the record has no close tag: the input ended, or another record began, inside it"
            )
          ),
          offset,
          d.xml
        )
      case _ =>
        val result: Norm.Result =
          parser
            .parse(d.xml, d.declared, maxRecord)
            .flatMap(DblpNormalizer.normalize(_, normalizeContext))
        publish(context, result, offset, d.xml)

/** J02. Input: JSON Lines, from [[BoundedLineInputFormat]]. One normalizer per selected dataset,
  * chosen by the job's dataset ID. A line at the length cap was cut by the reader, so it is rejected
  * and its checksum covers only the part that was read.
  */
final class SourceNormalizeMapper extends NormalizingMapper[Text]:
  private var normalizer: (String, NormalizeContext) => Norm.Result =
    scala.compiletime.uninitialized
  private var maxLine: Int = 0

  override protected def initialize(context: Mapper[LongWritable, Text, Text, Text]#Context): Unit =
    super.initialize(context)
    maxLine = context.getConfiguration
      .getInt(ConfKeys.MaxLineBytes, BoundedLineInputFormat.DefaultMaxLineBytes)
    normalizer = run.datasetId match
      case "openalex" => OpenAlexNormalizer.normalize
      case "crossref" => CrossrefNormalizer.normalize
      case "opencitations" => OpenCitationsNormalizer.normalize
      case "ror" => RorNormalizer.normalize
      case other => throw IllegalStateException(s"no normalizer for dataset $other")

  override protected def map(
      key: LongWritable,
      value: Text,
      context: Mapper[LongWritable, Text, Text, Text]#Context
  ): Unit =
    count(context, Counters.Input)
    val line = value.toString
    if value.getLength >= maxLine then
      publish(
        context,
        Left(
          Rejects.record(
            RejectReason.RecordTooLarge,
            s"line reached the limit of $maxLine bytes; the checksum covers only those bytes"
          )
        ),
        key.get,
        line
      )
    else publish(context, normalizer(line, normalizeContext), key.get, line)

/** Reducer of J01 and J02. The lowest-ranked source record of a group is kept, with its primary
  * output, its field rejects, and its enrichment for the second phase. Any other is written to
  * rejected output as `duplicate-superseded`, and leaves nothing else behind. A group never buffers
  * more than its first record.
  */
final class NormalizeReducer extends PipelineReducer:
  override protected def reduceGroup(
      kind: String,
      key: Text,
      values: java.lang.Iterable[Text],
      context: Reducer[Text, Text, NullWritable, Text]#Context
  ): Unit =
    val it = values.iterator
    val kept = BundlePayload.decode(it.next().toString)
    var n = 1L
    while it.hasNext do
      val other = BundlePayload.decode(it.next().toString)
      n += 1
      count(context, Counters.Duplicate)
      rejectHere(
        Rejects.record(RejectReason.DuplicateSuperseded, "another version of this record was kept"),
        other.sourceUri,
        other.offset,
        other.raw,
        context
      )
    count(context, Counters.Accepted)
    kept.primary.foreach {
      case (Outputs.FieldRejectLine, json) => writeBuiltReject(json, context)
      case (Outputs.PendingLine, json) => write(Outputs.EnrichmentPending, json, context)
      case (Outputs.DetailLine, name) => detail(context, name)
      case (output, json) => write(output, JsonLines.withInputCount(json, n), context)
    }

/** Second phase of J01 and J02, over the surviving records' enrichment. Group `C|<output>|<id>`. It
  * is a separate Hadoop job because whether a record survived is known only after the first shuffle.
  * The first phase's `INPUT` is the job's, so this mapper counts nothing.
  */
final class EnrichmentMapper extends PipelineMapper[LongWritable, Text]:
  override protected def map(
      key: LongWritable,
      value: Text,
      context: Mapper[LongWritable, Text, Text, Text]#Context
  ): Unit =
    val parts = ujson.read(value.toString).arr
    emit(context, s"C|${parts(0).str}|${parts(1).str}", parts(2).str, parts(3).str)

/** One enrichment record per key, with `inputRecordCount` set to the group size. */
final class EnrichmentReducer extends PipelineReducer:
  override protected def reduceGroup(
      kind: String,
      key: Text,
      values: java.lang.Iterable[Text],
      context: Reducer[Text, Text, NullWritable, Text]#Context
  ): Unit =
    val output = ShuffleKey.group(key.toString).split("\\|", 3)(1)
    val it = values.iterator
    val keptJson = it.next().toString
    val keptSort = ShuffleKey.sort(key.toString)
    var n = 1L
    while it.hasNext do
      it.next() // advances the key, whose sort part is all that is read here
      n += 1
      if ShuffleKey.sort(key.toString) != keptSort then detail(context, "ENRICHMENT_VARIANT")
    if n > 1 then detail(context, "ENRICHMENT_CONSOLIDATED", n - 1)
    write(output, JsonLines.withInputCount(keptJson, n), context)

/** Small edits to an already encoded record line. */
object JsonLines:
  /** Sets `provenance.inputRecordCount`. Field order stays as written, so output stays canonical. */
  def withInputCount(json: String, n: Long): String =
    if n <= 1 then json
    else
      val v = ujson.read(json)
      v.objOpt.flatMap(_.get("provenance")).flatMap(_.objOpt) match
        case Some(p) =>
          p("inputRecordCount") = ujson.Num(n.toDouble)
          ujson.write(v)
        case None => json
