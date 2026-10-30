package scholarchain.core.ids

import scholarchain.core.CoreError
import scholarchain.core.model.SourceType

import java.text.Normalizer
import java.util.Locale

/** Normalisation rules for the external identifiers that stable IDs are hashed from.
  *
  * All rules are locale-independent (`Locale.ROOT`) and use Unicode NFC, so the same raw input
  * yields the same normalised value on every machine.
  */
object Normalization:
  /** Generic source key: Unicode NFC, then trim leading and trailing whitespace. Case is kept
    * (DBLP and OpenAlex keys are case-sensitive). Rejects empty keys, keys with ISO control
    * characters, and keys longer than 1024 characters.
    */
  def sourceKey(raw: String): Either[CoreError, String] =
    if raw == null then Left(CoreError.MalformedId("source-key", "null", "key is null"))
    else
      val k = Normalizer.normalize(raw, Normalizer.Form.NFC).strip()
      if k.isEmpty then Left(CoreError.MalformedId("source-key", raw, "key is blank"))
      else if k.exists(Character.isISOControl) then
        Left(CoreError.MalformedId("source-key", raw, "key contains control characters"))
      else if k.length > 1024 then
        Left(CoreError.MalformedId("source-key", raw, "key longer than 1024 characters"))
      else Right(k)

  private def stripPrefixIgnoreCase(s: String, prefixes: Seq[String]): String =
    prefixes
      .find(p => s.regionMatches(true, 0, p, 0, p.length))
      .fold(s)(p => s.substring(p.length))

  private val DoiShape = "^10\\.[0-9]{4,9}/\\S+$".r

  /** DOI: trim; strip one of `https://doi.org/`, `http://doi.org/`, `https://dx.doi.org/`,
    * `http://dx.doi.org/`, `doi:` (case-insensitive); Unicode NFC; lowercase (DOIs are
    * case-insensitive). Must then match `10.<4-9 digits>/<non-space>`.
    */
  def doi(raw: String): Either[CoreError, String] =
    if raw == null then Left(CoreError.MalformedId("doi", "null", "DOI is null"))
    else
      val stripped = stripPrefixIgnoreCase(
        raw.strip(),
        Seq(
          "https://doi.org/",
          "http://doi.org/",
          "https://dx.doi.org/",
          "http://dx.doi.org/",
          "doi:"
        )
      )
      val d = Normalizer.normalize(stripped.strip(), Normalizer.Form.NFC).toLowerCase(Locale.ROOT)
      if DoiShape.matches(d) then Right(d)
      else Left(CoreError.MalformedId("doi", raw, "expected 10.<registrant>/<suffix>"))

  private val OrcidShape = "^[0-9]{4}-[0-9]{4}-[0-9]{4}-[0-9]{3}[0-9X]$".r

  /** ORCID iD: trim; strip `https://orcid.org/` or `http://orcid.org/` (case-insensitive);
    * uppercase the check character. Must match `dddd-dddd-dddd-dddX` and pass the ISO 7064
    * MOD 11-2 checksum.
    */
  def orcid(raw: String): Either[CoreError, String] =
    if raw == null then Left(CoreError.MalformedId("orcid", "null", "ORCID is null"))
    else
      val o = stripPrefixIgnoreCase(raw.strip(), Seq("https://orcid.org/", "http://orcid.org/"))
        .strip()
        .toUpperCase(Locale.ROOT)
      if !OrcidShape.matches(o) then
        Left(CoreError.MalformedId("orcid", raw, "expected dddd-dddd-dddd-dddX"))
      else if orcidCheckChar(o.filter(_.isDigit).take(15)) != o.last then
        Left(CoreError.MalformedId("orcid", raw, "ORCID checksum (ISO 7064 MOD 11-2) failed"))
      else Right(o)

  private[ids] def orcidCheckChar(first15Digits: String): Char =
    val total = first15Digits.foldLeft(0)((acc, c) => (acc + (c - '0')) * 2)
    val result = (12 - total % 11) % 11
    if result == 10 then 'X' else ('0' + result).toChar

  private val RorShape = "^0[0-9a-hjkmnp-tv-z]{6}[0-9]{2}$".r

  /** ROR ID: trim; strip `https://ror.org/` or `http://ror.org/` (case-insensitive); lowercase.
    * Must match `0` + 6 Crockford base32 characters + 2 digits.
    */
  def ror(raw: String): Either[CoreError, String] =
    if raw == null then Left(CoreError.MalformedId("ror", "null", "ROR ID is null"))
    else
      val r = stripPrefixIgnoreCase(raw.strip(), Seq("https://ror.org/", "http://ror.org/"))
        .strip()
        .toLowerCase(Locale.ROOT)
      if RorShape.matches(r) then Right(r)
      else Left(CoreError.MalformedId("ror", raw, "expected 0 + 6 base32 characters + 2 digits"))

  private val ArxivNew = "^[0-9]{4}\\.[0-9]{4,5}$".r
  private val ArxivOld = "^[a-z]+(-[a-z]+)*(\\.[A-Z]{2})?/[0-9]{7}$".r
  private val ArxivVersion = "v[0-9]+$".r

  /** arXiv identifier: trim; strip one of `https://arxiv.org/abs/`, `http://arxiv.org/abs/`,
    * `arxiv:` (case-insensitive); drop a trailing version suffix `v<digits>` (all versions are
    * the same work). Must then match the post-2007 form `YYMM.NNNN` / `YYMM.NNNNN` or the
    * pre-2007 form `archive(.SC)?/YYMMNNN` (for example `hep-th/9901001`, `math.GT/0309136`).
    * Case is kept: the pre-2007 subject class is uppercase by definition.
    */
  def arxiv(raw: String): Either[CoreError, String] =
    if raw == null then Left(CoreError.MalformedId("arxiv", "null", "arXiv ID is null"))
    else
      val stripped = stripPrefixIgnoreCase(
        raw.strip(),
        Seq("https://arxiv.org/abs/", "http://arxiv.org/abs/", "arxiv:")
      ).strip()
      val a = ArxivVersion.replaceFirstIn(stripped, "")
      if ArxivNew.matches(a) || ArxivOld.matches(a) then Right(a)
      else Left(CoreError.MalformedId("arxiv", raw, "expected YYMM.NNNNN or archive(.SC)/YYMMNNN"))

  private val NonAlphanumeric = "[^\\p{L}\\p{N}]+".r
  private val CombiningMark = "\\p{M}+".r

  /** Title normalisation used for `WorkRecord.normalizedTitle` (blocking and matching keys):
    *   1. lowercase with `Locale.ROOT`;
    *   2. Unicode NFKD (compatibility decomposition: ligatures and full-width forms split);
    *   3. remove every combining mark (`\p{M}`), so `é` becomes `e`;
    *   4. replace every run of characters that are not letters or digits (`\p{L}`, `\p{N}`)
    *      with one space;
    *   5. strip leading and trailing spaces, then Unicode NFC.
    *
    * The result is idempotent (`title(title(x)) == title(x)`). Rejects titles with no letters or
    * digits.
    */
  def title(raw: String): Either[CoreError, String] =
    if raw == null then Left(CoreError.InvalidField("title", "title is null"))
    else
      val lower = raw.toLowerCase(Locale.ROOT)
      val decomposed = Normalizer.normalize(lower, Normalizer.Form.NFKD)
      val unmarked = CombiningMark.replaceAllIn(decomposed, "")
      val spaced = NonAlphanumeric.replaceAllIn(unmarked, " ").strip()
      val t = Normalizer.normalize(spaced, Normalizer.Form.NFC)
      if t.isEmpty then Left(CoreError.InvalidField("title", "title has no letters or digits"))
      else Right(t)

  /** A version label or other short opaque token (policy, model, prompt, source version): must
    * be non-blank, have no leading or trailing whitespace, contain no ISO control characters,
    * and be at most 256 characters. Tokens are hashed verbatim, so they are not rewritten.
    */
  def token(field: String, s: String): Either[CoreError, String] =
    if s == null || s.isBlank then Left(CoreError.InvalidField(field, "must not be blank"))
    else if s.strip() != s then
      Left(CoreError.InvalidField(field, "must not have leading or trailing whitespace"))
    else if s.exists(Character.isISOControl) then
      Left(CoreError.InvalidField(field, "must not contain control characters"))
    else if s.length > 256 then
      Left(CoreError.InvalidField(field, "must be at most 256 characters"))
    else Right(s)

  /** Key normalisation for a given source namespace: ORCID iDs for `orcid`, ROR IDs for `ror`,
    * arXiv identifiers for `arxiv`, and the generic [[sourceKey]] rule for every other source.
    */
  def keyFor(source: SourceType, raw: String): Either[CoreError, String] = source match
    case SourceType.Orcid => orcid(raw)
    case SourceType.Ror => ror(raw)
    case SourceType.Arxiv => arxiv(raw)
    case _ => sourceKey(raw)

/** A normalised `(source, key)` anchor. Only constructible through [[SourceKey.of]]. */
final case class SourceKey private (source: SourceType, key: String)

object SourceKey:
  def of(source: SourceType, rawKey: String): Either[CoreError, SourceKey] =
    Normalization.keyFor(source, rawKey).map(k => new SourceKey(source, k))

  /** Deterministic total order: by source wire name, then by key (UTF-16 code units). */
  given Ordering[SourceKey] = Ordering.by(k => (k.source.wire, k.key))

/** How a work's stable ID is anchored: a DOI when one is known, else its source key. */
sealed trait WorkAnchor

object WorkAnchor:
  /** Holds a DOI already normalised by [[Normalization.doi]]; build it with [[WorkAnchor.doi]]. */
  final case class Doi private[WorkAnchor] (normalizedDoi: String) extends WorkAnchor
  final case class Source(key: SourceKey) extends WorkAnchor

  def doi(raw: String): Either[CoreError, WorkAnchor] = Normalization.doi(raw).map(new Doi(_))
