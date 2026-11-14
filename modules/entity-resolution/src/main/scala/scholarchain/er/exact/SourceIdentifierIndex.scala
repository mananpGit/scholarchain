package scholarchain.er.exact

import scholarchain.core.ids.Normalization
import scholarchain.core.model.{
  ExactIdentifierMatch,
  ExactMatchOutcome,
  IdentifierClaim,
  IdentifierType,
  MatchEntityKind,
  RecordRef,
  SourceType
}

import scala.collection.mutable

/** The researcher identifiers one author mention carries in its source record. */
final case class MentionIdentifiers(
    ref: RecordRef,
    orcid: Option[String],
    openAlexAuthorId: Option[String]
)

/** What the source-record cross-check found. `groups` is the J04b group list with every
  * supplemented group replaced or added; `counts` are named counters.
  */
final case class SupplementResult(groups: Vector[ExactIdentifierMatch], counts: Map[String, Long])

/** Exact-identifier path before blocking (er-policy-v2).
  *
  * ORCID and OpenAlex-author-ID matches are resolved from the identifier index, not from blocking:
  * J04b `ExactIdentifierMatch` groups are the primary source, and this object cross-checks them
  * against the identifiers carried by the source `AuthorMention` records (ORCID on any mention, the
  * OpenAlex author ID on OpenAlex mentions, both under core normalisation). A mention that carries
  * an identifier but is missing from its J04b group is added to the group, so it reaches the
  * resolver even when blocking put it in an oversize block. A J04b group that already records a
  * conflict is left unchanged (the missing members are only counted), so authoritative conflicts
  * keep blocking exactly as before.
  */
object SourceIdentifierIndex:
  private def norm(t: IdentifierType, raw: String): Option[String] =
    Normalization.identifier(t, raw).toOption

  /** Claims of the other researcher identifier type, used by core to derive conflicts. */
  private def claims(t: IdentifierType, ms: Seq[MentionIdentifiers]): Seq[IdentifierClaim] =
    t match
      case IdentifierType.Orcid =>
        ms.flatMap(m =>
          m.openAlexAuthorId
            .flatMap(norm(IdentifierType.OpenAlex, _))
            .map(v => IdentifierClaim(IdentifierType.OpenAlex, v, m.ref))
        )
      case _ =>
        ms.flatMap(m =>
          m.orcid
            .flatMap(norm(IdentifierType.Orcid, _))
            .map(v => IdentifierClaim(IdentifierType.Orcid, v, m.ref))
        )

  def supplement(
      j04b: Seq[ExactIdentifierMatch],
      mentions: Iterator[MentionIdentifiers]
  ): SupplementResult =
    val counts = mutable.LinkedHashMap.empty[String, Long]
    def inc(k: String, n: Long = 1L): Unit = counts(k) = counts.getOrElse(k, 0L) + n
    val bySource =
      mutable.HashMap.empty[(IdentifierType, String), mutable.ArrayBuffer[MentionIdentifiers]]
    mentions.foreach { m =>
      m.orcid.flatMap(norm(IdentifierType.Orcid, _)).foreach { v =>
        bySource.getOrElseUpdate((IdentifierType.Orcid, v), mutable.ArrayBuffer.empty) += m
      }
      if m.ref.source == SourceType.OpenAlex then
        m.openAlexAuthorId.flatMap(norm(IdentifierType.OpenAlex, _)).foreach { v =>
          bySource.getOrElseUpdate((IdentifierType.OpenAlex, v), mutable.ArrayBuffer.empty) += m
        }
    }
    val researcher = j04b.filter(g =>
      g.entityKind == MatchEntityKind.Researcher &&
        (g.identifierType == IdentifierType.Orcid || g.identifierType == IdentifierType.OpenAlex)
    )
    val index = researcher.map(g => (g.identifierType, g.identifierValue) -> g).toMap
    val provenance = j04b.headOption.map(_.provenance)
    val replaced = mutable.HashMap.empty[(IdentifierType, String), ExactIdentifierMatch]
    bySource.toSeq.sortBy((k, _) => (k._1.wire, k._2)).foreach { case ((t, v), ms0) =>
      val ms = ms0.distinctBy(_.ref.recordId.value).sortBy(_.ref.recordId.value).toSeq
      if ms.size >= 2 then
        inc(s"source-index/${t.wire}/groups-with-2-or-more-mentions")
        inc(s"source-index/${t.wire}/mentions", ms.size.toLong)
        index.get((t, v)) match
          case Some(g) =>
            val known = g.members.map(_.recordId.value).toSet
            val missing = ms.filterNot(m => known(m.ref.recordId.value))
            if missing.isEmpty then inc(s"source-index/${t.wire}/groups-complete-in-j04b")
            else if g.outcome == ExactMatchOutcome.Conflict then
              inc(
                s"source-index/${t.wire}/missing-members-in-conflict-group-left-unchanged",
                missing.size.toLong
              )
            else
              provenance.foreach { prov =>
                ExactIdentifierMatch.create(
                  MatchEntityKind.Researcher,
                  t,
                  v,
                  g.members ++ missing.map(_.ref),
                  claims(t, ms),
                  prov
                ) match
                  case Right(s) =>
                    replaced((t, v)) = s
                    inc(s"source-index/${t.wire}/members-added-to-j04b-group", missing.size.toLong)
                  case Left(_) => inc(s"source-index/${t.wire}/supplement-invalid")
              }
          case None =>
            provenance.foreach { prov =>
              ExactIdentifierMatch.create(
                MatchEntityKind.Researcher,
                t,
                v,
                ms.map(_.ref),
                claims(t, ms),
                prov
              ) match
                case Right(s) =>
                  replaced((t, v)) = s
                  inc(s"source-index/${t.wire}/groups-missing-from-j04b")
                  inc(s"source-index/${t.wire}/members-in-groups-missing-from-j04b", ms.size.toLong)
                case Left(_) => inc(s"source-index/${t.wire}/supplement-invalid")
            }
    }
    val out = j04b.map { g =>
      if g.entityKind == MatchEntityKind.Researcher then
        replaced.remove((g.identifierType, g.identifierValue)).getOrElse(g)
      else g
    } ++ replaced.toSeq.sortBy((k, _) => (k._1.wire, k._2)).map(_._2)
    researcher.foreach { g =>
      if !bySource.contains((g.identifierType, g.identifierValue)) then
        inc(s"source-index/${g.identifierType.wire}/j04b-groups-without-source-mentions")
    }
    SupplementResult(out.toVector, counts.toMap)
