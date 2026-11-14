package scholarchain.er.features

import scholarchain.core.model.{MatchEntityKind, SourceType}
import scholarchain.er.policy.PolicyConfig
import scholarchain.er.features.FeatureCatalog as F
import scholarchain.er.features.CandidateFields as C

/** Computes the `er-scoring-features-v1` vector for one pair. Pure: it reads only the pair, the
  * side lookup, and the policy, never labels. A feature that cannot be computed is left out.
  */
final class FeatureExtractor(policy: PolicyConfig, side: SideLookup):
  private val ev = policy.evidence

  def extract(p: PairInputs): Map[String, Double] = extractNoted(p)._1

  /** The feature vector and the evidence notes of v2 guards that fired: `guard:<feature>` when a
    * candidate value was dropped because an underlying set was empty, and
    * `not-comparable:<field>` when a source-scoped field of a cross-source pair was read as
    * missing. Notes are for counters only; they never change a feature beyond what is documented.
    */
  def extractNoted(p: PairInputs): (Map[String, Double], List[String]) =
    val b = Map.newBuilder[String, Double]
    val notes = List.newBuilder[String]
    p.entityKind match
      case MatchEntityKind.Researcher => researcher(p, b, notes)
      case MatchEntityKind.Work => work(p, b, notes)
      case MatchEntityKind.Institution => ()
    b += F.SameSource -> (if p.sameSource then 1.0 else 0.0)
    b += F.SourceReliability -> sourceReliability(p.left.source, p.right.source)
    (b.result(), notes.result())

  private type Notes = collection.mutable.Builder[String, List[String]]

  def sourceReliability(a: SourceType, b: SourceType): Double =
    math.min(
      policy.sourceReliability.getOrElse(a.wire, 0.5),
      policy.sourceReliability.getOrElse(b.wire, 0.5)
    )

  private def flag(v: Option[Boolean]): Option[Double] = v.map(if _ then 1.0 else 0.0)

  private def yearFeatures(
      gap: Option[Double],
      scale: Double,
      b: collection.mutable.Builder[(String, Double), Map[String, Double]]
  ): Unit =
    gap match
      case Some(g) =>
        b += F.YearGap -> g
        b += F.YearProximity -> math.max(0.0, 1.0 - g / scale)
        b += F.YearMissing -> 0.0
      case None =>
        b += F.YearMissing -> 1.0

  private def venueCompatibility(
      a: Option[String],
      b: Option[String],
      notes: Notes
  ): Option[Double] =
    val raw = for
      x <- a
      y <- b
    yield
      if x == y then Some(1.0)
      else
        (side.venue(x), side.venue(y)) match
          case (Some(vx), Some(vy)) =>
            val acronym =
              (vx.acronym, vy.acronym) match
                case (Some(p), Some(q)) => Some(if p.equalsIgnoreCase(q) then 1.0 else 0.0)
                case _ => None
            val names = (vx.normalizedName, vy.normalizedName) match
              case (Some(p), Some(q)) =>
                Some(StringSimilarity.jaccard(p.split(' ').toSet, q.split(' ').toSet))
              case _ => None
            (acronym ++ names).maxOption
          case _ => None
    raw match
      case Some(Some(v)) => Some(v)
      case Some(None) =>
        // Both venue IDs are known but nothing comparable is: v1 wrote 0, v2 leaves it absent.
        if ev.emptySetsAreMissing then
          notes += s"guard:${F.VenueCompatibility}"
          None
        else Some(0.0)
      case None => None

  // ---- researcher identity ----

  private def givenNameSimilarity(a: IndexedSeq[String], b: IndexedSeq[String]): Option[Double] =
    val ga = a.dropRight(1)
    val gb = b.dropRight(1)
    if ga.isEmpty || gb.isEmpty then None
    else
      val initialsOnly = ga.forall(_.length == 1) || gb.forall(_.length == 1)
      if initialsOnly then
        val ia = ga.map(_.head)
        val ib = gb.map(_.head)
        val (shorter, longer) = if ia.length <= ib.length then (ia, ib) else (ib, ia)
        Some(if longer.startsWith(shorter) then 0.75 else 0.0)
      else Some(StringSimilarity.jaroWinkler(ga.mkString(" "), gb.mkString(" ")))

  private def nameSimilarity(a: IndexedSeq[String], b: IndexedSeq[String]): Double =
    math.max(
      StringSimilarity.jaroWinkler(a.mkString(" "), b.mkString(" ")),
      StringSimilarity.jaroWinkler(a.sorted.mkString(" "), b.sorted.mkString(" "))
    )

  private def authorOrder(a: MentionSide, b: MentionSide): Option[Double] =
    for
      ta <- a.teamSize
      tb <- b.teamSize
    yield
      def rel(pos: Int, size: Int): Double = if size <= 1 then 0.0 else pos.toDouble / (size - 1)
      val bothFirst = a.position == 0 && b.position == 0
      val bothLast = ta > 1 && tb > 1 && a.position == ta - 1 && b.position == tb - 1
      if bothFirst || bothLast then 1.0
      else 1.0 - math.abs(rel(a.position, ta) - rel(b.position, tb))

  private def researcher(
      p: PairInputs,
      b: collection.mutable.Builder[(String, Double), Map[String, Double]],
      notes: Notes
  ): Unit =
    val l = side.mention(p.left)
    val r = side.mention(p.right)
    val tokens = for
      x <- l
      y <- r
      if x.nameTokens.nonEmpty && y.nameTokens.nonEmpty
    yield (x.nameTokens, y.nameTokens)

    tokens match
      case Some((ta, tb)) =>
        givenNameSimilarity(ta, tb).foreach(v => b += F.GivenNameSimilarity -> v)
        b += F.NameSimilarity -> nameSimilarity(ta, tb)
        val swapped = ta != tb && ta.sorted == tb.sorted
        b += F.NameOrderSwapped -> (if swapped then 1.0 else 0.0)
      case None =>
        // The candidate's token Jaccard is a fallback for a missing source record only: when a
        // source record exists and its name has no tokens, hadoop's value is a Jaccard of an
        // empty set (0), which v2 reads as missing.
        val knownEmpty = Seq(l, r).flatten.exists(_.nameTokens.isEmpty)
        p.numeric.get(C.NameTokenJaccard).foreach { v =>
          if ev.emptySetsAreMissing && knownEmpty then notes += s"guard:${F.NameSimilarity}"
          else b += F.NameSimilarity -> v
        }

    // Surname and initials: the candidate's categorical values; for a bare pair, compare sides.
    val surname = p.agreement(C.Surname).orElse(tokens.map((ta, tb) => ta.last == tb.last))
    flag(surname).foreach(v => b += F.SurnameMatch -> v)
    val initials =
      p.agreement(C.Initials).orElse(tokens.map((ta, tb) => ta.map(_.head) == tb.map(_.head)))
    flag(initials).foreach(v => b += F.InitialsAgreement -> v)

    val orcid = p.agreement(C.Orcid).orElse {
      for
        x <- l
        y <- r
        ox <- x.orcid
        oy <- y.orcid
      yield ox == oy
    }
    flag(orcid).foreach(v => b += F.OrcidAgreement -> v)

    val solo = l.exists(_.teamSize.contains(1)) || r.exists(_.teamSize.contains(1))
    // v2: a work whose other authors carry no surname gives hadoop an empty coauthor set.
    val noPeers = l.exists(_.peerSurnames.contains(0)) || r.exists(_.peerSurnames.contains(0))
    if !solo && l.isDefined && r.isDefined then
      p.numeric.get(C.PeerSurnameJaccard).foreach { v =>
        if ev.emptySetsAreMissing && noPeers then notes += s"guard:${F.CoauthorOverlap}"
        else
          val cap = policy.featureCaps.getOrElse(F.CoauthorOverlap, 1.0)
          b += F.CoauthorOverlap -> math.min(v, cap)
      }

    // Present only when both mentions carry an affiliation (an empty set is missing, since v1).
    if l.exists(_.hasAffiliations) && r.exists(_.hasAffiliations) then
      p.numeric.get(C.AffiliationTokenJaccard).foreach(v => b += F.AffiliationCompatibility -> v)

    for
      x <- l
      y <- r
      v <- authorOrder(x, y)
    do b += F.AuthorOrderCompatibility -> v

    val gap = p.numeric.get(C.YearGap).orElse {
      for
        x <- l.flatMap(_.year)
        y <- r.flatMap(_.year)
      yield math.abs(x - y).toDouble
    }
    yearFeatures(gap, policy.yearProximityScale.researcher, b)

    venueCompatibility(l.flatMap(_.venueId), r.flatMap(_.venueId), notes)
      .foreach(v => b += F.VenueCompatibility -> v)

    if !p.sameSource then
      CandidateFields.SourceScoped.foreach { k =>
        if p.categorical.get(k).exists(v => v == C.Agree || v == C.Disagree) &&
          p.comparableAgreement(k, ev.crossSourceKeysNotComparable).isEmpty
        then notes += s"not-comparable:$k"
      }

    // Source author keys are comparable only within one source.
    (p.left.source, p.right.source) match
      case (SourceType.OpenAlex, SourceType.OpenAlex) =>
        val disagree = p.agreement(C.SourceAuthorKey).orElse {
          for
            x <- l.flatMap(_.sourceAuthorKey)
            y <- r.flatMap(_.sourceAuthorKey)
          yield x == y
        }
        disagree.foreach(agree => b += F.OpenAlexAuthorIdDisagree -> (if agree then 0.0 else 1.0))
      case (SourceType.Dblp, SourceType.Dblp) =>
        val agree = p.agreement(C.SourceAuthorKey).orElse {
          for
            x <- l.flatMap(_.sourceAuthorKey)
            y <- r.flatMap(_.sourceAuthorKey)
          yield x == y
        }
        flag(agree).foreach(v => b += F.DblpPersonKeyAgreement -> v)
        val suffixes = for
          x <- l.flatMap(_.homonymSuffix)
          y <- r.flatMap(_.homonymSuffix)
        yield x != y
        val suffixConflict = suffixes.getOrElse(p.agreement(C.HomonymSuffix).contains(false))
        b += F.HomonymSuffixConflict -> (if suffixConflict then 1.0 else 0.0)
        val bothSuffixed =
          l.exists(_.homonymSuffix.isDefined) && r.exists(_.homonymSuffix.isDefined)
        b += F.DblpPersonKeySuffixed -> (if bothSuffixed then 1.0 else 0.0)
      case _ => ()

    val homonymKeys = Seq(l, r).flatten.flatMap(_.dblpPersonKeysForName)
    if homonymKeys.nonEmpty then b += F.NameAmbiguity -> (if homonymKeys.max > 1 then 1.0 else 0.0)

  // ---- works ----

  private def work(
      p: PairInputs,
      b: collection.mutable.Builder[(String, Double), Map[String, Double]],
      notes: Notes
  ): Unit =
    val l = side.work(p.left)
    val r = side.work(p.right)
    for
      x <- l
      y <- r
    do
      val ta = x.normalizedTitle.take(256)
      val tb = y.normalizedTitle.take(256)
      b += F.TitleSimilarity -> StringSimilarity.levenshteinSimilarity(ta, tb)
      b += F.TitleExact -> (if x.normalizedTitle == y.normalizedTitle then 1.0 else 0.0)
    p.numeric.get(C.TitleTokenJaccard).foreach(v => b += F.TitleTokenJaccard -> v)

    val authors = for
      x <- l
      y <- r
      if x.authorSurnames.nonEmpty && y.authorSurnames.nonEmpty
    yield (x.authorSurnames, y.authorSurnames)
    authors.foreach { (sa, sb) =>
      val overlap = p.numeric
        .get(C.AuthorSurnameJaccard)
        .getOrElse(StringSimilarity.jaccard(sa.toSet, sb.toSet))
      b += F.AuthorOverlap -> overlap
      b += F.AuthorSequenceSimilarity -> StringSimilarity.lcsRatio(sa, sb)
    }

    val doi = p.agreement(C.Doi).orElse {
      for
        x <- l.flatMap(_.doi)
        y <- r.flatMap(_.doi)
      yield x == y
    }
    flag(doi).foreach(v => b += F.DoiAgreement -> v)
    val arxiv = p.agreement(C.Arxiv).orElse {
      for
        x <- l.flatMap(_.arxivId)
        y <- r.flatMap(_.arxivId)
      yield x == y
    }
    flag(arxiv).foreach(v => b += F.ArxivAgreement -> v)

    val citations = for
      x <- l
      y <- r
      if x.citationNeighbours.nonEmpty && y.citationNeighbours.nonEmpty
    yield StringSimilarity.jaccard(x.citationNeighbours, y.citationNeighbours)
    citations match
      case Some(v) =>
        b += F.CitationOverlap -> v
        b += F.CitationEvidenceAvailable -> 1.0
      case None =>
        b += F.CitationEvidenceAvailable -> 0.0

    val gap = p.numeric.get(C.YearGap).orElse {
      for
        x <- l.flatMap(_.year)
        y <- r.flatMap(_.year)
      yield math.abs(x - y).toDouble
    }
    yearFeatures(gap, policy.yearProximityScale.work, b)

    venueCompatibility(l.flatMap(_.venueId), r.flatMap(_.venueId), notes)
      .foreach(v => b += F.VenueCompatibility -> v)

    // v2: repository / landing-page URLs, supporting only.
    if ev.repositoryUrlSupporting then
      for
        x <- l
        y <- r
        if x.repositoryUrls.nonEmpty && y.repositoryUrls.nonEmpty
      do
        val shared = x.repositoryUrls.exists(y.repositoryUrls)
        b += F.RepositoryUrlAgreement -> (if shared then 1.0 else 0.0)

    // v2: one arXiv DOI against a different, non-arXiv DOI.
    for
      x <- l
      y <- r
      dx <- x.doi
      dy <- y.doi
    do
      val prefix = policy.deterministic.arxivDoiPrefix
      val ax = dx.startsWith(prefix)
      val ay = dy.startsWith(prefix)
      b += F.PreprintVersion -> (if ax != ay then 1.0 else 0.0)
