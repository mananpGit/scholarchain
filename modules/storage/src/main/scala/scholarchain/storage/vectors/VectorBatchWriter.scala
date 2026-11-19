package scholarchain.storage.vectors

import scholarchain.core.config.DistanceMetric
import scholarchain.core.ids.{StableHash, VectorKey}
import scholarchain.core.model.VectorMetadata
import scholarchain.core.wire.Wire
import scholarchain.storage.StorageError
import scholarchain.storage.ports.{ObjectStore, VectorRecord, VectorStore}
import scholarchain.storage.retry.{JitterSource, RateLimiter, RetryPolicy, Sleeper}

/** One document to embed-and-store: its metadata, its embedding, and nothing else. The text itself
  * is already in ordinary S3 at `metadata.textUri`.
  */
final case class VectorDocument(metadata: VectorMetadata, embedding: Array[Float])

/** One rejected vector with its reasons, written to the rejected-records file. */
final case class RejectedVector(key: Option[String], entityId: String, reasons: List[String]):
  def toJson: ujson.Obj = ujson.Obj(
    "key" -> key.fold[ujson.Value](ujson.Null)(ujson.Str(_)),
    "entityId" -> entityId,
    "reasons" -> ujson.Arr.from(reasons.map(ujson.Str(_)))
  )

/** One truncation of filterable ID lists (never silent: reported per vector). */
final case class Truncation(key: String, droppedTopicIds: Int, droppedInstitutionIds: Int)

/** What happens when a key already holds a vector for different text (different `textSha256`). */
enum OnTextChange:
  /** Default: reject, so a key never silently starts to mean different text. */
  case Reject

  /** Replace, and list the key in the report (an intended re-embedding of changed text). */
  case Replace

/** The outcome of one `write`, always returned, including when it stopped early.
  *
  *   - `written`: vectors that landed (their keys in `writtenKeys`).
  *   - `metadataUpdated`: keys rewritten because stored metadata differed although the text and the
  *     model were unchanged (for example a new community or window).
  *   - `failure`: why the write stopped (for example retries exhausted on a batch, or the index
  *     could not be read); vectors after that point were not attempted and are listed in
  *     `notAttempted`.
  */
final case class VectorWriteReport(
    input: Int,
    written: Int,
    skippedUnchanged: Int,
    duplicatesCollapsed: Int,
    replaced: Seq[String],
    rejected: Seq[RejectedVector],
    truncations: Seq[Truncation],
    putCalls: Int,
    metadataUpdated: Seq[String] = Nil,
    writtenKeys: Seq[String] = Nil,
    notAttempted: Seq[String] = Nil,
    failure: Option[StorageError] = None
):
  def complete: Boolean = failure.isEmpty

/** Batch writer for one S3 Vectors index.
  *
  * Per document, in order (each failure is a rejection with a reason, never an exception):
  *   1. the metadata passes the core `VectorMetadata` contract;
  *   2. the embedding has the index spec's dimension and only finite values, and is not all zeros
  *      when the spec's `distanceMetric` is [[DistanceMetric.Cosine]]; the vector key is 1 to 1,024 characters (both documented
  *      PutInputVector rules, see [[S3VectorsRules]]);
  *   3. `textUri` names an object in the runtime bucket under the `semantic-context` prefix, and the
  *      stored object's SHA-256 equals `textSha256` (long text stays in S3; the vector holds only
  *      the reference);
  *   4. the filterable metadata fits 2 KB by [[VectorMetadataCodec.fit]] (truncations reported),
  *      and the encoded document passes [[VectorMetadataCodec.preSendViolations]] (no empty array,
  *      key and size limits, and the conservative writer rules);
  *   5. duplicate keys in the batch: identical text and model collapse to one; different text under
  *      one key rejects every copy;
  *   6. against the index: an existing vector whose whole stored metadata equals the new metadata
  *      is skipped as unchanged; same text and model with other metadata changed is rewritten
  *      (`metadataUpdated`); same text with a new model is re-embedded (`replaced`); a different
  *      `textSha256` is rejected or replaced per [[OnTextChange]].
  * Survivors are written in PutVectors calls of at most `batchSize` (<= 500) vectors, spaced by the
  * rate limiter, each call retried by the shared policy. A batch refused with a non-retryable error
  * is bisected down to the offending vectors, which are rejected; the rest land. Retries exhausted
  * on a batch stop the write. A write in which the store refused every one of at least 2 vectors
  * sent and accepted none ends with a `failure` (see [[VectorBatchWriter.wholesaleRefusal]]), so a
  * wholesale refusal never reads as `written = 0` with no failure. The report is returned in every
  * case.
  */
final class VectorBatchWriter(
    store: VectorStore,
    objects: ObjectStore,
    semanticContextPrefix: String,
    spec: VectorIndexSpec,
    retry: RetryPolicy,
    limiter: RateLimiter,
    batchSize: Int = 100,
    onTextChange: OnTextChange = OnTextChange.Reject
)(using Sleeper, JitterSource):
  require(batchSize >= 1 && batchSize <= VectorLimits.MaxPutBatch, "batchSize must be in [1, 500]")

  // Index name, dimension, and metric all come from the one spec, with no free-text or defaulted
  // metric, so they cannot disagree with each other or with the spec Terraform created.
  private val indexName: String = spec.name
  private val dimension: Int = spec.dimension
  private val zeroVectorForbidden: Boolean = spec.distanceMetric == DistanceMetric.Cosine

  private final case class Ready(key: VectorKey, doc: VectorDocument, fitted: VectorMetadata)

  /** Always returns a report; `report.failure` says whether and why it stopped early. */
  def write(docs: Seq[VectorDocument]): VectorWriteReport =
    val rejected = Vector.newBuilder[RejectedVector]
    val truncations = Vector.newBuilder[Truncation]

    val checked: Seq[Ready] = docs.flatMap { d =>
      val m = d.metadata
      val key = m.vectorKey(indexName).toOption
      def reject(rs: List[String]) =
        rejected += RejectedVector(key.map(_.value), m.entityId, rs); None
      Wire.validate(m) match
        case Left(es) => reject(es.map(_.toString))
        case Right(_) =>
          val k = key.get
          val vectorErrors =
            (if d.embedding.length != dimension then
               List(s"dimension ${d.embedding.length}, expected $dimension")
             else Nil) ++
              (if d.embedding.exists(f => f.isNaN || f.isInfinite) then
                 List("embedding has a non-finite value")
               else Nil) ++
              (if zeroVectorForbidden && d.embedding.forall(_ == 0.0f)
               then List("embedding is a zero vector (not allowed for the cosine metric)")
               else Nil) ++
              (if k.value.isEmpty || k.value.length > S3VectorsRules.MaxVectorKeyChars then
                 List(s"vector key must be 1 to ${S3VectorsRules.MaxVectorKeyChars} characters")
               else Nil)
          if vectorErrors.nonEmpty then reject(vectorErrors)
          else
            textCheck(m) match
              case Left(e) => reject(List(e))
              case Right(()) =>
                VectorMetadataCodec.fit(m) match
                  case Left(e) => reject(List(e))
                  case Right(f) =>
                    VectorMetadataCodec.preSendViolations(
                      k.value,
                      VectorMetadataCodec.encode(f.metadata)
                    ) match
                      case Nil =>
                        if f.truncated then
                          truncations += Truncation(
                            k.value,
                            f.droppedTopicIds,
                            f.droppedInstitutionIds
                          )
                        Some(Ready(k, d, f.metadata))
                      case vs => reject(vs.map(v => s"metadata refused before sending: $v"))
    }

    // Duplicate keys inside the batch.
    val byKey = checked.groupBy(_.key.value)
    var collapsed = 0
    val unique: Seq[Ready] = checked.map(_.key.value).distinct.flatMap { k =>
      val group = byKey(k)
      val versions = group.map(r => (r.fitted.textSha256, r.fitted.embeddingModelVersion)).distinct
      if versions.size == 1 then
        collapsed += group.size - 1
        Some(group.head)
      else
        group.foreach(r =>
          rejected += RejectedVector(
            Some(k),
            r.fitted.entityId,
            List("duplicate vector key in batch with different text")
          )
        )
        None
    }

    // Against what is already stored.
    store.get(indexName, unique.map(_.key)) match
      case Left(e) =>
        VectorWriteReport(
          docs.size,
          0,
          0,
          collapsed,
          Nil,
          rejected.result(),
          truncations.result(),
          0,
          notAttempted = unique.map(_.key.value),
          failure = Some(e)
        )
      case Right(existing) =>
        val stored = existing.map(s => s.key -> s.metadata).toMap
        var skipped = 0
        val replaced = Vector.newBuilder[String]
        val metadataUpdated = Vector.newBuilder[String]
        val toWrite = unique.filter { r =>
          stored.get(r.key.value) match
            case None => true
            case Some(Left(_)) =>
              // Stored metadata is malformed: overwrite it, and say so.
              replaced += r.key.value
              true
            case Some(Right(old)) if old == r.fitted =>
              // Same text, same model, and every other metadata field equal: nothing to do.
              skipped += 1
              false
            case Some(Right(old))
                if old.textSha256 == r.fitted.textSha256 && old.embeddingModelVersion == r.fitted.embeddingModelVersion =>
              // Same text and model, other metadata changed (community, topics, window, run...).
              metadataUpdated += r.key.value
              true
            case Some(Right(old)) if old.textSha256 == r.fitted.textSha256 =>
              replaced += r.key.value // same text, new model version: re-embedding
              true
            case Some(Right(_)) =>
              onTextChange match
                case OnTextChange.Reject =>
                  rejected += RejectedVector(
                    Some(r.key.value),
                    r.fitted.entityId,
                    List("existing vector key holds different text (textSha256 differs)")
                  )
                  false
                case OnTextChange.Replace =>
                  replaced += r.key.value
                  true
        }
        val written = Vector.newBuilder[String]
        var calls = 0
        var failure: Option[StorageError] = None
        var notAttempted = Vector.empty[String]

        val rejectedByStore = scala.collection.mutable.Set.empty[String]
        var firstRefusal: Option[StorageError] = None

        /** Writes one batch and returns how many vectors landed.
          *
          * Only a vector-specific refusal ([[VectorBatchWriter.isVectorSpecific]]: a validation
          * error, an invalid or oversized record) is isolated by bisection, so the good vectors land
          * and each bad one is rejected with the reason. Every other error is systemic (access
          * denied, missing index, exhausted retries, an unknown failure) and stops the whole write
          * at once.
          *
          * Bisection is stopped as systemic only when **no vector of the current top-level batch
          * has been accepted at any level** and the refused sub-batch has at least
          * [[VectorBatchWriter.MinSystemicSplit]] vectors. So a few genuinely bad vectors that end
          * up together (for example a split down to two bad neighbours) are rejected one by one and
          * the write continues, while a batch that the store refuses wholesale stops after a
          * bounded number of calls instead of one call per vector.
          */
        var acceptedInTop = false
        def putBatch(batch: Seq[Ready]): Either[StorageError, Int] =
          limiter.acquire()
          calls += 1
          retry
            .run(s"vector-batch:$indexName")(
              store.put(indexName, batch.map(r => VectorRecord(r.key, r.doc.embedding, r.fitted)))
            )
            .flatten match
            case Right(()) =>
              written ++= batch.map(_.key.value)
              acceptedInTop = true
              Right(batch.size)
            case Left(e) if !VectorBatchWriter.isVectorSpecific(e) => Left(e)
            case Left(e) if batch.size == 1 =>
              val r = batch.head
              rejected += RejectedVector(
                Some(r.key.value),
                r.fitted.entityId,
                List(s"refused by the store: ${e.describe}")
              )
              rejectedByStore += r.key.value
              if firstRefusal.isEmpty then firstRefusal = Some(e)
              Right(0)
            case Left(e) =>
              val (a, b) = batch.splitAt(batch.size / 2)
              for
                na <- putBatch(a)
                nb <- putBatch(b)
                n <-
                  if na == 0 && nb == 0 && !acceptedInTop && batch.size >= VectorBatchWriter.MinSystemicSplit
                  then
                    Left(
                      StorageError.ServiceFailure(
                        s"vector-batch:$indexName",
                        s"every vector of a ${batch.size}-vector batch was refused; stopping as systemic: ${e.describe}"
                      )
                    )
                  else Right(na + nb)
              yield n

        val batches = toWrite.grouped(batchSize).toVector
        batches.indices.foreach { i =>
          if failure.isEmpty then
            acceptedInTop = false
            putBatch(batches(i)) match
              case Right(_) => ()
              case Left(e) =>
                failure = Some(e)
                val done = written.result().toSet ++ rejectedByStore
                notAttempted = batches.drop(i).flatten.map(_.key.value).filterNot(done)
        }
        val ok = written.result()
        // A write in which the store refused every vector it was sent and accepted none is a
        // failure, whatever the batch sizes. Bisection alone stops as systemic only at
        // MinSystemicSplit or more vectors, so a small write refused wholesale (for example 3
        // vectors that all fail the same request validation) used to end with `failure = None`
        // and `written = 0`, which reads as success. The refused vectors stay listed in
        // `rejected` with the store's reason.
        if failure.isEmpty then
          VectorBatchWriter
            .wholesaleRefusal(indexName, toWrite.size, ok.size, rejectedByStore.size, firstRefusal)
            .foreach(e => failure = Some(e))
        VectorWriteReport(
          docs.size,
          ok.size,
          skipped,
          collapsed,
          replaced.result(),
          rejected.result(),
          truncations.result(),
          calls,
          metadataUpdated.result(),
          ok,
          notAttempted,
          failure
        )

  private def textCheck(m: VectorMetadata): Either[String, Unit] =
    objects.keyOf(m.textUri) match
      case None => Left(s"textUri is not in the runtime bucket s3://${objects.bucket}/")
      case Some(k) if !k.startsWith(semanticContextPrefix.stripSuffix("/") + "/") =>
        Left(s"textUri is not under the $semanticContextPrefix prefix")
      case Some(k) =>
        objects.head(k) match
          case Left(StorageError.MissingOrForbidden(_, key)) =>
            Left(s"text object missing or forbidden (S3 HeadObject 403): $key")
          case Left(e) => Left(s"text object unreadable: ${e.toString}")
          case Right(None) => Left("text object does not exist")
          case Right(Some(info)) if !info.sha256.contains(m.textSha256) =>
            Left(s"stored text hash ${info.sha256.getOrElse("absent")} differs from textSha256")
          case Right(Some(_)) => Right(())

object VectorBatchWriter:
  /** Smallest wholly refused sub-batch (with nothing accepted in its top-level batch) that stops a
    * write as systemic. Below it, refused vectors are rejected one by one.
    */
  val MinSystemicSplit: Int = 4

  /** The failure of a write whose store refused all of the `sent` vectors (at least 2) and
    * accepted none, or `None`. One refused vector alone stays a rejection: it cannot be told apart
    * from one bad vector.
    */
  def wholesaleRefusal(
      indexName: String,
      sent: Int,
      accepted: Int,
      refused: Int,
      first: Option[StorageError]
  ): Option[StorageError] =
    Option.when(sent >= 2 && accepted == 0 && refused == sent)(
      StorageError.ServiceFailure(
        s"vector-batch:$indexName",
        s"the store refused all $sent vectors of this write and accepted none; stopping as systemic: " +
          first.fold("no reason recorded")(_.describe)
      )
    )

  /** Errors that one vector can cause and that bisection can isolate: a request validation error
    * (HTTP 400 `ValidationException`) or a record refused before sending. Everything else is
    * systemic.
    */
  def isVectorSpecific(e: StorageError): Boolean = e match
    case _: StorageError.InvalidRecord | _: StorageError.TooLarge => true
    case StorageError.ServiceFailure(_, m) => m.startsWith("ValidationException")
    case _ => false

  /** Stores a document's text under the semantic-context key and returns its URI and hash, the
    * values the metadata's `textUri` and `textSha256` must carry.
    */
  def storeText(
      objects: ObjectStore,
      key: String,
      text: String
  ): Either[StorageError, (String, String)] =
    val bytes = text.getBytes(java.nio.charset.StandardCharsets.UTF_8)
    objects
      .putImmutable(key, bytes, "text/plain; charset=utf-8")
      .map(_ => (objects.uriOf(key), StableHash.textSha256(text)))
