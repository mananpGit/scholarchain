package scholarchain.hadoop.blocking

import scholarchain.core.model.MatchEntityKind
import scholarchain.hadoop.common.BlockMember

/** Deterministic pair features for `MatchCandidate`. These are measurements only: nothing here
  * weighs a feature, compares it to a threshold, or says that two records match. Entity resolution
  * does that from these values.
  *
  * Feature set `hadoop-candidate-features-v1`:
  *   - Numeric, researcher: `name_token_jaccard`, `peer_surname_jaccard`,
  *     `affiliation_token_jaccard`, and `year_gap` when both years are known.
  *   - Numeric, work: `title_token_jaccard`, `author_surname_jaccard`, and `year_gap`.
  *   - Categorical, each `agree | disagree | missing`: researcher `orcid`, `source_author_key`,
  *     `homonym_suffix`, `initials`, `surname`; work `doi`, `arxiv`, `venue`.
  *   - Categorical, both: `source_pair` (the two source wire names, sorted, joined by `+`) and
  *     `same_source_key` (`yes | no`).
  */
object CandidateFeatures:
  val SetVersion: String = "hadoop-candidate-features-v1"

  private def tokens(s: Option[String]): Set[String] =
    s.fold(Set.empty[String])(_.split(' ').iterator.filter(_.nonEmpty).toSet)

  /** |A intersect B| / |A union B|, and 0 when both are empty. */
  def jaccard(a: Set[String], b: Set[String]): Double =
    val union = (a union b).size
    if union == 0 then 0.0 else (a intersect b).size.toDouble / union.toDouble

  def agreement[A](a: Option[A], b: Option[A]): String =
    (a, b) match
      case (Some(x), Some(y)) => if x == y then "agree" else "disagree"
      case _ => "missing"

  def compute(a: BlockMember, b: BlockMember): (Map[String, Double], Map[String, String]) =
    val gap = for
      x <- a.year
      y <- b.year
    yield "year_gap" -> math.abs(x - y).toDouble
    val sources = Seq(a.ref.source.wire, b.ref.source.wire).sorted.mkString("+")
    val shared = Map(
      "source_pair" -> sources,
      "same_source_key" -> (if a.ref.sourceKey == b.ref.sourceKey then "yes" else "no")
    )
    a.entityKind match
      case MatchEntityKind.Researcher =>
        val numeric = Map(
          "name_token_jaccard" -> jaccard(tokens(a.normalizedName), tokens(b.normalizedName)),
          "peer_surname_jaccard" -> jaccard(a.peerSurnames.toSet, b.peerSurnames.toSet),
          "affiliation_token_jaccard" -> jaccard(
            a.affiliationTokens.toSet,
            b.affiliationTokens.toSet
          )
        ) ++ gap
        val categorical = shared ++ Map(
          "orcid" -> agreement(a.orcid, b.orcid),
          "source_author_key" -> agreement(a.sourceAuthorKey, b.sourceAuthorKey),
          "homonym_suffix" -> agreement(a.homonymSuffix, b.homonymSuffix),
          "initials" -> agreement(a.initials, b.initials),
          "surname" -> agreement(a.surname, b.surname)
        )
        (numeric, categorical)
      case _ =>
        val numeric = Map(
          "title_token_jaccard" -> jaccard(tokens(a.normalizedTitle), tokens(b.normalizedTitle)),
          "author_surname_jaccard" -> jaccard(a.peerSurnames.toSet, b.peerSurnames.toSet)
        ) ++ gap
        val categorical = shared ++ Map(
          "doi" -> agreement(a.doi, b.doi),
          "arxiv" -> agreement(a.arxivId, b.arxivId),
          "venue" -> agreement(a.venue, b.venue)
        )
        (numeric, categorical)
