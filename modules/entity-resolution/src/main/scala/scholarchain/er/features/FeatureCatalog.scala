package scholarchain.er.features

/** Which resolution a scoring feature applies to. */
enum FeatureScope:
  case Researcher, Work, Both

/** One scoring feature: a stable name, its scope, and a written definition.
  *
  * Names are owned by entity resolution (feature set `er-scoring-features-v1`). They are distinct
  * from the `MatchCandidate` field names of `hadoop-candidate-features-v1`, which hadoop computes
  * and core names; where a scoring feature reuses a candidate value the definition says so.
  * Every feature is in `[0, 1]` unless stated. A feature that cannot be computed is absent from
  * the vector (never 0), so missing evidence is never read as negative evidence.
  */
final case class FeatureDef(name: String, scope: FeatureScope, definition: String)

object FeatureCatalog:
  val SetVersion: String = "er-scoring-features-v2"

  val GivenNameSimilarity = "given_name_similarity"
  val SurnameMatch = "surname_match"
  val NameSimilarity = "name_similarity"
  val NameOrderSwapped = "name_order_swapped"
  val InitialsAgreement = "initials_agreement"
  val CoauthorOverlap = "coauthor_overlap"
  val AffiliationCompatibility = "affiliation_compatibility"
  val AuthorOrderCompatibility = "author_order_compatibility"
  val OrcidAgreement = "orcid_agreement"
  val OpenAlexAuthorIdDisagree = "openalex_author_id_disagree"
  val DblpPersonKeyAgreement = "dblp_person_key_agreement"
  val HomonymSuffixConflict = "homonym_suffix_conflict"
  val DblpPersonKeySuffixed = "dblp_person_key_suffixed"
  val NameAmbiguity = "name_ambiguity"
  val TitleSimilarity = "title_similarity"
  val TitleTokenJaccard = "title_token_jaccard"
  val TitleExact = "title_exact"
  val AuthorOverlap = "author_overlap"
  val AuthorSequenceSimilarity = "author_sequence_similarity"
  val DoiAgreement = "doi_agreement"
  val ArxivAgreement = "arxiv_agreement"
  val CitationOverlap = "citation_overlap"
  val CitationEvidenceAvailable = "citation_evidence_available"
  val YearProximity = "year_proximity"
  val YearGap = "year_gap"
  val YearMissing = "year_missing"
  val VenueCompatibility = "venue_compatibility"
  val SourceReliability = "source_reliability"
  val SameSource = "same_source"
  val Score = "score"
  val MergedCandidateCount = "merged_candidate_count"
  val RepositoryUrlAgreement = "repository_url_agreement"
  val PreprintVersion = "preprint_version"

  val all: Seq[FeatureDef] = Seq(
    FeatureDef(
      GivenNameSimilarity,
      FeatureScope.Researcher,
      "Jaro-Winkler similarity of the given-name parts (every token of core Normalization.personName " +
        "except the last token and digit-only homonym suffixes). If either given part is only " +
        "initials: 0.75 when the initials are compatible (one initial sequence is a prefix of the " +
        "other), else 0. Absent when either side has no given-name token or no source name."
    ),
    FeatureDef(
      SurnameMatch,
      FeatureScope.Researcher,
      "1 when the MatchCandidate categorical `surname` is agree, 0 when disagree, absent when missing."
    ),
    FeatureDef(
      NameSimilarity,
      FeatureScope.Researcher,
      "Order-insensitive full-name similarity: max of Jaro-Winkler on the normalized names and on " +
        "their tokens sorted, homonym suffixes removed. Falls back to the candidate " +
        "`name_token_jaccard` only when a source mention record is unavailable; absent when a " +
        "source record exists but its name has no letters (v2: an empty token set is missing, " +
        "not 0)."
    ),
    FeatureDef(
      NameOrderSwapped,
      FeatureScope.Researcher,
      "1 when both names have the same token multiset in a different order (for example family " +
        "name first), else 0. Informational; weight 0."
    ),
    FeatureDef(
      InitialsAgreement,
      FeatureScope.Researcher,
      "1 when the MatchCandidate categorical `initials` is agree, 0 when disagree, absent when missing."
    ),
    FeatureDef(
      CoauthorOverlap,
      FeatureScope.Researcher,
      "MatchCandidate `peer_surname_jaccard` (Jaccard of coauthor surnames), capped by policy " +
        "featureCaps. Absent when either mention is the only author of its work, or (v2) when " +
        "either work has no coauthor with a surname in the source records, because hadoop " +
        "writes 0 for an empty set."
    ),
    FeatureDef(
      AffiliationCompatibility,
      FeatureScope.Researcher,
      "MatchCandidate `affiliation_token_jaccard`, present only when both mentions carry at least " +
        "one raw affiliation (DBLP mentions usually carry none)."
    ),
    FeatureDef(
      AuthorOrderCompatibility,
      FeatureScope.Researcher,
      "1 when both mentions are first authors, or both are last authors of multi-author works, " +
        "else 1 - |relative position difference| where relative position = position / " +
        "(team size - 1). Absent when a team size is unknown."
    ),
    FeatureDef(
      OrcidAgreement,
      FeatureScope.Researcher,
      "1 when the candidate categorical `orcid` is agree, 0 when disagree, absent when missing. " +
        "ORCID is authoritative: agree decides ACCEPTED and disagree blocks a merge (exact-id path)."
    ),
    FeatureDef(
      OpenAlexAuthorIdDisagree,
      FeatureScope.Researcher,
      "1 when both mentions come from OpenAlex and their OpenAlex author IDs (candidate " +
        "`source_author_key`) differ, else 0. OpenAlex author IDs are not authoritative: " +
        "disagreement lowers the score but does not block."
    ),
    FeatureDef(
      DblpPersonKeyAgreement,
      FeatureScope.Researcher,
      "For dblp+dblp pairs only: 1 when the DBLP person key (candidate `source_author_key`, the " +
        "curated DBLP author name with homonym suffix) agrees, 0 when it differs. Absent for other " +
        "source pairs, because a DBLP name and an OpenAlex author ID are not comparable."
    ),
    FeatureDef(
      HomonymSuffixConflict,
      FeatureScope.Researcher,
      "For dblp+dblp pairs: 1 when both mentions carry a DBLP homonym suffix and the suffixes differ " +
        "(DBLP has curated them as different persons), else 0."
    ),
    FeatureDef(
      DblpPersonKeySuffixed,
      FeatureScope.Researcher,
      "For dblp+dblp pairs: 1 when both mentions carry a DBLP homonym suffix (a person DBLP has " +
        "explicitly disambiguated), else 0."
    ),
    FeatureDef(
      NameAmbiguity,
      FeatureScope.Researcher,
      "1 when the name (homonym suffix removed) of either DBLP mention maps to more than one " +
        "distinct DBLP person key in the loaded corpus (DBLP has curated homonyms for it, so an " +
        "unsuffixed key may pool several people), else 0. Absent when neither side is a DBLP mention."
    ),
    FeatureDef(
      TitleSimilarity,
      FeatureScope.Work,
      "1 - Levenshtein distance / max length over the core-normalized titles " +
        "(WorkRecord.normalizedTitle), each truncated to 256 characters. Absent without both titles."
    ),
    FeatureDef(
      TitleTokenJaccard,
      FeatureScope.Work,
      "MatchCandidate `title_token_jaccard` (hadoop), passed through."
    ),
    FeatureDef(
      TitleExact,
      FeatureScope.Work,
      "1 when the core-normalized titles are equal, else 0."
    ),
    FeatureDef(
      AuthorOverlap,
      FeatureScope.Work,
      "MatchCandidate `author_surname_jaccard`. Absent when either work has no author mentions."
    ),
    FeatureDef(
      AuthorSequenceSimilarity,
      FeatureScope.Work,
      "Longest common subsequence of the two ordered author-surname lists divided by the longer " +
        "list. Absent when either work has no author mentions."
    ),
    FeatureDef(
      DoiAgreement,
      FeatureScope.Work,
      "1 when the candidate categorical `doi` is agree, 0 when disagree, absent when missing. DOI " +
        "is authoritative."
    ),
    FeatureDef(
      ArxivAgreement,
      FeatureScope.Work,
      "1 when the candidate categorical `arxiv` is agree, 0 when disagree, absent when missing. " +
        "arXiv ID is authoritative."
    ),
    FeatureDef(
      CitationOverlap,
      FeatureScope.Work,
      "Jaccard of the two works' citation neighbourhoods (cited work IDs from WorkRecord.citedWorkIds " +
        "plus CITES edges, and citing work IDs). Absent unless both neighbourhoods are non-empty: a " +
        "missing join (for example OpenAlex-anchored citation IDs that do not join DOI-anchored work " +
        "IDs) is absent evidence, never negative evidence."
    ),
    FeatureDef(
      CitationEvidenceAvailable,
      FeatureScope.Work,
      "1 when citation_overlap is present, else 0. Informational; weight 0."
    ),
    FeatureDef(
      YearProximity,
      FeatureScope.Both,
      "max(0, 1 - |year gap| / scale), scale from policy yearProximityScale (researcher 20, work 3). " +
        "Absent when either year is missing; no year is ever guessed."
    ),
    FeatureDef(
      YearGap,
      FeatureScope.Both,
      "|year difference| in years (not in [0, 1]); absent when either year is missing."
    ),
    FeatureDef(
      YearMissing,
      FeatureScope.Both,
      "1 when either side has no publication year, else 0. Informational; weight 0."
    ),
    FeatureDef(
      VenueCompatibility,
      FeatureScope.Both,
      "1 when both works have the same venue ID; otherwise the token Jaccard of the core " +
        "title-normalized venue names, or 1 when the acronyms are equal. Absent when either venue " +
        "is unknown, or (v2) when neither the names nor the acronyms of both venues are known. " +
        "For researchers it compares the venues of the two mentions' works."
    ),
    FeatureDef(
      SourceReliability,
      FeatureScope.Both,
      "The lower of the two sources' prior reliability (policy sourceReliability table)."
    ),
    FeatureDef(
      SameSource,
      FeatureScope.Both,
      "1 when both records come from the same source, else 0. Informational; weight 0."
    ),
    FeatureDef(
      Score,
      FeatureScope.Both,
      "The policy score: logistic(bias + sum of weight * (value - pivot) over present weighted " +
        "features)."
    ),
    FeatureDef(
      MergedCandidateCount,
      FeatureScope.Work,
      "Number of MatchCandidates merged into one decision because several source records share one " +
        "DOI-anchored work ID. Present only when greater than 1."
    ),
    FeatureDef(
      RepositoryUrlAgreement,
      FeatureScope.Work,
      "v2. 1 when the two works share a repository or landing-page URL (DBLP `ee`, OpenAlex " +
        "landing page, Crossref URL, each under core Normalization.urlIdentifier with type " +
        "repository-url; doi.org and arxiv.org links are DOIs and arXiv IDs, not URLs), 0 when " +
        "both have such URLs and none is shared, absent otherwise. Supporting evidence only: its " +
        "pivot is 0, so a disagreement adds nothing to the score and is never a conflict."
    ),
    FeatureDef(
      PreprintVersion,
      FeatureScope.Work,
      "v2. 1 when one work's DOI is an arXiv DOI (10.48550/arxiv.) and the other's is a " +
        "different, non-arXiv DOI, else 0; absent unless both works carry a DOI. Informational; " +
        "weight 0. Read by the preprint-version rule."
    )
  )

  val names: Set[String] = all.map(_.name).toSet

  def definition(name: String): Option[FeatureDef] = all.find(_.name == name)
