package scholarchain.rag.workflow

import scholarchain.core.ids.StableHash
import scholarchain.storage.ports.{AttrValue, Item}

/** Prompt identity recorded in the audit: the version label and the SHA-256 of the template text. */
final case class PromptRef(label: String, sha256: String)

/** The audit of one workflow run (`collab-audit.v3`; v3 changes only the meaning of
  * `verification`, which counts claims per `collab-workflow-response.v2` status, including
  * `DATASET_EXCERPT_UNVERIFIED`). It never holds the API key, the prompt
  * text, the model's raw output, hidden reasoning (none is requested), the question text, or any
  * researcher name, topic, venue or institution text.
  *
  * v2 (fix round 4, minor 2) changes two fields; v1 stored both in clear:
  *   - `plan` (`planJson` in the item) is [[CollaborationPlan.auditJson]]: `researcherNames`,
  *     `topic`, `venue` and `institution` are replaced by `researcherNameSha256`, `topicSha256`,
  *     `venueSha256` and `institutionSha256`, each the [[textSha256]] of the normalised text;
  *   - `resolutionStatuses` is keyed by [[textSha256]] of each queried name, not by the name.
  * Hashes identify a name only to someone who already has the name (they are pseudonyms, not
  * anonymisation): a guessed name can be hashed and compared.
  *
  * Every field:
  *   - `schemaVersion`, `requestId` (the caller's ID), `createdAt`, `auditDay`, `expiresAt`;
  *   - `questionSha256`: SHA-256 of the exact question text;
  *   - `plan`: the redacted plan above (operations, windows, ranking metric, limit, hashes);
  *   - `resolvedResearcherIds`: accepted resolutions (stable IDs); `resolutionStatuses`: name
  *     hash -> status.
  *   - `evidenceIds`, `bundleId`, `metricVersions` (stored data versions), `graphRunIds`.
  *   - `prompts`, `schemaVersions`, `modelId`; `inputTokens`, `outputTokens` and whether the provider
  *     reported them; `attempts`: model calls per prompt label.
  *   - `latencyMillis` overall and per stage.
  *   - `verification`: claim count per status; `outcome`: ANSWERED or ABSTAINED with the reason.
  *   - `answerSha256`: SHA-256 of the exact answer text returned.
  */
final case class AuditRecord(
    schemaVersion: String,
    requestId: String,
    createdAt: String,
    questionSha256: String,
    plan: Option[ujson.Obj],
    resolvedResearcherIds: Seq[String],
    resolutionStatuses: Seq[(String, String)],
    bundleId: Option[String],
    evidenceIds: Seq[String],
    metricVersions: Seq[Long],
    graphRunIds: Seq[String],
    prompts: Seq[PromptRef],
    schemaVersions: Map[String, String],
    modelId: String,
    inputTokens: Long,
    outputTokens: Long,
    tokensProviderReported: Boolean,
    attempts: Map[String, Int],
    latencyMillis: Long,
    stageLatencyMillis: Seq[(String, Long)],
    verification: Map[String, Int],
    outcome: String,
    abstentionReason: Option[String],
    answerSha256: String
):
  def toJson: ujson.Obj = ujson.Obj(
    "schemaVersion" -> schemaVersion,
    "requestId" -> requestId,
    "createdAt" -> createdAt,
    "questionSha256" -> questionSha256,
    "plan" -> plan.getOrElse(ujson.Null),
    "resolvedResearcherIds" -> ujson.Arr.from(resolvedResearcherIds.map(ujson.Str(_))),
    "resolutionStatuses" -> ujson.Obj.from(resolutionStatuses.map((k, v) => k -> ujson.Str(v))),
    "bundleId" -> bundleId.fold[ujson.Value](ujson.Null)(ujson.Str(_)),
    "evidenceIds" -> ujson.Arr.from(evidenceIds.map(ujson.Str(_))),
    "metricVersions" -> ujson.Arr.from(metricVersions.map(v => ujson.Num(v.toDouble))),
    "graphRunIds" -> ujson.Arr.from(graphRunIds.map(ujson.Str(_))),
    "prompts" -> ujson.Arr.from(
      prompts.map(p => ujson.Obj("label" -> p.label, "sha256" -> p.sha256))
    ),
    "schemaVersions" -> ujson.Obj.from(
      schemaVersions.toSeq.sorted.map((k, v) => k -> ujson.Str(v))
    ),
    "modelId" -> modelId,
    "inputTokens" -> inputTokens.toDouble,
    "outputTokens" -> outputTokens.toDouble,
    "tokensProviderReported" -> tokensProviderReported,
    "attempts" -> ujson.Obj.from(attempts.toSeq.sorted.map((k, v) => k -> ujson.Num(v.toDouble))),
    "latencyMillis" -> latencyMillis.toDouble,
    "stageLatencyMillis" -> ujson.Obj.from(
      stageLatencyMillis.map((k, v) => k -> ujson.Num(v.toDouble))
    ),
    "verification" -> ujson.Obj.from(
      verification.toSeq.sorted.map((k, v) => k -> ujson.Num(v.toDouble))
    ),
    "outcome" -> outcome,
    "abstentionReason" -> abstentionReason.fold[ujson.Value](ujson.Null)(ujson.Str(_)),
    "answerSha256" -> answerSha256
  )

  /** The proposed DynamoDB item (table `QueryAudit`, see the Phase 9 report): partition key
    * `requestId`; `auditDay` (`YYYY-MM-DD` of `createdAt`) and `createdAt` for the proposed GSI
    * `auditDay-createdAt-index`; `expiresAt` (epoch seconds) for TTL. Nested values are maps and
    * lists; the plan is stored as compact JSON text.
    */
  def toItem(ttlSeconds: Long): Item =
    def strs(xs: Seq[String]) = AttrValue.L(xs.map(AttrValue.S(_)))
    def counts(m: Iterable[(String, Long)]) =
      AttrValue.M(m.map((k, v) => k -> AttrValue.num(v)).toMap)
    val created = java.time.Instant.parse(createdAt)
    Item.withHash(
      Map(
        "requestId" -> AttrValue.S(requestId),
        "schemaVersion" -> AttrValue.S(schemaVersion),
        "createdAt" -> AttrValue.S(createdAt),
        "auditDay" -> AttrValue.S(createdAt.take(10)),
        "expiresAt" -> AttrValue.num(created.getEpochSecond + ttlSeconds),
        "questionSha256" -> AttrValue.S(questionSha256),
        "planJson" -> plan.fold[AttrValue](AttrValue.Null)(p => AttrValue.S(ujson.write(p))),
        "resolvedResearcherIds" -> strs(resolvedResearcherIds),
        "resolutionStatuses" -> AttrValue.M(
          resolutionStatuses.map((k, v) => k -> AttrValue.S(v)).toMap
        ),
        "bundleId" -> bundleId.fold[AttrValue](AttrValue.Null)(AttrValue.S(_)),
        "evidenceIds" -> strs(evidenceIds),
        "metricVersions" -> AttrValue.L(metricVersions.map(AttrValue.num)),
        "graphRunIds" -> strs(graphRunIds),
        "prompts" -> AttrValue.M(prompts.map(p => p.label -> AttrValue.S(p.sha256)).toMap),
        "schemaVersions" -> AttrValue.M(schemaVersions.map((k, v) => k -> AttrValue.S(v))),
        "modelId" -> AttrValue.S(modelId),
        "inputTokens" -> AttrValue.num(inputTokens),
        "outputTokens" -> AttrValue.num(outputTokens),
        "tokensProviderReported" -> AttrValue.Bool(tokensProviderReported),
        "attempts" -> counts(attempts.map((k, v) => k -> v.toLong)),
        "latencyMillis" -> AttrValue.num(latencyMillis),
        "stageLatencyMillis" -> counts(stageLatencyMillis),
        "verification" -> counts(verification.map((k, v) => k -> v.toLong)),
        "outcome" -> AttrValue.S(outcome),
        "abstentionReason" -> abstentionReason.fold[AttrValue](AttrValue.Null)(AttrValue.S(_)),
        "answerSha256" -> AttrValue.S(answerSha256)
      )
    )

object AuditRecord:
  def sha(text: String): String = StableHash.textSha256(text)

  /** SHA-256 (`sha256:<64 hex>`) of the normalised text ([[PlanParser.folded]]: core person-name
    * normalisation, else lower case and stripped), so "Ada Graphwell" and "ada  graphwell" hash
    * alike. Used for every name, topic, venue and institution the audit refers to (v2).
    */
  def textSha256(text: String): String =
    StableHash.textSha256(PlanParser.folded(Option(text).getOrElse("")))
