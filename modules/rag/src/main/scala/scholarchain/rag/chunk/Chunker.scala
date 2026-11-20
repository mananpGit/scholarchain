package scholarchain.rag.chunk

import scholarchain.core.ids.StableHash
import scholarchain.rag.render.RenderedDocument
import scholarchain.rag.text.Text

/** Approximate token count, deterministic and deliberately conservative.
  *
  * `ceil(codePoints / 3)`. English text averages about 4 characters per token for common subword
  * tokenizers, so dividing by 3 over-estimates the count for prose and keeps chunks below their
  * nominal limit. The estimate is not the provider's tokenizer (Voyage's is not available offline
  * and would add a dependency); it only needs to be stable and on the safe side.
  */
object TokenEstimate:
  val CodePointsPerToken: Int = 3

  def approx(text: String): Int = approxFromCodePoints(Text.codePoints(text))

  def approxFromCodePoints(cp: Int): Int = (cp + CodePointsPerToken - 1) / CodePointsPerToken

/** Chunking limits, in approximate tokens ([[TokenEstimate]]).
  *
  * Limits relative to the embedding model (ASSUMPTION, not verified in this run: Voyage's public
  * documentation, https://docs.voyageai.com/docs/embeddings, lists a 32,000-token context length
  * per input for the voyage-4 series and voyage-3.5-lite; the repository holds no copy of it).
  *   - `Default` (512 max, 64 overlap) is about 1.6% of that context: small chunks keep each vector
  *     about one idea, which suits sentence-level retrieval of abstracts.
  *   - `HardCeiling` (8,000) is the largest `maxTokens` accepted: a quarter of the assumed
  *     context, so even a 2x error in the estimate stays inside it. The client also sends
  *     `truncation = false`, so an over-long input fails loudly instead of being cut silently.
  *   - Generated documents are never split; they are rejected above `GeneratedMaxTokens` (2,048),
  *     which the template caps keep far out of reach.
  *
  * `maxTokens` and `overlapTokens` come from core's `rag.chunking.*` configuration through
  * [[ChunkingPolicy.fromConfig]]; `Default` is the fallback when no configuration is loaded.
  */
final case class ChunkingPolicy private (maxTokens: Int, overlapTokens: Int):
  /** Names the algorithm and both parameters, so any change forces a re-embed. */
  def version: String = s"chunk.${ChunkingPolicy.Algorithm}-max$maxTokens-ovl$overlapTokens"

object ChunkingPolicy:
  val Algorithm: String = "s1"
  val HardCeiling: Int = 8000
  val GeneratedMaxTokens: Int = 2048
  val MinTokens: Int = 32

  /** The version token of the single-chunk policy used for every generated document. */
  val SingleChunkVersion: String = "chunk.single1"

  val Default: ChunkingPolicy = new ChunkingPolicy(512, 64)

  /** The policy from core's `rag.chunking` section. Core accepts `maxTokens` in [1, 8000] and
    * `overlapTokens` in [0, maxTokens); rag's splitter additionally needs `maxTokens >=`
    * [[MinTokens]] and `overlapTokens <= maxTokens / 2`. A configured value outside rag's rules is
    * refused with the reason, never clamped. Without configuration, callers use [[Default]]
    * (512/64, the same as core's defaults).
    */
  def fromConfig(c: scholarchain.core.config.ChunkingConfig): Either[String, ChunkingPolicy] =
    of(c.maxTokens, c.overlapTokens).left.map(e => s"rag.chunking: $e")

  def of(maxTokens: Int, overlapTokens: Int): Either[String, ChunkingPolicy] =
    if maxTokens < MinTokens || maxTokens > HardCeiling then
      Left(s"maxTokens must be in $MinTokens..$HardCeiling, was $maxTokens")
    else if overlapTokens < 0 || overlapTokens * 2 > maxTokens then
      Left(s"overlapTokens must be in 0..${maxTokens / 2}, was $overlapTokens")
    else Right(new ChunkingPolicy(maxTokens, overlapTokens))

/** One chunk of a document. `textSha256` is core [[StableHash.textSha256]] of exactly `text`,
  * the text that is embedded and whose hash goes into `VectorMetadata.textSha256`.
  */
final case class Chunk(ordinal: Int, text: String, textSha256: String, approxTokens: Int)

/** The chunks of one document and the chunker version that produced them. */
final case class ChunkedDocument(
    document: RenderedDocument,
    chunkerVersion: String,
    chunks: Seq[Chunk]
)

/** Deterministic chunking.
  *
  *   - Generated documents (every template with `generated = true`): exactly one chunk, ordinal 0,
  *     the whole text, version [[ChunkingPolicy.SingleChunkVersion]]. Their hash equals the
  *     document hash.
  *   - Longer text (licensed abstracts): [[split]] with the policy, version `policy.version`.
  */
object Chunker:
  def chunk(doc: RenderedDocument, policy: ChunkingPolicy): Either[String, ChunkedDocument] =
    if doc.template.generated then
      val tokens = TokenEstimate.approx(doc.text)
      if tokens > ChunkingPolicy.GeneratedMaxTokens then
        Left(
          s"${doc.template.token} ${doc.entityId}: generated document of ~$tokens tokens exceeds " +
            s"${ChunkingPolicy.GeneratedMaxTokens}"
        )
      else
        Right(
          ChunkedDocument(
            doc,
            ChunkingPolicy.SingleChunkVersion,
            Seq(Chunk(0, doc.text, doc.textSha256, tokens))
          )
        )
    else Right(ChunkedDocument(doc, policy.version, split(doc.text, policy)))

  /** A text unit and the separator that followed it in the source (`\n` or a space). */
  private final case class Piece(text: String, breakAfter: String):
    val cp: Int = Text.codePoints(text)

  /** Sentence-boundary splitter with overlap.
    *
    *   1. Lines are hard boundaries. Within a line, a sentence ends at `.`, `!` or `?` (optionally
    *      followed by closing quotes or brackets) followed by whitespace, unless the word before
    *      the period is a known abbreviation or a single letter (initials).
    *   2. A sentence longer than `maxTokens` is split at word boundaries; a single word longer than
    *      that is split at code points.
    *   3. Units are packed greedily into chunks of at most `maxTokens` (separators counted).
    *   4. The next chunk starts with the longest suffix of the previous chunk's units whose size is
    *      at most `overlapTokens` and that still leaves room for the next unit; every chunk adds at
    *      least one new unit, so the loop always terminates.
    *
    * Empty or blank text gives no chunks. Ordinals are 0, 1, 2, ... in text order.
    */
  def split(text: String, policy: ChunkingPolicy): Seq[Chunk] =
    val units = sentenceUnits(text).flatMap(u => fit(u, policy.maxTokens))
    if units.isEmpty then Nil
    else
      val max = policy.maxTokens
      def size(from: Int, until: Int): Int = // approx tokens of units [from, until)
        var cp = 0
        var i = from
        while i < until do
          cp += units(i).cp + (if i > from then 1 else 0)
          i += 1
        TokenEstimate.approxFromCodePoints(cp)
      val out = Vector.newBuilder[(Int, Int)]
      var start = 0
      var done = false
      while !done do
        var end = start + 1
        while end < units.size && size(start, end + 1) <= max do end += 1
        out += ((start, end))
        if end >= units.size then done = true
        else
          // Overlap: the smallest k in (start, end] with size(k, end) <= overlap and
          // size(k, end + 1) <= max. k = end means no overlap.
          var k = end
          var j = end - 1
          while j > start && size(j, end) <= policy.overlapTokens && size(j, end + 1) <= max do
            k = j
            j -= 1
          start = k
      out.result().zipWithIndex.map { case ((from, until), ordinal) =>
        val sb = new StringBuilder
        var i = from
        while i < until do
          sb.append(units(i).text)
          if i < until - 1 then sb.append(units(i).breakAfter)
          i += 1
        val t = sb.result()
        Chunk(ordinal, t, StableHash.textSha256(t), TokenEstimate.approx(t))
      }

  private val Abbreviations: Set[String] =
    Set(
      "e.g.",
      "i.e.",
      "et al.",
      "al.",
      "etc.",
      "vs.",
      "cf.",
      "fig.",
      "figs.",
      "eq.",
      "eqs.",
      "dr.",
      "prof.",
      "no.",
      "vol.",
      "pp.",
      "approx.",
      "resp.",
      "sec.",
      "ch."
    )

  private val Closers = "\"')]}”’"

  /** The sentence units [[split]] packs, before over-long sentences are cut (for inspection). */
  def sentences(text: String): Seq[String] = sentenceUnits(text).map(_.text)

  /** Splits into sentences; whitespace inside a sentence is collapsed to single spaces. */
  private def sentenceUnits(text: String): Seq[Piece] =
    val lines = Option(text)
      .getOrElse("")
      .split("\n", -1)
      .toSeq
      .map(l => l.trim.split("\\s+").filter(_.nonEmpty).toSeq)
      .filter(_.nonEmpty)
    lines.zipWithIndex.flatMap { (words, li) =>
      val sentences = Vector.newBuilder[String]
      val cur = Vector.newBuilder[String]
      var curEmpty = true
      words.foreach { w =>
        cur += w
        curEmpty = false
        val stem = w.reverse.dropWhile(c => Closers.indexOf(c) >= 0).reverse
        val endsSentence =
          stem.nonEmpty && ".!?".indexOf(stem.last) >= 0 &&
            !Abbreviations.contains(stem.toLowerCase(java.util.Locale.ROOT)) &&
            !(stem.length == 2 && stem.last == '.' && Character.isLetter(stem.head))
        if endsSentence then
          sentences += cur.result().mkString(" ")
          cur.clear()
          curEmpty = true
      }
      if !curEmpty then sentences += cur.result().mkString(" ")
      val ss = sentences.result()
      val lastLine = li == lines.size - 1
      ss.zipWithIndex.map { (s, si) =>
        Piece(s, if si == ss.size - 1 && !lastLine then "\n" else " ")
      }
    }

  /** Splits a unit that alone exceeds `max` tokens into word windows, then code-point pieces. */
  private def fit(u: Piece, max: Int): Seq[Piece] =
    if TokenEstimate.approxFromCodePoints(u.cp) <= max then Seq(u)
    else
      val maxCp = max * TokenEstimate.CodePointsPerToken
      val pieces = u.text.split(" ").toSeq.flatMap { w =>
        if Text.codePoints(w) <= maxCp then Seq(w)
        else
          val b = Vector.newBuilder[String]
          var i = 0
          while i < w.length do
            val end = w.offsetByCodePoints(i, math.min(maxCp, w.codePointCount(i, w.length)))
            b += w.substring(i, end)
            i = end
          b.result()
      }
      val windows = Vector.newBuilder[String]
      val cur = new StringBuilder
      pieces.foreach { p =>
        val candidate = if cur.isEmpty then p else cur.toString + " " + p
        if cur.nonEmpty && Text.codePoints(candidate) > maxCp then
          windows += cur.toString
          cur.clear()
          cur.append(p)
        else
          cur.clear()
          cur.append(candidate)
      }
      if cur.nonEmpty then windows += cur.toString
      val ws = windows.result()
      ws.zipWithIndex.map((w, i) => Piece(w, if i == ws.size - 1 then u.breakAfter else " "))
