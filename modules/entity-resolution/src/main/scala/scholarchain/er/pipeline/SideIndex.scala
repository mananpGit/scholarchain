package scholarchain.er.pipeline

import scholarchain.core.ids.{Normalization, UrlIdentifier}
import scholarchain.core.model.{
  AuthorMention,
  EdgeType,
  GraphEdge,
  IdentifierType,
  RecordRef,
  SourceAttributeRecord,
  SourceType,
  Venue,
  WorkRecord
}
import scholarchain.core.wire.Wire
import scholarchain.er.features.{MentionSide, SideLookup, VenueSide, WorkSide}
import scholarchain.er.io.JsonLines

import java.nio.file.Path
import scala.collection.mutable

/** Read-only side information for scoring and review display, built from core records of the J09
  * export (`WorkRecord`, `AuthorMention`, `Venue`, `GraphEdge` CITES). Records that fail core
  * decoding are counted and skipped, never guessed.
  */
final class SideIndex private (
    works: mutable.HashMap[String, WorkSide],
    mentions: mutable.HashMap[String, SideIndex.CompactMention],
    venues: mutable.HashMap[String, VenueSide],
    dblpKeysPerName: Map[String, Int],
    surnameCounts: Map[String, Int],
    val workKeysById: Map[String, Seq[String]],
    val counts: Map[String, Long]
) extends SideLookup:
  import SideIndex.*

  private def side(id: String, m: CompactMention): MentionSide =
    val w = works.get(workKey(m.source, m.sourceWorkKey))
    val own = if m.tokens.nonEmpty then 1 else 0
    MentionSide(
      id,
      m.source,
      m.sourceWorkKey,
      m.position,
      Some(m.teamSize),
      m.rawName,
      m.tokens,
      m.suffix,
      m.orcid,
      m.sourceAuthorKey,
      m.hasAffiliations,
      w.flatMap(_.year),
      w.flatMap(_.venueId),
      w.map(_.title),
      if m.source == SourceType.Dblp then dblpKeysPerName.get(m.tokens.mkString(" ")) else None,
      w.map(x => math.max(0, x.authorSurnames.size - own))
    )

  def mention(ref: RecordRef): Option[MentionSide] =
    mentions.get(ref.recordId.value).map(side(ref.recordId.value, _))

  def mentionById(id: String): Option[MentionSide] = mentions.get(id).map(side(id, _))

  def work(ref: RecordRef): Option[WorkSide] = works.get(workKey(ref.source, ref.sourceKey))
  def workByKey(key: String): Option[WorkSide] = works.get(key)
  def venue(venueId: String): Option[VenueSide] = venues.get(venueId)

  def workCount: Int = works.size
  def mentionCount: Int = mentions.size

  /** Every loaded mention ID, in a stable order. */
  def mentionIds: Seq[String] = mentions.keys.toSeq.sorted

  /** Every loaded DOI-anchored or source-anchored work ID, in a stable order. */
  def workIds: Seq[String] = workKeysById.keys.toSeq.sorted

  /** Mentions as `(id, compact record)`, unordered. Read-only. */
  def mentionEntries: Iterator[(String, CompactMention)] = mentions.iterator

  /** How many loaded mentions carry this surname (last name token). */
  def surnameCount(surname: String): Int = surnameCounts.getOrElse(surname, 0)

  /** Venue display name, if known. */
  def venueName(venueId: String): Option[String] = venues.get(venueId).flatMap(_.normalizedName)

  /** One-line description of a record for the review queue. */
  def display(ref: RecordRef): String =
    ref.recordId.kind.prefix match
      case "mnt" =>
        mention(ref).fold(s"(no source record) ${ref.source.wire}:${ref.sourceKey}") { m =>
          val year = m.year.fold("year?")(_.toString)
          val team = m.teamSize.fold("?")(_.toString)
          val orcid = m.orcid.fold("")(o => s" | orcid $o")
          s"${m.rawName} | pos ${m.position + 1}/$team | ${m.workTitle.getOrElse("(no title)")} " +
            s"($year) | ${m.source.wire}:${m.sourceWorkKey}$orcid"
        }
      case _ =>
        work(ref).fold(s"(no source record) ${ref.source.wire}:${ref.sourceKey}") { w =>
          val year = w.year.fold("year?")(_.toString)
          val venue = w.venueId.flatMap(venues.get).flatMap(_.normalizedName).getOrElse("venue?")
          val authors = w.authorSurnames.take(6).mkString(", ")
          val doi = w.doi.fold("")(d => s" | doi $d")
          s"${w.title} ($year) | $venue | authors: $authors | ${w.source.wire}:${w.sourceWorkKey}$doi"
        }

object SideIndex:
  def workKey(source: SourceType, key: String): String = s"${source.wire}\u0000$key"

  final case class CompactMention(
      source: SourceType,
      sourceWorkKey: String,
      position: Int,
      teamSize: Int,
      rawName: String,
      tokens: IndexedSeq[String],
      suffix: Option[String],
      orcid: Option[String],
      sourceAuthorKey: Option[String],
      hasAffiliations: Boolean
  )

  /** Source attribute schemes that hold a work's repository or landing-page URL. */
  val UrlSchemes: Set[String] = Set("dblp-ee", "openalex-landing-page", "crossref-url")

  /** Loads the index. `log` receives progress lines. `attributeParts` are core
    * `SourceAttributeRecord` files (J09 enrichment-attribute); only [[UrlSchemes]] are read.
    */
  def load(
      workParts: Seq[Path],
      mentionParts: Seq[Path],
      venueParts: Seq[Path],
      citationParts: Seq[Path],
      log: String => Unit,
      attributeParts: Seq[Path] = Nil
  ): SideIndex =
    val counts = mutable.LinkedHashMap.empty[String, Long]
    def inc(k: String, n: Long = 1L): Unit = counts(k) = counts.getOrElse(k, 0L) + n

    // Repository / landing-page URLs per work source record, classified by core.
    val urls = mutable.HashMap.empty[String, Set[String]]
    attributeParts.foreach { p =>
      JsonLines.foreachLine(p) { (line, _) =>
        if UrlSchemes.exists(s => line.contains(s"\"scheme\":\"$s\"")) then
          Wire.decode[SourceAttributeRecord](line) match
            case Right(a) if UrlSchemes(a.scheme) && a.record.recordId.kind.prefix == "work" =>
              inc(s"url.${a.scheme}.read")
              Normalization.urlIdentifier(a.value) match
                case Right(UrlIdentifier(t, v)) =>
                  inc(s"url.${a.scheme}.as-${t.wire}")
                  if t == IdentifierType.RepositoryUrl then
                    val k = workKey(a.record.source, a.record.sourceKey)
                    urls(k) = urls.getOrElse(k, Set.empty) + v
                case Left(_) => inc(s"url.${a.scheme}.not-an-identifier")
            case Right(_) => ()
            case Left(_) => inc("url.decode-failed")
      }
    }
    if attributeParts.nonEmpty then log(s"side index: repository URLs for ${urls.size} works")

    val venues = mutable.HashMap.empty[String, VenueSide]
    venueParts.foreach { p =>
      JsonLines.foreachLine(p) { (line, _) =>
        Wire.decode[Venue](line) match
          case Right(v) =>
            inc("venue.read")
            venues(v.venueId.value) =
              VenueSide(v.venueId.value, Normalization.title(v.name).toOption, v.acronym)
          case Left(_) => inc("venue.decode-failed")
      }
    }
    log(s"side index: ${venues.size} venues")

    // Works first, without author lists.
    val rawWorks = mutable.HashMap.empty[String, WorkRecord]
    workParts.foreach { p =>
      JsonLines.foreachLine(p) { (line, _) =>
        Wire.decode[WorkRecord](line) match
          case Right(w) =>
            inc("work.read")
            val k = workKey(w.source, w.sourceWorkKey)
            if rawWorks.contains(k) then inc("work.duplicate-source-key")
            else rawWorks(k) = w.copy(provenance = null, topicIds = Nil, abstractTextRef = None)
          case Left(_) => inc("work.decode-failed")
      }
    }
    log(s"side index: ${rawWorks.size} works")

    // Mentions, team sizes, and ordered author surnames per work.
    val teamSize = mutable.HashMap.empty[String, Int]
    val surnames = mutable.HashMap.empty[String, mutable.ArrayBuffer[(Int, String)]]
    val mentions = mutable.HashMap.empty[String, CompactMention]
    mentionParts.foreach { p =>
      JsonLines.foreachLine(p) { (line, _) =>
        Wire.decode[AuthorMention](line) match
          case Right(m) =>
            inc("mention.read")
            val wk = workKey(m.source, m.sourceWorkKey)
            teamSize(wk) = teamSize.getOrElse(wk, 0) + 1
            val (tokens, suffix) = MentionSide.nameParts(m.rawName)
            tokens.lastOption.foreach { s =>
              surnames.getOrElseUpdate(wk, mutable.ArrayBuffer.empty) += (m.position -> s)
            }
            mentions(m.mentionId.value) = CompactMention(
              m.source,
              m.sourceWorkKey,
              m.position,
              0,
              m.rawName,
              tokens,
              suffix,
              m.orcid,
              m.sourceAuthorKey,
              m.rawAffiliations.exists(_.trim.nonEmpty)
            )
          case Left(_) => inc("mention.decode-failed")
      }
    }
    mentions.mapValuesInPlace((_, m) =>
      m.copy(teamSize = teamSize.getOrElse(workKey(m.source, m.sourceWorkKey), 0))
    )
    // Distinct DBLP person keys per name (homonym suffix removed): more than one means DBLP has
    // curated homonyms for the name, so its unsuffixed key may pool several people.
    val keysPerName = mutable.HashMap.empty[String, mutable.Set[String]]
    mentions.values.foreach { m =>
      if m.source == SourceType.Dblp && m.tokens.nonEmpty then
        m.sourceAuthorKey.foreach { k =>
          keysPerName.getOrElseUpdate(m.tokens.mkString(" "), mutable.HashSet.empty) += k
        }
    }
    val dblpKeysPerName = keysPerName.view.mapValues(_.size).toMap
    inc("dblp.names-with-several-person-keys", dblpKeysPerName.count(_._2 > 1).toLong)
    log(s"side index: ${mentions.size} mentions")

    // Citation neighbourhoods keyed by work ID: "c>" + cited ID and "c<" + citing ID.
    val neighbours = mutable.HashMap.empty[String, mutable.Set[String]]
    def link(from: String, to: String): Unit =
      neighbours.getOrElseUpdate(from, mutable.HashSet.empty) += s"c>$to"
      neighbours.getOrElseUpdate(to, mutable.HashSet.empty) += s"c<$from"
    rawWorks.values.foreach(w => w.citedWorkIds.foreach(c => link(w.workId.value, c.value)))
    citationParts.foreach { p =>
      JsonLines.foreachLine(p) { (line, _) =>
        Wire.decode[GraphEdge](line) match
          case Right(e) if e.edgeType == EdgeType.Cites =>
            inc("citation.read")
            link(e.fromId.value, e.toId.value)
          case Right(_) => inc("citation.not-cites")
          case Left(_) => inc("citation.decode-failed")
      }
    }
    // How many work records have a neighbourhood that reaches another loaded work record.
    val loadedWorkIds = rawWorks.values.map(_.workId.value).toSet
    val joinable = neighbours.count { (id, ns) =>
      loadedWorkIds(id) && ns.exists(n => loadedWorkIds(n.drop(2)))
    }
    inc("citation.works-with-neighbourhood", neighbours.keySet.count(loadedWorkIds).toLong)
    inc("citation.works-with-joinable-neighbour", joinable.toLong)

    val works = mutable.HashMap.empty[String, WorkSide]
    rawWorks.foreach { (k, w) =>
      val authors =
        surnames.get(k).fold(IndexedSeq.empty[String])(_.sortBy(_._1).map(_._2).toIndexedSeq)
      // WorkRecord v3 stored a title normalised without markup removal; v4's rule is recomputed
      // from the raw title so stored v3 values are never compared with new output.
      val title = Normalization.title(w.title).getOrElse(w.normalizedTitle)
      if title != w.normalizedTitle then inc("work.title-renormalised")
      works(k) = WorkSide(
        w.workId.value,
        w.source,
        w.sourceWorkKey,
        w.title,
        title,
        w.year,
        w.venueId.map(_.value),
        w.doi,
        w.arxivId,
        authors,
        neighbours.get(w.workId.value).fold(Set.empty[String])(_.toSet),
        urls.getOrElse(k, Set.empty)
      )
    }
    inc("work.year-missing", works.values.count(_.year.isEmpty).toLong)
    inc("work.with-repository-url", works.values.count(_.repositoryUrls.nonEmpty).toLong)
    val byId = works.toSeq
      .groupMap(_._2.recordId)(_._1)
      .view
      .mapValues(_.sorted)
      .toMap
    inc("work.ids", byId.size.toLong)
    inc("work.ids-with-several-source-records", byId.count(_._2.size > 1).toLong)
    inc(
      "work.same-id-source-record-pairs",
      byId.values.map(ks => ks.size.toLong * (ks.size - 1) / 2).sum
    )
    val surnameCounts = mentions.values
      .flatMap(_.tokens.lastOption)
      .groupMapReduce(identity)(_ => 1)(_ + _)
    log(s"side index: ready ($counts)")
    new SideIndex(works, mentions, venues, dblpKeysPerName, surnameCounts, byId, counts.toMap)
