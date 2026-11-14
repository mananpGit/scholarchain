package scholarchain.er.policy

import scholarchain.core.ids.Normalization
import scholarchain.core.model.{IdentifierType, MatchEntityKind}

/** How much an external identifier is trusted. */
enum IdentifierAuthority(val wire: String):
  /** Registry-issued and curated: agreement decides a match, disagreement blocks a merge. */
  case Authoritative extends IdentifierAuthority("authoritative")

  /** Algorithmically assigned by one aggregator: agreement decides a match when nothing
    * authoritative disagrees; disagreement only lowers the score (it does not block).
    */
  case Secondary extends IdentifierAuthority("secondary")

  /** Supporting evidence only: never decides, never blocks. */
  case Supporting extends IdentifierAuthority("supporting")

/** One exact-identifier rule.
  *
  * @param normalization
  *   the core rule used to compare values, or `None` when core has no rule yet (the identifier is
  *   then inactive: it is never compared, because a local copy of normalisation is not allowed).
  */
final case class IdentifierRule(
    name: String,
    identifierType: Option[IdentifierType],
    entityKind: MatchEntityKind,
    authority: IdentifierAuthority,
    agreement: String,
    disagreement: String,
    normalization: Option[String => Either[?, String]]
):
  def active: Boolean = normalization.isDefined

  /** Whether two raw values denote the same identifier under core normalisation. `None` if the
    * rule is inactive or either value does not normalise.
    */
  def sameValue(a: String, b: String): Option[Boolean] =
    normalization.flatMap { n =>
      for
        x <- n(a).toOption
        y <- n(b).toOption
      yield x == y
    }

/** Exact-identifier matching policy of er-policy-v2 (owned by entity resolution; normalisation
  * itself is core's `Normalization.identifier`). Every core `IdentifierType` that applies to works
  * or researchers has a rule; ROR (institutions) is not resolved by this stage.
  */
object IdentifierPolicy:
  private def core(t: IdentifierType): Option[String => Either[?, String]] =
    Some((raw: String) => Normalization.identifier(t, raw))

  val rules: Seq[IdentifierRule] = Seq(
    IdentifierRule(
      "doi",
      Some(IdentifierType.Doi),
      MatchEntityKind.Work,
      IdentifierAuthority.Authoritative,
      "ACCEPTED (exact-id), unless another authoritative work identifier disagrees (CONFLICT)",
      "blocks the merge: REJECTED, or CONFLICT when title, year, and authors otherwise match " +
        "(likely a preprint and published version pair)",
      core(IdentifierType.Doi)
    ),
    IdentifierRule(
      "arxiv",
      Some(IdentifierType.Arxiv),
      MatchEntityKind.Work,
      IdentifierAuthority.Authoritative,
      "ACCEPTED (exact-id); version suffixes are dropped by core, so all versions agree",
      "blocks the merge, as for DOI",
      core(IdentifierType.Arxiv)
    ),
    IdentifierRule(
      "openalex-work",
      Some(IdentifierType.OpenAlex),
      MatchEntityKind.Work,
      IdentifierAuthority.Secondary,
      "supports a match; the same OpenAlex work record",
      "non-blocking: OpenAlex keeps duplicate works per DOI, so two OpenAlex work IDs under one DOI " +
        "are recorded as aliases and the DOI decides (J04b conflict kind A)",
      core(IdentifierType.OpenAlex)
    ),
    IdentifierRule(
      "semanticscholar-work",
      Some(IdentifierType.SemanticScholar),
      MatchEntityKind.Work,
      IdentifierAuthority.Supporting,
      "supporting only",
      "non-blocking: a paper's 40-hex ID and its corpus ID are two spellings core cannot unify",
      core(IdentifierType.SemanticScholar)
    ),
    IdentifierRule(
      "repository-url",
      Some(IdentifierType.RepositoryUrl),
      MatchEntityKind.Work,
      IdentifierAuthority.Supporting,
      "supporting only (er-policy-v2): adds repository_url_agreement = 1 to the work score; " +
        "never decides a match on its own. Values are DBLP ee, OpenAlex landing-page, and " +
        "Crossref URLs under core Normalization.urlIdentifier; doi.org and arxiv.org links are " +
        "DOIs and arXiv IDs, not repository URLs",
      "never blocks and is never a CONFLICT: one work commonly has several legitimate landing " +
        "pages (publisher, repository, mirror), so a disagreement is recorded as " +
        "repository_url_agreement = 0, which adds nothing to the score (pivot 0)",
      core(IdentifierType.RepositoryUrl)
    ),
    IdentifierRule(
      "orcid",
      Some(IdentifierType.Orcid),
      MatchEntityKind.Researcher,
      IdentifierAuthority.Authoritative,
      "ACCEPTED (exact-id), unless a DBLP homonym suffix disagrees (CONFLICT) or the two mentions " +
        "are on one source work record (REJECTED by the v2 same-record rule; counted as an " +
        "identifier anomaly); resolved from the J04b index and the source records before blocking",
      "blocks the merge: REJECTED, or CONFLICT when the DBLP person key agrees; clusters with " +
        "different ORCIDs are never merged (v2 cannot-link)",
      core(IdentifierType.Orcid)
    ),
    IdentifierRule(
      "openalex-author",
      Some(IdentifierType.OpenAlex),
      MatchEntityKind.Researcher,
      IdentifierAuthority.Secondary,
      "ACCEPTED (exact-id) when no ORCID disagrees",
      "non-blocking alone (lowers the score); when the mentions share an ORCID the pair is a " +
        "CONFLICT routed to review, not merged (J04b conflict kind B)",
      core(IdentifierType.OpenAlex)
    ),
    IdentifierRule(
      "semanticscholar-author",
      Some(IdentifierType.SemanticScholar),
      MatchEntityKind.Researcher,
      IdentifierAuthority.Supporting,
      "supporting only",
      "non-blocking",
      core(IdentifierType.SemanticScholar)
    )
  )

  def rule(t: IdentifierType, kind: MatchEntityKind): Option[IdentifierRule] =
    rules.find(r => r.identifierType.contains(t) && r.entityKind == kind)

  def authority(t: IdentifierType, kind: MatchEntityKind): IdentifierAuthority =
    rule(t, kind).fold(IdentifierAuthority.Supporting)(_.authority)

  /** Whether a disagreement on `t` blocks a merge of two `kind` records. */
  def blocksMerge(t: IdentifierType, kind: MatchEntityKind): Boolean =
    authority(t, kind) == IdentifierAuthority.Authoritative

  /** Whether agreement on the shared identifier of an exact-identifier group decides ACCEPTED. */
  def decidesMatch(t: IdentifierType, kind: MatchEntityKind): Boolean =
    authority(t, kind) != IdentifierAuthority.Supporting
