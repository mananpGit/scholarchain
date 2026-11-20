package scholarchain.storage.ingest

import scholarchain.core.config.S3VectorsConfig
import scholarchain.core.ids.{InstitutionId, ResearcherId, RunId, StableHash, TopicId}
import scholarchain.core.model.{RunLedgerEntry, VectorDocumentType, VectorMetadata}
import scholarchain.core.wire.{SchemaVersions, Wire}
import scholarchain.storage.ingest.JsonFields.{opt, strArr}
import scholarchain.storage.ports.ObjectStore
import scholarchain.storage.provenance.*
import scholarchain.storage.s3.{S3Area, S3Layout}
import scholarchain.storage.{Sha256, StorageError}

import java.nio.charset.StandardCharsets.UTF_8

/** A document rendered by rag from a profile-source record: its vector facets, its chunk number
  * (0 when not split), the exact text to embed, and the source record it was rendered from
  * (`sourceUri`, for example the profile-source shard URI with `#<type>/<entity>/<window>`).
  */
final case class RenderedDocument(
    facets: VectorFacets,
    chunkOrdinal: Int,
    text: String,
    sourceUri: String
)

/** One queued document: everything its vector metadata needs except the embedding model version
  * and the ingestion run ID, which the driver adds. The text itself is in S3 at `textUri`.
  */
final case class QueuedDocument(
    vectorKey: String,
    indexName: String,
    documentType: VectorDocumentType,
    entityId: String,
    chunkOrdinal: Int,
    researcherId: Option[String],
    windowStart: Int,
    windowEnd: Int,
    sourceDataset: String,
    topicIds: Seq[String],
    institutionIds: Seq[String],
    communityId: Option[String],
    textUri: String,
    textSha256: String,
    textCharacters: Int,
    sourceUri: String
):
  /** The vector metadata for `modelVersion` and the run `runId`, validated by the core contract. */
  def metadata(modelVersion: String, runId: RunId): Either[List[String], VectorMetadata] =
    QueuedDocument.metadataOf(this, modelVersion, runId)

  def toJson: ujson.Obj = ujson.Obj(
    "vectorKey" -> vectorKey,
    "indexName" -> indexName,
    "documentType" -> documentType.wire,
    "entityId" -> entityId,
    "chunkOrdinal" -> chunkOrdinal,
    "researcherId" -> opt(researcherId)(ujson.Str(_)),
    "windowStart" -> windowStart,
    "windowEnd" -> windowEnd,
    "sourceDataset" -> sourceDataset,
    "topicIds" -> strArr(topicIds),
    "institutionIds" -> strArr(institutionIds),
    "communityId" -> opt(communityId)(ujson.Str(_)),
    "textUri" -> textUri,
    "textSha256" -> textSha256,
    "textCharacters" -> textCharacters,
    "sourceUri" -> sourceUri
  )

object QueuedDocument:
  private def ids[A](
      field: String,
      xs: Seq[String],
      p: String => Either[scholarchain.core.CoreError, A]
  ): Either[List[String], Seq[A]] =
    val r = xs.map(x => p(x).left.map(e => s"$field: $e"))
    val bad = r.collect { case Left(e) => e }
    if bad.isEmpty then Right(r.collect { case Right(a) => a }) else Left(bad.toList)

  def metadataOf(
      d: QueuedDocument,
      modelVersion: String,
      runId: RunId
  ): Either[List[String], VectorMetadata] =
    val researcher = d.researcherId match
      case None => Right(None)
      case Some(r) => ResearcherId.parse(r).map(Some(_)).left.map(e => List(s"researcherId: $e"))
    val topics = ids("topicIds", d.topicIds, TopicId.parse)
    val insts = ids("institutionIds", d.institutionIds, InstitutionId.parse)
    val errors = researcher.left.toSeq.flatten ++ topics.left.toSeq.flatten ++
      insts.left.toSeq.flatten
    if errors.nonEmpty then Left(errors.toList)
    else
      val m = VectorMetadata(
        SchemaVersions.VectorMetadata.current,
        d.documentType,
        d.entityId,
        d.chunkOrdinal,
        researcher.toOption.flatten,
        d.windowStart,
        d.windowEnd,
        d.sourceDataset,
        topics.toOption.get,
        insts.toOption.get,
        d.communityId,
        modelVersion,
        d.textSha256,
        runId,
        d.textUri
      )
      Wire.validate(m).left.map(_.map(_.toString)).map(_ => m)

  def decode(v: ujson.Value): Either[List[String], QueuedDocument] = JsonFields.decode(v) { f =>
    for
      k <- f.str("vectorKey")
      ix <- f.str("indexName")
      dt <- f.str("documentType").flatMap { w =>
        val r = VectorDocumentType.values.find(_.wire == w)
        if r.isEmpty then f.errors += s"documentType: unknown '$w'"
        r
      }
      e <- f.str("entityId")
      c <- f.int("chunkOrdinal")
      r <- f.optStr("researcherId")
      ws <- f.int("windowStart")
      we <- f.int("windowEnd")
      ds <- f.str("sourceDataset")
      ts <- f.strs("topicIds")
      is <- f.strs("institutionIds")
      cm <- f.optStr("communityId")
      tu <- f.str("textUri")
      th <- f.str("textSha256")
      tc <- f.int("textCharacters")
      su <- f.str("sourceUri")
    yield QueuedDocument(k, ix, dt, e, c, r, ws, we, ds, ts, is, cm, tu, th, tc, su)
  }

  def renderShard(docs: Seq[QueuedDocument]): Array[Byte] =
    docs.map(d => ujson.write(d.toJson)).mkString("", "\n", "\n").getBytes(UTF_8)

  /** Documents of a shard, and malformed lines by 1-based line number. */
  def parseShard(bytes: Array[Byte]): (Seq[QueuedDocument], Seq[(Int, List[String])]) =
    val lines = new String(bytes, UTF_8).split('\n').toVector.zipWithIndex.filter(_._1.nonEmpty)
    val parsed = lines.map { (l, i) =>
      val r =
        try decode(ujson.read(l))
        catch case scala.util.control.NonFatal(e) => Left(List(s"not JSON: ${e.getMessage}"))
      (i + 1, r)
    }
    (parsed.collect { case (_, Right(d)) => d }, parsed.collect { case (n, Left(es)) => (n, es) })

/** One bounded shard of the queue. */
final case class QueueShard(
    shardId: String,
    key: String,
    documents: Int,
    sha256: String,
    documentTypes: Map[String, Int]
)

/** The manifest of an embedding work queue, written once at
  * `semantic-context/embedding-queue/run-<queue hex>/queue-manifest.json`. It is immutable (the
  * object store never overwrites), so shard status is not stored in it: status lives in per-run
  * attempt markers next to it and is summarised by each ingestion invocation (see
  * [[VectorIngestionDriver]]).
  */
final case class QueueManifest(
    manifestVersion: Int,
    queueRunId: String,
    stage: String,
    gitCommit: String,
    sourceDataset: String,
    maxDocumentsPerShard: Int,
    documents: Int,
    duplicatesCollapsed: Int,
    rejected: Int,
    rejectedUri: Option[String],
    inputUris: Seq[String],
    indexes: Map[String, String],
    shards: Seq[QueueShard]
):
  def toJson: ujson.Obj = ujson.Obj(
    "manifestVersion" -> manifestVersion,
    "kind" -> QueueManifest.Kind,
    "queueRunId" -> queueRunId,
    "stage" -> stage,
    "gitCommit" -> gitCommit,
    "sourceDataset" -> sourceDataset,
    "maxDocumentsPerShard" -> maxDocumentsPerShard,
    "documents" -> documents,
    "duplicatesCollapsed" -> duplicatesCollapsed,
    "rejected" -> rejected,
    "rejectedUri" -> opt(rejectedUri)(ujson.Str(_)),
    "inputUris" -> strArr(inputUris),
    "indexes" -> ujson.Obj.from(indexes.toSeq.sorted.map((k, v) => k -> ujson.Str(v))),
    "shards" -> ujson.Arr.from(
      shards.map(s =>
        ujson.Obj(
          "shardId" -> s.shardId,
          "key" -> s.key,
          "documents" -> s.documents,
          "sha256" -> s.sha256,
          "documentTypes" -> ujson.Obj.from(
            s.documentTypes.toSeq.sorted.map((k, v) => k -> ujson.Num(v))
          )
        )
      )
    )
  )

  def render: Array[Byte] = ujson.write(toJson, indent = 2).getBytes(UTF_8)

object QueueManifest:
  val Version: Int = 1
  val Kind: String = "scholarchain-embedding-queue"
  val FileName: String = "queue-manifest.json"

  def parse(bytes: Array[Byte]): Either[StorageError, QueueManifest] =
    JsonFields
      .parse(new String(bytes, UTF_8)) { f =>
        for
          v <- f.version("manifestVersion", Version)
          _ <- f.str("kind").filter { k =>
            if k != Kind then f.errors += s"kind: expected $Kind"
            k == Kind
          }
          q <- f.str("queueRunId")
          st <- f.str("stage")
          g <- f.str("gitCommit")
          ds <- f.str("sourceDataset")
          mx <- f.int("maxDocumentsPerShard")
          n <- f.int("documents")
          dc <- f.int("duplicatesCollapsed")
          rj <- f.int("rejected")
          ru <- f.optStr("rejectedUri")
          in <- f.strs("inputUris")
          indexes <- f.strMap("indexes")
          sh <- f.objs("shards")(g =>
            for
              id <- g.str("shardId"); k <- g.str("key"); d <- g.int("documents");
              h <- g.str("sha256"); t <- g.intMap("documentTypes")
            yield QueueShard(id, k, d, h, t)
          )
        yield QueueManifest(v, q, st, g, ds, mx, n, dc, rj, ru, in, indexes, sh)
      }
      .left
      .map(StorageError.InvalidRecord("QueueManifest", _))

/** What a render-and-enqueue run consumed. Its run ID (the queue run ID) is the [[LoadFacts]]
  * formula over these values, so enqueuing the same rendered documents again is a no-op.
  *
  *   - `inputUris`: the profile-source manifest URIs the documents were rendered from;
  *   - `inputChecksum`: the SHA-256 (`sha256:<hex>`) of that manifest (or of the sorted manifest
  *     hashes when there are several);
  *   - `rendererVersion`: rag's renderer or prompt version, a token;
  *   - `label`: distinguishes queues rendered from the same input (for example one per document
  *     type), a token.
  */
final case class EnqueueRequest(
    datasetId: String,
    gitCommit: String,
    inputUris: Seq[String],
    inputChecksum: String,
    rendererVersion: String,
    label: String = "all",
    maxDocumentsPerShard: Int = EnqueueRequest.DefaultMaxDocumentsPerShard,
    maxTextCharacters: Int = EnqueueRequest.DefaultMaxTextCharacters,
    stage: String = EnqueueRequest.DefaultStage,
    sourceRecordCount: Option[Long] = None,
    upstreamRejections: Seq[UpstreamRejection] = Nil,
    notMeaningful: Map[String, Long] = Map.empty
):
  require(
    maxDocumentsPerShard >= 1 && maxDocumentsPerShard <= EnqueueRequest.MaxDocumentsPerShardCap,
    s"maxDocumentsPerShard must be in [1, ${EnqueueRequest.MaxDocumentsPerShardCap}]"
  )
  require(maxTextCharacters >= 1, "maxTextCharacters must be >= 1")

  def notMeaningfulTotal: Long = notMeaningful.values.sum

/** A source record that rag refused before rendering it (it never becomes a document).
  * `sourceType` is a [[ProfileSourceType]] wire name; `reasons` is non-empty.
  */
final case class UpstreamRejection(entityId: String, sourceType: String, reasons: Seq[String])

object EnqueueRequest:
  /** `stage` value of a rejection refused upstream, by rag, before rendering. */
  val RenderStage: String = "render"

  /** `stage` value of a rejection refused by `enqueue`. */
  val EnqueueStage: String = "enqueue"

  val DefaultStage: String = "embedding-render"
  val DefaultMaxDocumentsPerShard: Int = 200
  val MaxDocumentsPerShardCap: Int = 5000
  val DefaultMaxTextCharacters: Int = 100000

/** The outcome of `enqueue`. `alreadyEnqueued` is true when the same request had already
  * succeeded: nothing was written and the stored manifest is returned.
  */
final case class EnqueueResult(
    manifest: QueueManifest,
    manifestUri: String,
    rejected: Seq[Rejection],
    alreadyEnqueued: Boolean,
    ledger: RunLedgerEntry
)

/** The embedding work queue in ordinary S3 (no SQS: that would be a new AWS resource).
  *
  * `enqueue` validates rendered documents, stores each text once at its content-addressed key
  * ([[S3Layout.documentTextKey]]), collapses identical duplicates and rejects conflicting ones
  * (same vector key, different text), sorts by `(documentType, vectorKey)`, cuts bounded shards
  * of at most `maxDocumentsPerShard` documents, and writes the shards and the manifest, with
  * provenance through [[LoadRecorder]]. Every object is immutable, so a re-run writes nothing new.
  */
final class EmbeddingQueue(
    objects: ObjectStore,
    layout: S3Layout,
    vectors: S3VectorsConfig,
    recorder: LoadRecorder
):
  def manifestKey(queueRunId: RunId): Either[StorageError, String] =
    layout.embeddingQueueKey(queueRunId, QueueManifest.FileName)

  def facts(req: EnqueueRequest): LoadFacts = LoadFacts(
    req.stage,
    req.datasetId,
    req.inputChecksum,
    req.gitCommit,
    Map(
      "embedding.renderer-version" -> req.rendererVersion,
      "embedding.queue.label" -> req.label,
      "embedding.queue.max-documents-per-shard" -> req.maxDocumentsPerShard.toString,
      "embedding.queue.max-text-characters" -> req.maxTextCharacters.toString
    ) ++ VectorDocumentType.values.map(t => s"embedding.index.${t.wire}" -> vectors.indexFor(t)),
    req.inputUris,
    Nil,
    0,
    0,
    0,
    Nil,
    Map.empty
  )

  def enqueue(
      req: EnqueueRequest,
      docs: Seq[RenderedDocument]
  ): Either[StorageError, EnqueueResult] =
    val base = facts(req)
    for
      _ <- EmbeddingQueue.checkUpstream(req, docs)
      runId <- base.runId
      done <- recorder.succeeded(base)
      result <- done match
        case Some(entry) =>
          for
            key <- manifestKey(runId)
            bytes <- objects.get(key).flatMap(_.toRight(StorageError.NotFound("s3", key)))
            m <- QueueManifest.parse(bytes)
          yield EnqueueResult(m, objects.uriOf(key), Nil, alreadyEnqueued = true, entry)
        case None =>
          for
            started <- recorder.begin(base)
            r <- body(req, base, started, docs).left.map(e => recorder.failWith(started, e))
          yield r
    yield result

  private final case class Checked(doc: QueuedDocument, text: String)

  private def body(
      req: EnqueueRequest,
      base: LoadFacts,
      started: RunLedgerEntry,
      docs: Seq[RenderedDocument]
  ): Either[StorageError, EnqueueResult] =
    val runId = started.runId
    val rejected = Vector.newBuilder[Rejection]
    def where(d: RenderedDocument) =
      s"${d.facets.documentType.wire}/${d.facets.entityId}/${d.facets.window.startYear}-${d.facets.window.endYear}/${d.chunkOrdinal}"
    val checked: Seq[Checked] = docs.flatMap { d =>
      val sha = StableHash.textSha256(d.text)
      val textProblems =
        (if d.text.isBlank then List("text-blank") else Nil) ++
          (if d.text.length > req.maxTextCharacters then
             List(s"text-too-long: ${d.text.length} > ${req.maxTextCharacters} characters")
           else Nil) ++
          (if d.text.exists(c => Character.isISOControl(c) && c != '\n' && c != '\t' && c != '\r')
           then List("text-control-characters")
           else Nil) ++
          (if d.sourceUri == null || d.sourceUri.isBlank then List("missing-source-uri") else Nil)
      val built = for
        key <- layout.documentTextKey(d.facets.documentType, sha).left.map(e => List(e.describe))
        index = vectors.indexFor(d.facets.documentType)
        qd0 = QueuedDocument(
          "",
          index,
          d.facets.documentType,
          d.facets.entityId,
          d.chunkOrdinal,
          d.facets.researcherId,
          d.facets.window.startYear,
          d.facets.window.endYear,
          d.facets.sourceDataset,
          d.facets.topicIds.distinct,
          d.facets.institutionIds.distinct,
          d.facets.communityId,
          objects.uriOf(key),
          sha,
          d.text.length,
          d.sourceUri
        )
        m <- qd0.metadata("validation-probe", runId)
        vk <- m.vectorKey(index).left.map(e => List(e.toString))
      yield qd0.copy(vectorKey = vk.value)
      (built, textProblems) match
        case (Right(q), Nil) => Some(Checked(q, d.text))
        case (b, tp) =>
          rejected += Rejection(
            "rendered-document",
            where(d),
            b.left.toSeq.flatten ++ tp,
            Some(EnqueueRequest.EnqueueStage)
          )
          None
    }
    var collapsed = 0
    val unique = checked.groupBy(_.doc.vectorKey).toSeq.flatMap { (k, group) =>
      if group.map(_.doc.textSha256).distinct.size == 1 then
        collapsed += group.size - 1
        Some(group.head)
      else
        // One rejection per copy, so every rendered document is accounted for exactly once.
        group.zipWithIndex.foreach { (_, i) =>
          rejected += Rejection(
            "rendered-document",
            s"$k#copy-${i + 1}",
            Seq(s"duplicate-vector-key-different-text: ${group.size} documents"),
            Some(EnqueueRequest.EnqueueStage)
          )
        }
        None
    }
    val sorted = unique.sortBy(c => (c.doc.documentType.wire, c.doc.vectorKey))
    val enqueueRejections = rejected.result()
    val upstream = req.upstreamRejections.map(u =>
      Rejection(u.sourceType, u.entityId, u.reasons, Some(EnqueueRequest.RenderStage))
    )
    val rejections = upstream ++ enqueueRejections
    val inputRecords =
      req.sourceRecordCount.getOrElse(docs.size.toLong + upstream.size + req.notMeaningfulTotal)
    for
      _ <- sorted
        .map(c => c.doc.textUri -> c.text)
        .distinctBy(_._1)
        .foldLeft[Either[StorageError, Unit]](Right(())) { case (acc, (uri, text)) =>
          acc.flatMap(_ =>
            objects
              .putImmutable(
                objects.keyOf(uri).get,
                text.getBytes(UTF_8),
                "text/plain; charset=utf-8"
              )
              .map(_ => ())
          )
        }
      shards <- sorted
        .grouped(req.maxDocumentsPerShard)
        .toVector
        .zipWithIndex
        .foldLeft[Either[StorageError, Vector[QueueShard]]](Right(Vector.empty)) {
          case (acc, (group, i)) =>
            acc.flatMap { v =>
              val id = EmbeddingQueue.shardId(i)
              val bytes = QueuedDocument.renderShard(group.map(_.doc))
              for
                key <- layout.embeddingQueueKey(runId, s"shards/$id.jsonl")
                _ <- objects.putImmutable(key, bytes, "application/x-ndjson")
              yield v :+ QueueShard(
                id,
                key,
                group.size,
                Sha256.ofBytes(bytes),
                group.groupBy(_.doc.documentType.wire).view.mapValues(_.size).toMap
              )
            }
        }
      rejectedKey <- layout.key(S3Area.Reports, req.stage, runId, "rejected-records.jsonl")
      rejectedBytes = RejectedRecords.render(rejections).getBytes(UTF_8)
      _ <-
        if rejections.isEmpty then Right(())
        else objects.putImmutable(rejectedKey, rejectedBytes, "application/x-ndjson").map(_ => ())
      manifest = QueueManifest(
        QueueManifest.Version,
        runId.value,
        req.stage,
        req.gitCommit,
        req.datasetId,
        req.maxDocumentsPerShard,
        sorted.size,
        collapsed,
        rejections.size,
        Option.when(rejections.nonEmpty)(objects.uriOf(rejectedKey)),
        req.inputUris,
        VectorDocumentType.values.map(t => t.wire -> vectors.indexFor(t)).toMap,
        shards
      )
      manifestKey <- manifestKey(runId)
      manifestBytes = manifest.render
      _ <- objects.putImmutable(manifestKey, manifestBytes, "application/json")
      finalFacts = base.copy(
        outputUris = Seq(objects.uriOf(manifestKey)),
        inputRecordCount = inputRecords,
        outputRecordCount = sorted.size.toLong,
        rejectedRecordCount = rejections.size.toLong,
        rejectedRecordUris = manifest.rejectedUri.toSeq,
        counters = RejectedRecords.summary(rejections).map((k, v) => s"rejected.$k" -> v) ++ Map(
          "source-records.input" -> inputRecords,
          "source-records.rendered" -> EmbeddingQueue.renderedRecords(docs).toLong,
          "source-records.rejected-upstream" -> upstream.size.toLong,
          "source-records.not-meaningful" -> req.notMeaningfulTotal,
          "documents.input" -> docs.size.toLong,
          "documents.queued" -> sorted.size.toLong,
          "documents.rejected-at-enqueue" -> enqueueRejections.size.toLong,
          "documents.duplicates-collapsed" -> collapsed.toLong,
          "shards" -> shards.size.toLong
        ) ++ req.notMeaningful.map((t, n) => s"source-records.not-meaningful.$t" -> n) ++ sorted
          .groupBy(_.doc.documentType.wire)
          .map((t, g) => s"documents.queued.$t" -> g.size.toLong)
      )
      ledger <- recorder.succeed(
        started,
        finalFacts,
        Seq(
          ArtifactOutput.objectOutput(
            "embedding-queue/manifest",
            objects.uriOf(manifestKey),
            "json",
            sorted.size.toLong,
            manifestBytes
          )
        )
      )
    yield EnqueueResult(
      manifest,
      objects.uriOf(manifestKey),
      rejections,
      alreadyEnqueued = false,
      ledger
    )

object EmbeddingQueue:
  def shardId(i: Int): String = f"shard-$i%05d"

  /** Distinct source records the documents were rendered from: `(documentType, entityId, window)`
    * (chunks of one record count once).
    */
  def renderedRecords(docs: Seq[RenderedDocument]): Int =
    docs.map(d => (d.facets.documentType, d.facets.entityId, d.facets.window)).distinct.size

  /** Checks the upstream accounting of a request before anything is written.
    *
    *   - every upstream rejection names an entity, a [[ProfileSourceType]] wire name and a reason;
    *   - every `notMeaningful` key is a [[ProfileSourceType]] wire name with a count >= 0;
    *   - when `sourceRecordCount` is given, it reconciles exactly:
    *     `sourceRecordCount = renderedRecords(docs) + upstreamRejections.size + notMeaningfulTotal`.
    *
    * The document-level identity, which `enqueue` guarantees by construction, is
    * `docs.size = queued + rejectedAtEnqueue + duplicatesCollapsed`. With one document per source
    * record the two combine into `input = output + rejected + notMeaningful + duplicatesCollapsed`.
    */
  def checkUpstream(req: EnqueueRequest, docs: Seq[RenderedDocument]): Either[StorageError, Unit] =
    val types = ProfileSourceType.values.map(_.wire).toSet
    val problems =
      req.upstreamRejections.zipWithIndex.flatMap { (u, i) =>
        Option.when(u.entityId == null || u.entityId.isBlank)(
          s"upstreamRejections[$i]: blank entityId"
        ) ++
          Option.when(!types(u.sourceType))(
            s"upstreamRejections[$i]: unknown sourceType '${u.sourceType}'"
          ) ++
          Option.when(u.reasons.isEmpty || u.reasons.exists(_.isBlank))(
            s"upstreamRejections[$i]: reasons must be non-empty"
          )
      } ++ req.notMeaningful.toSeq.flatMap { (t, n) =>
        Option.when(!types(t))(s"notMeaningful: unknown sourceType '$t'") ++
          Option.when(n < 0)(s"notMeaningful.$t: negative count $n")
      } ++ req.sourceRecordCount.toSeq.flatMap { n =>
        val accounted =
          renderedRecords(docs).toLong + req.upstreamRejections.size + req.notMeaningfulTotal
        Option.when(n != accounted)(
          s"sourceRecordCount $n does not reconcile: rendered records ${renderedRecords(docs)} + " +
            s"upstream rejections ${req.upstreamRejections.size} + not meaningful ${req.notMeaningfulTotal} = $accounted"
        )
      }
    if problems.isEmpty then Right(())
    else Left(StorageError.InvalidRecord("EnqueueRequest", problems.toList))

  /** Reads a queue manifest by URI. */
  def readManifest(
      objects: ObjectStore,
      uri: String
  ): Either[StorageError, (QueueManifest, Array[Byte])] =
    for
      key <- objects
        .keyOf(uri)
        .toRight(StorageError.InvalidRecord("QueueManifest", List(s"not in bucket: $uri")))
      bytes <- objects.get(key).flatMap(_.toRight(StorageError.NotFound("s3", key)))
      m <- QueueManifest.parse(bytes)
    yield (m, bytes)

  /** Reads one shard and checks its hash against the manifest. */
  def readShard(
      objects: ObjectStore,
      s: QueueShard
  ): Either[StorageError, (Seq[QueuedDocument], Seq[(Int, List[String])])] =
    for
      bytes <- objects.get(s.key).flatMap(_.toRight(StorageError.NotFound("s3", s.key)))
      _ <- Either.cond(
        Sha256.ofBytes(bytes) == s.sha256,
        (),
        StorageError.Conflict("s3", s.key, s"shard hash differs from the manifest (${s.sha256})")
      )
    yield QueuedDocument.parseShard(bytes)
