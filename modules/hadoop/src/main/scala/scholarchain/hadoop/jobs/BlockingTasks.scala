package scholarchain.hadoop.jobs

import org.apache.hadoop.io.{LongWritable, NullWritable, Text}
import org.apache.hadoop.mapreduce.lib.input.FileSplit
import org.apache.hadoop.mapreduce.{Mapper, Reducer}
import scholarchain.core.model.*
import scholarchain.core.wire.{SchemaVersions, Wire}
import scholarchain.hadoop.blocking.{BlockingKeys, CandidateFeatures}
import scholarchain.hadoop.common.*
import upickle.default.{read, write as writeJson}

/** Map side of J05a and J07: a work and its mentions meet at `T|<source>|<source work key>`.
  * Sort `0` for the work and `1<position>` for mentions, so the work is always first and mentions
  * arrive in author order.
  */
final class WorkAndMentionsMapper extends PipelineMapper[LongWritable, Text]:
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
    val decoded = kind match
      case Outputs.Works =>
        Wire.decode[WorkRecord](line).map(w => (s"T|${w.source.wire}|${w.sourceWorkKey}", "0"))
      case _ =>
        Wire
          .decode[AuthorMention](line)
          .map(m => (s"T|${m.source.wire}|${m.sourceWorkKey}", f"1${m.position}%010d"))
    decoded match
      case Right((group, sort)) =>
        // The reducer counts `ACCEPTED`: a mention with no work is refused only there.
        emit(context, group, sort, line)
      case Left(errors) =>
        emitReject(
          context,
          Rejects.record(RejectReason.SchemaFailure, errors.mkString("; ")),
          uri,
          key.get,
          line
        )

/** One work with its mentions in order. A team is bounded by one source record's size, which the
  * record reader caps, so holding it in a reducer is safe.
  */
private[jobs] object TeamGroup:
  def read(
      key: Text,
      values: java.lang.Iterable[Text]
  ): (Option[WorkRecord], Vector[AuthorMention]) =
    val it = values.iterator
    var work = Option.empty[WorkRecord]
    val mentions = Vector.newBuilder[AuthorMention]
    while it.hasNext do
      val line = it.next().toString
      // The key advances with the value, and sort `0` marks the work.
      if ShuffleKey.sort(key.toString) == "0" then work = Some(Strict.decode[WorkRecord](line))
      else mentions += Strict.decode[AuthorMention](line)
    (work, mentions.result())

/** J05a reduce. Writes one [[BlockMember]] per work and per mention, with the peer context and year
  * that a mention does not carry on its own. Peer lists are capped so that a large team cannot make
  * one member line large.
  */
final class BlockMemberReducer extends PipelineReducer:
  private val PeerCap = 50

  override protected def reduceGroup(
      kind: String,
      key: Text,
      values: java.lang.Iterable[Text],
      context: Reducer[Text, Text, NullWritable, Text]#Context
  ): Unit =
    val (work, mentions) = TeamGroup.read(key, values)
    work match
      case None =>
        mentions.foreach { m =>
          rejectHere(
            Rejects.record(RejectReason.OrphanMention, "mention has no work"),
            run.outputUri,
            0L,
            Wire.encode(m),
            context
          )
        }
      case Some(w) =>
        count(context, Counters.Accepted, 1L + mentions.size)
        val surnames = mentions.map(surnameOf)
        val counts = surnames.flatten.groupMapReduce(identity)(_ => 1)(_ + _)
        val sorted = counts.keys.toVector.sorted
        def peersOf(own: Option[String]): Seq[String] =
          sorted.iterator
            .filter(s => !own.contains(s) || counts(s) > 1)
            .take(PeerCap)
            .toVector
        write(
          Outputs.Members,
          writeJson(BlockingKeys.workMember(w, sorted.take(PeerCap))),
          context
        )
        mentions.zip(surnames).foreach { (m, s) =>
          write(
            Outputs.Members,
            writeJson(BlockingKeys.mentionMember(m, w.year, peersOf(s))),
            context
          )
        }

  private def surnameOf(m: AuthorMention): Option[String] =
    scholarchain.core.ids.Normalization
      .personName(m.rawName)
      .toOption
      .flatMap(n => BlockingKeys.surnameOf(BlockingKeys.splitHomonym(n)._1))

/** J05b map. Emits a member under each primary key. A member with no key at all cannot be blocked,
  * which is written to rejected output so that it is visible.
  */
final class BlockingKeyMapper extends PipelineMapper[LongWritable, Text]:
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
    val member = read[BlockMember](line)
    val keys = BlockingKeys.primary(member)
    if keys.isEmpty then
      emitReject(
        context,
        Rejects.field(RejectReason.MissingKey, "no blocking key could be built"),
        uri,
        key.get,
        line
      )
    else
      count(context, Counters.Accepted)
      keys.foreach { k =>
        emit(
          context,
          BlockGroups.group(member.entityKind, k),
          IdentifierIndex.refSort(member.ref),
          line
        )
      }

/** J05c map. Input: the `fallback-input` of J05b, each line a member under a narrower key. */
final class BlockingFallbackMapper extends PipelineMapper[LongWritable, Text]:
  override protected def map(
      key: LongWritable,
      value: Text,
      context: Mapper[LongWritable, Text, Text, Text]#Context
  ): Unit =
    count(context, Counters.Input)
    count(context, Counters.Accepted)
    val k = read[KeyedMember](value.toString)
    emit(
      context,
      BlockGroups.group(k.member.entityKind, k.key),
      IdentifierIndex.refSort(k.member.ref),
      writeJson(k.member)
    )

object BlockGroups:
  /** `B|<kind>|<key type>|<key value>`. */
  def group(kind: MatchEntityKind, k: BlockKey): String =
    s"B|${kind.wire}|${k.keyType.wire}|${k.keyValue}"

  def parse(group: String): (MatchEntityKind, BlockKey) =
    val p = group.split("\\|", 4)
    val kind = MatchEntityKind.values.find(_.wire == p(1)).get
    val keyType = BlockingKeyType.values.find(_.wire == p(2)).get
    (kind, BlockKey(keyType, p(3)))

/** Reduce side of J05b and J05c. The oversize policy lives here.
  *
  * Members stream through. Every member is written to `block-keys` immediately, so the audit
  * artifact holds the whole block. At most `max` members are held; a group that passes `max` flushes
  * and stops holding them. So the reducer's memory is bounded by the maximum block size, whatever a
  * group's real size.
  *
  *   - At most `max`: the block goes to `ready-blocks`, for pair expansion by J06.
  *   - Over `max` in J05b: `OVERSIZE_BLOCK` is counted, an [[OversizeBlock]] with disposition
  *     `fallback-keys` is written, and members go to `fallback-input` under narrower keys.
  *   - Over `max` in J05c: `OVERSIZE_BLOCK` is counted, an [[OversizeBlock]] with disposition
  *     `not-expanded` is written, and no pair is generated under that key.
  */
final class BlockReducer extends PipelineReducer:
  private var maxBlock: Int = 0
  private var fallbackStage: Boolean = false
  private var largest: Long = 0L
  private var largestExpanded: Long = 0L

  override protected def initialize(
      context: Reducer[Text, Text, NullWritable, Text]#Context
  ): Unit =
    maxBlock = context.getConfiguration.getInt(ConfKeys.MaxBlockSize, 1000)
    fallbackStage = context.getConfiguration.getBoolean(ConfKeys.FallbackStage, false)

  private def writeFallback(
      json: String,
      parent: BlockKey,
      context: Reducer[Text, Text, NullWritable, Text]#Context
  ): Unit =
    val member = read[BlockMember](json)
    val keys = BlockingKeys.fallback(member, parent)
    if keys.isEmpty then detail(context, "OVERSIZE_MEMBER_WITHOUT_FALLBACK_KEY")
    keys.foreach { k =>
      write(
        Outputs.FallbackInput,
        writeJson(KeyedMember(HadoopRecords.V1.current, k, member)),
        context
      )
    }

  override protected def reduceGroup(
      kind: String,
      key: Text,
      values: java.lang.Iterable[Text],
      context: Reducer[Text, Text, NullWritable, Text]#Context
  ): Unit =
    val (entityKind, blockKey) = BlockGroups.parse(ShuffleKey.group(key.toString))
    val held = collection.mutable.ArrayBuffer.empty[String]
    var n = 0L
    val it = values.iterator
    while it.hasNext do
      val json = it.next().toString
      val member = read[BlockMember](json)
      n += 1
      val record = BlockingKeyRecord(
        SchemaVersions.BlockingKeyRecord.current,
        entityKind,
        blockKey,
        member.ref,
        run.provenance()
      )
      Wire.encodeValidated(record) match
        case Right(line) => write(Outputs.BlockKeys, line, context)
        case Left(errors) =>
          rejectHere(
            Rejects.field(RejectReason.SchemaFailure, errors.mkString("; ")),
            run.outputUri,
            0L,
            json,
            context
          )
      if n <= maxBlock then held += json
      else
        if n == maxBlock + 1L then
          if !fallbackStage then held.foreach(writeFallback(_, blockKey, context))
          held.clear()
        if !fallbackStage then writeFallback(json, blockKey, context)
    largest = math.max(largest, n)

    if n <= maxBlock then
      largestExpanded = math.max(largestExpanded, n)
      held.foreach { json =>
        write(
          Outputs.ReadyBlocks,
          writeJson(KeyedMember(HadoopRecords.V1.current, blockKey, read[BlockMember](json))),
          context
        )
      }
    else
      count(context, Counters.OversizeBlock)
      val disposition =
        if fallbackStage then OversizeBlockDisposition.NotExpanded
        else OversizeBlockDisposition.FallbackKeys
      val record = OversizeBlock(
        SchemaVersions.OversizeBlock.current,
        entityKind,
        blockKey,
        n,
        maxBlock.toLong,
        disposition,
        s"${run.outputUri}/${Outputs.BlockKeys}",
        run.provenance(n)
      )
      write(Outputs.OversizeBlocks, Wire.encode(record), context)

  override protected def finish(context: Reducer[Text, Text, NullWritable, Text]#Context): Unit =
    writeMetric("largest-blocking-group", largest, context)
    writeMetric("largest-expanded-block", largestExpanded, context)

/** J06a map. Input: `ready-blocks`, from both J05b and J05c. */
final class CandidatePairMapper extends PipelineMapper[LongWritable, Text]:
  override protected def map(
      key: LongWritable,
      value: Text,
      context: Mapper[LongWritable, Text, Text, Text]#Context
  ): Unit =
    count(context, Counters.Input)
    count(context, Counters.Accepted)
    val line = value.toString
    val k = read[KeyedMember](line)
    emit(
      context,
      BlockGroups.group(k.member.entityKind, k.key),
      IdentifierIndex.refSort(k.member.ref),
      line
    )

/** J06a reduce. Expands one block into pairs with features.
  *
  * Expected count: a block of `s` members gives `s * (s - 1) / 2` pairs, less any pair whose two
  * records share a stable ID (those are an exact match, not a matching problem, and core rejects
  * them). With maximum block size `B`, one key gives at most `B * (B - 1) / 2` pairs. J05 already
  * bounded these blocks, so a larger group here is a pipeline bug and fails the task.
  */
final class CandidatePairReducer extends PipelineReducer:
  private var maxBlock: Int = 0

  override protected def initialize(
      context: Reducer[Text, Text, NullWritable, Text]#Context
  ): Unit =
    maxBlock = context.getConfiguration.getInt(ConfKeys.MaxBlockSize, 1000)

  override protected def reduceGroup(
      kind: String,
      key: Text,
      values: java.lang.Iterable[Text],
      context: Reducer[Text, Text, NullWritable, Text]#Context
  ): Unit =
    val members = collection.mutable.ArrayBuffer.empty[KeyedMember]
    val it = values.iterator
    while it.hasNext do
      members += read[KeyedMember](it.next().toString)
      if members.size > maxBlock then
        throw IllegalStateException(
          s"block over $maxBlock in J06: ${ShuffleKey.group(key.toString)}"
        )
    var i = 0
    while i < members.size do
      var j = i + 1
      while j < members.size do
        val a = members(i).member
        val b = members(j).member
        if a.ref.recordId.value == b.ref.recordId.value then
          detail(context, "PAIR_WITH_SAME_RECORD_ID")
        else
          val (left, right) = if a.ref.recordId.value < b.ref.recordId.value then (a, b) else (b, a)
          val (numeric, categorical) = CandidateFeatures.compute(left, right)
          val pair = KeyedPair(
            HadoopRecords.V1.current,
            left.entityKind,
            left.ref,
            right.ref,
            members(i).key,
            numeric,
            categorical
          )
          write(Outputs.KeyedPairs, writeJson(pair), context)
        j += 1
      i += 1

/** J06b map. */
final class CandidateJoinMapper extends PipelineMapper[LongWritable, Text]:
  override protected def map(
      key: LongWritable,
      value: Text,
      context: Mapper[LongWritable, Text, Text, Text]#Context
  ): Unit =
    count(context, Counters.Input)
    count(context, Counters.Accepted)
    val line = value.toString
    val p = read[KeyedPair](line)
    emit(
      context,
      s"C|${p.entityKind.wire}|${IdentifierIndex.refSort(p.left)}|${IdentifierIndex.refSort(p.right)}",
      s"${p.key.keyType.wire}\u0001${p.key.keyValue}",
      line
    )

/** J06b reduce. Consolidates every block key that found a pair into one [[MatchCandidate]]. Reads
  * features and keys and writes them unjudged: no score, threshold, or decision exists here.
  */
final class CandidateJoinReducer extends PipelineReducer:
  override protected def reduceGroup(
      kind: String,
      key: Text,
      values: java.lang.Iterable[Text],
      context: Reducer[Text, Text, NullWritable, Text]#Context
  ): Unit =
    val it = values.iterator
    val first = read[KeyedPair](it.next().toString)
    val keys = Vector.newBuilder[BlockKey]
    keys += first.key
    var n = 1L
    while it.hasNext do
      keys += read[KeyedPair](it.next().toString).key
      n += 1
    if n > 1 then count(context, Counters.Duplicate, n - 1)
    MatchCandidate.create(
      first.entityKind,
      first.left,
      first.right,
      keys.result(),
      CandidateFeatures.SetVersion,
      first.numericFeatures,
      first.categoricalFeatures,
      run.provenance(n)
    ) match
      case Right(c) => write(Outputs.Candidates, Wire.encode(c), context)
      case Left(errors) =>
        rejectHere(
          Rejects.field(RejectReason.SchemaFailure, errors.mkString("; ")),
          run.outputUri,
          0L,
          writeJson(first),
          context
        )
