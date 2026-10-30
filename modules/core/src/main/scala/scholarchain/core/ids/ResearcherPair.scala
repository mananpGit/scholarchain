package scholarchain.core.ids

import scholarchain.core.{CoreError, CoreErrorException}
import upickle.default.{ReadWriter, macroRW}

/** An unordered pair of distinct researchers in canonical order.
  *
  * Canonicalisation rule: the two IDs are ordered by `String.compareTo` on their wire form
  * (`res:<hex>`, pure ASCII, so this is also byte order); `low` is the smaller and `high` the
  * larger. Self-pairs are rejected. The constructor is private: [[ResearcherPair.of]] accepts
  * either order and canonicalises, while [[ResearcherPair.canonical]] (used on decode) accepts
  * only `low < high` and rejects anything else.
  *
  * Wire form: `{"low":"res:...","high":"res:..."}`.
  */
final case class ResearcherPair private (low: ResearcherId, high: ResearcherId):
  def contains(id: ResearcherId): Boolean = low == id || high == id

object ResearcherPair:
  /** Canonicalising smart constructor: `of(a, b) == of(b, a)`. */
  def of(a: ResearcherId, b: ResearcherId): Either[CoreError, ResearcherPair] =
    val c = a.value.compareTo(b.value)
    if c == 0 then Left(CoreError.SelfPair(a.value))
    else if c < 0 then Right(new ResearcherPair(a, b))
    else Right(new ResearcherPair(b, a))

  /** Strict constructor: accepts only an already canonical pair. */
  def canonical(low: ResearcherId, high: ResearcherId): Either[CoreError, ResearcherPair] =
    val c = low.value.compareTo(high.value)
    if c == 0 then Left(CoreError.SelfPair(low.value))
    else if c > 0 then Left(CoreError.NonCanonicalPair(low.value, high.value))
    else Right(new ResearcherPair(low, high))

  private final case class WirePair(low: ResearcherId, high: ResearcherId)
  private given wirePairRW: ReadWriter[WirePair] = macroRW

  given ReadWriter[ResearcherPair] =
    summon[ReadWriter[WirePair]].bimap[ResearcherPair](
      p => WirePair(p.low, p.high),
      w => canonical(w.low, w.high).fold(e => throw CoreErrorException(e), identity)
    )

  given Ordering[ResearcherPair] = Ordering.by(p => (p.low.value, p.high.value))
