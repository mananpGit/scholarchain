package scholarchain.er.llm

import scholarchain.core.ids.StableHash
import scholarchain.er.decision.LlmTrace
import upickle.default.ReadWriter

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path}
import java.util.concurrent.ConcurrentHashMap
import scala.jdk.CollectionConverters.*

/** One cached adjudication. The key is a hash of the input hash, prompt version, model version, and
  * policy version, so a change to any of them misses the cache. The raw response is kept and
  * re-validated on every hit, so a cache entry can never bypass validation.
  */
final case class CachedAdjudication(
    key: String,
    inputHash: String,
    promptVersion: String,
    modelVersion: String,
    policyVersion: String,
    candidateId: String,
    rawResponse: String
) derives ReadWriter

object AdjudicationCache:
  def key(
      inputHash: String,
      promptVersion: String,
      modelVersion: String,
      policyVersion: String
  ): String =
    StableHash.textSha256(
      Seq(inputHash, promptVersion, modelVersion, policyVersion).mkString("\u0000")
    )

/** Thread-safe in-memory cache, loadable from and saved to a JSON Lines file (sorted by key). */
final class AdjudicationCache:
  private val entries = ConcurrentHashMap[String, CachedAdjudication]()
  @volatile private var hitCount = 0L
  @volatile private var missCount = 0L

  def get(key: String): Option[CachedAdjudication] =
    val e = Option(entries.get(key))
    synchronized { if e.isDefined then hitCount += 1 else missCount += 1 }
    e

  def put(e: CachedAdjudication): Unit = entries.put(e.key, e)
  def size: Int = entries.size
  def hits: Long = hitCount
  def misses: Long = missCount

  def load(file: Path): Int =
    if Files.exists(file) then
      Files.readAllLines(file, UTF_8).asScala.filter(_.nonEmpty).foreach { line =>
        val e = upickle.default.read[CachedAdjudication](line)
        entries.put(e.key, e)
      }
    entries.size

  def save(file: Path): Unit =
    Files.createDirectories(file.getParent)
    val lines = entries.values.asScala.toSeq.sortBy(_.key).map(upickle.default.write(_))
    Files.write(file, (lines.mkString("\n") + (if lines.isEmpty then "" else "\n")).getBytes(UTF_8))

/** Runs one adjudication: cache lookup, client call on a miss, strict validation. Invalid output
  * yields a trace with `valid = false`, which the decision engine turns into UNRESOLVED.
  */
final class Adjudicator(
    client: LlmClient,
    cache: AdjudicationCache,
    promptVersion: String,
    policyVersion: String
):
  def clientTrusted: Boolean = client.trusted

  def adjudicate(req: AdjudicationRequest): LlmTrace =
    val inputHash = req.inputHash
    val k = AdjudicationCache.key(inputHash, promptVersion, client.modelVersion, policyVersion)
    val (raw, hit) = cache.get(k) match
      case Some(e) => (Right(e.rawResponse), true)
      case None =>
        val out = client.complete(AdjudicationPrompt.render(req), req)
        out.foreach { r =>
          cache.put(
            CachedAdjudication(
              k,
              inputHash,
              promptVersion,
              client.modelVersion,
              policyVersion,
              req.candidateId,
              r
            )
          )
        }
        (out, false)
    raw match
      case Left(err) =>
        LlmTrace(
          client.modelVersion,
          promptVersion,
          None,
          valid = false,
          Seq(s"client-error"),
          hit,
          applied = false
        )
      case Right(text) =>
        AdjudicationSchema.validate(text, req) match
          case Right(resp) =>
            LlmTrace(
              client.modelVersion,
              promptVersion,
              Some(resp.outcome),
              valid = true,
              Nil,
              hit,
              applied = false
            )
          case Left(errors) =>
            LlmTrace(
              client.modelVersion,
              promptVersion,
              None,
              valid = false,
              errors,
              hit,
              applied = false
            )
