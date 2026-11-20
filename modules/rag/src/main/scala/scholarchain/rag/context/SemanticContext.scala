package scholarchain.rag.context

import scholarchain.core.config.DistanceMetric
import scholarchain.core.ids.StableRef
import scholarchain.core.model.{TimeWindow, VectorDocumentType, VectorMetadata}
import scholarchain.rag.text.{Fmt, Text}
import scholarchain.storage.ports.VectorHit

/** One retrieved vector, ready for the semantic context.
  *
  *   - `score`: higher is more similar ([[ContextHit.scoreFromDistance]]).
  *   - `excerpt`: a short piece of the stored text, when the caller fetched it; otherwise the
  *     reader follows `textUri` (the ordinary S3 object, checked against `textSha256`).
  *   - `sourceRecordIds`: the stable IDs a statement drawn from this hit may cite.
  */
final case class ContextHit(
    vectorKey: String,
    documentType: VectorDocumentType,
    entityId: String,
    window: TimeWindow,
    score: Double,
    excerpt: Option[String],
    textUri: String,
    textSha256: String,
    embeddingModelVersion: String,
    sourceRecordIds: Seq[String]
)

object ContextHit:
  /** Similarity from an S3 Vectors distance: `1 - d` for cosine (so 1 is identical), `1 / (1 + d)`
    * for Euclidean.
    */
  def scoreFromDistance(metric: DistanceMetric, distance: Double): Double = metric match
    case DistanceMetric.Cosine => 1.0 - distance
    case DistanceMetric.Euclidean => 1.0 / (1.0 + distance)

  /** Citation IDs recoverable from the vector metadata alone: the entity (when it is a stable ID,
    * not a graph-stage token), the researcher, and the topic and institution facets. Sorted and
    * distinct. The full set rendered into the document is `RenderedDocument.sourceRecordIds`.
    */
  def citationsFromMetadata(m: VectorMetadata): Seq[String] =
    (StableRef.parse(m.entityId).toOption.map(_.value).toSeq ++
      m.researcherId.map(_.value).toSeq ++ m.topicIds.map(_.value) ++
      m.institutionIds.map(_.value)).distinct.sorted

  /** Adapts a storage query hit. A hit without a distance or with malformed metadata is refused
    * with a reason (it can never be cited).
    */
  def fromVectorHit(
      hit: VectorHit,
      metric: DistanceMetric,
      excerpt: Option[String] = None,
      extraSourceRecordIds: Seq[String] = Nil
  ): Either[String, ContextHit] =
    (hit.distance, hit.metadata) match
      case (None, _) => Left(s"${hit.key}: no distance")
      case (_, Left(reasons)) => Left(s"${hit.key}: malformed metadata (${reasons.mkString("; ")})")
      case (Some(d), Right(m)) =>
        Right(
          ContextHit(
            hit.key,
            m.documentType,
            m.entityId,
            m.window,
            scoreFromDistance(metric, d),
            excerpt,
            m.textUri,
            m.textSha256,
            m.embeddingModelVersion,
            (citationsFromMetadata(m) ++ extraSourceRecordIds).distinct.sorted
          )
        )

/** Size limits for the semantic context. */
final case class ContextBudget(
    maxChars: Int,
    maxHits: Int,
    maxExcerptChars: Int,
    maxCitationsPerHit: Int
):
  require(maxChars >= 256, "maxChars must be >= 256")
  require(maxHits >= 1, "maxHits must be >= 1")
  require(maxExcerptChars >= 16, "maxExcerptChars must be >= 16")
  require(maxCitationsPerHit >= 1, "maxCitationsPerHit must be >= 1")

object ContextBudget:
  /** About 6,000 characters (roughly 1,500 tokens), 10 hits, 400-character excerpts. */
  val Default: ContextBudget = ContextBudget(6000, 10, 400, 16)

/** The serialized semantic context handed to the synthesis agent.
  *
  *   - `text`: the bounded serialization (at most `budget.maxChars` characters).
  *   - `included`: the hits in `text`, in output order.
  *   - `omittedKeys`: hits left out (over budget or `maxHits`, duplicates, or non-finite score),
  *     sorted.
  *   - `excerptsDropped`: included hits whose excerpt was removed to fit the budget.
  */
final case class SemanticContext(
    text: String,
    included: Seq[ContextHit],
    omittedKeys: Seq[String],
    excerptsDropped: Int
)

/** Format `semantic-context.v2`.
  *
  * {{{
  * semantic-context.v2 hits=<n> omitted=<m>
  * note: <Note, see below>
  * [1] score=0.8731 type=researcher-profile entity=res:... window=2016-2020 key=vec:...
  * cite: res:..., topic:...
  * uri: s3://.../researcher-profile/....txt sha256:...
  * text: <one-line excerpt>
  * [2] ...
  * }}}
  *
  * Ordering is by score (descending), then vector key, so equal inputs give equal bytes. Duplicate
  * keys keep the best-scoring copy. Excerpts are cleaned to one line ([[Text.clean]]), so text from
  * a document can never start a line that looks like a field or a new hit. When a block does not
  * fit, it is retried without its `text:` line; if it still does not fit, it and every later hit are
  * omitted (the output is always a prefix of the ranking).
  *
  * The [[Note]] (gate criterion 5) is line 2 of every context, before any hit. Its space is
  * reserved before any hit is placed, so the character budget can drop hits but never the note.
  * Excerpts are cleaned to one line and prefixed `text: `, so no excerpt can produce a second
  * `note:` line or override it.
  *
  * Version history: `v1` said "descriptive context only; exact counts, metrics, paths and
  * components come from the graph and metric stores". `v2` states that numbers inside the
  * excerpts are descriptive and never the answer source, adds community sizes, and names the
  * stores.
  */
object SemanticContext:
  val FormatVersion: String = "semantic-context.v2"
  val Note: String =
    "note: numbers in excerpts (counts, metrics, paths, components, community sizes) are " +
      "DESCRIPTIVE, never the answer source; exact values come only from the graph store " +
      "(Neptune) and metric stores (DynamoDB)"

  def render(
      hits: Seq[ContextHit],
      budget: ContextBudget = ContextBudget.Default
  ): SemanticContext =
    val (finite, nonFinite) = hits.partition(h => !h.score.isNaN && !h.score.isInfinite)
    val ranked = finite.sortBy(h => (-h.score, h.vectorKey))
    val seen = scala.collection.mutable.HashSet.empty[String]
    val (unique, dups) = ranked.partition(h => seen.add(h.vectorKey))
    // Upper bound of the header: counts can only be <= hits.size.
    val headerBound = header(hits.size, hits.size).length + 1 + Note.length + 1
    val blocks = Vector.newBuilder[(ContextHit, String, Boolean)]
    var used = headerBound
    var stopped = false
    var n = 0
    val it = unique.iterator
    val leftOut = Vector.newBuilder[String]
    while it.hasNext do
      val h = it.next()
      if stopped || n >= budget.maxHits then leftOut += h.vectorKey
      else
        val full = block(n + 1, h, budget, withText = true)
        val lean = block(n + 1, h, budget, withText = false)
        if used + full.length + 1 <= budget.maxChars then
          blocks += ((h, full, false))
          used += full.length + 1
          n += 1
        else if used + lean.length + 1 <= budget.maxChars then
          blocks += ((
            h,
            lean,
            h.excerpt.exists(e => Text.clean(e, budget.maxExcerptChars).nonEmpty)
          ))
          used += lean.length + 1
          n += 1
        else
          stopped = true
          leftOut += h.vectorKey
    val chosen = blocks.result()
    val omitted = (leftOut.result() ++ dups.map(_.vectorKey) ++ nonFinite.map(_.vectorKey)).sorted
    val text =
      (Seq(header(chosen.size, omitted.size), Note) ++ chosen.map(_._2)).mkString("\n")
    SemanticContext(text, chosen.map(_._1), omitted, chosen.count(_._3))

  private def header(hits: Int, omitted: Int): String =
    s"$FormatVersion hits=$hits omitted=$omitted"

  private def block(rank: Int, h: ContextHit, b: ContextBudget, withText: Boolean): String =
    val cites = h.sourceRecordIds.map(Text.clean(_, 100)).filter(_.nonEmpty).distinct.sorted
    val shown = cites.take(b.maxCitationsPerHit)
    val citeLine =
      if shown.isEmpty then "cite: none"
      else
        "cite: " + shown.mkString(", ") +
          (if cites.size > shown.size then s" (+${cites.size - shown.size} more)" else "")
    val head =
      s"[$rank] score=${Fmt.decimal(h.score, 4)} type=${h.documentType.wire} " +
        s"entity=${Text.clean(h.entityId, 300)} " +
        s"window=${Fmt.window(h.window.startYear, h.window.endYear)} key=${Text.clean(h.vectorKey, 300)}"
    val uri = s"uri: ${Text.clean(h.textUri, 1024)} ${Text.clean(h.textSha256, 80)}"
    val textLine = h.excerpt
      .map(e => Text.clean(e, b.maxExcerptChars))
      .filter(_.nonEmpty)
      .filter(_ => withText)
      .map("text: " + _)
    (Seq(head, citeLine, uri) ++ textLine).mkString("\n")
