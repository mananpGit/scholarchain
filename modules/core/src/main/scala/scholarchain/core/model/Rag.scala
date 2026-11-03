package scholarchain.core.model

import scholarchain.core.CoreError
import scholarchain.core.ids.*
import scholarchain.core.validation.Checks
import scholarchain.core.wire.{RecordContract, SchemaVersions}
import upickle.default.ReadWriter

/** One verifiable fact used to ground an answer.
  *
  * `evidenceId` = [[StableIds.evidenceId]] of `(evidenceType, sourceRecordIds, statement)`.
  * `sourceRecordIds` are the stable IDs of the records the fact comes from (non-empty, distinct).
  * `path` is the node sequence for `graph-path` evidence (at least two nodes) and empty
  * otherwise. `score` is a relevance score in [0, 1]. `provenance` is that of the batch output the
  * evidence was read from.
  *
  * `workId` and `chunkId` name the work and the text chunk the evidence is about; when present
  * each must also be listed in `sourceRecordIds`, so the evidence ID covers them without a new
  * formula. `text-passage` evidence must name its chunk. `sourceUri` is an optional absolute
  * URI locating the source (a locator, not identity, so it is not hashed).
  */
final case class EvidenceItem(
    schemaVersion: Int,
    evidenceId: EvidenceId,
    evidenceType: EvidenceType,
    workId: Option[WorkId],
    sourceUri: Option[String],
    chunkId: Option[ChunkId],
    sourceRecordIds: Seq[StableRef],
    statement: String,
    path: Seq[StableRef],
    score: Double,
    provenance: Provenance
) derives ReadWriter

object EvidenceItem:
  private def rules(r: EvidenceItem): List[CoreError] =
    val pathRule =
      if r.evidenceType == EvidenceType.GraphPath then Checks.atLeast("path.size", r.path.size, 2)
      else if r.path.nonEmpty then
        List(CoreError.InvalidField("path", "only graph-path evidence has a path"))
      else Nil
    val sources = r.sourceRecordIds.map(_.value).toSet
    def listed(field: String, id: Option[String]): List[CoreError] =
      id.filterNot(sources).toList.map { v =>
        CoreError.InvalidField(field, s"$v must also be listed in sourceRecordIds")
      }
    val chunkRule =
      if r.evidenceType == EvidenceType.TextPassage && r.chunkId.isEmpty then
        List(CoreError.InvalidField("chunkId", "text-passage evidence must name its chunk"))
      else Nil
    Checks.nonEmpty("sourceRecordIds", r.sourceRecordIds) ++
      Checks.distinct("sourceRecordIds", r.sourceRecordIds.map(_.value)) ++
      listed("workId", r.workId.map(_.value)) ++ listed("chunkId", r.chunkId.map(_.value)) ++
      chunkRule ++ r.sourceUri.toList.flatMap(Checks.uri("sourceUri", _)) ++
      Checks.nonBlank("statement", r.statement) ++ Checks.wellFormed("statement", r.statement) ++
      pathRule ++
      Checks.confidence("score", r.score) ++
      Checks.sameId(
        "evidenceId",
        StableIds.evidenceId(r.evidenceType, r.sourceRecordIds, r.statement).value,
        r.evidenceId.value
      ) ++
      Rules.provenance(r.provenance, r)

  given contract: RecordContract[EvidenceItem] =
    RecordContract.of[EvidenceItem]("EvidenceItem", SchemaVersions.EvidenceItem, provenance = true)(
      _.schemaVersion
    )(rules)

/** The evidence retrieved for one question. Runtime record (no provenance of its own; each item
  * carries the provenance of its source). `bundleId` = [[StableIds.bundleId]].
  */
final case class EvidenceBundle(
    schemaVersion: Int,
    bundleId: BundleId,
    question: String,
    items: Seq[EvidenceItem]
) derives ReadWriter

object EvidenceBundle:
  private def rules(r: EvidenceBundle): List[CoreError] =
    Checks.nonBlank("question", r.question) ++ Checks.wellFormed("question", r.question) ++
      Checks.distinct("items.evidenceId", r.items.map(_.evidenceId.value)) ++
      r.items.toList.flatMap(EvidenceItem.contract.validate) ++
      Checks.sameId(
        "bundleId",
        StableIds.bundleId(r.question, r.items.map(_.evidenceId)).value,
        r.bundleId.value
      )

  given contract: RecordContract[EvidenceBundle] =
    RecordContract.of[EvidenceBundle](
      "EvidenceBundle",
      SchemaVersions.EvidenceBundle,
      provenance = false
    )(_.schemaVersion)(rules)

/** One step of a query plan. Versioned by [[QueryPlan]]. `rank-by-metric` requires `metric`;
  * `limit` must be positive when present.
  */
final case class QueryStep(
    operation: QueryOperation,
    targetIds: Seq[StableRef],
    window: Option[TimeWindow],
    metric: Option[CollaborationMetric],
    limit: Option[Int]
) derives ReadWriter

/** A structured plan for answering one question. Runtime record. */
final case class QueryPlan(schemaVersion: Int, question: String, steps: Seq[QueryStep])
    derives ReadWriter

object QueryPlan:
  private def stepRules(s: QueryStep): List[CoreError] =
    s.window.toList.flatMap(TimeWindow.check) ++
      s.limit.toList.flatMap(Checks.atLeast("steps.limit", _, 1)) ++
      (if s.operation == QueryOperation.RankByMetric && s.metric.isEmpty then
         List(CoreError.InvalidField("steps.metric", "rank-by-metric requires a metric"))
       else Nil)

  private def rules(r: QueryPlan): List[CoreError] =
    Checks.nonBlank("question", r.question) ++ Checks.wellFormed("question", r.question) ++
      Checks.nonEmpty("steps", r.steps) ++
      r.steps.toList.flatMap(stepRules)

  given contract: RecordContract[QueryPlan] =
    RecordContract.of[QueryPlan]("QueryPlan", SchemaVersions.QueryPlan, provenance = false)(
      _.schemaVersion
    )(rules)

/** One claim in an answer with its verification result.
  *
  * `claimId` = [[StableIds.claimId]] of `(text, evidenceIds)`. `confidence` is in [0, 1].
  * `uncertainty`, when present, is a non-blank statement of what the evidence leaves open.
  * Every status except `UNSUPPORTED` must cite at least one evidence ID.
  */
final case class AnswerClaim(
    schemaVersion: Int,
    claimId: ClaimId,
    text: String,
    evidenceIds: Seq[EvidenceId],
    verificationStatus: VerificationStatus,
    confidence: Double,
    uncertainty: Option[String]
) derives ReadWriter

object AnswerClaim:
  /** Builds a current-version claim with its ID computed from `text` and `evidenceIds`. */
  def create(
      text: String,
      evidenceIds: Seq[EvidenceId],
      verificationStatus: VerificationStatus,
      confidence: Double,
      uncertainty: Option[String]
  ): Either[List[CoreError], AnswerClaim] =
    val c = AnswerClaim(
      SchemaVersions.AnswerClaim.current,
      StableIds.claimId(text, evidenceIds),
      text,
      evidenceIds,
      verificationStatus,
      confidence,
      uncertainty
    )
    contract.validate(c) match
      case Nil => Right(c)
      case errors => Left(errors)

  private def rules(r: AnswerClaim): List[CoreError] =
    Checks.nonBlank("text", r.text) ++ Checks.wellFormed("text", r.text) ++
      Checks.confidence("confidence", r.confidence) ++
      Checks.distinct("evidenceIds", r.evidenceIds.map(_.value)) ++
      (if r.verificationStatus.requiresEvidence && r.evidenceIds.isEmpty then
         List(
           CoreError.InvalidField(
             "evidenceIds",
             s"a ${r.verificationStatus.wire} claim must cite evidence"
           )
         )
       else Nil) ++
      r.uncertainty.toList.flatMap(Checks.nonBlank("uncertainty", _)) ++
      Checks.sameId("claimId", StableIds.claimId(r.text, r.evidenceIds).value, r.claimId.value)

  given contract: RecordContract[AnswerClaim] =
    RecordContract.of[AnswerClaim]("AnswerClaim", SchemaVersions.AnswerClaim, provenance = false)(
      _.schemaVersion
    )(rules)

/** A grounded answer: the plan, the evidence bundle, and the verified claims.
  *
  * Every evidence ID cited by a claim must be in `bundle`, and `plan` and `bundle` must be for
  * the same `question`. Whether unsupported claims may appear at all is rag policy, not core.
  */
final case class AnswerResponse(
    schemaVersion: Int,
    question: String,
    answer: String,
    modelId: String,
    plan: QueryPlan,
    bundle: EvidenceBundle,
    claims: Seq[AnswerClaim]
) derives ReadWriter

object AnswerResponse:
  private def rules(r: AnswerResponse): List[CoreError] =
    val bundleIds = r.bundle.items.map(_.evidenceId.value).toSet
    val dangling = r.claims.flatMap(_.evidenceIds.map(_.value)).filterNot(bundleIds).distinct
    Checks.nonBlank("question", r.question) ++ Checks.wellFormed("question", r.question) ++
      Checks.nonBlank("answer", r.answer) ++
      Checks.nonBlank("modelId", r.modelId) ++
      Checks.distinct("claims.claimId", r.claims.map(_.claimId.value)) ++
      (if r.plan.question != r.question then
         List(CoreError.InvalidField("plan.question", "must equal question"))
       else Nil) ++
      (if r.bundle.question != r.question then
         List(CoreError.InvalidField("bundle.question", "must equal question"))
       else Nil) ++
      (if dangling.nonEmpty then
         List(
           CoreError.InvalidField(
             "claims.evidenceIds",
             s"cites evidence not in the bundle: ${dangling.sorted.mkString(", ")}"
           )
         )
       else Nil) ++
      QueryPlan.contract.validate(r.plan) ++ EvidenceBundle.contract.validate(r.bundle) ++
      r.claims.toList.flatMap(AnswerClaim.contract.validate)

  given contract: RecordContract[AnswerResponse] =
    RecordContract.of[AnswerResponse](
      "AnswerResponse",
      SchemaVersions.AnswerResponse,
      provenance = false
    )(_.schemaVersion)(rules)
