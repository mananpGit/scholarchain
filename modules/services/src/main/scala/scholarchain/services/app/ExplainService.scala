package scholarchain.services.app

import scholarchain.rag.workflow.WorkflowResponse
import scholarchain.services.api.{ApiError, ErrorCode}

/** `GET /v1/explain/{queryId}` (`scholarchain-explain.v1`): how a query was answered, from audit
  * fields only.
  *
  * Included: the audited (hashed) query plan, the stages executed with their latencies, prompt
  * labels and SHA-256 digests, schema, verifier, claim-template and model versions, the bundle and
  * evidence IDs, score components (evidence scores and kinds, claim confidences and statuses),
  * token and attempt counters, and the verification counts.
  *
  * Never included: prompt text, the question or answer text (only their SHA-256 digests from the
  * audit), raw model output, reasoning or chain-of-thought (the workflow requests and stores
  * none), store text, names, claim text or verifier reasons.
  */
final class ExplainService(registry: JobRegistry):
  val SchemaVersion: String = "scholarchain-explain.v1"

  def explain(queryId: String): Either[ApiError, ujson.Obj] =
    if !IdGenerator.QueryIdShape.matches(queryId) then
      Left(ApiError(ErrorCode.InvalidId, "the query ID must have the shape qry_<32 hex>"))
    else
      registry.byQueryId(queryId) match
        case None =>
          Left(
            ApiError(
              ErrorCode.QueryNotFound,
              "no query with this ID is held by this service within the retention period"
            )
          )
        case Some(job) =>
          job.outcome match
            case None =>
              Left(
                ApiError(
                  ErrorCode.QueryNotFinished,
                  "the query has not finished; poll its job",
                  ujson.Obj("jobId" -> job.jobId, "state" -> job.state.wire),
                  Some(1)
                )
              )
            case Some(o) =>
              val response = o match
                case JobOutcome.Succeeded(r) => Some(r)
                case JobOutcome.Failed(_, r) => r
              val error = o match
                case JobOutcome.Failed(e, _) => ujson.Str(e.code.wire)
                case _ => ujson.Null
              Right(
                ujson.Obj(
                  "schemaVersion" -> SchemaVersion,
                  "queryId" -> job.queryId,
                  "jobId" -> job.jobId,
                  "jobState" -> job.state.wire,
                  "errorCode" -> error,
                  // Whether the workflow's create-once audit write succeeded (review m6), not
                  // merely whether a workflow response exists.
                  "auditAvailable" -> response.exists(_.auditWritten),
                  "workflowResponseAvailable" -> response.isDefined,
                  "workflow" -> response.fold[ujson.Value](ujson.Null)(ExplainService.of)
                )
              )

object ExplainService:
  /** The audit-only view of one workflow response. */
  def of(r: WorkflowResponse): ujson.Obj =
    val a = r.audit
    val aj = a.toJson
    val bundle = r.bundle
    ujson.Obj(
      "outcome" -> a.outcome,
      "abstentionReason" -> a.abstentionReason.fold[ujson.Value](ujson.Null)(ujson.Str(_)),
      "plan" -> aj("plan"),
      "stagesExecuted" -> ujson.Arr.from(
        a.stageLatencyMillis.map((n, ms) => ujson.Obj("stage" -> n, "latencyMillis" -> ms.toDouble))
      ),
      "versions" -> ujson.Obj(
        "responseSchema" -> r.schemaVersion,
        "auditSchema" -> a.schemaVersion,
        "modelId" -> a.modelId,
        "prompts" -> aj("prompts"),
        "schemaVersions" -> aj("schemaVersions")
      ),
      "evidence" -> ujson.Obj(
        "bundleId" -> aj("bundleId"),
        "evidenceIds" -> aj("evidenceIds"),
        "metricVersions" -> aj("metricVersions"),
        "graphRunIds" -> aj("graphRunIds")
      ),
      "scoreComponents" -> ujson.Obj(
        "evidence" -> ujson.Arr.from(bundle.toSeq.flatMap(_.all).map { e =>
          ujson.Obj(
            "evidenceId" -> e.evidenceId.value,
            "kind" -> e.kind.wire,
            "class" -> e.cls.wire,
            "score" -> e.score.fold[ujson.Value](ujson.Null)(ujson.Num(_)),
            "metricVersion" -> e.metricVersion
              .fold[ujson.Value](ujson.Null)(v => ujson.Num(v.toDouble))
          )
        }),
        "claims" -> ujson.Arr.from(r.claims.map { c =>
          ujson.Obj(
            "claimId" -> c.claim.claimId.value,
            "type" -> c.draft.claimType.wire,
            "verificationStatus" -> c.responseStatus.wire,
            "confidence" -> c.claim.confidence,
            "evidenceIds" -> ujson.Arr.from(c.claim.evidenceIds.map(e => ujson.Str(e.value)))
          )
        })
      ),
      "counters" -> ujson.Obj(
        "inputTokens" -> a.inputTokens.toDouble,
        "outputTokens" -> a.outputTokens.toDouble,
        "tokensProviderReported" -> a.tokensProviderReported,
        "attempts" -> aj("attempts"),
        "latencyMillis" -> a.latencyMillis.toDouble,
        "resolvedResearchers" -> a.resolvedResearcherIds.size,
        "evidenceItems" -> a.evidenceIds.size,
        "claims" -> r.claims.size
      ),
      "verification" -> ujson.Obj(
        "counts" -> aj("verification"),
        "auditWritten" -> r.auditWritten
      ),
      "audit" -> ujson.Obj(
        "createdAt" -> a.createdAt,
        "questionSha256" -> a.questionSha256,
        "answerSha256" -> a.answerSha256,
        "resolvedResearcherIds" -> aj("resolvedResearcherIds")
      )
    )
