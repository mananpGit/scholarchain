package scholarchain.rag.smoke

import scholarchain.rag.embedding.{Embedder, EmbeddingError, Embeddings, InputType}

import java.nio.charset.StandardCharsets.UTF_8
import java.security.MessageDigest

/** Deterministic offline stand-in for a semantic embedding model (test only).
  *
  * Feature hashing of lower-cased word tokens: each token adds +1 or -1 to one of `dimension`
  * buckets chosen by its SHA-256, and the vector is L2-normalised. Texts that share content words
  * are close in cosine distance. Stop words, the template's field labels, and hex identifiers are
  * ignored, so similarity comes from content (names, topics, titles), not layout.
  */
final class HashingEmbedder(val dimension: Int = 1024) extends Embedder:
  val provider: String = "test-hashing"
  val modelId: String = "hashing-v1"

  private val Ignored: Set[String] = Set(
    "the",
    "and",
    "for",
    "with",
    "who",
    "what",
    "works",
    "work",
    "joint",
    "about",
    "on",
    "of",
    "in",
    "researcher",
    "profile",
    "name",
    "window",
    "publications",
    "distinct",
    "coauthors",
    "weighted",
    "degree",
    "coreness",
    "bridge",
    "score",
    "community",
    "topics",
    "institutions",
    "frequent",
    "representative",
    "source",
    "dataset",
    "dblp",
    "collaboration",
    "members",
    "algorithm",
    "label",
    "propagation",
    "approximate",
    "membership",
    "depends",
    "connected",
    "component",
    "internal",
    "coauthor",
    "edges",
    "cross",
    "most",
    "none",
    "more",
    "topic",
    "summary",
    "leading",
    "researchers",
    "related",
    "approximate",
    "res",
    "work",
    "inst",
    "comp",
    "com"
  )

  def tokens(text: String): Seq[String] =
    text
      .toLowerCase(java.util.Locale.ROOT)
      .split("[^a-z0-9]+")
      .toSeq
      .filter(t =>
        t.length >= 3 && !Ignored.contains(t) && !t.matches("^[0-9a-f]{16,}$") && !t.matches(
          "^[0-9]+$"
        )
      )

  def vector(text: String): Array[Float] =
    val v = new Array[Double](dimension)
    tokens(text).foreach { t =>
      val h = MessageDigest.getInstance("SHA-256").digest(t.getBytes(UTF_8))
      val bucket = (((h(0) & 0xff) << 16) | ((h(1) & 0xff) << 8) | (h(2) & 0xff)) % dimension
      v(bucket) += (if (h(3) & 1) == 0 then 1.0 else -1.0)
    }
    val norm = math.sqrt(v.map(x => x * x).sum)
    if norm == 0.0 then
      v(0) = 1.0
      v.map(_.toFloat)
    else v.map(x => (x / norm).toFloat)

  def embed(texts: Seq[String], inputType: InputType): Either[EmbeddingError, Embeddings] =
    if texts.isEmpty then Left(EmbeddingError.InvalidInput("no texts"))
    else Right(Embeddings(texts.map(vector), httpCalls = 0, retries = 0, totalTokens = None))
