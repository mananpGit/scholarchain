package scholarchain.core.ids

import scholarchain.core.CoreError
import scholarchain.core.model.{IdentifierType, SourceType}

import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.charset.{CharacterCodingException, CodingErrorAction}
import java.text.Normalizer
import java.util.Locale

/** A URL classified as the exact identifier it denotes ([[Normalization.urlIdentifier]]).
  * `value` is normalised under `identifierType`. Not a wire record.
  */
final case class UrlIdentifier(identifierType: IdentifierType, value: String)

/** Normalisation rules for the external identifiers that stable IDs are hashed from.
  *
  * All rules are locale-independent (`Locale.ROOT`) and use Unicode NFC, so the same raw input
  * yields the same normalised value on every machine.
  */
object Normalization:
  /** True when `s` holds a surrogate that is not half of a valid pair. Stable IDs hash UTF-8, and
    * Java encodes such a surrogate as `?`, so it would make different strings share an ID.
    */
  private[core] def hasLoneSurrogate(s: String): Boolean =
    s.codePoints().anyMatch(cp => cp >= Character.MIN_SURROGATE && cp <= Character.MAX_SURROGATE)

  /** Generic source key: Unicode NFC, then trim leading and trailing whitespace. Case is kept
    * (DBLP and OpenAlex keys are case-sensitive). Rejects empty keys, keys with ISO control
    * characters or a lone surrogate, and keys longer than 1024 UTF-16 code units (a supplementary
    * character counts as two). The whole key is hashed, so the limit never truncates.
    */
  def sourceKey(raw: String): Either[CoreError, String] =
    if raw == null then Left(CoreError.MalformedId("source-key", "null", "key is null"))
    else
      val k = Normalizer.normalize(raw, Normalizer.Form.NFC).strip()
      if k.isEmpty then Left(CoreError.MalformedId("source-key", raw, "key is blank"))
      else if k.exists(Character.isISOControl) then
        Left(CoreError.MalformedId("source-key", raw, "key contains control characters"))
      else if hasLoneSurrogate(k) then
        Left(CoreError.MalformedId("source-key", raw, "key contains a lone surrogate"))
      else if k.length > 1024 then
        Left(CoreError.MalformedId("source-key", raw, "key longer than 1024 characters"))
      else Right(k)

  private def stripPrefixIgnoreCase(s: String, prefixes: Seq[String]): String =
    prefixes
      .find(p => s.regionMatches(true, 0, p, 0, p.length))
      .fold(s)(p => s.substring(p.length))

  private val DoiShape = "^10\\.[0-9]{4,9}/[^\\s\\p{Z}\\p{Cc}\\p{Cf}\\p{Cs}\\p{Co}]+$".r

  /** DOI: trim; strip one of `https://doi.org/`, `http://doi.org/`, `https://dx.doi.org/`,
    * `http://dx.doi.org/`, `doi:` (case-insensitive); Unicode NFC; lowercase (DOIs are
    * case-insensitive). Must then match `10.<4-9 digits>/<suffix>`, where the suffix holds no
    * whitespace or separator (`\p{Z}`), control (`\p{Cc}`), format (`\p{Cf}`), surrogate, or
    * private-use character. Such a character would make two DOIs look identical but hash apart.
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

  private val OpenAlexShape = "^[A-Z][0-9]+$".r

  /** OpenAlex ID: trim; strip `https://openalex.org/` or `http://openalex.org/`
    * (case-insensitive); uppercase. Must match one entity letter followed by digits (`W2741809807`,
    * `A5023888391`, `I...`, `S...`, `T...`). Hierarchy URLs such as `https://openalex.org/fields/17`
    * are not entity IDs and are rejected.
    *
    * [[keyFor]] does not apply this rule, because the source keys of OpenAlex records are opaque
    * under the generic rule. Call it before [[SourceKey.of]] so that a URL and a bare ID give the
    * same key.
    */
  def openAlex(raw: String): Either[CoreError, String] =
    if raw == null then Left(CoreError.MalformedId("openalex", "null", "OpenAlex ID is null"))
    else
      val o =
        stripPrefixIgnoreCase(raw.strip(), Seq("https://openalex.org/", "http://openalex.org/"))
          .strip()
          .toUpperCase(Locale.ROOT)
      if OpenAlexShape.matches(o) then Right(o)
      else Left(CoreError.MalformedId("openalex", raw, "expected <entity letter><digits>"))

  private val SemanticScholarShape = "^([0-9a-f]{40}|[1-9][0-9]*)$".r
  private val SemanticScholarPages = Seq(
    "https://www.semanticscholar.org/paper/",
    "https://www.semanticscholar.org/author/"
  )

  /** Semantic Scholar ID: trim; strip `https://api.semanticscholar.org/CorpusID:` or `CorpusID:`
    * (case-insensitive); for a `https://www.semanticscholar.org/paper/...` or `/author/...` page
    * URL keep the last path segment; lowercase. Must then be a 40-hex paper ID or a decimal corpus
    * or author ID without leading zeros.
    *
    * A paper's 40-hex ID and its corpus ID are two spellings that this rule cannot unify, and a
    * corpus ID can equal an author ID, so exact-identifier joins also key on the entity kind (see
    * [[scholarchain.core.model.ExactIdentifierEntry]]). [[keyFor]] does not apply this rule; call
    * it before [[SourceKey.of]].
    */
  def semanticScholar(raw: String): Either[CoreError, String] =
    if raw == null then
      Left(CoreError.MalformedId("semanticscholar", "null", "Semantic Scholar ID is null"))
    else
      val trimmed = raw.strip()
      val isPage = SemanticScholarPages.exists(p => trimmed.regionMatches(true, 0, p, 0, p.length))
      val id =
        if isPage then trimmed.substring(trimmed.lastIndexOf('/') + 1)
        else
          stripPrefixIgnoreCase(
            trimmed,
            Seq("https://api.semanticscholar.org/corpusid:", "corpusid:")
          )
      val s = id.strip().toLowerCase(Locale.ROOT)
      if SemanticScholarShape.matches(s) then Right(s)
      else Left(CoreError.MalformedId("semanticscholar", raw, "expected 40 hex or a decimal ID"))

  // ---- repository URLs ------------------------------------------------------------------

  private val UrlShape = "^([A-Za-z][A-Za-z0-9+.-]*)://([^/?#]*)([^?#]*)(\\?[^#]*)?(#.*)?$".r
  private val HostLabel = "[\\p{L}\\p{N}](?:[\\p{L}\\p{N}-]*[\\p{L}\\p{N}])?"
  private val HostShape = s"^$HostLabel(?:\\.$HostLabel)+$$".r
  private val AuthorityShape = "^(.*?)(?::([0-9]*))?$".r
  private val ArxivUrlPath = "^/(abs|pdf)/(.+)$".r
  private val DoiHosts = Set("doi.org", "dx.doi.org")
  private val ArxivHosts = Set("arxiv.org", "export.arxiv.org")
  private val MaxUrlLength = 2048

  private def isUnreserved(c: Char): Boolean =
    (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') ||
      c == '-' || c == '.' || c == '_' || c == '~'

  private def hexValue(c: Char): Int = Character.digit(c, 16)

  /** RFC 3986 section 6.2.2 percent-encoding normalisation: an escape of an unreserved character
    * is decoded, every other escape is kept with uppercase hex digits. A `%` not followed by two hex
    * digits is refused.
    */
  private def normaliseEscapes(s: String): Either[String, String] =
    val out = new StringBuilder
    var i = 0
    var error: Option[String] = None
    while error.isEmpty && i < s.length do
      val c = s.charAt(i)
      if c != '%' then
        out.append(c)
        i += 1
      else if i + 2 < s.length && hexValue(s.charAt(i + 1)) >= 0 && hexValue(s.charAt(i + 2)) >= 0
      then
        val v = (hexValue(s.charAt(i + 1)) << 4) | hexValue(s.charAt(i + 2))
        if v < 0x80 && isUnreserved(v.toChar) then out.append(v.toChar)
        else out.append('%').append(s.substring(i + 1, i + 3).toUpperCase(Locale.ROOT))
        i += 3
      else error = Some("malformed percent escape")
    error.toLeft(out.toString)

  /** Full percent-decoding as UTF-8 (used only for the DOI inside a doi.org URL). */
  private def percentDecode(s: String): Either[String, String] =
    val bytes = new java.io.ByteArrayOutputStream
    var i = 0
    var error: Option[String] = None
    while error.isEmpty && i < s.length do
      val c = s.charAt(i)
      if c != '%' then
        val cp = s.codePointAt(i)
        bytes.writeBytes(new String(Character.toChars(cp)).getBytes(UTF_8))
        i += Character.charCount(cp)
      else if i + 2 < s.length && hexValue(s.charAt(i + 1)) >= 0 && hexValue(s.charAt(i + 2)) >= 0
      then
        bytes.write((hexValue(s.charAt(i + 1)) << 4) | hexValue(s.charAt(i + 2)))
        i += 3
      else error = Some("malformed percent escape")
    error.toLeft(()).flatMap { _ =>
      try
        Right(
          UTF_8
            .newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes.toByteArray))
            .toString
        )
      catch case _: CharacterCodingException => Left("percent escapes are not UTF-8")
    }

  /** Removes every leading `www.` label that leaves a dotted host behind. */
  @annotation.tailrec
  private def dropWww(host: String): String =
    if host.startsWith("www.") && host.indexOf('.', 4) > 0 then dropWww(host.substring(4))
    else host

  /** The URL forms [[urlIdentifier]] can return. */
  private enum ParsedUrl:
    case DoiUrl(doiPath: String)
    case ArxivUrl(id: String)
    case Repository(url: String)

  private def parseUrl(raw: String): Either[String, ParsedUrl] =
    if raw == null then Left("URL is null")
    else
      val s = Normalizer.normalize(raw, Normalizer.Form.NFC).strip()
      if s.isEmpty then Left("URL is blank")
      else if s.length > MaxUrlLength then Left(s"URL longer than $MaxUrlLength characters")
      else if hasLoneSurrogate(s) then Left("URL contains a lone surrogate")
      else if s.exists(c => Character.isWhitespace(c) || Character.isSpaceChar(c)) then
        Left("URL contains whitespace")
      else if s.exists(c => Character.isISOControl(c) || Character.getType(c) == Character.FORMAT)
      then Left("URL contains control or format characters")
      else
        s match
          case UrlShape(scheme, authority, path, query, _) =>
            val sch = scheme.toLowerCase(Locale.ROOT)
            if sch != "http" && sch != "https" then Left("not an http or https URL")
            else if authority.contains('@') then Left("URL carries user information")
            else
              authority match
                case AuthorityShape(hostPart, port) =>
                  val host = dropWww(hostPart.toLowerCase(Locale.ROOT).replaceAll("\\.+$", ""))
                  val portNumber = Option(port).filter(_.nonEmpty).map(p => p.toIntOption)
                  if !HostShape.matches(host) then Left("expected a dotted host name")
                  else if portNumber.exists(p => p.forall(n => n < 1 || n > 65535)) then
                    Left("port out of range")
                  else
                    val portText = portNumber.flatten
                      .filterNot(n => n == 80 || n == 443)
                      .fold("")(n => s":$n")
                    if DoiHosts(host) then
                      Right(ParsedUrl.DoiUrl(path.stripPrefix("/").replaceAll("/+$", "")))
                    else
                      (host, path) match
                        case (h, ArxivUrlPath(_, rest)) if ArxivHosts(h) =>
                          val id = rest.stripSuffix("/")
                          val noPdf =
                            if id.regionMatches(true, id.length - 4, ".pdf", 0, 4) then
                              id.dropRight(4)
                            else id
                          Right(ParsedUrl.ArxivUrl(noPdf))
                        case _ =>
                          for
                            p <- normaliseEscapes(path)
                            q <- normaliseEscapes(Option(query).getOrElse(""))
                          yield
                            val trimmedPath = p.replaceAll("/+$", "")
                            val queryText = if q == "?" then "" else q
                            ParsedUrl.Repository(s"https://$host$portText$trimmedPath$queryText")
                case _ => Left("expected host[:port]")
          case _ => Left("expected scheme://host/path")

  /** Repository or landing-page URL (for example a DBLP `ee` link or an OpenAlex landing page):
    *   - trim, Unicode NFC; refuse whitespace, control and format characters, lone surrogates, and
    *     input longer than 2048 UTF-16 code units;
    *   - only `http` and `https` are accepted, and both become `https`: the same landing page is
    *     served under either scheme, and DBLP mixes them across years;
    *   - lowercase the host, drop trailing dots and every leading `www.` that leaves a dotted host,
    *     and refuse user information and hosts without a dot;
    *   - drop ports 80 and 443 (under either scheme, so the rule is idempotent once the scheme is
    *     unified), and write other ports without leading zeros;
    *   - RFC 3986 percent-encoding normalisation of path and query (escapes of unreserved
    *     characters decoded, other escapes uppercased; a malformed escape is refused);
    *   - drop the fragment, every trailing `/` of the path, and an empty `?`. Path and query case
    *     is kept, and query parameters are not reordered.
    *
    * A `doi.org` / `dx.doi.org` URL is a DOI, and an `arxiv.org/abs/` or `arxiv.org/pdf/` URL is an
    * arXiv identifier, so this rule refuses both; [[urlIdentifier]] maps them to their own type.
    * Output: `https://<host>[:<port>]<path>[?<query>]`. Idempotent.
    */
  def repositoryUrl(raw: String): Either[CoreError, String] =
    urlIdentifier(raw).flatMap {
      case UrlIdentifier(IdentifierType.RepositoryUrl, v) => Right(v)
      case UrlIdentifier(t, _) =>
        Left(
          CoreError.MalformedId("repository-url", raw, s"a ${t.wire} URL is a ${t.wire} identifier")
        )
    }

  /** Classifies a URL as the exact identifier it denotes:
    *   - `doi.org` / `dx.doi.org` (any scheme, `www.` allowed): the path without its leading and
    *     trailing `/`, percent-decoded as UTF-8, under [[doi]]; query and fragment are ignored;
    *   - `arxiv.org/abs/<id>` or `arxiv.org/pdf/<id>[.pdf]` (also `export.arxiv.org`): `<id>` under
    *     [[arxiv]], which drops the version suffix;
    *   - any other `http` or `https` URL: [[repositoryUrl]].
    *
    * Left when the input is not an http(s) URL, or when a DOI or arXiv URL holds a malformed
    * identifier (such a URL never falls back to a repository URL).
    */
  def urlIdentifier(raw: String): Either[CoreError, UrlIdentifier] =
    val parsed = parseUrl(raw).left.map { reason =>
      CoreError.MalformedId("repository-url", String.valueOf(raw), reason)
    }
    parsed.flatMap {
      case ParsedUrl.DoiUrl(path) =>
        percentDecode(path).left
          .map(reason => CoreError.MalformedId("doi", raw, reason))
          .flatMap(doi)
          .map(UrlIdentifier(IdentifierType.Doi, _))
      case ParsedUrl.ArxivUrl(id) => arxiv(id).map(UrlIdentifier(IdentifierType.Arxiv, _))
      case ParsedUrl.Repository(url) => Right(UrlIdentifier(IdentifierType.RepositoryUrl, url))
    }

  /** The normalisation rule of an exact-identifier type. */
  def identifier(identifierType: IdentifierType, raw: String): Either[CoreError, String] =
    identifierType match
      case IdentifierType.Doi => doi(raw)
      case IdentifierType.Arxiv => arxiv(raw)
      case IdentifierType.Orcid => orcid(raw)
      case IdentifierType.OpenAlex => openAlex(raw)
      case IdentifierType.SemanticScholar => semanticScholar(raw)
      case IdentifierType.Ror => ror(raw)
      case IdentifierType.RepositoryUrl => repositoryUrl(raw)

  // ---- titles ----------------------------------------------------------------------------

  private val NonAlphanumeric = "[^\\p{L}\\p{N}]+".r
  private val CombiningMark = "\\p{M}+".r

  /** Title normalisation used for `WorkRecord.normalizedTitle` (blocking and matching keys), for
    * `WorkRecord` schema version 4 and later:
    *   - M. remove markup ([[stripMarkup]]): XML, HTML, JATS, and MathML tags, HTML entities, and
    *     inline LaTeX math delimiters. An inline tag never splits a word, so
    *     `<u>h</u>eterogeneous` is `heterogeneous`;
    *   0. remove every format character (`\p{Cf}`: zero-width space, joiners, BOM, soft hyphen, bidi
    *      marks). They are invisible and are never a token boundary, so `learn<ZWSP>ing` is
    *      `learning`;
    *   1. lowercase with `Locale.ROOT`;
    *   2. Unicode NFKD (compatibility decomposition: ligatures and full-width forms split);
    *   3. remove every combining mark (`\p{M}`), so `é` becomes `e`, and lowercase again, because
    *      decomposition can produce uppercase (`™` becomes `TM`);
    *   4. replace every run of characters that are not letters or digits (`\p{L}`, `\p{N}`)
    *      with one space;
    *   5. strip leading and trailing spaces, then Unicode NFC.
    *
    * The result is idempotent (`title(title(x)) == title(x)`). Rejects titles with no letters or
    * digits.
    */
  def title(raw: String): Either[CoreError, String] =
    if raw == null then Left(CoreError.InvalidField("title", "title is null"))
    else foldTitle(stripMarkup(raw))

  /** The `WorkRecord` v3 title rule: [[title]] without step M. Kept only so that v3 records
    * written before markup removal still validate; new records use [[title]].
    */
  private[core] def titleV3(raw: String): Either[CoreError, String] =
    if raw == null then Left(CoreError.InvalidField("title", "title is null"))
    else foldTitle(raw)

  private def foldTitle(raw: String): Either[CoreError, String] =
    val spaced = NonAlphanumeric.replaceAllIn(foldText(raw), " ").strip()
    val t = Normalizer.normalize(spaced, Normalizer.Form.NFC)
    if t.isEmpty then Left(CoreError.InvalidField("title", "title has no letters or digits"))
    else Right(t)

  // ---- markup removal (title step M) -----------------------------------------------------

  /** Tag names (case-insensitive) removed by [[stripMarkup]], besides any namespaced tag
    * (`mml:math`, `jats:italic`). HTML inline formatting, JATS formatting and formula elements,
    * and MathML presentation elements.
    */
  private val KnownTags: Set[String] = Set(
    // HTML
    "a",
    "abbr",
    "b",
    "big",
    "br",
    "cite",
    "code",
    "del",
    "div",
    "em",
    "font",
    "i",
    "ins",
    "mark",
    "p",
    "q",
    "s",
    "small",
    "span",
    "strike",
    "strong",
    "sub",
    "sup",
    "tt",
    "u",
    "var",
    "wbr",
    // JATS
    "alternatives",
    "bold",
    "disp-formula",
    "inline-formula",
    "italic",
    "monospace",
    "named-content",
    "overline",
    "roman",
    "sans-serif",
    "sc",
    "scp",
    "styled-content",
    "tex-math",
    "underline",
    // MathML
    "math",
    "menclose",
    "mfenced",
    "mfrac",
    "mi",
    "mmultiscripts",
    "mn",
    "mo",
    "mover",
    "mpadded",
    "mphantom",
    "mprescripts",
    "mroot",
    "mrow",
    "ms",
    "mspace",
    "msqrt",
    "mstyle",
    "msub",
    "msubsup",
    "msup",
    "mtable",
    "mtd",
    "mtext",
    "mtr",
    "munder",
    "munderover",
    "none",
    "semantics"
  )

  /** Tags that separate words (a line or block break); every other known tag is removed without
    * a trace, so it never splits a word.
    */
  private val BreakingTags: Set[String] = Set("br", "p", "div")

  private val TagName = "(?:[A-Za-z][A-Za-z0-9.-]*:)?[A-Za-z][A-Za-z0-9.-]*"
  private val Attribute =
    "\\s+[A-Za-z_:][A-Za-z0-9_:.-]*\\s*=\\s*(?:\"[^\"<>]*\"|'[^'<>]*'|[^\\s\"'<>=`]+)"
  private val Tag = s"<\\s*/?\\s*($TagName)((?:$Attribute)*)\\s*/?\\s*>".r

  /** MathML annotations repeat the formula in another notation (usually TeX), so their content is
    * removed with them.
    */
  private val Annotation =
    ("(?is)<\\s*(?:[a-z][a-z0-9.-]*:)?annotation(?:-xml)?(?:\\s[^<>]*)?>.*?" +
      "<\\s*/\\s*(?:[a-z][a-z0-9.-]*:)?annotation(?:-xml)?\\s*>").r

  private def removeTags(s: String): String =
    Tag.replaceAllIn(
      s,
      m =>
        val name = m.group(1).toLowerCase(Locale.ROOT)
        val replacement =
          if BreakingTags(name) then " "
          else if name.contains(':') || KnownTags(name) then ""
          else m.matched
        scala.util.matching.Regex.quoteReplacement(replacement)
    )

  private val GreekNames: Seq[String] = Seq(
    "alpha",
    "beta",
    "gamma",
    "delta",
    "epsilon",
    "zeta",
    "eta",
    "theta",
    "iota",
    "kappa",
    "lambda",
    "mu",
    "nu",
    "xi",
    "omicron",
    "pi",
    "rho",
    "sigmaf",
    "sigma",
    "tau",
    "upsilon",
    "phi",
    "chi",
    "psi",
    "omega"
  )

  /** Greek letter names, lowercase from U+03B1 and capitalised from U+0391 (U+03A2 is unassigned,
    * so capital `Sigmaf` is skipped).
    */
  private val Greek: Map[String, String] =
    val lower = GreekNames.zipWithIndex.map((n, i) => n -> (0x3b1 + i).toChar.toString)
    val upper = GreekNames.zipWithIndex.collect {
      case (n, i) if n != "sigmaf" => n.capitalize -> (0x391 + i).toChar.toString
    }
    (lower ++ upper).toMap ++ Map(
      "varepsilon" -> "ε",
      "vartheta" -> "θ",
      "varphi" -> "φ",
      "varpi" -> "π",
      "varrho" -> "ρ",
      "varsigma" -> "ς"
    )

  private val NamedEntities: Map[String, String] = Greek - "varepsilon" - "vartheta" - "varphi" -
    "varpi" - "varrho" - "varsigma" ++ Map(
      "amp" -> "&",
      "lt" -> "<",
      "gt" -> ">",
      "quot" -> "\"",
      "apos" -> "'",
      "nbsp" -> "\u00a0",
      "ensp" -> "\u2002",
      "emsp" -> "\u2003",
      "thinsp" -> "\u2009",
      "shy" -> "\u00ad",
      "zwj" -> "\u200d",
      "zwnj" -> "\u200c",
      "ndash" -> "\u2013",
      "mdash" -> "\u2014",
      "hellip" -> "\u2026",
      "lsquo" -> "\u2018",
      "rsquo" -> "\u2019",
      "sbquo" -> "\u201a",
      "ldquo" -> "\u201c",
      "rdquo" -> "\u201d",
      "bdquo" -> "\u201e",
      "laquo" -> "\u00ab",
      "raquo" -> "\u00bb",
      "times" -> "\u00d7",
      "divide" -> "\u00f7",
      "minus" -> "\u2212",
      "plusmn" -> "\u00b1",
      "deg" -> "\u00b0",
      "middot" -> "\u00b7",
      "prime" -> "\u2032",
      "Prime" -> "\u2033",
      "szlig" -> "\u00df",
      "oslash" -> "\u00f8",
      "Oslash" -> "\u00d8",
      "aelig" -> "\u00e6",
      "AElig" -> "\u00c6",
      "oelig" -> "\u0153",
      "OElig" -> "\u0152",
      "eth" -> "\u00f0",
      "ETH" -> "\u00d0",
      "thorn" -> "\u00fe",
      "THORN" -> "\u00de"
    )

  /** `&<letter><accent>;` entities, as the letter plus a combining mark. */
  private val AccentEntity = "^([A-Za-z])(acute|grave|circ|uml|tilde|cedil|ring|caron)$".r
  private val CombiningAccents: Map[String, String] = Map(
    "acute" -> "\u0301",
    "grave" -> "\u0300",
    "circ" -> "\u0302",
    "uml" -> "\u0308",
    "tilde" -> "\u0303",
    "cedil" -> "\u0327",
    "ring" -> "\u030a",
    "caron" -> "\u030c"
  )

  private val Entity = "&(#[0-9]{1,7}|#[xX][0-9a-fA-F]{1,6}|[A-Za-z][A-Za-z0-9]{1,31});".r

  private def decodeEntity(body: String): Option[String] =
    if body.startsWith("#") then
      val cp =
        if body.length > 1 && (body(1) == 'x' || body(1) == 'X') then
          Integer.parseInt(body.substring(2), 16)
        else Integer.parseInt(body.substring(1))
      val valid = cp > 0 && cp <= Character.MAX_CODE_POINT &&
        !(cp >= Character.MIN_SURROGATE && cp <= Character.MAX_SURROGATE)
      Option.when(valid)(new String(Character.toChars(cp)))
    else
      NamedEntities.get(body).orElse {
        body match
          case AccentEntity(letter, accent) => Some(letter + CombiningAccents(accent))
          case _ => None
      }

  /** Decodes numeric entities and the named entities above; an unknown or invalid entity is kept
    * as written. One pass, so `&amp;lt;` becomes `&lt;`, not `<`.
    */
  private def decodeEntities(s: String): String =
    Entity.replaceAllIn(
      s,
      m => scala.util.matching.Regex.quoteReplacement(decodeEntity(m.group(1)).getOrElse(m.matched))
    )

  /** Inline math: `$$...$$`, `$...$`, or `\(...\)`, without a `$` or line break inside and at
    * most 500 characters long.
    */
  private val InlineMath =
    "\\$\\$([^$\\n\\r]{1,500}?)\\$\\$|\\$([^$\\n\\r]{1,500}?)\\$|\\\\\\(([^\\n\\r]{1,500}?)\\\\\\)".r

  /** Font and text commands whose argument is kept and whose name is dropped. */
  private val LatexFontCommand =
    ("\\\\(?:mathrm|mathit|mathbf|mathsf|mathtt|mathcal|mathbb|mathfrak|mathscr|boldsymbol|bm|" +
      "textrm|textit|textbf|textsf|texttt|textsc|text|operatorname|rm|it|bf|cal)(?![A-Za-z])\\s*").r
  private val LatexSpacing = "\\\\[,;:! ]".r
  private val LatexCommand = "\\\\([A-Za-z]+)".r
  private val LatexBraces = "[{}]".r

  /** Rewrites the content of one inline math span: font commands go, Greek letter commands become
    * the letter (so `$\alpha$` and `&alpha;` agree), spacing commands become a space, any other
    * command keeps its name as a word (`\log` becomes ` log`), and grouping braces go.
    */
  private def latexMath(content: String): String =
    val noFonts = LatexFontCommand.replaceAllIn(content, "")
    val spaced = LatexSpacing.replaceAllIn(noFonts, " ")
    val commands = LatexCommand.replaceAllIn(
      spaced,
      m =>
        scala.util.matching.Regex.quoteReplacement(
          Greek.get(m.group(1)).getOrElse(" " + m.group(1))
        )
    )
    LatexBraces.replaceAllIn(commands, "")

  /** Step M of [[title]], in order:
    *   1. remove MathML `annotation` and `annotation-xml` elements with their content;
    *   2. remove known tags: HTML inline formatting, JATS (`italic`, `sc`, `scp`, `inline-formula`,
    *      ...), MathML, and any namespaced tag (`mml:math`). A tag is removed without a trace, so it
    *      never splits a word; only `br`, `p`, and `div` become a space. An unknown tag, or text
    *      such as `a < b and c > d`, is kept and falls to the punctuation rule;
    *   3. decode HTML entities (numeric, the common named ones, Greek letters, and accented
    *      letters), once;
    *   4. remove known tags again, for markup that arrived escaped (`&lt;i&gt;`);
    *   5. inline LaTeX math (`$...$`, `$$...$$`, `\(...\)`): drop the delimiters and keep the
    *      content, rewritten by [[latexMath]], so `$k$NN` is `kNN`.
    */
  private def stripMarkup(raw: String): String =
    val noAnnotations = Annotation.replaceAllIn(raw, "")
    val decoded = removeTags(decodeEntities(removeTags(noAnnotations)))
    InlineMath.replaceAllIn(
      decoded,
      m =>
        val content = Option(m.group(1)).orElse(Option(m.group(2))).getOrElse(m.group(3))
        scala.util.matching.Regex.quoteReplacement(latexMath(content))
    )

  private val FormatCharacter = "\\p{Cf}+".r

  /** Steps 0 to 3 of [[title]]. */
  private def foldText(raw: String): String =
    val lower = FormatCharacter.replaceAllIn(raw, "").toLowerCase(Locale.ROOT)
    val decomposed = Normalizer.normalize(lower, Normalizer.Form.NFKD)
    CombiningMark.replaceAllIn(decomposed, "").toLowerCase(Locale.ROOT)

  private val Apostrophes = "['`´ʻʼ‘’＇]+".r
  private val Letter = "\\p{L}".r

  /** Person-name normalisation, the one shared by Hadoop blocking and entity resolution:
    *   1. remove apostrophes (`O'Brien` and `OBrien` are one spelling);
    *   2. apply the [[title]] steps 0 to 5 (format characters, case, compatibility forms,
    *      diacritics, punctuation, whitespace), so `J.-P. Müller` becomes `j p muller`.
    *
    * It is idempotent and rejects names with no letter. It only rewrites spelling. It does not
    * compare names, and it keeps what a comparison might want to read: token order
    * (`Carberry, Josiah` becomes `carberry josiah`) and digits, including DBLP's homonym suffix
    * (`Wei Wang 0001` becomes `wei wang 0001`). Only visible separators split tokens, so
    * `An<ZWSP>n Lee` is `ann lee` and `Wei<ZWSP>Wang` is `weiwang`, not `wei wang`.
    */
  def personName(raw: String): Either[CoreError, String] =
    if raw == null then Left(CoreError.InvalidField("name", "name is null"))
    else
      val noApostrophes = Apostrophes.replaceAllIn(raw, "")
      // Compatibility forms can decompose into an apostrophe, so remove them once more.
      val folded = Apostrophes.replaceAllIn(foldText(noApostrophes), "")
      val n = Normalizer
        .normalize(NonAlphanumeric.replaceAllIn(folded, " ").strip(), Normalizer.Form.NFC)
      if Letter.findFirstIn(n).isEmpty then
        Left(CoreError.InvalidField("name", "name has no letters"))
      else Right(n)

  /** Initials of a person name: the first character of each token of [[personName]] that starts
    * with a letter, separated by one space (`Josiah S. Carberry` becomes `j s c`; `Wei Wang 0001`
    * becomes `w w`). Token order is kept. It is idempotent.
    */
  def personInitials(raw: String): Either[CoreError, String] =
    personName(raw).map { n =>
      n.split(' ')
        .iterator
        .map(token => token.substring(0, token.offsetByCodePoints(0, 1)))
        .filter(first => Letter.findFirstIn(first).isDefined)
        .mkString(" ")
    }

  /** A version label or other short opaque token (policy, model, prompt, source version): must
    * be non-blank, have no leading or trailing whitespace, contain no ISO control characters or
    * lone surrogates, and be at most 256 UTF-16 code units. Tokens are hashed verbatim, so they are
    * not rewritten.
    */
  def token(field: String, s: String): Either[CoreError, String] =
    if s == null || s.isBlank then Left(CoreError.InvalidField(field, "must not be blank"))
    else if s.strip() != s then
      Left(CoreError.InvalidField(field, "must not have leading or trailing whitespace"))
    else if s.exists(Character.isISOControl) then
      Left(CoreError.InvalidField(field, "must not contain control characters"))
    else if hasLoneSurrogate(s) then
      Left(CoreError.InvalidField(field, "must not contain a lone surrogate"))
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
