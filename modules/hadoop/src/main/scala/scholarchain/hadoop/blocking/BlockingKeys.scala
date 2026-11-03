package scholarchain.hadoop.blocking

import scholarchain.core.ids.Normalization
import scholarchain.core.model.{
  AuthorMention,
  BlockKey,
  BlockingKeyType,
  MatchEntityKind,
  RecordRef,
  WorkRecord
}
import scholarchain.hadoop.common.{BlockMember, Digests, HadoopRecords}

/** Pure key functions and member construction for J05. Every value goes through core's normalisers,
  * and [[BlockingKeys.bounded]] enforces core's key shape, so an oversized value is hashed rather
  * than truncated (two long titles sharing a prefix must not collide into one block).
  *
  * Primary keys, by entity:
  *   - researcher: `normalized-name` (name without the homonym suffix), `initials` (first initial and
  *     surname), `coauthor-context` (surname and each of the two smallest peer surnames),
  *     `affiliation` (surname and the first three affiliation tokens).
  *   - work: `title` (normalised title), `year` (year and the first three title tokens), `venue`
  *     (venue and the first two title tokens).
  *
  * Fallback keys narrow a primary key that went over the maximum block size (`composite`, always
  * `<primary key type>:<primary value>|<narrowing>`): by year, first coauthor, and first affiliation
  * token for a researcher, and by year, source, and first eight title code points for a work.
  * Fallback keys are never themselves re-keyed, so an oversize fallback block ends as `not-expanded`.
  */
object BlockingKeys:
  /** dblp's homonym suffix is the four digit last token of a name (`wei wang 0001`). */
  private val HomonymSuffix = "^(.*\\S) ([0-9]{4})$".r

  def splitHomonym(normalizedName: String): (String, Option[String]) =
    normalizedName match
      case HomonymSuffix(base, suffix) => (base, Some(suffix))
      case other => (other, None)

  /** The key for `raw`, or a hash of it when core refuses it as a key. The hash keeps refused values
    * apart, including ones differing only in a lone surrogate (see [[Digests.sha256Hex]]).
    */
  def bounded(raw: String): Option[String] =
    Normalization.sourceKey(raw) match
      case Right(k) => Some(k)
      case Left(_) if raw != null && !raw.isBlank =>
        Some("sha256:" + Digests.sha256Hex(raw))
      case Left(_) => None

  private def tokens(s: String): Seq[String] = s.split(' ').toSeq.filter(_.nonEmpty)

  private def key(t: BlockingKeyType, value: String): Option[BlockKey] =
    bounded(value).map(BlockKey(t, _))

  /** Surname is the last token of a name without its suffix, which core does not interpret. */
  def surnameOf(baseName: String): Option[String] = tokens(baseName).lastOption

  def affiliationTokens(rawAffiliations: Seq[String]): Seq[String] =
    rawAffiliations.headOption.toSeq
      .flatMap(a => Normalization.title(a).toOption)
      .flatMap(tokens)
      .take(3)

  /** A mention's member record. `peers` is the surnames of the other authors on the same work. */
  def mentionMember(m: AuthorMention, year: Option[Int], peers: Seq[String]): BlockMember =
    val name = Normalization.personName(m.rawName).toOption
    val split = name.map(splitHomonym)
    val base = split.map(_._1)
    val initials =
      base.flatMap(b => Normalization.personInitials(b).toOption).map(_.split(' ').head)
    BlockMember(
      HadoopRecords.V1.current,
      MatchEntityKind.Researcher,
      RecordRef.ofMention(m),
      base,
      split.flatMap(_._2),
      initials,
      base.flatMap(surnameOf),
      m.orcid,
      m.sourceAuthorKey,
      year,
      None,
      None,
      None,
      None,
      peers.distinct.sorted,
      affiliationTokens(m.rawAffiliations)
    )

  def workMember(w: WorkRecord, authorSurnames: Seq[String]): BlockMember =
    BlockMember(
      HadoopRecords.V1.current,
      MatchEntityKind.Work,
      RecordRef.ofWork(w),
      None,
      None,
      None,
      None,
      None,
      None,
      w.year,
      w.venueId.map(_.value),
      Some(w.normalizedTitle),
      w.doi,
      w.arxivId,
      authorSurnames.distinct.sorted,
      Nil
    )

  def primary(m: BlockMember): Seq[BlockKey] =
    val keys = m.entityKind match
      case MatchEntityKind.Researcher =>
        val name = m.normalizedName.flatMap(key(BlockingKeyType.NormalizedName, _))
        val initials =
          for
            i <- m.initials
            s <- m.surname
            k <- key(BlockingKeyType.Initials, s"$i $s")
          yield k
        val coauthor = m.surname.toSeq.flatMap { s =>
          m.peerSurnames.take(2).flatMap(p => key(BlockingKeyType.CoauthorContext, s"$s|$p"))
        }
        val affiliation =
          for
            s <- m.surname
            if m.affiliationTokens.nonEmpty
            k <- key(BlockingKeyType.Affiliation, s"$s|${m.affiliationTokens.mkString(" ")}")
          yield k
        name.toSeq ++ initials ++ coauthor ++ affiliation
      case MatchEntityKind.Work =>
        val title = m.normalizedTitle.toSeq.flatMap(t => key(BlockingKeyType.Title, t))
        val firstTokens = m.normalizedTitle.toSeq.flatMap(tokens)
        val year =
          for
            y <- m.year.toSeq
            if firstTokens.nonEmpty
            k <- key(BlockingKeyType.Year, s"$y|${firstTokens.take(3).mkString(" ")}")
          yield k
        val venue =
          for
            v <- m.venue.toSeq
            if firstTokens.nonEmpty
            k <- key(BlockingKeyType.Venue, s"$v|${firstTokens.take(2).mkString(" ")}")
          yield k
        title ++ year ++ venue
      case MatchEntityKind.Institution => Nil
    keys.distinct.sorted

  /** Never cuts a surrogate pair, whose first half alone would become `?` in UTF-8. */
  def codePointPrefix(s: String, n: Int): String =
    s.substring(0, s.offsetByCodePoints(0, math.min(n, s.codePointCount(0, s.length))))

  def fallback(m: BlockMember, parent: BlockKey): Seq[BlockKey] =
    val prefix = s"${parent.keyType.wire}:${parent.keyValue}"
    val narrowings = m.entityKind match
      case MatchEntityKind.Researcher =>
        m.year.map(y => s"year=$y").toSeq ++
          m.peerSurnames.headOption.map(p => s"coauthor=$p") ++
          m.affiliationTokens.headOption.map(a => s"affiliation=$a")
      case MatchEntityKind.Work =>
        m.year.map(y => s"year=$y").toSeq ++
          Some(s"source=${m.ref.source.wire}") ++
          m.normalizedTitle.map(t => s"title=${codePointPrefix(t, 8)}")
      case MatchEntityKind.Institution => Nil
    narrowings.flatMap(n => key(BlockingKeyType.Composite, s"$prefix|$n")).distinct.sorted
