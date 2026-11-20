package scholarchain.rag.text

import java.math.{BigDecimal as JBigDecimal, RoundingMode}
import java.text.Normalizer

/** Deterministic text helpers shared by the rendering templates, the chunker, and the semantic
  * context. Nothing here reads the clock, the default locale, or a random source, so the same
  * input gives the same bytes on every JVM.
  */
object Text:

  /** The replacement for an ill-formed (lone) surrogate. UTF-8 would otherwise encode it as `?`,
    * which makes two different strings hash the same (see core `StableHash`).
    */
  private val Replacement = '�'

  /** One-line, bounded, normalised form of untrusted text (titles, names, abstracts).
    *
    *   - NFC normalisation;
    *   - lone surrogates become U+FFFD;
    *   - every ISO control character, line or paragraph separator, and whitespace run becomes one
    *     space, so untrusted text can never start a new line in a rendered document or in the
    *     semantic context (no forged field lines);
    *   - leading and trailing spaces are removed;
    *   - at most `maxCodePoints` code points; a longer value is cut and ends with `...`.
    */
  def clean(s: String, maxCodePoints: Int): String =
    require(maxCodePoints >= 4, "maxCodePoints must be >= 4")
    if s == null then ""
    else
      val fixed = replaceLoneSurrogates(Normalizer.normalize(s, Normalizer.Form.NFC))
      val sb = new java.lang.StringBuilder(fixed.length)
      var pendingSpace = false
      var i = 0
      while i < fixed.length do
        val cp = fixed.codePointAt(i)
        if isBlankCodePoint(cp) then pendingSpace = sb.length > 0
        else
          if pendingSpace then sb.append(' ')
          pendingSpace = false
          sb.appendCodePoint(cp)
        i += Character.charCount(cp)
      truncateCodePoints(sb.toString, maxCodePoints)

  /** The code points [[clean]] turns into spaces (and drops at the ends). */
  def isBlankCodePoint(cp: Int): Boolean =
    Character.isWhitespace(cp) || Character.isISOControl(cp) || Character.isSpaceChar(cp) ||
      cp == 0x2028 || cp == 0x2029

  /** Whether `s` is empty after [[clean]]: null, or only blank code points (including U+00A0 and
    * every other space separator, which `String.strip` keeps). Such a value is absent.
    */
  def isBlank(s: String): Boolean = s == null || s.codePoints().allMatch(isBlankCodePoint(_))

  /** Cuts `s` to at most `max` code points, ending with `...` when it was cut. */
  def truncateCodePoints(s: String, max: Int): String =
    val n = s.codePointCount(0, s.length)
    if n <= max then s
    else
      val keep = math.max(0, max - 3)
      val end = s.offsetByCodePoints(0, keep)
      s.substring(0, end).stripTrailing() + "..."

  def codePoints(s: String): Int = s.codePointCount(0, s.length)

  private def replaceLoneSurrogates(s: String): String =
    val sb = new java.lang.StringBuilder(s.length)
    var i = 0
    while i < s.length do
      val c = s.charAt(i)
      if Character.isHighSurrogate(c) && i + 1 < s.length && Character.isLowSurrogate(
          s.charAt(i + 1)
        )
      then
        sb.append(c).append(s.charAt(i + 1))
        i += 2
      else
        sb.append(if Character.isSurrogate(c) then Replacement else c)
        i += 1
    sb.toString

/** Locale-independent number formatting. Integers are plain digits with no grouping. Decimals use
  * a fixed number of places, half-even rounding, `.` as the separator, and never exponent
  * notation. A non-finite value renders as `n/a`, so it can never reach a document as `NaN`.
  */
object Fmt:
  def int(n: Long): String = n.toString

  def decimal(d: Double, places: Int): String =
    require(places >= 0 && places <= 12, "places must be in 0..12")
    if d.isNaN || d.isInfinite then "n/a"
    else
      val s = new JBigDecimal(d).setScale(places, RoundingMode.HALF_EVEN).toPlainString
      // -0.00 and 0.00 are the same fact.
      if s.startsWith("-") && s.forall(c => c == '-' || c == '0' || c == '.') then s.substring(1)
      else s

  /** `start-end`, the window form used everywhere in rag output. */
  def window(startYear: Int, endYear: Int): String = s"$startYear-$endYear"

  /** `1 work` / `2 works`. */
  def plural(n: Long, singular: String, plural: String): String =
    s"$n ${if n == 1 then singular else plural}"
