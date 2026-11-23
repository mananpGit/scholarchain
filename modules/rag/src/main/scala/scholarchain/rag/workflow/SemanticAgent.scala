package scholarchain.rag.workflow

import scholarchain.core.config.DistanceMetric
import scholarchain.core.ids.{StableRef, TopicId}
import scholarchain.core.model.{TimeWindow, VectorDocumentType}
import scholarchain.rag.context.ContextHit
import scholarchain.rag.embedding.Embedder
import scholarchain.rag.text.Text
import scholarchain.storage.ports.{MetadataFilter, ObjectStore, VectorStore}

/** Runs a blocking call on a daemon thread and waits for it at most `millis` (fix round 2, item 6).
  * When the wait runs out the thread is interrupted and abandoned, and the call may keep running
  * until its own client timeouts end it. The caller's wait, not the call, is what is bounded.
  *
  * Fix round 3, minor 4: the pool is bounded. At most `maxThreads` threads exist (abandoned calls
  * included, since an abandoned call keeps its thread), and there is no queue (a direct hand-off):
  * when every thread is busy the call is refused at once with [[BoundedCall.Failure.Busy]] and the
  * caller does not wait. Idle threads end after `keepAliveSeconds`. Every thread is a daemon.
  */
final class BoundedCall(
    val maxThreads: Int,
    keepAliveSeconds: Long = 30,
    threadName: String = "scholarchain-bounded-call"
):
  import java.util.concurrent.{
    Callable,
    ExecutionException,
    RejectedExecutionException,
    SynchronousQueue,
    ThreadFactory,
    ThreadPoolExecutor,
    TimeUnit,
    TimeoutException
  }
  require(maxThreads >= 1, "maxThreads must be >= 1")

  private val factory: ThreadFactory = (r: Runnable) =>
    val t = Thread(r, threadName)
    t.setDaemon(true)
    t
  private val pool = ThreadPoolExecutor(
    0,
    maxThreads,
    keepAliveSeconds,
    TimeUnit.SECONDS,
    SynchronousQueue[Runnable](),
    factory,
    ThreadPoolExecutor.AbortPolicy()
  )

  /** Threads that exist now (running, abandoned or idle); never more than `maxThreads`. */
  def threadCount: Int = pool.getPoolSize

  /** The result, or why there is none. Never throws for a failure of `body`. */
  def attempt[A](millis: Long)(body: => A): Either[BoundedCall.Failure, A] =
    if millis <= 0 then Left(BoundedCall.Failure.TimedOut)
    else
      val task: Callable[A] = () => body
      try
        val f = pool.submit(task)
        try Right(f.get(millis, TimeUnit.MILLISECONDS))
        catch
          case _: TimeoutException =>
            f.cancel(true)
            Left(BoundedCall.Failure.TimedOut)
          case _: ExecutionException => Left(BoundedCall.Failure.Failed)
          case _: InterruptedException =>
            f.cancel(true)
            Thread.currentThread().interrupt()
            Left(BoundedCall.Failure.TimedOut)
      catch case _: RejectedExecutionException => Left(BoundedCall.Failure.Busy)

  def within[A](millis: Long)(body: => A): Option[A] = attempt(millis)(body).toOption

object BoundedCall:
  /** Why a bounded call gave no result. The details are fixed text. */
  enum Failure(val detail: String):
    case Busy extends Failure("embedder unavailable: too many calls are already in flight")
    case TimedOut extends Failure("query embedding failed or timed out")
    case Failed extends Failure("query embedding failed or timed out")

  /** Threads of the shared pool. */
  val DefaultMaxThreads: Int = 16

  /** The process-wide pool used when no other is given. */
  lazy val shared: BoundedCall = BoundedCall(DefaultMaxThreads)

  def within[A](millis: Long)(body: => A): Option[A] = shared.within(millis)(body)

/** Semantic retrieval limits.
  *
  * `maxExcerptBytes` (fix round 5, m1) caps every request-path read of a vector's text object,
  * through `ObjectStore.getAtMost`: a larger object is not downloaded, its hit carries no text,
  * and its excerpt is not quoted (the fixed reason [[SemanticContextAgent.ExcerptTooLarge]]).
  * Default [[SemanticLimits.DefaultMaxExcerptBytes]].
  */
final case class SemanticLimits(
    topKPerIndex: Int = 5,
    maxExcerptChars: Int = 1000,
    minScore: Double = 0.0,
    maxExcerptBytes: Long = SemanticLimits.DefaultMaxExcerptBytes
):
  require(topKPerIndex >= 1 && topKPerIndex <= 30, "topKPerIndex must be in [1, 30]")
  require(
    maxExcerptBytes >= 1 && maxExcerptBytes <= ObjectStore.MaxGetAtMostBytes,
    "maxExcerptBytes must be in [1, ObjectStore.MaxGetAtMostBytes]"
  )

object SemanticLimits:
  /** 64 KiB. Well above any semantic document this module renders (a profile or summary is a few
    * KiB; the largest field, an abstract of at most 20,000 code points, is off by default) and
    * small enough that one read cannot strain the request path.
    */
  val DefaultMaxExcerptBytes: Long = 64L * 1024

/** One semantic request: which index, the query text, and an exact metadata filter. */
final case class SemanticRequest(
    documentType: VectorDocumentType,
    query: String,
    filter: Option[MetadataFilter],
    subject: Option[String]
)

/** SemanticContextAgent: descriptive context from the S3 Vectors indexes, with vector scores and
  * source pointers (vector key, text URI checked against `textSha256`).
  *
  * Semantic items are never proof of a coauthorship edge or a numerical graph metric: they are
  * typed [[EvidenceClass.Semantic]], rendered in the untrusted data block, and the verifier refuses
  * any number or edge that only they support. Text that looks like instructions (for example
  * "ignore previous instructions") is kept as data and flagged.
  */
final class SemanticContextAgent(
    vectors: VectorStore,
    objects: ObjectStore,
    embedder: Embedder,
    indexes: Map[VectorDocumentType, String],
    metric: DistanceMetric,
    limits: SemanticLimits,
    deadline: Option[Deadline] = None,
    calls: BoundedCall = BoundedCall.shared,
    expectedModelVersion: Option[String] = None
):
  /** Requirement 11: the embedding model version every semantic hit must carry. It is the version
    * of the query embedder (`provider:modelId:dimension`, as [[scholarchain.rag.embedding.EmbeddingModelVersion]] writes it),
    * since a query vector is comparable only with vectors from the same model. When the caller
    * also names a configured version and it differs from the embedder's, no hit is usable.
    */
  val queryModelVersion: String =
    Seq(embedder.provider, embedder.modelId, embedder.dimension.toString).mkString(":")

  private def versionUsable(v: String): Boolean =
    v == queryModelVersion && expectedModelVersion.forall(_ == queryModelVersion)

  /** The query embedding, waited on for at most the time left before `deadline` (fix round 2,
    * item 6) on the bounded pool `calls` (fix round 3, minor 4). `Left` holds a fixed detail: the
    * deadline has passed, the wait ran out, embedding failed, or the pool is full (refused at once,
    * "embedder unavailable"). Error text is never kept (item 4).
    */
  private def embedQuery(text: String): Either[String, Array[Float]] =
    val failed = BoundedCall.Failure.Failed.detail
    deadline match
      case None => embedder.embedQuery(text).left.map(_ => failed)
      case Some(d) if d.expired => Left(failed)
      case Some(d) =>
        calls
          .attempt(d.remaining)(embedder.embedQuery(text))
          .left
          .map(_.detail)
          .flatMap(_.left.map(_ => failed))

  /** Fix round 5, M1: the check runs on the normalised text (NFKC, confusables folded, format
    * characters removed, case folded), with the broadened phrase list of [[UntrustedText]].
    */
  def looksLikeInstruction(s: String): Boolean = UntrustedText.looksLikeInstruction(s)

  /** The stored text of a vector, read with the size cap `limits.maxExcerptBytes` (m1) and checked
    * against its `textSha256`. `Left(true)` means the object is over the cap (never downloaded);
    * `Left(false)` any other failure. No store text is kept.
    */
  private def textOf(m: scholarchain.core.model.VectorMetadata): Either[Boolean, String] =
    objects.keyOf(m.textUri).toRight(false).flatMap { key =>
      objects.getAtMost(key, limits.maxExcerptBytes) match
        case Left(_: scholarchain.storage.StorageError.TooLarge) => Left(true)
        case Left(_) | Right(None) => Left(false)
        case Right(Some(bytes)) =>
          val text = new String(bytes, java.nio.charset.StandardCharsets.UTF_8)
          if scholarchain.core.ids.StableHash.textSha256(text) == m.textSha256 then Right(text)
          else Left(false)
    }

  def windowFilter(w: TimeWindow): MetadataFilter =
    MetadataFilter.And(
      Seq(
        MetadataFilter.EqNum("windowStart", w.startYear.toLong),
        MetadataFilter.EqNum("windowEnd", w.endYear.toLong)
      )
    )

  /** Runs the requests; a failure of one index is a missing-evidence note, not an error. No
    * request starts after the deadline.
    */
  def retrieve(requests: Seq[SemanticRequest]): AgentOutput =
    requests
      .map(r =>
        if deadline.exists(_.expired) then
          AgentOutput.missing(
            MissingCodes.SemanticUnavailable,
            s"${r.documentType.wire} skipped: workflow deadline"
          )
        else one(r)
      )
      .foldLeft(AgentOutput.empty)(_ ++ _)

  private def one(r: SemanticRequest): AgentOutput =
    indexes.get(r.documentType) match
      case None =>
        AgentOutput.missing(
          MissingCodes.SemanticUnavailable,
          s"no index for ${r.documentType.wire}"
        )
      case Some(index) =>
        // Fixed details only (fix round 2, item 4): never the embedder's or the store's text.
        embedQuery(r.query) match
          case Left(detail) =>
            AgentOutput.missing(
              MissingCodes.SemanticUnavailable,
              s"$detail for ${r.documentType.wire}"
            )
          case Right(q) =>
            vectors.query(index, q, limits.topKPerIndex, r.filter) match
              case Left(_) =>
                AgentOutput.missing(
                  MissingCodes.SemanticUnavailable,
                  s"vector query failed for ${r.documentType.wire}"
                )
              case Right(hits) =>
                var overCap = 0
                var staleModel = 0
                val items = hits.flatMap { h =>
                  ContextHit.fromVectorHit(h, metric).toOption.flatMap { c =>
                    if c.score < limits.minScore then None
                    else if !versionUsable(c.embeddingModelVersion) then
                      // Requirement 11: a hit embedded by another model is not comparable with
                      // the query vector; it is excluded before its text is read.
                      staleModel += 1
                      None
                    else
                      val read = h.metadata.toOption.map(textOf)
                      val tooLarge = read.exists(_.left.toOption.contains(true))
                      if tooLarge then overCap += 1
                      item(index, c, read.flatMap(_.toOption), r.subject, tooLarge)
                  }
                }
                AgentOutput(
                  items,
                  Option
                    .when(overCap > 0)(
                      MissingEvidence(
                        MissingCodes.SemanticUnavailable,
                        s"$overCap excerpt(s) over the ${limits.maxExcerptBytes}-byte cap not read for ${r.documentType.wire}"
                      )
                    )
                    .toSeq ++ Option
                    .when(staleModel > 0)(
                      MissingEvidence(
                        MissingCodes.SemanticUnavailable,
                        s"$staleModel hit(s) excluded for ${r.documentType.wire}: ${SemanticContextAgent.StaleModelVersion}"
                      )
                    )
                    .toSeq
                )

  /** A hit with no citable stable ID in its metadata is dropped: it could never be cited. */
  private def item(
      index: String,
      c: ContextHit,
      text: Option[String],
      subject: Option[String],
      tooLarge: Boolean = false
  ): Option[Evidence] =
    val excerpt = text.map(t => Text.clean(t, limits.maxExcerptChars))
    val flagged = text.exists(looksLikeInstruction)
    val refs = c.sourceRecordIds.flatMap(StableRef.parse(_).toOption)
    // The profile's own `Name:` line, so the verifier can check names against cited subjects.
    val name =
      if c.documentType != VectorDocumentType.ResearcherProfile then None
      else
        text
          .flatMap(_.linesIterator.find(_.startsWith("Name: ")).map(_.drop(6).strip()))
          .filter(_.nonEmpty)
    val profileOwner =
      Option.when(c.documentType == VectorDocumentType.ResearcherProfile)(c.entityId)
    Option.when(refs.nonEmpty)(
      Evidence.of(
        EvidenceKind.SemanticContext,
        (profileOwner.toSeq ++ subject.toSeq ++ c.sourceRecordIds.filter(
          _.startsWith("res:")
        )).distinct,
        name.map(n => "displayName" -> FactValue.Txt(n)).toSeq ++ Seq(
          "index" -> FactValue.Txt(index),
          "documentType" -> FactValue.Txt(c.documentType.wire),
          "entityId" -> FactValue.Txt(c.entityId),
          "vectorKey" -> FactValue.Txt(c.vectorKey),
          "embeddingModelVersion" -> FactValue.Txt(c.embeddingModelVersion),
          "textVerified" -> FactValue.Flag(text.isDefined),
          "instructionLikeText" -> FactValue.Flag(flagged),
          "excerptOverCap" -> FactValue.Flag(tooLarge)
        ),
        refs,
        Some(c.window),
        None,
        score = Some(c.score),
        pointer = Some(c.textUri),
        excerpt = excerpt,
        label = c.vectorKey
      )
    )

  /** Confirms a topic or institution name: the summary index proposes candidates by similarity,
    * and a candidate is accepted only if its stored summary names exactly that subject (`Topic:` or
    * `Institution:` line, normalised). Similarity alone never identifies an entity.
    */
  def confirmSubject(name: String, institution: Boolean): Option[String] =
    confirmSubjectChecked(name, institution).entityId

  /** [[confirmSubject]] with the requirement 11 model-version check (repair cycle 2, NEW-03): a
    * summary hit embedded by another model version than the query (`versionUsable`) is excluded
    * before its text is read, so it can never confirm a topic or institution ID. The result counts
    * the excluded hits; the caller records them as missing evidence with the fixed note
    * [[SemanticContextAgent.StaleModelVersion]] (the stored version is never echoed).
    */
  def confirmSubjectChecked(name: String, institution: Boolean): SubjectConfirmation =
    indexes.get(VectorDocumentType.TopicInstitutionSummary) match
      case None => SubjectConfirmation(None, 0)
      case Some(index) =>
        embedQuery(name).toOption.flatMap(q => vectors.query(index, q, 10, None).toOption) match
          case None => SubjectConfirmation(None, 0)
          case Some(hits) =>
            val label = if institution then "Institution: " else "Topic: "
            val want = PlanParser.folded(name)
            val (usable, stale) = hits
              .flatMap(h => h.metadata.toOption)
              .partition(m => versionUsable(m.embeddingModelVersion))
            val confirmed = usable
              .find { m =>
                val idOk =
                  if institution then m.entityId.startsWith("inst:")
                  else TopicId.parse(m.entityId).isRight
                idOk && textOf(m).toOption.exists { t =>
                  t.linesIterator.exists(l =>
                    l.startsWith(label) && PlanParser.folded(l.drop(label.length)) == want
                  )
                }
              }
              .map(_.entityId)
            SubjectConfirmation(confirmed, stale.size)

/** The outcome of [[SemanticContextAgent.confirmSubjectChecked]]: the confirmed entity ID, if any,
  * and how many summary hits were excluded because another embedding model version made them.
  */
final case class SubjectConfirmation(entityId: Option[String], staleModelHits: Int)

object SemanticContextAgent:
  /** The fixed reason an excerpt over `SemanticLimits.maxExcerptBytes` is not quoted (m1). */
  val ExcerptTooLarge: String =
    "the excerpt's text object is larger than the request-path size cap, so it was not read or quoted"

  /** The fixed reason a hit from another embedding model version is excluded (requirement 11).
    * Stored version strings are never echoed.
    */
  val StaleModelVersion: String =
    "embedded by a different embedding model version than the query, so not used as semantic evidence"
