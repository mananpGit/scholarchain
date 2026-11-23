package scholarchain.storage.ingest

import scholarchain.core.config.S3VectorsConfig
import scholarchain.core.ids.{RunId, StableHash, VectorKey}
import scholarchain.core.model.{RunLedgerEntry, VectorMetadata}
import scholarchain.storage.ingest.JsonFields.{opt, strArr}
import scholarchain.storage.ports.{
  EmbeddingError,
  ObjectStore,
  PutOutcome,
  TextEmbedder,
  VectorStore
}
import scholarchain.storage.provenance.{ArtifactOutput, LoadFacts, LoadRecorder}
import scholarchain.storage.retry.{JitterSource, MonotonicClock, RateLimiter, RetryPolicy, Sleeper}
import scholarchain.storage.s3.{S3Area, S3Layout}
import scholarchain.storage.vectors.*
import scholarchain.storage.{Sha256, StorageError}

import java.nio.charset.StandardCharsets.UTF_8
import java.time.Instant
import scala.collection.mutable
import scala.util.control.NonFatal

/** Bounds and policy of one ingestion run. Only `maxAttemptsPerShard`, `retryGeneration` and
  * `onTextChange` change what a run does to the indexes, so only they (with the embedding model)
  * enter the run ID; the batch sizes and rates are operational.
  *
  *   - `maxAttemptsPerShard`: attempts a shard may use in this run, counting failed and
  *     interrupted attempts (not aborted ones, see [[EmbeddingError.Fatal]]). Then the shard is
  *     dead-lettered.
  *   - `retryGeneration`: bump it to start a new run (new run ID, fresh attempt budget) after
  *     dead-lettered shards; documents already stored are skipped without an embedding call.
  *   - `embedBatchSize`: texts per embedding call (also capped by the embedder's own limits).
  *   - `lookupBatchSize`: keys read per skip check (GetVectors), at most 500.
  *   - `writeBatchSize` / `writeRatePerSecond`: PutVectors batch size and call rate.
  *   - `maxShardsPerInvocation`: bounded runs (for example a smoke test of one shard).
  *   - `stopAfterDeadLetteredShards`: an invocation stops after this many shards were
  *     dead-lettered in it (repeated shard failures are almost always systemic).
  *   - `attemptBackoff`: the wait between attempts of one shard (`delayFor(failures, jitter)`).
  */
final case class IngestOptions(
    maxAttemptsPerShard: Int = 3,
    retryGeneration: Int = 0,
    onTextChange: OnTextChange = OnTextChange.Replace,
    embedBatchSize: Int = 64,
    lookupBatchSize: Int = 200,
    writeBatchSize: Int = 100,
    writeRatePerSecond: Double = 5.0,
    maxShardsPerInvocation: Int = Int.MaxValue,
    stopAfterDeadLetteredShards: Int = 1,
    attemptBackoff: RetryPolicy = RetryPolicy.Default,
    maxAbortedAttemptsPerShard: Int = 10
):
  require(
    maxAbortedAttemptsPerShard >= 1 && maxAbortedAttemptsPerShard <= 500,
    "maxAbortedAttemptsPerShard: 1 to 500"
  )
  require(maxAttemptsPerShard >= 1 && maxAttemptsPerShard <= 99, "maxAttemptsPerShard: 1 to 99")
  require(retryGeneration >= 0, "retryGeneration must be >= 0")
  require(embedBatchSize >= 1, "embedBatchSize must be >= 1")
  require(lookupBatchSize >= 1 && lookupBatchSize <= 500, "lookupBatchSize: 1 to 500")
  require(writeBatchSize >= 1 && writeBatchSize <= 500, "writeBatchSize: 1 to 500")
  require(writeRatePerSecond > 0.0, "writeRatePerSecond must be > 0")
  require(maxShardsPerInvocation >= 1, "maxShardsPerInvocation must be >= 1")
  require(stopAfterDeadLetteredShards >= 1, "stopAfterDeadLetteredShards must be >= 1")

/** Per-index counts of one invocation. */
final case class IndexIngestCounts(
    index: String,
    written: Int,
    skippedUnchanged: Int,
    replaced: Int,
    metadataUpdated: Int,
    rejected: Int
)

enum ShardStatus(val wire: String):
  case Pending extends ShardStatus("pending")
  case Done extends ShardStatus("done")
  case DeadLettered extends ShardStatus("dead-lettered")

/** The status of one shard in this ingestion run (all invocations so far). */
final case class ShardReport(
    shardId: String,
    status: ShardStatus,
    attemptsUsed: Int,
    failedAttempts: Int,
    lastFailure: Option[String]
)

/** One dead-lettered item: a rejected document, or every document of an exhausted shard. */
final case class DeadLetter(
    shardId: String,
    vectorKey: Option[String],
    entityId: Option[String],
    kind: String,
    reasons: Seq[String]
):
  def toJson: ujson.Obj = ujson.Obj(
    "shardId" -> shardId,
    "vectorKey" -> opt(vectorKey)(ujson.Str(_)),
    "entityId" -> opt(entityId)(ujson.Str(_)),
    "kind" -> kind,
    "reasons" -> strArr(reasons)
  )

object DeadLetter:
  /** A document refused before or by the store (it will be refused again on a retry). */
  val Rejected = "rejected"

  /** A document of a shard whose attempts were exhausted (it may succeed in a later run). */
  val ShardExhausted = "shard-exhausted"

  def render(ds: Seq[DeadLetter]): Array[Byte] =
    ds.map(d => ujson.write(d.toJson))
      .mkString("", "\n", if ds.isEmpty then "" else "\n")
      .getBytes(UTF_8)

/** The result of one driver invocation. Counts are for this invocation; `shards` is the status of
  * every shard of the queue in this run. Throughput is over this invocation's wall time:
  * `documentsPerSecond` counts documents of the shards attempted, `vectorsPerSecond` vectors
  * written.
  *
  * `failure` is set when the invocation stopped early (a fatal error) or when the run did not
  * finish (dead-lettered or pending shards); the ledger entry is then `failed` with the same
  * reason. A complete run has `failure = None` and a `succeeded` ledger entry.
  */
final case class IngestReport(
    ingestRunId: RunId,
    queueRunId: String,
    invocationId: String,
    alreadySucceeded: Boolean,
    shardsAttempted: Int,
    documents: Int,
    embedded: Int,
    embedCalls: Int,
    written: Int,
    skippedUnchanged: Int,
    duplicatesCollapsed: Int,
    rejected: Int,
    replaced: Int,
    metadataUpdated: Int,
    perIndex: Seq[IndexIngestCounts],
    retries: Int,
    failedAttempts: Int,
    deadLetteredShards: Int,
    deadLetters: Seq[DeadLetter],
    deadLetterUris: Seq[String],
    shards: Seq[ShardReport],
    elapsedSeconds: Double,
    documentsPerSecond: Double,
    vectorsPerSecond: Double,
    failure: Option[String],
    snapshotUri: Option[String],
    ledger: RunLedgerEntry
):
  def writtenPerIndex: Map[String, Int] = perIndex.map(c => c.index -> c.written).toMap
  def complete: Boolean = failure.isEmpty && shards.forall(_.status == ShardStatus.Done)

/** Embeds the documents of an [[EmbeddingQueue]] into S3 Vectors.
  *
  * Per shard, per attempt:
  *   1. claim the attempt (an immutable marker written with `If-None-Match`);
  *   2. read the shard (hash checked), rebuild each document's metadata with this run's ID and the
  *      embedder's model version, and check it against the core contract and the index spec;
  *   3. collapse duplicate keys (identical text) and reject conflicting ones;
  *   4. read the stored vectors (GetVectors) and **skip, before any embedding call**, every
  *      document whose stored metadata equals the new metadata apart from `runId` (same text hash,
  *      same model version, same facets: the stored vector keeps the run that embedded it);
  *   5. fetch each remaining text from S3 and check its SHA-256;
  *   6. embed in bounded batches and write each batch at once through [[VectorBatchWriter]] (so a
  *      crash keeps every finished batch, and the resumed attempt skips it in step 4);
  *   7. write the attempt's dead-letter file, then its `done` marker with the counts.
  * A failed attempt (transient embedding error, store throttling, a systemic write failure) writes
  * a `failed` marker and is retried after a backoff, up to `maxAttemptsPerShard`; then the shard
  * is dead-lettered. A claim without an outcome (a crashed invocation) counts as a failed attempt.
  * A fatal error (embedding authorization, a missing index, access denied) writes an `aborted`
  * marker, which does not count, and stops the invocation.
  *
  * The run is recorded through [[LoadRecorder]]: RunLedger `started`, then `succeeded` with the
  * provenance (input = the queue manifest and its SHA-256; counters = every count, attempt and
  * failure) once every shard is done, or `failed` with the counts in the reason. A failed or
  * paused run resumes under the same run ID: done shards are not touched.
  *
  * Each invocation writes its own `invocations/invocation-<n>.json` snapshot (timings, this
  * invocation's counts). The succeeded run's provenance, manifest and registry record name the
  * run-level `run-status.json` instead, which depends only on the run's immutable markers, so a
  * run that failed after part of the success recording (provenance written, then the manifest,
  * registry or ledger write failed) reaches `succeeded` when resumed.
  *
  * Exclusivity: one invocation per run at a time. The RunLedger lease refuses a second `begin` of
  * a live run, and a claim marker that already exists stops the invocation as a conflict.
  */
final class VectorIngestionDriver(
    objects: ObjectStore,
    vectors: VectorStore,
    embedder: TextEmbedder,
    layout: S3Layout,
    vectorsConfig: S3VectorsConfig,
    recorder: LoadRecorder,
    options: IngestOptions = IngestOptions(),
    clock: MonotonicClock = MonotonicClock.system,
    wallClock: () => Instant = () => Instant.now()
)(using sleeper: Sleeper, jitter: JitterSource):
  import VectorIngestionDriver.*

  private val specs: Map[String, VectorIndexSpec] =
    VectorIndexCatalog.specs(vectorsConfig).map(s => s.name -> s).toMap
  private val embedBatch: Int =
    Seq(options.embedBatchSize, embedder.maxBatchSize, TextEmbedder.MaxBatchSizeCap).min
  private val limiter = RateLimiter(options.writeRatePerSecond, clock, sleeper)
  private val writers = mutable.Map.empty[String, VectorBatchWriter]
  private def writer(spec: VectorIndexSpec): VectorBatchWriter =
    writers.getOrElseUpdate(
      spec.name,
      VectorBatchWriter(
        vectors,
        objects,
        layout.prefix(S3Area.SemanticContext),
        spec,
        RetryPolicy.Default,
        limiter,
        options.writeBatchSize,
        options.onTextChange
      )
    )

  /** The provenance facts of the ingestion of the queue at `manifestUri` (bytes `manifestBytes`). */
  def facts(
      manifest: QueueManifest,
      manifestUri: String,
      manifestBytes: Array[Byte],
      gitCommit: String
  ): LoadFacts =
    LoadFacts(
      Stage,
      manifest.sourceDataset,
      Sha256.ofBytes(manifestBytes),
      gitCommit,
      Map(
        "embedding.provider" -> embedder.provider,
        "embedding.model-version" -> embedder.modelVersion,
        "embedding.dimension" -> embedder.dimension.toString,
        "ingest.max-attempts-per-shard" -> options.maxAttemptsPerShard.toString,
        "ingest.retry-generation" -> options.retryGeneration.toString,
        "ingest.on-text-change" -> options.onTextChange.toString,
        "s3vectors.bucket" -> vectorsConfig.bucket
      ),
      Seq(manifestUri),
      Nil,
      0,
      0,
      0,
      Nil,
      Map.empty
    )

  /** Runs (or resumes) the ingestion of the queue whose manifest is at `queueManifestUri`.
    * `Left` only when the run could not start (unreadable manifest, an embedder that does not
    * match the indexes, a live run holding the ledger, or a ledger failure); otherwise a report.
    */
  def run(
      queueManifestUri: String,
      gitCommit: String,
      invocationId: String = java.util.UUID.randomUUID().toString
  ): Either[StorageError, IngestReport] =
    val t0 = clock.nanos()
    for
      _ <- TextEmbedder.check(embedder, vectorsConfig.dimension)
      read <- EmbeddingQueue.readManifest(objects, queueManifestUri)
      (manifest, manifestBytes) = read
      base = facts(manifest, queueManifestUri, manifestBytes, gitCommit)
      runId <- base.runId
      done <- recorder.succeeded(base)
      report <- done match
        case Some(entry) =>
          shardStates(manifest, runId).map { states =>
            emptyReport(runId, manifest, invocationId, entry, states, alreadySucceeded = true)
          }
        case None =>
          recorder.begin(base).flatMap { started =>
            Run(manifest, queueManifestUri, base, started, invocationId, t0).execute()
          }
    yield report

  private def emptyReport(
      runId: RunId,
      m: QueueManifest,
      invocationId: String,
      ledger: RunLedgerEntry,
      states: Seq[(QueueShard, ShardState)],
      alreadySucceeded: Boolean
  ): IngestReport =
    IngestReport(
      runId,
      m.queueRunId,
      invocationId,
      alreadySucceeded,
      0,
      0,
      0,
      0,
      0,
      0,
      0,
      0,
      0,
      0,
      Nil,
      0,
      0,
      0,
      Nil,
      Nil,
      states.map((s, st) => st.report(s.shardId, options.maxAttemptsPerShard)),
      0.0,
      0.0,
      0.0,
      None,
      None,
      ledger
    )

  // ---- shard state from markers -------------------------------------------------------------

  private def attemptsPrefix(queueRunId: RunId, runId: RunId, shardId: String) =
    layout
      .embeddingQueueKey(queueRunId, s"attempts/${layout.runSegment(runId)}/$shardId/x")
      .map(
        _.stripSuffix("x")
      )

  private def shardState(
      queueRunId: RunId,
      runId: RunId,
      shardId: String
  ): Either[StorageError, ShardState] =
    for
      prefix <- attemptsPrefix(queueRunId, runId, shardId)
      keys <- objects.list(prefix, MaxMarkersPerShard)
      failures <- keys
        .filter(_.endsWith(".failed.json"))
        .foldLeft[Either[StorageError, Map[Int, String]]](Right(Map.empty)) { (acc, k) =>
          acc.flatMap { m =>
            attemptOf(k.stripPrefix(prefix)) match
              case None => Right(m)
              case Some(n) =>
                objects.get(k).map { b =>
                  val reason = b
                    .flatMap(x =>
                      scala.util.Try(ujson.read(new String(x, UTF_8))("reason").str).toOption
                    )
                    .getOrElse("unreadable failure marker")
                  m + (n -> reason)
                }
          }
        }
    yield ShardState.of(keys.map(_.stripPrefix(prefix)), failures)

  private def shardStates(
      m: QueueManifest,
      runId: RunId
  ): Either[StorageError, Seq[(QueueShard, ShardState)]] =
    for
      q <- queueRunId(m)
      out <- m.shards.foldLeft[Either[StorageError, Vector[(QueueShard, ShardState)]]](
        Right(Vector.empty)
      )((acc, s) => acc.flatMap(v => shardState(q, runId, s.shardId).map(st => v :+ (s -> st))))
    yield out

  private def queueRunId(m: QueueManifest): Either[StorageError, RunId] =
    RunId.parse(m.queueRunId).left.map(e => StorageError.fromCore("QueueManifest", List(e)))

  // ---- one invocation -----------------------------------------------------------------------

  private final class Tally:
    var documents = 0
    var embedded = 0
    var embedCalls = 0
    var written = 0
    var skipped = 0
    var duplicates = 0
    var replaced = 0
    var metadataUpdated = 0
    var reembeddedForMetadata = 0
    val perIndex = mutable.LinkedHashMap.empty[String, Array[Int]] // w, s, rep, md, rej
    val dead = mutable.ArrayBuffer.empty[DeadLetter]
    def idx(i: String): Array[Int] = perIndex.getOrElseUpdate(i, Array(0, 0, 0, 0, 0))
    def reject(shard: String, key: Option[String], entity: Option[String], index: Option[String])(
        reasons: Seq[String]
    ): Unit =
      dead += DeadLetter(shard, key, entity, DeadLetter.Rejected, reasons)
      index.foreach(i => idx(i)(4) += 1)
    def add(o: Tally): Unit =
      documents += o.documents; embedded += o.embedded; embedCalls += o.embedCalls
      written += o.written; skipped += o.skipped; duplicates += o.duplicates
      replaced += o.replaced; metadataUpdated += o.metadataUpdated
      reembeddedForMetadata += o.reembeddedForMetadata
      o.perIndex.foreach((k, a) => idx(k).indices.foreach(j => idx(k)(j) += a(j)))
      dead ++= o.dead

    /** The counts of a failed or aborted attempt: its vectors did land, but its documents are
      * counted by the attempt that completes the shard, and its rejections are recomputed then.
      */
    def withoutDead: Tally =
      val c = Tally()
      c.add(this)
      c.dead.clear()
      c.documents = 0
      c

    def toJson: ujson.Obj = ujson.Obj(
      "documents" -> documents,
      "embedded" -> embedded,
      "embedCalls" -> embedCalls,
      "written" -> written,
      "skippedUnchanged" -> skipped,
      "duplicatesCollapsed" -> duplicates,
      "rejected" -> dead.count(_.kind == DeadLetter.Rejected),
      "replaced" -> replaced,
      "metadataUpdated" -> metadataUpdated,
      "reembeddedForMetadata" -> reembeddedForMetadata,
      "perIndex" -> ujson.Obj.from(perIndex.toSeq.map { (ix, a) =>
        ix -> ujson.Obj(
          "written" -> a(0),
          "skippedUnchanged" -> a(1),
          "replaced" -> a(2),
          "metadataUpdated" -> a(3),
          "rejected" -> a(4)
        )
      })
    )

  private enum Outcome:
    case Completed(t: Tally)
    case Failed(reason: String, t: Tally)
    case Aborted(reason: String, t: Tally)

  private final class Run(
      manifest: QueueManifest,
      manifestUri: String,
      base: LoadFacts,
      started: RunLedgerEntry,
      invocationId: String,
      t0: Long
  ):
    private val runId = started.runId
    private val total = Tally()
    private var attempted = 0
    private var failedAttempts = 0
    private var retries = 0
    private var deadLettered = 0
    private val deadLetterUris = mutable.ArrayBuffer.empty[String]
    private var stop: Option[String] = None

    def execute(): Either[StorageError, IngestReport] =
      val result = for
        q <- queueRunId(manifest)
        _ <- manifest.shards.foldLeft[Either[StorageError, Unit]](Right(())) { (acc, shard) =>
          acc.flatMap { _ =>
            if stop.isDefined || attempted >= options.maxShardsPerInvocation then Right(())
            else shardState(q, runId, shard.shardId).flatMap(st => processShard(q, shard, st))
          }
        }
        states <- shardStates(manifest, runId)
        snapshot <- writeSnapshot(states)
        ledger <- finish(q, states, snapshot)
      yield report(states, snapshot, ledger)
      result.left.map(e => recorder.failWith(started, e))

    private def marker(q: RunId, shardId: String, name: String) =
      layout.embeddingQueueKey(q, s"attempts/${layout.runSegment(runId)}/$shardId/$name")

    private def putJson(key: String, o: ujson.Obj): Either[StorageError, PutOutcome] =
      objects.putImmutable(key, ujson.write(o).getBytes(UTF_8), "application/json")

    private def markerJson(shardId: String, attempt: Int, extra: (String, ujson.Value)*) =
      val o = ujson.Obj(
        "shardId" -> shardId,
        "attempt" -> attempt,
        "ingestRunId" -> runId.value,
        "invocationId" -> invocationId,
        "at" -> wallClock().toString
      )
      extra.foreach((k, v) => o(k) = v)
      o

    private def processShard(
        q: RunId,
        shard: QueueShard,
        st0: ShardState
    ): Either[StorageError, Unit] =
      if st0.done.isDefined || st0.exhausted then Right(())
      else if st0.aborted.size >= options.maxAbortedAttemptsPerShard then
        // Aborted attempts do not use the retry budget, so they are bounded separately: a fatal
        // cause that keeps recurring ends the invocation with a clear reason instead of claiming
        // attempt after attempt.
        stop = Some(
          s"shard ${shard.shardId} has ${st0.aborted.size} aborted attempts (limit " +
            s"${options.maxAbortedAttemptsPerShard}); fix the fatal cause, then start a new run " +
            "with a higher retryGeneration"
        )
        Right(())
      else
        attempted += 1
        // A claim with no outcome is an attempt that died (crash, kill): it counts as failed.
        val interrupted = st0.interrupted
        val recorded = interrupted.foldLeft[Either[StorageError, Unit]](Right(())) { (acc, n) =>
          acc.flatMap(_ =>
            marker(q, shard.shardId, attemptFile(n, "failed")).flatMap(k =>
              putJson(
                k,
                markerJson(
                  shard.shardId,
                  n,
                  "reason" -> "interrupted: the attempt was claimed and recorded no outcome"
                )
              ).map(_ => failedAttempts += 1)
            )
          )
        }
        recorded.flatMap { _ =>
          var failures = st0.countedFailures + interrupted.size
          var attempt = st0.nextAttempt
          var result: Either[StorageError, Unit] = Right(())
          var looping = failures < options.maxAttemptsPerShard
          if !looping then
            // The budget was used up before this invocation (for example by an interrupted
            // attempt): dead-letter the shard now.
            result = exhaust(
              q,
              shard,
              failures,
              st0.lastFailure.getOrElse("interrupted: the attempt recorded no outcome")
            )
          while looping do
            looping = false
            val claimed = for
              k <- marker(q, shard.shardId, attemptFile(attempt, "claim"))
              out <- putJson(k, markerJson(shard.shardId, attempt))
            yield out
            claimed match
              case Left(StorageError.Conflict(_, key, _)) =>
                stop = Some(s"concurrent ingestion: attempt marker $key already exists")
                result = Left(StorageError.Conflict("ingest", key, stop.get))
              case Left(e) => result = Left(e)
              case Right(_) =>
                attemptShard(shard) match
                  case Outcome.Completed(t) =>
                    total.add(t)
                    result = complete(q, shard, attempt, t)
                  case Outcome.Failed(reason, t) =>
                    total.add(t.withoutDead)
                    failures += 1
                    failedAttempts += 1
                    result = marker(q, shard.shardId, attemptFile(attempt, "failed"))
                      .flatMap(k =>
                        putJson(k, markerJson(shard.shardId, attempt, "reason" -> bound(reason)))
                      )
                      .map(_ => ())
                    if result.isRight then
                      if failures >= options.maxAttemptsPerShard then
                        result = exhaust(q, shard, failures, reason)
                      else
                        retries += 1
                        sleeper.sleep(options.attemptBackoff.delayFor(failures, jitter.next()))
                        attempt += 1
                        looping = true
                  case Outcome.Aborted(reason, t) =>
                    total.add(t.withoutDead)
                    stop = Some(reason)
                    result = marker(q, shard.shardId, attemptFile(attempt, "aborted"))
                      .flatMap(k =>
                        putJson(k, markerJson(shard.shardId, attempt, "reason" -> bound(reason)))
                      )
                      .map(_ => ())
          result
        }

    private def complete(
        q: RunId,
        shard: QueueShard,
        attempt: Int,
        t: Tally
    ): Either[StorageError, Unit] =
      for
        dlKey <- layout.key(
          S3Area.Reports,
          Stage,
          runId,
          s"dead-letter/${shard.shardId}.${attemptFile(attempt, "rejected").stripSuffix(".json")}.jsonl"
        )
        dlUri <-
          if t.dead.isEmpty then Right(None)
          else
            objects
              .putImmutable(dlKey, DeadLetter.render(t.dead.toSeq), "application/x-ndjson")
              .map(_ => Some(objects.uriOf(dlKey)))
        _ = dlUri.foreach(deadLetterUris += _)
        k <- marker(q, shard.shardId, attemptFile(attempt, "done"))
        _ <- putJson(
          k,
          markerJson(
            shard.shardId,
            attempt,
            "counts" -> t.toJson,
            "deadLetterUri" -> opt(dlUri)(ujson.Str(_))
          )
        )
      yield ()

    private def exhaust(
        q: RunId,
        shard: QueueShard,
        failures: Int,
        reason: String
    ): Either[StorageError, Unit] =
      deadLettered += 1
      if deadLettered >= options.stopAfterDeadLetteredShards && stop.isEmpty then
        stop = Some(
          s"stopped after $deadLettered dead-lettered shard(s) in this invocation (last: ${shard.shardId}: $reason)"
        )
      val docs = EmbeddingQueue.readShard(objects, shard).map(_._1).getOrElse(Nil)
      val letters =
        if docs.isEmpty then
          Seq(DeadLetter(shard.shardId, None, None, DeadLetter.ShardExhausted, Seq(reason)))
        else
          docs.map(d =>
            DeadLetter(
              shard.shardId,
              Some(d.vectorKey),
              Some(d.entityId),
              DeadLetter.ShardExhausted,
              Seq(s"shard exhausted $failures attempt(s); last failure: $reason")
            )
          )
      total.dead ++= letters
      for
        dlKey <- layout.key(
          S3Area.Reports,
          Stage,
          runId,
          s"dead-letter/${shard.shardId}.exhausted.jsonl"
        )
        _ <- objects.putImmutable(dlKey, DeadLetter.render(letters), "application/x-ndjson")
        _ = deadLetterUris += objects.uriOf(dlKey)
        k <- marker(q, shard.shardId, ExhaustedFile)
        _ <- putJson(
          k,
          markerJson(
            shard.shardId,
            failures,
            "reason" -> bound(reason),
            "deadLetterUri" -> objects.uriOf(dlKey)
          )
        )
      yield ()

    // ---- one attempt ------------------------------------------------------------------------

    private def attemptShard(shard: QueueShard): Outcome =
      val t = Tally()
      val sid = shard.shardId
      EmbeddingQueue.readShard(objects, shard) match
        case Left(e) if isFatal(e) => Outcome.Aborted(s"shard ${shard.key}: ${e.describe}", t)
        case Left(e) => Outcome.Failed(s"shard ${shard.key} unreadable: ${e.describe}", t)
        case Right((docs, malformed)) =>
          t.documents = docs.size + malformed.size
          malformed.foreach((n, es) => t.reject(sid, None, None, None)(es.map(e => s"line $n: $e")))
          // Metadata for this run, checked against the index spec and the queued key.
          val ready = docs.flatMap { d =>
            val r = for
              spec <- specs
                .get(d.indexName)
                .filter(_.documentType == d.documentType)
                .toRight(
                  List(s"index-not-configured: ${d.indexName} for ${d.documentType.wire}")
                )
              m <- d.metadata(embedder.modelVersion, runId)
              k <- m.vectorKey(spec.name).left.map(e => List(e.toString))
              _ <- Either.cond(
                k.value == d.vectorKey,
                (),
                List(s"vector-key-mismatch: queued ${d.vectorKey}, computed ${k.value}")
              )
              fit <- VectorMetadataCodec.fit(m).left.map(List(_))
            yield Ready(d, spec, k, m, fit.metadata)
            r.left.foreach(t.reject(sid, Some(d.vectorKey), Some(d.entityId), Some(d.indexName)))
            r.toOption
          }
          // Duplicate keys inside the shard (the queue already collapses across the queue).
          val unique = ready.groupBy(_.key.value).toSeq.sortBy(_._1).flatMap { (k, g) =>
            if g.map(_.doc.textSha256).distinct.size == 1 then
              t.duplicates += g.size - 1
              Some(g.head)
            else
              g.foreach(r =>
                t.reject(sid, Some(k), Some(r.doc.entityId), Some(r.spec.name))(
                  Seq("duplicate-vector-key-different-text")
                )
              )
              None
          }
          val byIndex = unique.groupBy(_.spec.name).toSeq.sortBy(_._1)
          var outcome: Option[Outcome] = None
          byIndex.foreach { (index, group) =>
            group.grouped(options.lookupBatchSize).foreach { chunk =>
              if outcome.isEmpty then outcome = processChunk(sid, index, chunk, t)
            }
          }
          outcome.getOrElse(Outcome.Completed(t))

    private def processChunk(
        sid: String,
        index: String,
        chunk: Seq[Ready],
        t: Tally
    ): Option[Outcome] =
      vectors.get(index, chunk.map(_.key)) match
        case Left(e) => Some(classify(s"reading stored vectors of $index: ${e.describe}", e, t))
        case Right(existing) =>
          val stored = existing.map(s => s.key -> s.metadata).toMap
          val toEmbed = chunk.filter { r =>
            stored.get(r.key.value) match
              case Some(Right(old)) if old.copy(runId = r.fitted.runId) == r.fitted =>
                t.skipped += 1
                t.idx(index)(1) += 1
                false
              case Some(Right(old))
                  if old.textSha256 == r.fitted.textSha256 &&
                    old.embeddingModelVersion == r.fitted.embeddingModelVersion =>
                // Same text and model, other facets changed: the port cannot read the stored
                // embedding back, so the document is embedded again with its new metadata.
                t.reembeddedForMetadata += 1
                true
              case _ => true
          }
          // Texts from S3, each checked against its hash.
          val withText: Seq[(Ready, String)] = toEmbed.flatMap { r =>
            val text = objects.keyOf(r.doc.textUri) match
              case None => Left(s"text-uri-outside-bucket: ${r.doc.textUri}")
              case Some(k) =>
                objects.get(k) match
                  case Left(e) => Left(s"text-unreadable: ${e.describe}")
                  case Right(None) => Left(s"text-missing: ${r.doc.textUri}")
                  case Right(Some(b)) =>
                    val s = new String(b, UTF_8)
                    if StableHash.textSha256(s) == r.doc.textSha256 then Right(s)
                    else
                      Left(s"text-hash-mismatch: stored text does not hash to ${r.doc.textSha256}")
            text.left.foreach(e =>
              t.reject(sid, Some(r.key.value), Some(r.doc.entityId), Some(index))(Seq(e))
            )
            text.toOption.map(r -> _)
          }
          val batches =
            TextEmbedder.batches(withText.map(_._2.length), embedBatch, embedder.maxBatchCharacters)
          var outcome: Option[Outcome] = None
          batches.foreach { idxs =>
            if outcome.isEmpty then
              val batch = idxs.map(withText)
              outcome = embedAndWrite(sid, index, batch, t)
          }
          outcome

    /** Embeds one batch (refused inputs are rejected and the rest is sent once more), then writes
      * it. `None` means the batch is finished; `Some` stops the attempt.
      */
    private def embedAndWrite(
        sid: String,
        index: String,
        batch: Seq[(Ready, String)],
        t: Tally
    ): Option[Outcome] =
      def call(b: Seq[(Ready, String)]): Either[EmbeddingError, Seq[Array[Float]]] =
        t.embedCalls += 1
        try embedder.embed(b.map(_._2))
        catch
          case NonFatal(e) =>
            Left(
              EmbeddingError.Transient(
                s"embedder threw ${e.getClass.getSimpleName}: ${e.getMessage}"
              )
            )
      val first = call(batch)
      val (sent, result) = first match
        case Left(EmbeddingError.InvalidInput(bad, msg)) if bad.nonEmpty =>
          val badSet = bad.toSet
          batch.indices.filter(badSet).foreach { i =>
            val r = batch(i)._1
            t.reject(sid, Some(r.key.value), Some(r.doc.entityId), Some(index))(
              Seq(s"embedding-refused: $msg")
            )
          }
          val rest = batch.indices.filterNot(badSet).map(batch)
          if rest.isEmpty then (rest, Right(Nil)) else (rest, call(rest))
        case other => (batch, other)
      result match
        case Left(EmbeddingError.Fatal(m)) => Some(Outcome.Aborted(s"embedding: $m", t))
        case Left(e) => Some(Outcome.Failed(e.describe, t))
        case Right(vs) if vs.size != sent.size =>
          Some(Outcome.Failed(s"embedder returned ${vs.size} vectors for ${sent.size} texts", t))
        case Right(vs) if vs.exists(_.length != embedder.dimension) =>
          Some(
            Outcome.Aborted(
              s"embedder returned a vector whose dimension is not ${embedder.dimension}",
              t
            )
          )
        case Right(vs) =>
          t.embedded += sent.size
          val docs = sent.zip(vs).map((r, v) => VectorDocument(r._1.metadata, v))
          if docs.isEmpty then None
          else
            val wr = writer(sent.head._1.spec).write(docs)
            t.written += wr.written
            t.skipped += wr.skippedUnchanged
            t.duplicates += wr.duplicatesCollapsed
            t.replaced += wr.replaced.size
            t.metadataUpdated += wr.metadataUpdated.size
            val a = t.idx(index)
            a(0) += wr.written; a(1) += wr.skippedUnchanged; a(2) += wr.replaced.size
            a(3) += wr.metadataUpdated.size
            wr.rejected.foreach(rv =>
              t.reject(sid, rv.key, Some(rv.entityId), Some(index))(rv.reasons)
            )
            wr.failure.map(e => classify(s"writing $index: ${e.describe}", e, t))

    private def classify(reason: String, e: StorageError, t: Tally): Outcome =
      if isFatal(e) then Outcome.Aborted(reason, t) else Outcome.Failed(reason, t)

    // ---- end of invocation ------------------------------------------------------------------

    private def elapsedSeconds: Double = math.max(clock.nanos() - t0, 1L) / 1e9

    private def snapshotJson(states: Seq[(QueueShard, ShardState)], n: Int): ujson.Obj =
      val el = elapsedSeconds
      ujson.Obj(
        "snapshotVersion" -> 1,
        "kind" -> SnapshotKind,
        "ingestRunId" -> runId.value,
        "queueRunId" -> manifest.queueRunId,
        "queueManifestUri" -> manifestUri,
        "invocation" -> n,
        "invocationId" -> invocationId,
        "embedding" -> ujson.Obj(
          "provider" -> embedder.provider,
          "modelVersion" -> embedder.modelVersion,
          "dimension" -> embedder.dimension
        ),
        "shards" -> ujson.Arr.from(states.map { (s, st) =>
          val r = st.report(s.shardId, options.maxAttemptsPerShard)
          ujson.Obj(
            "shardId" -> r.shardId,
            "status" -> r.status.wire,
            "documents" -> s.documents,
            "attemptsUsed" -> r.attemptsUsed,
            "failedAttempts" -> r.failedAttempts,
            "lastFailure" -> opt(r.lastFailure)(ujson.Str(_))
          )
        }),
        "invocationCounts" -> total.toJson,
        "retries" -> retries,
        "failedAttempts" -> failedAttempts,
        "deadLetteredShards" -> deadLettered,
        "deadLetterUris" -> strArr(deadLetterUris.toSeq),
        "throughput" -> ujson.Obj(
          "elapsedSeconds" -> el,
          "documentsPerSecond" -> total.documents / el,
          "vectorsPerSecond" -> total.written / el
        ),
        "stopped" -> opt(stop)(ujson.Str(_))
      )

    /** Writes `invocations/invocation-<n>.json` under the run's reports prefix, at the first free
      * number (an immutable object per invocation, never overwritten).
      */
    private def writeSnapshot(states: Seq[(QueueShard, ShardState)]): Either[StorageError, String] =
      def attempt(n: Int, left: Int): Either[StorageError, String] =
        layout.key(S3Area.Reports, Stage, runId, f"invocations/invocation-$n%04d.json").flatMap {
          k =>
            objects.putImmutable(
              k,
              ujson.write(snapshotJson(states, n), indent = 2).getBytes(UTF_8),
              "application/json"
            ) match
              case Right(_) => Right(objects.uriOf(k))
              case Left(_: StorageError.Conflict) if left > 0 => attempt(n + 1, left - 1)
              case Left(e) => Left(e)
        }
      for
        prefix <- layout.key(S3Area.Reports, Stage, runId, "invocations/x").map(_.stripSuffix("x"))
        existing <- objects.list(prefix, 10000)
        uri <- attempt(existing.size + 1, 10)
      yield uri

    private def finish(
        q: RunId,
        states: Seq[(QueueShard, ShardState)],
        snapshotUri: String
    ): Either[StorageError, RunLedgerEntry] =
      val reports = states.map((s, st) => st.report(s.shardId, options.maxAttemptsPerShard))
      val done = reports.count(_.status == ShardStatus.Done)
      val dead = reports.count(_.status == ShardStatus.DeadLettered)
      val pending = reports.count(_.status == ShardStatus.Pending)
      if stop.isEmpty && dead == 0 && pending == 0 then succeed(q, states)
      else
        val why = stop.map(s => s"stopped: $s; ").getOrElse("") +
          s"ingest not complete: done $done/${reports.size} shards, dead-lettered $dead, pending $pending; " +
          s"this invocation: written ${total.written}, skippedUnchanged ${total.skipped}, rejected ${total.dead.size}, " +
          s"failedAttempts $failedAttempts, retries $retries; status $snapshotUri"
        recorder.fail(started, why)

    private def succeed(
        q: RunId,
        states: Seq[(QueueShard, ShardState)]
    ): Either[StorageError, RunLedgerEntry] =
      for
        markers <- states.foldLeft[Either[StorageError, Vector[ujson.Value]]](Right(Vector.empty)) {
          case (acc, (s, st)) =>
            acc.flatMap { v =>
              marker(q, s.shardId, attemptFile(st.done.get, "done"))
                .flatMap(k => objects.get(k).flatMap(_.toRight(StorageError.NotFound("s3", k))))
                .flatMap(b =>
                  scala.util
                    .Try(ujson.read(new String(b, UTF_8)))
                    .toEither
                    .left
                    .map(e => StorageError.InvalidRecord("done marker", List(e.getMessage)))
                )
                .map(v :+ _)
            }
        }
        sum = (k: String) => markers.map(m => m("counts")(k).num.toLong).sum
        perIndex = markers
          .flatMap(m => m("counts")("perIndex").obj.toSeq)
          .groupBy(_._1)
          .map((ix, xs) => ix -> xs.map(_._2("written").num.toLong).sum)
        dlUris = markers.flatMap(m => m("deadLetterUri").strOpt).sorted
        rejected = sum("rejected")
        // The run-level status: a function of the run's immutable markers only, so every
        // invocation that completes the run writes the same bytes (CR-01). The per-invocation
        // snapshot is not referenced by the provenance, the manifest or the registry.
        statusKey <- layout.key(S3Area.Reports, Stage, runId, RunStatusFile)
        statusBytes = ujson
          .write(runStatusJson(states, markers, dlUris), indent = 2)
          .getBytes(UTF_8)
        _ <- objects.putImmutable(statusKey, statusBytes, "application/json")
        statusUri = objects.uriOf(statusKey)
        facts = base.copy(
          outputUris =
            perIndex.keys.toSeq.sorted.map(ix => s"s3vectors://${vectorsConfig.bucket}/$ix") :+
              statusUri,
          inputRecordCount = manifest.documents.toLong,
          outputRecordCount = sum("written") + sum("skippedUnchanged"),
          rejectedRecordCount = rejected,
          rejectedRecordUris = if rejected > 0 then dlUris else Nil,
          counters = Map(
            "documents" -> sum("documents"),
            "embedded" -> sum("embedded"),
            "embed-calls" -> sum("embedCalls"),
            "written" -> sum("written"),
            "skipped-unchanged" -> sum("skippedUnchanged"),
            "duplicates-collapsed" -> sum("duplicatesCollapsed"),
            "replaced" -> sum("replaced"),
            "metadata-updated" -> sum("metadataUpdated"),
            "reembedded-for-metadata" -> sum("reembeddedForMetadata"),
            "rejected" -> rejected,
            "shards" -> states.size.toLong,
            "shard-attempts" -> states.map(_._2.attemptsUsed.toLong).sum,
            "shard-failed-attempts" -> states.map(_._2.countedFailures.toLong).sum,
            "shard-retries" -> states.map(st => (st._2.attemptsUsed - 1).max(0).toLong).sum
          ) ++ perIndex.map((ix, n) => s"written.$ix" -> n)
        )
        ledger <- recorder.succeed(
          started,
          facts,
          Seq(
            ArtifactOutput.objectOutput(
              "embedding-ingest/status",
              statusUri,
              "json",
              states.size.toLong,
              statusBytes
            )
          )
        )
      yield ledger

    /** The run-level status of a run whose shards are all done: per shard its status, documents,
      * attempts and done attempt, and the sums of the `done` markers' counts. No invocation ID,
      * invocation number, wall time or throughput, so it does not depend on which invocation
      * completes the run.
      */
    private def runStatusJson(
        states: Seq[(QueueShard, ShardState)],
        markers: Seq[ujson.Value],
        dlUris: Seq[String]
    ): ujson.Obj =
      val countKeys = Seq(
        "documents",
        "embedded",
        "embedCalls",
        "written",
        "skippedUnchanged",
        "duplicatesCollapsed",
        "rejected",
        "replaced",
        "metadataUpdated",
        "reembeddedForMetadata"
      )
      ujson.Obj(
        "statusVersion" -> 1,
        "kind" -> RunStatusKind,
        "ingestRunId" -> runId.value,
        "queueRunId" -> manifest.queueRunId,
        "queueManifestUri" -> manifestUri,
        "embedding" -> ujson.Obj(
          "provider" -> embedder.provider,
          "modelVersion" -> embedder.modelVersion,
          "dimension" -> embedder.dimension
        ),
        "shards" -> ujson.Arr.from(states.map { (s, st) =>
          val r = st.report(s.shardId, options.maxAttemptsPerShard)
          ujson.Obj(
            "shardId" -> r.shardId,
            "status" -> r.status.wire,
            "documents" -> s.documents,
            "doneAttempt" -> opt(st.done)(n => ujson.Num(n.toDouble)),
            "attemptsUsed" -> r.attemptsUsed,
            "failedAttempts" -> r.failedAttempts,
            "lastFailure" -> opt(r.lastFailure)(ujson.Str(_))
          )
        }),
        "runCounts" -> ujson.Obj.from(
          countKeys.map(k => k -> ujson.Num(markers.map(m => m("counts")(k).num).sum))
        ),
        "deadLetterUris" -> strArr(dlUris)
      )

    private def report(
        states: Seq[(QueueShard, ShardState)],
        snapshotUri: String,
        ledger: RunLedgerEntry
    ): IngestReport =
      val reports = states.map((s, st) => st.report(s.shardId, options.maxAttemptsPerShard))
      val el = elapsedSeconds
      val failure =
        if ledger.status == scholarchain.core.model.RunStatus.Succeeded then None
        else ledger.failureReason.orElse(Some("ingest not complete"))
      IngestReport(
        runId,
        manifest.queueRunId,
        invocationId,
        alreadySucceeded = false,
        attempted,
        total.documents,
        total.embedded,
        total.embedCalls,
        total.written,
        total.skipped,
        total.duplicates,
        total.dead.count(_.kind == DeadLetter.Rejected),
        total.replaced,
        total.metadataUpdated,
        total.perIndex.toSeq.map((ix, a) => IndexIngestCounts(ix, a(0), a(1), a(2), a(3), a(4))),
        retries,
        failedAttempts,
        deadLettered,
        total.dead.toSeq,
        deadLetterUris.toSeq,
        reports,
        el,
        total.documents / el,
        total.written / el,
        failure,
        Some(snapshotUri),
        ledger
      )

object VectorIngestionDriver:
  val Stage: String = "storage-vector-ingest"
  val SnapshotKind: String = "scholarchain-embedding-ingest-status"

  /** The run-level status object (`<reports run prefix>/run-status.json`) named by the provenance,
    * the run manifest and the `embedding-ingest/status` registry record. Deterministic per run.
    */
  val RunStatusFile: String = "run-status.json"
  val RunStatusKind: String = "scholarchain-embedding-ingest-run-status"
  private[ingest] val ExhaustedFile = "exhausted.json"

  /** Enough for every marker of the largest bounds: (99 failed + 500 aborted + 1 done) attempts,
    * a claim and an outcome each, plus `exhausted.json`.
    */
  private[ingest] val MaxMarkersPerShard = 2000

  private[ingest] final case class Ready(
      doc: QueuedDocument,
      spec: VectorIndexSpec,
      key: VectorKey,
      metadata: VectorMetadata,
      fitted: VectorMetadata
  )

  /** `attempt-NN.<kind>.json`: at least two digits (attempts 1 to 99 keep the original names),
    * more from attempt 100 on.
    */
  def attemptFile(n: Int, kind: String): String = f"attempt-$n%02d.$kind.json"

  /** Any width of digits, so attempt 100 and later are read back (a two-digit-only pattern made
    * them invisible and wedged the shard on a claim conflict).
    */
  private val AttemptName = "^attempt-(\\d{2,9})\\.(claim|failed|aborted|done)\\.json$".r

  private[ingest] def attemptOf(name: String): Option[Int] = name match
    case AttemptName(n, _) => n.toIntOption.filter(_ >= 1)
    case _ => None

  /** Errors no retry of the same attempt can fix: stop the invocation. */
  def isFatal(e: StorageError): Boolean = e match
    case _: StorageError.NotFound | _: StorageError.MissingOrForbidden |
        _: StorageError.Unsupported =>
      true
    case StorageError.ServiceFailure(_, m) =>
      Seq("AccessDenied", "UnrecognizedClient", "ExpiredToken", "InvalidAccessKeyId")
        .exists(m.contains)
    case StorageError.RecordingFailed(o, _) => isFatal(o)
    case _ => false

  private[ingest] def bound(s: String): String = s.replace('\n', ' ').take(1000)

/** What the markers of one shard in one run say. */
private[ingest] final case class ShardState(
    claims: Set[Int],
    failed: Map[Int, String],
    aborted: Set[Int],
    done: Option[Int],
    exhausted: Boolean
):
  /** Claims with no outcome: attempts that died. */
  def interrupted: Seq[Int] =
    (claims -- failed.keySet -- aborted -- done.toSet).toSeq.sorted

  /** Failed attempts, the ones that use up the budget (aborted ones do not). */
  def countedFailures: Int = failed.size

  def attemptsUsed: Int = (claims ++ failed.keySet ++ aborted ++ done.toSet).size

  def nextAttempt: Int =
    (claims ++ failed.keySet ++ aborted ++ done.toSet).maxOption.getOrElse(0) + 1

  def lastFailure: Option[String] = failed.maxByOption(_._1).map(_._2)

  def report(shardId: String, maxAttempts: Int): ShardReport =
    val status =
      if done.isDefined then ShardStatus.Done
      else if exhausted || (failed.size + interrupted.size) >= maxAttempts then
        ShardStatus.DeadLettered
      else ShardStatus.Pending
    ShardReport(shardId, status, attemptsUsed, failed.size + interrupted.size, lastFailure)

private[ingest] object ShardState:
  def of(names: Seq[String], failures: Map[Int, String]): ShardState =
    val parsed = names.flatMap { n =>
      VectorIngestionDriver.attemptOf(n).map(i => i -> n.split('.')(1))
    }
    ShardState(
      parsed.collect { case (i, "claim") => i }.toSet,
      failures,
      parsed.collect { case (i, "aborted") => i }.toSet,
      parsed.collect { case (i, "done") => i }.minOption,
      names.contains(VectorIngestionDriver.ExhaustedFile)
    )
