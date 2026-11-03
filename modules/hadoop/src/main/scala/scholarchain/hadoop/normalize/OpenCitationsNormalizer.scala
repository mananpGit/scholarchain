package scholarchain.hadoop.normalize

import scholarchain.core.ids.{Normalization, SourceKey, StableIds, WorkAnchor, WorkId}
import scholarchain.core.model.{
  EdgeType,
  ExactIdentifierEntry,
  GraphEdge,
  IdentifierType,
  MatchEntityKind,
  RecordRef,
  SourceType
}
import scholarchain.core.wire.SchemaVersions
import scholarchain.hadoop.common.*

/** OpenCitations row to a `CITES` [[GraphEdge]], with the identifiers of both endpoints indexed.
  * See `datasets/schemas/opencitations.md`.
  *
  * A row names no title, so it cannot make a `WorkRecord`. Each endpoint's work ID is DOI-anchored
  * when the row has a DOI, else OpenAlex-anchored, else anchored on the OMID. PID lists are a
  * multi-map parsed by scheme, never by position, and a side with two DOIs anchors on the smallest
  * with both indexed.
  */
object OpenCitationsNormalizer:
  private final case class Side(
      dois: Seq[String],
      openAlex: Seq[String],
      omid: Option[String],
      other: Seq[(String, String)]
  )

  private def parseSide(pids: String, problem: Rejects.Rejection => Unit): Side =
    val tokens = pids.split("\\s+").toSeq.filter(_.contains(':')).map { t =>
      val i = t.indexOf(':')
      t.substring(0, i) -> t.substring(i + 1)
    }
    def values(scheme: String) = tokens.collect { case (`scheme`, v) => v }
    val dois = values("doi").flatMap { raw =>
      Normalization.doi(raw) match
        case Right(d) => Some(d)
        case Left(_) =>
          problem(Rejects.field(RejectReason.InvalidIdentifier, s"doi: $raw"))
          None
    }
    val openAlex = values("openalex").flatMap { raw =>
      Normalization.openAlex(raw) match
        case Right(o) => Some(o)
        case Left(_) =>
          problem(Rejects.field(RejectReason.InvalidIdentifier, s"openalex: $raw"))
          None
    }
    Side(
      dois.distinct.sorted,
      openAlex.distinct.sorted,
      values("omid").sorted.headOption,
      tokens.filter((s, _) => s != "doi" && s != "openalex" && s != "omid").distinct.sorted
    )

  /** The stable ID, and the source key that names this side in `RecordRef`. */
  private def anchor(side: Side): Option[(WorkId, String)] =
    val sourceKey = side.omid.orElse(side.openAlex.headOption).orElse(side.dois.headOption)
    val workId = side.dois.headOption
      .flatMap(d => WorkAnchor.doi(d).toOption.map(StableIds.workId))
      .orElse(
        side.openAlex.headOption
          .flatMap(o => SourceKey.of(SourceType.OpenAlex, o).toOption)
          .map(k => StableIds.workId(WorkAnchor.Source(k)))
      )
      .orElse(
        side.omid
          .flatMap(o => SourceKey.of(SourceType.OpenCitations, o).toOption)
          .map(k => StableIds.workId(WorkAnchor.Source(k)))
      )
    for
      id <- workId
      keyRaw <- sourceKey
      key <- Normalization.sourceKey(keyRaw).toOption
    yield id -> key

  def normalize(line: String, ctx: NormalizeContext): Norm.Result =
    val problems = Vector.newBuilder[Rejects.Rejection]
    for
      v <- Norm.parseObject(line)
      rawOci <- Norm.str(v, "oci").toRight(Rejects.record(RejectReason.MissingKey, "no oci field"))
      oci <- Normalization
        .sourceKey(rawOci)
        .left
        .map(_ => Rejects.record(RejectReason.MissingKey, "unusable oci"))
      citing <- Norm
        .str(v, "citing")
        .toRight(Rejects.record(RejectReason.MissingKey, "no citing field"))
      cited <- Norm
        .str(v, "cited")
        .toRight(Rejects.record(RejectReason.MissingKey, "no cited field"))
      citingSide = parseSide(citing, problems += _)
      citedSide = parseSide(cited, problems += _)
      from <- anchor(citingSide).toRight(
        Rejects.record(RejectReason.MissingKey, "citing side has no usable PID")
      )
      to <- anchor(citedSide).toRight(
        Rejects.record(RejectReason.MissingKey, "cited side has no usable PID")
      )
      _ <- Either.cond(
        from._1 != to._1,
        (),
        Rejects.record(
          RejectReason.SelfCitation,
          s"citing and cited are one work: ${from._1.value}"
        )
      )
      edgeId <- StableIds
        .edgeId(EdgeType.Cites, from._1.asRef, to._1.asRef)
        .left
        .map(e => Rejects.record(RejectReason.SchemaFailure, s"edge ID: $e"))
      properties = Map(
        "oci" -> oci,
        "creation" -> Norm.str(v, "creation").getOrElse(""),
        "timespan" -> Norm.str(v, "timespan").getOrElse(""),
        "journal_sc" -> Norm.str(v, "journal_sc").getOrElse(""),
        "author_sc" -> Norm.str(v, "author_sc").getOrElse("")
      ).filter((_, value) => value.nonEmpty)
      edge = GraphEdge(
        SchemaVersions.GraphEdge.current,
        edgeId,
        from._1.asRef,
        EdgeType.Cites,
        to._1.asRef,
        None,
        None,
        None,
        properties,
        ctx.provenance
      )
      edgeJson <- Norm.encode(edge)
      entries <- Norm.sequence(
        Seq((citingSide, from), (citedSide, to)).flatMap { (side, end) =>
          val ref = RecordRef(end._1.asRef, SourceType.OpenCitations, end._2)
          val ids = side.dois.map(IdentifierType.Doi -> _) ++
            side.openAlex.map(IdentifierType.OpenAlex -> _)
          ids.map { (t, value) =>
            ExactIdentifierEntry
              .create(MatchEntityKind.Work, t, value, ref, ctx.provenance)
              .left
              .map(e =>
                Rejects.record(RejectReason.SchemaFailure, s"identifier: ${e.mkString("; ")}")
              )
              .flatMap(Norm.encode(_))
          }
        }
      )
      attributes = Seq((citingSide, from), (citedSide, to)).map { (side, end) =>
        val omid = side.omid.map("opencitations-omid" -> _).toSeq
        Norm.attributes(
          RecordRef(end._1.asRef, SourceType.OpenCitations, end._2),
          omid ++ side.other.map((s, value) => s"opencitations-$s" -> value),
          ctx.provenance
        )
      }
    yield NormalizedBundle(
      s"opencitations-row|$oci",
      "0",
      (Outputs.Citations -> edgeJson) +:
        (entries.map(Outputs.Identifiers -> _) ++ attributes.flatMap(_._1)),
      Nil,
      problems.result() ++ attributes.flatMap(_._2)
    )
