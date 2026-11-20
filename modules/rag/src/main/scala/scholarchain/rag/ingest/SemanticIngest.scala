package scholarchain.rag.ingest

import scholarchain.rag.chunk.ChunkingPolicy
import scholarchain.storage.{Sha256, StorageError}
import scholarchain.storage.ingest.{
  EmbeddingQueue,
  EnqueueRequest,
  EnqueueResult,
  IngestOptions,
  IngestReport,
  ProfileSourceManifest,
  ProfileSourceStore,
  ProfileSourceType,
  VectorIngestionDriver
}
import scholarchain.storage.ports.TextEmbedder
import scholarchain.storage.retry.{JitterSource, MonotonicClock, Sleeper}

/** One render, enqueue and ingest run over a profile-source manifest.
  *
  *   - `minimumUnits`: the run fails before enqueuing anything when fewer meaningful units are
  *     rendered, unless `allowBelowMinimum` (default off; orchestrator decision 5).
  *   - `embed = false` stops after the queue is written (a dry run without the driver).
  */
final case class SemanticIngestRequest(
    profileSourceManifestUri: String,
    types: Seq[ProfileSourceType],
    shardSize: Int,
    gitCommit: String,
    options: IngestOptions,
    allowBelowMinimum: Boolean = false,
    minimumUnits: Int = SemanticIngest.MinimumMeaningfulUnits,
    embed: Boolean = true,
    chunking: ChunkingPolicy = ChunkingPolicy.Default
):
  require(types.nonEmpty, "select at least one source type")
  require(
    shardSize >= 1 && shardSize <= EnqueueRequest.MaxDocumentsPerShardCap,
    s"shardSize must be in [1, ${EnqueueRequest.MaxDocumentsPerShardCap}]"
  )

/** Why a run stopped before or during ingestion. Every case keeps the counts seen so far. */
enum SemanticIngestFailure:
  case Storage(stage: String, error: StorageError)
  case Shortfall(render: RenderOutcome, minimum: Int)

  def message: String = this match
    case Storage(stage, e) => s"$stage failed: ${e.describe}"
    case Shortfall(r, min) =>
      val perIndex = r.counts.map(c => s"${c.index}=${c.units}").mkString(", ")
      s"SHORTFALL: ${r.units} meaningful units rendered, below the required minimum of $min " +
        s"(short by ${min - r.units}; per index: $perIndex). Nothing was enqueued or embedded. " +
        "Select more source types or a larger slice; --allow-below-minimum-units true overrides " +
        "this check only with explicit approval."

final case class SemanticIngestResult(
    manifestSha256: String,
    manifest: ProfileSourceManifest,
    render: RenderOutcome,
    rendererVersion: String,
    enqueue: EnqueueResult,
    ingest: Option[IngestReport]
)

object SemanticIngest:
  val MinimumMeaningfulUnits: Int = 10000

  /** The queue label: `all`, or the selected type names joined by `+`. */
  def label(types: Seq[ProfileSourceType]): String =
    if ProfileSourceType.values.forall(types.contains) then "all"
    else ProfileSourceType.values.filter(types.contains).map(_.wire).mkString("+")

  def run(req: SemanticIngestRequest, b: Backends, embedder: TextEmbedder)(using
      Sleeper,
      JitterSource
  ): Either[SemanticIngestFailure, SemanticIngestResult] =
    run(req, b, embedder, MonotonicClock.system)

  def run(
      req: SemanticIngestRequest,
      b: Backends,
      embedder: TextEmbedder,
      clock: MonotonicClock
  )(using Sleeper, JitterSource): Either[SemanticIngestFailure, SemanticIngestResult] =
    import SemanticIngestFailure.*
    val store = ProfileSourceStore(b.objects)
    val rendererVersion = RendererVersion.of(req.types, req.chunking)
    for
      manifest <- store.manifest(req.profileSourceManifestUri).left.map(Storage("read manifest", _))
      bytes <- b.objects
        .keyOf(req.profileSourceManifestUri)
        .toRight(StorageError.NotFound("s3", req.profileSourceManifestUri))
        .flatMap(k => b.objects.get(k).flatMap(_.toRight(StorageError.NotFound("s3", k))))
        .left
        .map(Storage("read manifest", _))
      sha = Sha256.ofBytes(bytes)
      render <- SemanticRender
        .run(store, manifest, req.types, b.vectorsConfig.indexFor, req.chunking)
        .left
        .map(Storage("render", _))
      _ <- Either.cond(
        req.allowBelowMinimum || render.units >= req.minimumUnits,
        (),
        Shortfall(render, req.minimumUnits)
      )
      enqueued <- EmbeddingQueue(b.objects, b.layout, b.vectorsConfig, b.recorder)
        .enqueue(
          EnqueueRequest(
            manifest.sourceDataset,
            req.gitCommit,
            Seq(req.profileSourceManifestUri),
            sha,
            rendererVersion,
            label(req.types),
            req.shardSize,
            sourceRecordCount = Some(render.sourceRecords),
            upstreamRejections = render.upstreamRejections,
            notMeaningful = render.notMeaningfulByType
          ),
          render.documents
        )
        .left
        .map(Storage("enqueue", _))
      ingest <-
        if !req.embed then Right(None)
        else
          VectorIngestionDriver(
            b.objects,
            b.vectors,
            embedder,
            b.layout,
            b.vectorsConfig,
            b.recorder,
            req.options,
            clock
          ).run(enqueued.manifestUri, req.gitCommit).map(Some(_)).left.map(Storage("ingest", _))
    yield SemanticIngestResult(sha, manifest, render, rendererVersion, enqueued, ingest)

/** The JSON printed by [[SemanticIngestMain]]. It holds counts, IDs, URIs and reasons only: never
  * document text and never the API key.
  */
object SemanticIngestJson:
  private def opt[A](o: Option[A])(f: A => ujson.Value): ujson.Value = o.fold(ujson.Null)(f)

  def counts(r: RenderOutcome, minimum: Int, allowBelow: Boolean): ujson.Obj = ujson.Obj(
    "perIndex" -> ujson.Arr.from(
      r.counts.map(c =>
        ujson.Obj(
          "sourceType" -> c.sourceType.wire,
          "documentType" -> c.documentType.wire,
          "index" -> c.index,
          "sourceRecords" -> c.sourceRecords,
          "renderedRecords" -> c.renderedRecords,
          "refused" -> c.refused,
          "notMeaningful" -> c.notMeaningful,
          "units" -> c.units
        )
      )
    ),
    "totalUnits" -> r.units,
    "minimumUnits" -> minimum,
    "belowMinimumAllowed" -> allowBelow,
    "refusalSamples" -> ujson.Arr.from(
      r.refusals
        .take(20)
        .map(x =>
          ujson.Obj(
            "sourceType" -> x.sourceType.wire,
            "entityId" -> x.entityId,
            "window" -> x.window,
            "reasons" -> ujson.Arr.from(x.reasons.take(5).map(s => ujson.Str(s.take(300))))
          )
        )
    )
  )

  def ingest(r: IngestReport, modelVersion: String): ujson.Obj = ujson.Obj(
    "ingestRunId" -> r.ingestRunId.value,
    "queueRunId" -> r.queueRunId,
    "invocationId" -> r.invocationId,
    "embeddingModelVersion" -> modelVersion,
    "complete" -> r.complete,
    "alreadySucceeded" -> r.alreadySucceeded,
    "shardsAttempted" -> r.shardsAttempted,
    "documents" -> r.documents,
    "embedded" -> r.embedded,
    "embedCalls" -> r.embedCalls,
    "written" -> r.written,
    "skippedUnchanged" -> r.skippedUnchanged,
    "duplicatesCollapsed" -> r.duplicatesCollapsed,
    "rejected" -> r.rejected,
    "replaced" -> r.replaced,
    "metadataUpdated" -> r.metadataUpdated,
    "retries" -> r.retries,
    "failedAttempts" -> r.failedAttempts,
    "deadLetteredShards" -> r.deadLetteredShards,
    "deadLetters" -> r.deadLetters.size,
    "deadLetterUris" -> ujson.Arr.from(r.deadLetterUris.map(ujson.Str(_))),
    "perIndex" -> ujson.Arr.from(
      r.perIndex.map(c =>
        ujson.Obj(
          "index" -> c.index,
          "written" -> c.written,
          "skippedUnchanged" -> c.skippedUnchanged,
          "replaced" -> c.replaced,
          "metadataUpdated" -> c.metadataUpdated,
          "rejected" -> c.rejected
        )
      )
    ),
    "shards" -> ujson.Obj(
      "total" -> r.shards.size,
      "done" -> r.shards.count(_.status.wire == "done"),
      "pending" -> r.shards.count(_.status.wire == "pending"),
      "deadLettered" -> r.shards.count(_.status.wire == "dead-lettered")
    ),
    "throughput" -> ujson.Obj(
      "elapsedSeconds" -> r.elapsedSeconds,
      "documentsPerSecond" -> r.documentsPerSecond,
      "vectorsPerSecond" -> r.vectorsPerSecond
    ),
    "failure" -> opt(r.failure)(s => ujson.Str(s.take(1000))),
    "snapshotUri" -> opt(r.snapshotUri)(ujson.Str(_)),
    "ledgerStatus" -> r.ledger.status.wire
  )

  def result(
      res: SemanticIngestResult,
      req: SemanticIngestRequest,
      embedder: TextEmbedder,
      mode: String
  ): ujson.Obj = ujson.Obj(
    "kind" -> "scholarchain-semantic-ingest-report",
    "mode" -> mode,
    "embeddingModelVersion" -> embedder.modelVersion,
    "embeddingProvider" -> embedder.provider,
    "rendererVersion" -> res.rendererVersion,
    "abstractTextPolicy" -> "disabled: paper-abstract index holds generated paper summaries",
    "profileSource" -> ujson.Obj(
      "manifestUri" -> req.profileSourceManifestUri,
      "manifestSha256" -> res.manifestSha256,
      "runId" -> res.manifest.runId,
      "slice" -> s"${res.manifest.slice.mode}:${res.manifest.slice.label}",
      "researchers" -> opt(res.manifest.slice.researcherCount)(ujson.Num(_)),
      "works" -> opt(res.manifest.slice.workCount)(ujson.Num(_))
    ),
    "types" -> ujson.Arr.from(req.types.map(t => ujson.Str(t.wire))),
    "units" -> counts(res.render, req.minimumUnits, req.allowBelowMinimum),
    "queue" -> ujson.Obj(
      "manifestUri" -> res.enqueue.manifestUri,
      "queueRunId" -> res.enqueue.manifest.queueRunId,
      "alreadyEnqueued" -> res.enqueue.alreadyEnqueued,
      "documents" -> res.enqueue.manifest.documents,
      "duplicatesCollapsed" -> res.enqueue.manifest.duplicatesCollapsed,
      "rejected" -> res.enqueue.manifest.rejected,
      "rejectedUri" -> opt(res.enqueue.manifest.rejectedUri)(ujson.Str(_)),
      "shards" -> res.enqueue.manifest.shards.size,
      "maxDocumentsPerShard" -> res.enqueue.manifest.maxDocumentsPerShard
    ),
    "ingest" -> opt(res.ingest)(ingest(_, embedder.modelVersion))
  )
