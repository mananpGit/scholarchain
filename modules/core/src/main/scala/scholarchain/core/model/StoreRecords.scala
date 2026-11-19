package scholarchain.core.model

import scholarchain.core.CoreError
import scholarchain.core.ids.*
import scholarchain.core.validation.Checks
import scholarchain.core.wire.{RecordContract, SchemaVersions}
import upickle.default.ReadWriter

/** The metadata stored with one vector in an S3 Vectors index. Written by the storage loaders, read
  * by rag retrieval for filtering and for locating the embedded text.
  *
  * Compact by design: only filterable or short fields. The embedded text itself is never stored
  * here; `textUri` points to it, and `textSha256` ([[StableHash.textSha256]] of the exact embedded
  * text) lets a reader check that the text it fetched is the text that was embedded. The vector's
  * own key is [[StableIds.vectorKey]] of `(index name, documentType, entityId, window,
  * chunkOrdinal)`; every input except the index name is carried here, so the key can be recomputed
  * by a reader that knows the index.
  *
  * Rules:
  *   - `entityId`, `sourceDataset`, `embeddingModelVersion`, and `communityId` are
  *     [[Normalization.token]]s. `sourceDataset` follows the `Provenance.datasetId` convention
  *     (sorted IDs joined with `+`).
  *   - `windowStart <= windowEnd`. Unwindowed documents use the baseline filing window.
  *   - `chunkOrdinal >= 0` (0 for a document that is not split).
  *   - `topicIds` and `institutionIds` are distinct.
  *   - `researcher-profile`: `researcherId` is required and `entityId` equals it.
  *   - `paper-abstract`: `entityId` is a `work:` ID.
  *   - `collaboration-community`: `communityId` is required and `entityId` equals it.
  *   - `textSha256` is `sha256:<64 lowercase hex>`; `textUri` is an absolute URI.
  *
  * Runtime-store record: no embedded provenance. `runId` names the run whose provenance sidecar
  * describes how the text and the embedding were produced.
  */
final case class VectorMetadata(
    schemaVersion: Int,
    documentType: VectorDocumentType,
    entityId: String,
    chunkOrdinal: Int,
    researcherId: Option[ResearcherId],
    windowStart: Int,
    windowEnd: Int,
    sourceDataset: String,
    topicIds: Seq[TopicId],
    institutionIds: Seq[InstitutionId],
    communityId: Option[String],
    embeddingModelVersion: String,
    textSha256: String,
    runId: RunId,
    textUri: String
) derives ReadWriter:
  def window: TimeWindow = TimeWindow(windowStart, windowEnd)

  /** The vector key of this document in the named index. */
  def vectorKey(indexName: String): Either[CoreError, VectorKey] =
    StableIds.vectorKey(indexName, documentType, entityId, window, chunkOrdinal)

object VectorMetadata:
  private def rules(r: VectorMetadata): List[CoreError] =
    val typeRules = r.documentType match
      case VectorDocumentType.ResearcherProfile =>
        r.researcherId match
          case None =>
            List(CoreError.InvalidField("researcherId", "required for researcher-profile"))
          case Some(id) =>
            if id.value == r.entityId then Nil
            else List(CoreError.InvalidField("entityId", "must equal researcherId"))
      case VectorDocumentType.PaperAbstract =>
        if WorkId.parse(r.entityId).isRight then Nil
        else List(CoreError.InvalidField("entityId", "paper-abstract must name a work: ID"))
      case VectorDocumentType.CollaborationCommunity =>
        r.communityId match
          case None =>
            List(CoreError.InvalidField("communityId", "required for collaboration-community"))
          case Some(c) =>
            if c == r.entityId then Nil
            else List(CoreError.InvalidField("entityId", "must equal communityId"))
      case _ => Nil
    Checks.token("entityId", r.entityId) ++
      Checks.nonNegative("chunkOrdinal", r.chunkOrdinal.toLong) ++
      TimeWindow.check(r.window) ++
      Checks.token("sourceDataset", r.sourceDataset) ++
      Checks.distinct("topicIds", r.topicIds.map(_.value)) ++
      Checks.distinct("institutionIds", r.institutionIds.map(_.value)) ++
      r.communityId.toList.flatMap(Checks.token("communityId", _)) ++
      Checks.token("embeddingModelVersion", r.embeddingModelVersion) ++
      (if StableHash.isSha256Ref(r.textSha256) then Nil
       else List(CoreError.InvalidField("textSha256", "expected sha256:<64 lowercase hex>"))) ++
      Checks.uri("textUri", r.textUri) ++
      typeRules

  given contract: RecordContract[VectorMetadata] =
    RecordContract.of[VectorMetadata](
      "VectorMetadata",
      SchemaVersions.VectorMetadata,
      provenance = false
    )(_.schemaVersion)(rules)

/** One row of the run ledger: the lifecycle state of one run. Written by the stage or loader that
  * executes the run (through storage), read by services and later stages to find completed runs.
  *
  * It complements [[Provenance]] and does not repeat it: provenance is written once, when a run
  * succeeds, and holds the inputs, outputs, counts, and counters. The ledger also records runs that
  * have started or failed, which have no provenance. Identity: `runId` (one current entry per run;
  * a later state replaces an earlier one).
  *
  * Rules:
  *   - `stage` is a [[Normalization.token]].
  *   - `startedAt` and `finishedAt` are canonical ISO-8601 UTC instants, `finishedAt >= startedAt`.
  *   - `started`: no `finishedAt`, no `provenanceUri`, no `failureReason`.
  *   - `succeeded`: `finishedAt` and `provenanceUri` (absolute URI of the run-level
  *     `_provenance.json`) required, no `failureReason`.
  *   - `failed`: `finishedAt` and a non-blank `failureReason` (at most 1024 characters) required;
  *     `provenanceUri` optional (a partial sidecar may exist).
  */
final case class RunLedgerEntry(
    schemaVersion: Int,
    runId: RunId,
    stage: String,
    status: RunStatus,
    startedAt: String,
    finishedAt: Option[String],
    provenanceUri: Option[String],
    failureReason: Option[String]
) derives ReadWriter

object RunLedgerEntry:
  val MaxFailureReasonLength: Int = 1024

  private def rules(r: RunLedgerEntry): List[CoreError] =
    val finished = r.finishedAt.toList.flatMap { f =>
      Checks.instantUtc("finishedAt", f) match
        case Nil
            if Checks.instantUtc("startedAt", r.startedAt).isEmpty &&
              java.time.Instant.parse(f).isBefore(java.time.Instant.parse(r.startedAt)) =>
          List(CoreError.InvalidField("finishedAt", "must not be before startedAt"))
        case errors => errors
    }
    def absent(field: String, v: Option[?]): List[CoreError] =
      v.toList.map(_ =>
        CoreError.InvalidField(field, s"must be absent for status ${r.status.wire}")
      )
    def present(field: String, v: Option[?]): List[CoreError] =
      if v.isEmpty then List(CoreError.InvalidField(field, s"required for status ${r.status.wire}"))
      else Nil
    val statusRules = r.status match
      case RunStatus.Started =>
        absent("finishedAt", r.finishedAt) ++ absent("provenanceUri", r.provenanceUri) ++
          absent("failureReason", r.failureReason)
      case RunStatus.Succeeded =>
        present("finishedAt", r.finishedAt) ++ present("provenanceUri", r.provenanceUri) ++
          absent("failureReason", r.failureReason)
      case RunStatus.Failed =>
        present("finishedAt", r.finishedAt) ++ present("failureReason", r.failureReason)
    val reason = r.failureReason.toList.flatMap { s =>
      Checks.nonBlank("failureReason", s) ++ Checks.wellFormed("failureReason", s) ++
        (if s.length > MaxFailureReasonLength then
           List(
             CoreError.InvalidField(
               "failureReason",
               s"must be at most $MaxFailureReasonLength characters"
             )
           )
         else Nil)
    }
    Checks.token("stage", r.stage) ++ Checks.instantUtc("startedAt", r.startedAt) ++ finished ++
      r.provenanceUri.toList.flatMap(Checks.uri("provenanceUri", _)) ++ reason ++ statusRules

  given contract: RecordContract[RunLedgerEntry] =
    RecordContract.of[RunLedgerEntry](
      "RunLedgerEntry",
      SchemaVersions.RunLedgerEntry,
      provenance = false
    )(_.schemaVersion)(rules)

/** One row of the artifact registry: one output artifact (a file or a table prefix) produced by one
  * run. Written by the producing stage or loader (through storage), read by services, rag, and the
  * next stage to locate versioned inputs. Identity: `(artifactName, runId)`.
  *
  * Rules:
  *   - `stage`, `artifactName` (for example `primary-refined/researcher`), and `format` (for example
  *     `parquet`, `jsonl`) are [[Normalization.token]]s.
  *   - `uri` and `provenanceUri` are absolute URIs. `provenanceUri` is required, because an output
  *     without provenance is not a valid input to the next stage (CLAUDE.md).
  *   - `window`, when present, is a valid [[TimeWindow]]; absent for an artifact spanning windows.
  *   - `recordCount >= 0`.
  *   - `contentChecksum`, when present, is `sha256:<64 lowercase hex>`.
  */
final case class ArtifactRecord(
    schemaVersion: Int,
    artifactName: String,
    runId: RunId,
    stage: String,
    uri: String,
    format: String,
    window: Option[TimeWindow],
    recordCount: Long,
    contentChecksum: Option[String],
    provenanceUri: String
) derives ReadWriter

object ArtifactRecord:
  private def rules(r: ArtifactRecord): List[CoreError] =
    Checks.token("artifactName", r.artifactName) ++ Checks.token("stage", r.stage) ++
      Checks.uri("uri", r.uri) ++ Checks.token("format", r.format) ++
      r.window.toList.flatMap(TimeWindow.check) ++
      Checks.nonNegative("recordCount", r.recordCount) ++
      r.contentChecksum.toList.flatMap { c =>
        if StableHash.isSha256Ref(c) then Nil
        else List(CoreError.InvalidField("contentChecksum", "expected sha256:<64 lowercase hex>"))
      } ++
      Checks.uri("provenanceUri", r.provenanceUri)

  given contract: RecordContract[ArtifactRecord] =
    RecordContract.of[ArtifactRecord](
      "ArtifactRecord",
      SchemaVersions.ArtifactRecord,
      provenance = false
    )(_.schemaVersion)(rules)
