package scholarchain.storage.fakes

import scholarchain.storage.ports.{EmbeddingError, TextEmbedder}

import java.nio.charset.StandardCharsets.UTF_8
import java.security.MessageDigest
import scala.collection.mutable

/** A deterministic [[TextEmbedder]] for tests in storage, rag and services. It calls no service:
  * each vector is derived from SHA-256 of `modelVersion` and the text, so the same text and model
  * always give the same non-zero, finite vector, and a different model gives a different one.
  *
  * Fault injection (all optional):
  *   - `transientFailures`: the next N calls fail with [[EmbeddingError.Transient]];
  *   - `failFromCall`: every call from this 1-based call number on fails transiently;
  *   - `fatalFromCall`: every call from this 1-based call number on fails with
  *     [[EmbeddingError.Fatal]];
  *   - `refuse`: texts matching it are refused with [[EmbeddingError.InvalidInput]];
  *   - `wrongCount`: the next call returns one vector too few.
  * Every call and every text sent is recorded (`calls`, `textsEmbedded`).
  */
final class DeterministicTextEmbedder(
    val modelVersion: String = "fake-embedding-v1",
    val dimension: Int = 1024,
    val maxBatchSize: Int = 32,
    override val maxBatchCharacters: Int = Int.MaxValue,
    val provider: String = "deterministic-fake"
) extends TextEmbedder:
  var transientFailures: Int = 0
  var failFromCall: Int = Int.MaxValue
  var fatalFromCall: Int = Int.MaxValue
  var refuse: String => Boolean = _ => false
  var wrongCount: Boolean = false

  var calls: Int = 0
  val textsEmbedded: mutable.ArrayBuffer[String] = mutable.ArrayBuffer.empty
  val batchSizes: mutable.ArrayBuffer[Int] = mutable.ArrayBuffer.empty

  def embed(texts: Seq[String]): Either[EmbeddingError, Seq[Array[Float]]] = synchronized {
    calls += 1
    batchSizes += texts.size
    if texts.size > maxBatchSize then
      Left(EmbeddingError.Fatal(s"batch of ${texts.size} exceeds maxBatchSize $maxBatchSize"))
    else if calls >= fatalFromCall then
      Left(EmbeddingError.Fatal("simulated authorization failure"))
    else if transientFailures > 0 then
      transientFailures -= 1
      Left(EmbeddingError.Transient("simulated throttling (HTTP 429)"))
    else if calls >= failFromCall then Left(EmbeddingError.Transient("simulated HTTP 503"))
    else
      val bad = texts.indices.filter(i => refuse(texts(i)))
      if bad.nonEmpty then Left(EmbeddingError.InvalidInput(bad, "simulated: input too long"))
      else
        textsEmbedded ++= texts
        val vs = texts.map(DeterministicTextEmbedder.vector(modelVersion, _, dimension))
        if wrongCount then
          wrongCount = false
          Right(vs.drop(1))
        else Right(vs)
  }

object DeterministicTextEmbedder:
  /** The vector the fake returns for `text` under `model`: 32-byte SHA-256 blocks expanded with a
    * counter, mapped to [-1, 1). Never all zero (a zero block maps to -1).
    */
  def vector(model: String, text: String, dimension: Int): Array[Float] =
    val out = new Array[Float](dimension)
    var i = 0
    var block = 0
    while i < dimension do
      val md = MessageDigest.getInstance("SHA-256")
      md.update(model.getBytes(UTF_8))
      md.update(0.toByte)
      md.update(text.getBytes(UTF_8))
      md.update(BigInt(block).toByteArray)
      val h = md.digest()
      var j = 0
      while j < h.length && i < dimension do
        out(i) = ((h(j) & 0xff) / 128.0f) - 1.0f
        i += 1
        j += 1
      block += 1
    out
