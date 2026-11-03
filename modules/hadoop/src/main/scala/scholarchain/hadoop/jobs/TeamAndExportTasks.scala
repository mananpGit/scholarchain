package scholarchain.hadoop.jobs

import org.apache.hadoop.io.{LongWritable, NullWritable, Text}
import org.apache.hadoop.mapreduce.lib.input.FileSplit
import org.apache.hadoop.mapreduce.{Mapper, Reducer}
import scholarchain.core.CoreError
import scholarchain.core.model.*
import scholarchain.core.wire.{RecordContract, Wire}
import scholarchain.hadoop.common.*
import scholarchain.hadoop.normalize.Norm
import scholarchain.hadoop.team.PairExpansion

/** J07 reduce. Input group: a work and its mentions, from [[WorkAndMentionsMapper]].
  *
  * Writes one [[MentionTeamRecord]] for every retained work, including a work with no authors (its
  * team is empty and gives no pairs), and one [[AuthorPaperRecord]] per mention.
  */
final class PublicationTeamReducer extends PipelineReducer:
  private var threshold: Int = 0
  private var limit: Int = 0
  private var maxTeam: Long = 0L

  override protected def initialize(
      context: Reducer[Text, Text, NullWritable, Text]#Context
  ): Unit =
    threshold = context.getConfiguration.getInt(ConfKeys.OversizeTeamThreshold, 100)
    limit = context.getConfiguration.getInt(ConfKeys.TeamExpansionLimit, 5000)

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
        val papers = mentions.map(AuthorPaperRecord.create(_, w.year, run.provenance()))
        val failures = papers.collect { case Left(errors) => errors }.flatten
        val team = MentionTeamRecord
          .create(
            w.workId,
            w.source,
            w.sourceWorkKey,
            w.year,
            mentions.map(MentionTeamMember.of),
            run.provenance(1L + mentions.size)
          )
          .filterOrElse(_ => failures.isEmpty, failures)
        team match
          case Left(errors) =>
            // One line per input record, so that `INPUT = ACCEPTED + REJECTED` still holds.
            (Wire.encode(w) +: mentions.map(m => Wire.encode(m))).foreach { line =>
              rejectHere(
                Rejects.record(RejectReason.SchemaFailure, errors.mkString("; ")),
                run.outputUri,
                0L,
                line,
                context
              )
            }
          case Right(record) =>
            count(context, Counters.Accepted, 1L + mentions.size)
            maxTeam = math.max(maxTeam, mentions.size.toLong)
            if PairExpansion.oversize(mentions.size, threshold, limit) then
              count(context, Counters.OversizeAuthorTeam)
            write(Outputs.Teams, Wire.encode(record), context)
            papers.collect { case Right(paper) => paper }.foreach { paper =>
              write(Outputs.AuthorPapers, Wire.encode(paper), context)
            }

  override protected def finish(context: Reducer[Text, Text, NullWritable, Text]#Context): Unit =
    writeMetric("max-team-size", maxTeam, context)

/** J08 map. Pairs are generated here, so that no reducer needs to hold a team. Group
  * `P|<source>|<source work key>` keeps a work's pairs together, sorted by their two positions.
  */
final class PairExpansionMapper extends PipelineMapper[LongWritable, Text]:
  private var uri: String = scala.compiletime.uninitialized
  private var threshold: Int = 0
  private var limit: Int = 0

  override protected def initialize(context: Mapper[LongWritable, Text, Text, Text]#Context): Unit =
    uri = Uris.of(context.getInputSplit.asInstanceOf[FileSplit].getPath)
    threshold = context.getConfiguration.getInt(ConfKeys.OversizeTeamThreshold, 100)
    limit = context.getConfiguration.getInt(ConfKeys.TeamExpansionLimit, 5000)

  override protected def map(
      key: LongWritable,
      value: Text,
      context: Mapper[LongWritable, Text, Text, Text]#Context
  ): Unit =
    count(context, Counters.Input)
    val line = value.toString
    Wire.decode[MentionTeamRecord](line) match
      case Left(errors) =>
        emitReject(
          context,
          Rejects.record(RejectReason.SchemaFailure, errors.mkString("; ")),
          uri,
          key.get,
          line
        )
      case Right(team) =>
        count(context, Counters.Accepted)
        val n = team.teamSize
        if PairExpansion.oversize(n, threshold, limit) then
          count(context, Counters.OversizeAuthorTeam)
        PairExpansion.decide(n, threshold, limit) match
          case PairExpansion.Decision.NotExpanded =>
            emitReject(
              context,
              Rejects.field(
                RejectReason.OversizeTeamNotExpanded,
                s"team of $n would give ${PairExpansion.pairCount(n)} pairs; the limit is a team of $limit"
              ),
              uri,
              key.get,
              line
            )
          case PairExpansion.Decision.Expand(oversize) =>
            val group = s"P|${team.source.wire}|${team.sourceWorkKey}"
            PairExpansion.expand(team, oversize, run.provenance(n.toLong)).foreach {
              case Right(p) =>
                emit(
                  context,
                  group,
                  f"${p.left.position}%010d${p.right.position}%010d",
                  Wire.encode(p)
                )
              case Left(errors) =>
                emitReject(
                  context,
                  Rejects.field(RejectReason.SchemaFailure, errors.mkString("; ")),
                  uri,
                  key.get,
                  line
                )
            }

/** J08 reduce. Streams pairs, unconsolidated. Consolidation needs canonical researchers, so it
  * belongs to the graph stage after entity resolution.
  */
final class PairExpansionReducer extends PipelineReducer:
  private var largestExpansion: Long = 0L

  override protected def reduceGroup(
      kind: String,
      key: Text,
      values: java.lang.Iterable[Text],
      context: Reducer[Text, Text, NullWritable, Text]#Context
  ): Unit =
    var n = 0L
    val it = values.iterator
    while it.hasNext do
      write(Outputs.Pairs, it.next().toString, context)
      n += 1
      count(context, Counters.EmittedPair)
    largestExpansion = math.max(largestExpansion, n)

  override protected def finish(context: Reducer[Text, Text, NullWritable, Text]#Context): Unit =
    writeMetric("largest-pair-expansion", largestExpansion, context)

/** Maps an input directory to its export directory, and reads a line's identity through its
  * contract, so that an invalid record cannot reach Spark.
  */
object GraphExport:
  val Directories: Map[String, String] = Map(
    Outputs.Works -> "work",
    Outputs.Mentions -> "author-mention",
    Outputs.Teams -> "team",
    Outputs.AuthorPapers -> "author-paper",
    Outputs.Pairs -> "pair-candidate",
    Outputs.Topics -> "topic",
    Outputs.Institutions -> "institution",
    Outputs.Venues -> "venue",
    Outputs.Citations -> "citation",
    Outputs.Attributes -> "enrichment-attribute",
    Outputs.Abstracts -> "enrichment-abstract",
    Outputs.MentionInstitutions -> "enrichment-mention-institution"
  )

  private def decode[A: RecordContract](line: String)(
      id: A => String
  ): Either[List[CoreError], String] =
    Wire.decode[A](line).map(id)

  /** `(export directory, record identity)`, or the contract's errors. */
  def identify(directory: String, line: String): Either[List[CoreError], (String, String)] =
    val exported = Directories
      .get(directory)
      .toRight(
        List(CoreError.InvalidField("input", s"unexpected directory $directory"))
      )
    exported.flatMap { e =>
      val id: Either[List[CoreError], String] = directory match
        case Outputs.Works => decode[WorkRecord](line)(w => s"${w.source.wire}|${w.sourceWorkKey}")
        case Outputs.Mentions => decode[AuthorMention](line)(_.mentionId.value)
        case Outputs.Teams =>
          decode[MentionTeamRecord](line)(t => s"${t.source.wire}|${t.sourceWorkKey}")
        case Outputs.AuthorPapers => decode[AuthorPaperRecord](line)(_.mentionId.value)
        case Outputs.Pairs =>
          decode[MentionPairCandidate](line) { p =>
            f"${p.source.wire}|${p.sourceWorkKey}|${p.left.position}%010d|${p.right.position}%010d"
          }
        case Outputs.Topics => decode[Topic](line)(_.topicId.value)
        case Outputs.Institutions => decode[Institution](line)(_.institutionId.value)
        case Outputs.Venues => decode[Venue](line)(_.venueId.value)
        case Outputs.Citations => decode[GraphEdge](line)(_.edgeId.value)
        case Outputs.Attributes =>
          decode[SourceAttributeRecord](line) { a =>
            val r = a.record
            s"${r.recordId.value}|${r.source.wire}|${r.sourceKey}|${a.scheme}|${a.value}"
          }
        case Outputs.Abstracts =>
          decode[AbstractTextRecord](line)(a => s"${a.source.wire}|${a.sourceWorkKey}")
        case _ =>
          decode[MentionInstitutionRecord](line)(l =>
            s"${l.mentionId.value}|${l.institutionId.value}"
          )
      id.map(e -> _)
    }

/** J09 map. Input: the normalised records, teams, author-paper records, and pairs of every dataset.
  * The records are passed through verbatim, so each keeps the provenance of the job that made it.
  * The institution from the ROR dataset outranks the same institution named by another dataset.
  */
final class GraphExportMapper extends PipelineMapper[LongWritable, Text]:
  private var directory: String = scala.compiletime.uninitialized
  private var uri: String = scala.compiletime.uninitialized

  override protected def initialize(context: Mapper[LongWritable, Text, Text, Text]#Context): Unit =
    val path = context.getInputSplit.asInstanceOf[FileSplit].getPath
    directory = path.getParent.getName
    uri = Uris.of(path)

  override protected def map(
      key: LongWritable,
      value: Text,
      context: Mapper[LongWritable, Text, Text, Text]#Context
  ): Unit =
    count(context, Counters.Input)
    val line = value.toString
    GraphExport.identify(directory, line) match
      case Left(errors) =>
        emitReject(
          context,
          Rejects.record(RejectReason.SchemaFailure, errors.mkString("; ")),
          uri,
          key.get,
          line
        )
      case Right((exported, id)) if !ShuffleKey.clean(s"G|$exported|$id") =>
        emitReject(
          context,
          Rejects
            .record(RejectReason.SchemaFailure, "the record's identity holds a control character"),
          uri,
          key.get,
          line
        )
      case Right((exported, id)) =>
        val rank = if line.contains("\"datasetId\":\"ror\"") then "0" else "1"
        // Source facts decide the winner. The whole line only orders records stating the same facts.
        val facts = Digests.sha256Hex(Norm.sourceFacts(line))
        emit(context, s"G|$exported|$id", s"$rank$facts${Digests.sha256Hex(line)}", line)

/** J09 reduce. One record per identity. Repeats are counted, and a same-identity record whose bytes
  * differ is also counted as a variant.
  */
final class GraphExportReducer extends PipelineReducer:
  override protected def reduceGroup(
      kind: String,
      key: Text,
      values: java.lang.Iterable[Text],
      context: Reducer[Text, Text, NullWritable, Text]#Context
  ): Unit =
    val exported = ShuffleKey.group(key.toString).split("\\|", 3)(1)
    val it = values.iterator
    val first = it.next().toString
    write(exported, first, context)
    count(context, Counters.Accepted)
    while it.hasNext do
      val other = it.next().toString
      count(context, Counters.Duplicate)
      if other != first then detail(context, "EXPORT_VARIANT")
