package scholarchain.storage.s3

import scholarchain.core.config.S3Prefixes
import scholarchain.core.ids.{RunId, StableHash}
import scholarchain.core.model.VectorDocumentType
import scholarchain.storage.StorageError

/** The six top-level areas of the runtime-artifact bucket (`storage.s3.prefixes`).
  *
  * `Logs` is disposable: the bucket expires `logs/` after 90 days (and `logs/storage-it/` after
  * 1 day). Nothing durable goes there: provenance, run manifests and rejected-record files, which
  * provenance cites, go under `Reports`.
  */
enum S3Area:
  case Raw, Curated, Graph, SemanticContext, Reports, Logs

/** Versioned key layout of the runtime-artifact bucket:
  *
  * {{{
  * <area prefix>/<dataset-or-stage>/run-<run hex>/<relative path>
  * <area prefix>/<dataset-or-stage>/run-<run hex>/_manifest.json      run manifest
  * <area prefix>/<dataset-or-stage>/run-<run hex>/_provenance.json    run-level provenance
  * }}}
  *
  * The run segment makes every key versioned: two runs never share a key, so no write needs to
  * overwrite (see [[scholarchain.storage.ports.ObjectStore]]). Long text and generated profile
  * documents go under the `semantic-context` area and are referenced from vector metadata by URI.
  */
final class S3Layout(prefixes: S3Prefixes):
  private val Segment = "^[a-z0-9][a-z0-9._-]{0,127}$".r
  private val RelativePath = "^[A-Za-z0-9][A-Za-z0-9._=-]*(/[A-Za-z0-9][A-Za-z0-9._=-]*)*$".r

  def prefix(area: S3Area): String = area match
    case S3Area.Raw => prefixes.raw
    case S3Area.Curated => prefixes.curated
    case S3Area.Graph => prefixes.graph
    case S3Area.SemanticContext => prefixes.semanticContext
    case S3Area.Reports => prefixes.reports
    case S3Area.Logs => prefixes.logs

  /** `run-<32 hex>`, the run segment of a key. */
  def runSegment(runId: RunId): String = "run-" + runId.value.stripPrefix("run:")

  def runPrefix(area: S3Area, datasetOrStage: String, runId: RunId): Either[StorageError, String] =
    if !Segment.matches(datasetOrStage) then
      Left(
        StorageError.InvalidRecord(
          "S3Layout",
          List(s"dataset-or-stage '$datasetOrStage' must be a lowercase [a-z0-9._-] segment")
        )
      )
    else Right(s"${prefix(area)}/$datasetOrStage/${runSegment(runId)}")

  def key(
      area: S3Area,
      datasetOrStage: String,
      runId: RunId,
      relative: String
  ): Either[StorageError, String] =
    if relative == null || !RelativePath.matches(relative) || relative.split('/').contains("..")
    then Left(StorageError.InvalidRecord("S3Layout", List(s"invalid relative path '$relative'")))
    else runPrefix(area, datasetOrStage, runId).map(p => s"$p/$relative")

  def manifestKey(
      area: S3Area,
      datasetOrStage: String,
      runId: RunId
  ): Either[StorageError, String] =
    runPrefix(area, datasetOrStage, runId).map(_ + "/_manifest.json")

  def provenanceKey(
      area: S3Area,
      datasetOrStage: String,
      runId: RunId
  ): Either[StorageError, String] =
    runPrefix(area, datasetOrStage, runId).map(_ + "/_provenance.json")

  /** The authoritative text of one embedded document, content-addressed and therefore immutable
    * and shared by every run that embeds the same text for the same document type:
    *
    * {{{
    * <semantic-context>/vector-text/<documentType wire>/<first 2 hex>/<64 hex>.txt
    * }}}
    *
    * `textUri` in vector metadata points here; `textSha256` is the same hash.
    */
  def documentTextKey(
      documentType: VectorDocumentType,
      textSha256: String
  ): Either[StorageError, String] =
    if !StableHash.isSha256Ref(textSha256) then
      Left(StorageError.InvalidRecord("S3Layout", List(s"not a sha256 reference: $textSha256")))
    else
      val hex = textSha256.stripPrefix("sha256:")
      Right(
        s"${prefix(S3Area.SemanticContext)}/${S3Layout.VectorTextSegment}/${documentType.wire}/" +
          s"${hex.take(2)}/$hex.txt"
      )

  /** A file of a profile-source extraction run (`semantic-context/profile-source/run-<hex>/...`). */
  def profileSourceKey(runId: RunId, relative: String): Either[StorageError, String] =
    key(S3Area.SemanticContext, S3Layout.ProfileSourceStage, runId, relative)

  /** A file of an embedding work queue (`semantic-context/embedding-queue/run-<hex>/...`). */
  def embeddingQueueKey(queueRunId: RunId, relative: String): Either[StorageError, String] =
    key(S3Area.SemanticContext, S3Layout.EmbeddingQueueStage, queueRunId, relative)

object S3Layout:
  /** Dataset-or-stage segment of profile-source shards. */
  val ProfileSourceStage: String = "profile-source"

  /** Dataset-or-stage segment of embedding work queues. */
  val EmbeddingQueueStage: String = "embedding-queue"

  /** Segment under semantic-context holding content-addressed document texts. */
  val VectorTextSegment: String = "vector-text"

/** One object listed in a run manifest, with its content hash and source references. */
final case class RunManifestEntry(
    key: String,
    sha256: String,
    bytes: Option[Long], // absent for table outputs (DynamoDB), whose sha256 is an item digest
    records: Option[Long],
    sourceUris: Seq[String]
) derives upickle.default.ReadWriter

/** The run manifest written next to a run's objects: what the run wrote, with hashes. */
final case class RunManifest(
    manifestVersion: Int,
    runId: String,
    stage: String,
    gitCommit: String,
    entries: Seq[RunManifestEntry]
) derives upickle.default.ReadWriter:
  def toJson: String = upickle.default.write(this, indent = 2)

object RunManifest:
  val CurrentVersion: Int = 1

  def parse(json: String): Either[StorageError, RunManifest] =
    try
      val m = upickle.default.read[RunManifest](json)
      if m.manifestVersion != CurrentVersion then
        Left(
          StorageError
            .InvalidRecord("RunManifest", List(s"unsupported version ${m.manifestVersion}"))
        )
      else Right(m)
    catch
      case scala.util.control.NonFatal(e) =>
        Left(StorageError.InvalidRecord("RunManifest", List(String.valueOf(e.getMessage))))
