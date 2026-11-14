package scholarchain.er.pipeline

import scholarchain.core.model.{AuthorMention, RecordRef, SourceType}
import scholarchain.core.wire.Wire
import scholarchain.er.io.JsonLines
import scholarchain.er.review.Evidence

import java.nio.file.Path
import scala.collection.mutable

/** Plain side-by-side evidence for the records of the review queue, read from the source records
  * (core `WorkRecord` and `AuthorMention` via the side index, plus one extra pass over the mention
  * files for full author names and affiliations of the selected works only).
  *
  * Evidence is shown as the sources state it. Nothing here compares the two sides or states an
  * agreement, a score, or an outcome.
  */
final class QueueEvidence(side: SideIndex, mentionParts: Seq[Path], refs: Seq[RecordRef]):
  private case class Author(
      position: Int,
      name: String,
      orcid: Option[String],
      key: Option[String],
      affiliations: Seq[String]
  )

  private def workKeyOf(ref: RecordRef): String =
    if ref.recordId.kind.prefix == "mnt" then
      side
        .mentionById(ref.recordId.value)
        .fold(SideIndex.workKey(ref.source, ref.sourceKey))(m =>
          SideIndex.workKey(m.source, m.sourceWorkKey)
        )
    else SideIndex.workKey(ref.source, ref.sourceKey)

  private val wanted: Set[String] = refs.map(workKeyOf).toSet

  private val authors: Map[String, Seq[Author]] =
    val acc = mutable.HashMap.empty[String, mutable.ArrayBuffer[Author]]
    mentionParts.foreach { p =>
      JsonLines.foreachLine(p) { (line, _) =>
        Wire.decode[AuthorMention](line).foreach { m =>
          val k = SideIndex.workKey(m.source, m.sourceWorkKey)
          if wanted(k) then
            acc.getOrElseUpdate(k, mutable.ArrayBuffer.empty) += Author(
              m.position,
              m.rawName,
              m.orcid,
              m.sourceAuthorKey,
              m.rawAffiliations.map(_.trim).filter(_.nonEmpty)
            )
        }
      }
    }
    acc.view.mapValues(_.sortBy(_.position).toSeq).toMap

  private def cap(xs: Seq[String], n: Int): String =
    val shown = xs.take(n).mkString("; ")
    if xs.size > n then s"$shown; ... (${xs.size} in total)" else shown

  private def workCells(key: String): (String, String, String) =
    side.workByKey(key).fold(("(no source record)", "", "")) { w =>
      (w.title, w.venueId.flatMap(side.venueName).getOrElse(""), w.year.fold("")(_.toString))
    }

  def apply(ref: RecordRef): Evidence =
    val key = workKeyOf(ref)
    val (title, venue, year) = workCells(key)
    val team = authors.getOrElse(key, Nil)
    if ref.recordId.kind.prefix == "mnt" then
      side.mentionById(ref.recordId.value).fold(Evidence.missing) { m =>
        val me = team.find(_.position == m.position)
        val others = team.filterNot(_.position == m.position).map(_.name)
        val ids = Seq(
          m.orcid.map(o => s"orcid:$o"),
          m.sourceAuthorKey.map(k =>
            if m.source == SourceType.Dblp then s"dblp-person-key:$k"
            else if m.source == SourceType.OpenAlex then s"openalex-author:$k"
            else s"${m.source.wire}-author-key:$k"
          ),
          side.workByKey(key).flatMap(_.doi).map(d => s"work-doi:$d")
        ).flatten
        Evidence(
          s"${m.rawName} (author ${m.position + 1} of ${m.teamSize.getOrElse(team.size)})",
          title,
          venue,
          year,
          cap(others, 25),
          cap(me.fold(Seq.empty[String])(_.affiliations), 5),
          ids.mkString("; ")
        )
      }
    else
      side.workByKey(key).fold(Evidence.missing) { w =>
        val ids = Seq(
          w.doi.map(d => s"doi:$d"),
          w.arxivId.map(a => s"arxiv:$a"),
          Some(s"${w.source.wire}-key:${w.sourceWorkKey}")
        ).flatten ++ w.repositoryUrls.toSeq.sorted.map(u => s"url:$u")
        Evidence(
          "",
          title,
          venue,
          year,
          cap(team.map(_.name), 25),
          "",
          ids.mkString("; ")
        )
      }
