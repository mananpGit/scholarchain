package scholarchain.core.model

import scholarchain.core.wire.RecordContract

/** Every versioned record contract defined in core. */
object RecordContracts:
  val all: Seq[RecordContract[?]] = Seq(
    Provenance.contract,
    WorkRecord.contract,
    AuthorMention.contract,
    CanonicalResearcher.contract,
    AuthorshipRecord.contract,
    MatchDecision.contract,
    PublicationTeam.contract,
    CoauthorPairCandidate.contract,
    CoauthorEdge.contract,
    ResearcherMetrics.contract,
    Venue.contract,
    Institution.contract,
    Topic.contract,
    GraphNode.contract,
    GraphEdge.contract,
    EvidenceItem.contract,
    EvidenceBundle.contract,
    QueryPlan.contract,
    AnswerClaim.contract,
    AnswerResponse.contract
  )
