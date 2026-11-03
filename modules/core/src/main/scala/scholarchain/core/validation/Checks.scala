package scholarchain.core.validation

import scholarchain.core.CoreError
import scholarchain.core.ids.{IdKind, Normalization, StableRef}

/** Small, pure validation helpers. Each returns the list of errors it found (empty if valid). */
object Checks:
  def confidence(field: String, v: Double): List[CoreError] =
    if v.isNaN || v < 0.0 || v > 1.0 then List(CoreError.ConfidenceOutOfRange(field, v)) else Nil

  def nonBlank(field: String, s: String): List[CoreError] =
    if s == null || s.isBlank then List(CoreError.InvalidField(field, "must not be blank")) else Nil

  def nonNegative(field: String, n: Long): List[CoreError] =
    if n < 0 then List(CoreError.InvalidField(field, s"must be >= 0, was $n")) else Nil

  def atLeast(field: String, n: Long, min: Long): List[CoreError] =
    if n < min then List(CoreError.InvalidField(field, s"must be >= $min, was $n")) else Nil

  def finiteNonNegative(field: String, d: Double): List[CoreError] =
    if d.isNaN || d.isInfinite || d < 0.0 then
      List(CoreError.InvalidField(field, s"must be finite and >= 0, was $d"))
    else Nil

  def finite(field: String, d: Double): List[CoreError] =
    if d.isNaN || d.isInfinite then List(CoreError.InvalidField(field, s"must be finite, was $d"))
    else Nil

  def nonEmpty(field: String, xs: Iterable[?]): List[CoreError] =
    if xs.isEmpty then List(CoreError.InvalidField(field, "must not be empty")) else Nil

  def distinct[A](field: String, xs: Seq[A]): List[CoreError] =
    val dups = xs.groupBy(identity).collect { case (k, v) if v.size > 1 => k.toString }
    if dups.isEmpty then Nil
    else
      List(CoreError.InvalidField(field, s"duplicate values: ${dups.toList.sorted.mkString(", ")}"))

  def sameId(field: String, expected: String, found: String): List[CoreError] =
    if expected == found then Nil else List(CoreError.IdMismatch(field, expected, found))

  def kindIs(field: String, ref: StableRef, kind: IdKind): List[CoreError] =
    if ref.kind == kind then Nil
    else
      List(
        CoreError.MalformedId(
          kind.prefix,
          ref.value,
          s"$field must be a '${kind.prefix}:' identifier"
        )
      )

  /** Lifts an Either into an error list. */
  def from[A](e: Either[CoreError, A]): List[CoreError] = e.left.toSeq.toList

  private val UriShape = "^[a-z][a-z0-9+.-]*://[^\\s\\p{Cc}\\p{Cs}]+$".r

  /** Text that feeds a stable ID or hash must not hold a lone surrogate, because UTF-8 encodes one
    * as `?` and two different texts would then hash alike. A valid surrogate pair is accepted. See
    * the known limitation on [[scholarchain.core.ids.StableHash.encode]].
    */
  def wellFormed(field: String, s: String): List[CoreError] =
    if s != null && Normalization.hasLoneSurrogate(s) then
      List(CoreError.InvalidField(field, "must not contain a lone surrogate"))
    else Nil

  /** An absolute URI: `<lowercase scheme>://<rest>`, where the rest holds no whitespace, control
    * character, or lone surrogate. A space must be percent-encoded (`has%20space.xml`), as RFC 3986
    * requires. This checks shape only and does not decode, so a producer must pass the encoded form.
    */
  def uri(field: String, s: String): List[CoreError] =
    if s != null && UriShape.matches(s) then Nil
    else List(CoreError.InvalidField(field, s"not an absolute URI: $s"))

  /** A version label or opaque token, see [[scholarchain.core.ids.Normalization.token]]. */
  def token(field: String, s: String): List[CoreError] = from(Normalization.token(field, s))

  /** An ISO-8601 UTC instant in the canonical form produced by `java.time.Instant.toString`
    * (for example `2026-10-28T14:03:07Z` or `2026-10-28T14:03:07.250Z`). Requiring the
    * canonical form gives every instant exactly one spelling.
    */
  def instantUtc(field: String, s: String): List[CoreError] =
    val canonical =
      try Option(s).map(java.time.Instant.parse(_).toString)
      catch case _: java.time.format.DateTimeParseException => None
    if canonical.contains(s) then Nil
    else List(CoreError.InvalidField(field, s"expected a canonical ISO-8601 UTC instant: $s"))

  def kindIn(field: String, ref: StableRef, kinds: Set[IdKind]): List[CoreError] =
    if kinds.contains(ref.kind) then Nil
    else
      List(
        CoreError.InvalidField(
          field,
          s"must be one of ${kinds.map(_.prefix + ":").toList.sorted.mkString(", ")}; was ${ref.value}"
        )
      )
