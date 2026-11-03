package scholarchain.hadoop.jobs

import org.apache.hadoop.io.{LongWritable, NullWritable, Text}
import org.apache.hadoop.mapreduce.lib.input.FileSplit
import org.apache.hadoop.mapreduce.{Mapper, Reducer}
import scholarchain.core.CoreError
import scholarchain.core.model.*
import scholarchain.core.wire.{SchemaVersions, Wire}
import scholarchain.hadoop.common.*

/** Pure extraction of exact-identifier entries from normalised records. */
object IdentifierIndex:
  type Built = Seq[Either[List[CoreError], ExactIdentifierEntry]]

  def ofWork(r: WorkRecord, p: Provenance): Built =
    val ref = RecordRef.ofWork(r)
    def entry(t: IdentifierType, v: String) =
      ExactIdentifierEntry.create(MatchEntityKind.Work, t, v, ref, p)
    r.doi.map(entry(IdentifierType.Doi, _)).toSeq ++
      r.arxivId.map(entry(IdentifierType.Arxiv, _)) ++
      (if r.source == SourceType.OpenAlex then Some(entry(IdentifierType.OpenAlex, r.sourceWorkKey))
       else None)

  def ofMention(r: AuthorMention, p: Provenance): Built =
    val ref = RecordRef.ofMention(r)
    def entry(t: IdentifierType, v: String) =
      ExactIdentifierEntry.create(MatchEntityKind.Researcher, t, v, ref, p)
    r.orcid.map(entry(IdentifierType.Orcid, _)).toSeq ++
      (if r.source == SourceType.OpenAlex then
         r.sourceAuthorKey.map(entry(IdentifierType.OpenAlex, _))
       else None)

  def ofInstitution(r: Institution, p: Provenance): Built =
    val ref = RecordRef.ofInstitution(r)
    r.rorId.map { v =>
      ExactIdentifierEntry.create(MatchEntityKind.Institution, IdentifierType.Ror, v, ref, p)
    }.toSeq ++
      (if r.source == SourceType.OpenAlex then
         Some(
           ExactIdentifierEntry.create(
             MatchEntityKind.Institution,
             IdentifierType.OpenAlex,
             r.sourceInstitutionKey,
             ref,
             p
           )
         )
       else None)

  def joinGroup(kind: String, e: ExactIdentifierEntry): String =
    s"$kind|${e.entityKind.wire}|${e.identifierType.wire}|${e.identifierValue}"

  def refSort(r: RecordRef): String =
    s"${r.recordId.value}\u0001${r.source.wire}\u0001${r.sourceKey}"

/** J03 map. Input: `works`, `mentions`, `institutions`, and `identifiers` of one dataset. */
final class ExactIndexMapper extends PipelineMapper[LongWritable, Text]:
  private var kind: String = scala.compiletime.uninitialized
  private var uri: String = scala.compiletime.uninitialized

  override protected def initialize(context: Mapper[LongWritable, Text, Text, Text]#Context): Unit =
    val path = context.getInputSplit.asInstanceOf[FileSplit].getPath
    kind = path.getParent.getName
    uri = Uris.of(path)

  override protected def map(
      key: LongWritable,
      value: Text,
      context: Mapper[LongWritable, Text, Text, Text]#Context
  ): Unit =
    count(context, Counters.Input)
    val line = value.toString
    val p = run.provenance()
    val built: Either[List[CoreError], IdentifierIndex.Built] = kind match
      case Outputs.Works => Wire.decode[WorkRecord](line).map(IdentifierIndex.ofWork(_, p))
      case Outputs.Mentions => Wire.decode[AuthorMention](line).map(IdentifierIndex.ofMention(_, p))
      case Outputs.Institutions =>
        Wire.decode[Institution](line).map(IdentifierIndex.ofInstitution(_, p))
      case Outputs.Identifiers =>
        Wire.decode[ExactIdentifierEntry](line).map(e => Seq(Right(e.copy(provenance = p))))
      case other => Left(List(CoreError.InvalidField("input", s"unexpected directory $other")))
    built match
      case Left(errors) =>
        emitReject(
          context,
          Rejects.record(RejectReason.SchemaFailure, errors.mkString("; ")),
          uri,
          key.get,
          line
        )
      case Right(entries) =>
        count(context, Counters.Accepted)
        if entries.isEmpty then count(context, Counters.MissingKey)
        entries.foreach {
          case Right(e) if !ShuffleKey.clean(IdentifierIndex.joinGroup("E", e)) =>
            emitReject(
              context,
              Rejects.field(RejectReason.InvalidIdentifier, "identifier holds a control character"),
              uri,
              key.get,
              line
            )
          case Right(e) =>
            emit(
              context,
              IdentifierIndex.joinGroup("E", e),
              IdentifierIndex.refSort(e.record),
              Wire.encode(e)
            )
          case Left(errors) =>
            emitReject(
              context,
              Rejects.field(RejectReason.InvalidIdentifier, errors.mkString("; ")),
              uri,
              key.get,
              line
            )
        }

/** J03 reduce. Writes one sorted index entry per `(key, record)`; repeats count as duplicates. */
final class ExactIndexReducer extends PipelineReducer:
  override protected def reduceGroup(
      kind: String,
      key: Text,
      values: java.lang.Iterable[Text],
      context: Reducer[Text, Text, NullWritable, Text]#Context
  ): Unit =
    var previous: String = null
    val it = values.iterator
    while it.hasNext do
      val line = it.next().toString
      val current = ShuffleKey.sort(key.toString)
      if current == previous then count(context, Counters.Duplicate)
      else write(Outputs.Entries, line, context)
      previous = current

/** J04a map. Groups all of a record's entries, across datasets, by the record. */
final class ClaimAttachMapper extends PipelineMapper[LongWritable, Text]:
  private var uri: String = scala.compiletime.uninitialized

  override protected def initialize(context: Mapper[LongWritable, Text, Text, Text]#Context): Unit =
    uri = Uris.of(context.getInputSplit.asInstanceOf[FileSplit].getPath)

  override protected def map(
      key: LongWritable,
      value: Text,
      context: Mapper[LongWritable, Text, Text, Text]#Context
  ): Unit =
    count(context, Counters.Input)
    val line = value.toString
    Wire.decode[ExactIdentifierEntry](line) match
      case Left(errors) =>
        emitReject(
          context,
          Rejects.record(RejectReason.SchemaFailure, errors.mkString("; ")),
          uri,
          key.get,
          line
        )
      case Right(e) =>
        count(context, Counters.Accepted)
        emit(
          context,
          s"K|${e.entityKind.wire}|${IdentifierIndex.refSort(e.record)}",
          s"${e.identifierType.wire}\u0001${e.identifierValue}",
          line
        )

/** J04a reduce. A record holds a handful of identifiers, so this group is small by nature. The
  * reducer attaches them all to each entry, which is what conflict detection in J04b reads.
  */
final class ClaimAttachReducer extends PipelineReducer:
  override protected def reduceGroup(
      kind: String,
      key: Text,
      values: java.lang.Iterable[Text],
      context: Reducer[Text, Text, NullWritable, Text]#Context
  ): Unit =
    val entries = Vector.newBuilder[ExactIdentifierEntry]
    var previous: String = null
    val it = values.iterator
    while it.hasNext do
      val line = it.next().toString
      val current = ShuffleKey.sort(key.toString)
      if current == previous then count(context, Counters.Duplicate)
      else entries += Strict.decode[ExactIdentifierEntry](line).copy(provenance = run.provenance())
      previous = current
    val all = entries.result()
    val claims =
      all.map(e => IdentifierClaim(e.identifierType, e.identifierValue, e.record))
    all.foreach { e =>
      write(
        Outputs.Claimed,
        upickle.default.write(ClaimedEntry(HadoopRecords.V1.current, e, claims)),
        context
      )
    }

/** J04b map. */
final class ExactJoinMapper extends PipelineMapper[LongWritable, Text]:
  override protected def map(
      key: LongWritable,
      value: Text,
      context: Mapper[LongWritable, Text, Text, Text]#Context
  ): Unit =
    count(context, Counters.Input)
    val line = value.toString
    val c = upickle.default.read[ClaimedEntry](line)
    count(context, Counters.Accepted)
    emit(
      context,
      IdentifierIndex.joinGroup("J", c.entry),
      IdentifierIndex.refSort(c.entry.record),
      line
    )

/** J04b reduce. Buffers at most [[ConfKeys.MaxExactGroupSize]] members; over that it stops holding
  * them and only counts, then writes an audit record instead of a match. A singleton key is not a
  * match and is only counted. Records are observations: this job never decides anything.
  */
final class ExactJoinReducer extends PipelineReducer:
  private var maxGroup: Int = 0
  private var largest: Long = 0L

  override protected def initialize(
      context: Reducer[Text, Text, NullWritable, Text]#Context
  ): Unit =
    maxGroup = context.getConfiguration.getInt(ConfKeys.MaxExactGroupSize, 5000)

  override protected def reduceGroup(
      kind: String,
      key: Text,
      values: java.lang.Iterable[Text],
      context: Reducer[Text, Text, NullWritable, Text]#Context
  ): Unit =
    var n = 0L
    val members = collection.mutable.ArrayBuffer.empty[ClaimedEntry]
    var overflow = false
    var first: ClaimedEntry = null
    val it = values.iterator
    while it.hasNext do
      val c = upickle.default.read[ClaimedEntry](it.next().toString)
      if first == null then first = c
      n += 1
      if !overflow then
        if n > maxGroup then
          overflow = true
          members.clear()
        else members += c
    largest = math.max(largest, n)
    val e = first.entry
    if overflow then oversize(e, n, context)
    else if n < 2 then detail(context, "SINGLETON_IDENTIFIER_KEY")
    else
      ExactIdentifierMatch.create(
        e.entityKind,
        e.identifierType,
        e.identifierValue,
        members.map(_.entry.record).toSeq,
        members.flatMap(_.claims).toSeq,
        run.provenance(n)
      ) match
        case Right(m) =>
          if m.outcome == ExactMatchOutcome.Conflict then count(context, Counters.Conflict)
          write(Outputs.ExactMatches, Wire.encode(m), context)
        case Left(errors) =>
          rejectHere(
            Rejects.field(RejectReason.SchemaFailure, errors.mkString("; ")),
            run.outputUri,
            0L,
            s"${e.identifierType.wire}=${e.identifierValue}",
            context
          )

  private def oversize(
      e: ExactIdentifierEntry,
      n: Long,
      context: Reducer[Text, Text, NullWritable, Text]#Context
  ): Unit =
    count(context, Counters.OversizeBlock)
    if e.entityKind.blockable then
      val record = OversizeBlock(
        SchemaVersions.OversizeBlock.current,
        e.entityKind,
        BlockKey(
          BlockingKeyType.Composite,
          s"exact:${e.identifierType.wire}=${e.identifierValue}"
        ),
        n,
        maxGroup.toLong,
        OversizeBlockDisposition.NotExpanded,
        s"${run.outputUri}/${Outputs.ExactMatches}",
        run.provenance(n)
      )
      write(Outputs.OversizeBlocks, Wire.encode(record), context)
    else
      rejectHere(
        Rejects.field(
          RejectReason.OversizeExactGroup,
          s"$n members is over the maximum of $maxGroup"
        ),
        run.outputUri,
        0L,
        s"${e.identifierType.wire}=${e.identifierValue}",
        context
      )

  override protected def finish(context: Reducer[Text, Text, NullWritable, Text]#Context): Unit =
    writeMetric("largest-exact-group", largest, context)
