package scholarchain.hadoop.dblp

import java.nio.charset.{Charset, StandardCharsets}

/** Entity handling for dblp records, which are parsed one at a time without the external DTD.
  *
  * dblp's records use named Latin-1 entities that nothing here declares, as `dblp.dtd` is not read,
  * so each record is rewritten before parsing: the XML predefined entities stay, HTML Latin-1 names
  * become numeric references, entities declared with a literal value in the file's internal DTD
  * subset are substituted once, and anything else is reported as undefined.
  *
  *   - External entities (`SYSTEM`, `PUBLIC`) are never loaded.
  *   - A declaration inside a comment or processing instruction is not a declaration.
  *   - Comments, processing instructions, and CDATA are text, so references inside them are left
  *     alone.
  *   - A declared value is substituted as text, with its markup characters escaped, so an entity
  *     cannot close an attribute or inject one.
  *   - Expansion is one pass and is capped, so a small record cannot grow past the record limit.
  */
object DblpEntities:
  /** HTML Latin-1 entity names, in code-point order from 160 to 255. */
  private val Latin1Names: Vector[String] =
    ("nbsp iexcl cent pound curren yen brvbar sect uml copy ordf laquo not shy reg macr deg plusmn " +
      "sup2 sup3 acute micro para middot cedil sup1 ordm raquo frac14 frac12 frac34 iquest Agrave " +
      "Aacute Acirc Atilde Auml Aring AElig Ccedil Egrave Eacute Ecirc Euml Igrave Iacute Icirc Iuml " +
      "ETH Ntilde Ograve Oacute Ocirc Otilde Ouml times Oslash Ugrave Uacute Ucirc Uuml Yacute THORN " +
      "szlig agrave aacute acirc atilde auml aring aelig ccedil egrave eacute ecirc euml igrave " +
      "iacute icirc iuml eth ntilde ograve oacute ocirc otilde ouml divide oslash ugrave uacute ucirc " +
      "uuml yacute thorn yuml").split(' ').toVector

  val Latin1: Map[String, Int] = Latin1Names.zipWithIndex.map((n, i) => n -> (160 + i)).toMap

  private val Predefined = Set("amp", "lt", "gt", "quot", "apos")

  private val Reference = "&([A-Za-z_][A-Za-z0-9._-]*);".r

  /** Text sections (group 1 unset) or an entity reference (group 1, its name). */
  private val SectionOrReference =
    "(?s)<!\\[CDATA\\[.*?\\]\\]>|<!--.*?-->|<\\?.*?\\?>|&([A-Za-z_][A-Za-z0-9._-]*);".r

  enum Resolution:
    case Resolved(text: String)
    case Undefined(name: String)
    case TooLarge

  /** A declared value as XML text, so it cannot close an attribute or open a tag. `&` stays: a value
    * holds only character references or a bare `&`, which is malformed XML and is rejected as such.
    */
  private def asText(value: String): String =
    val out = new java.lang.StringBuilder(value.length)
    value.foreach {
      case '<' => out.append("&lt;")
      case '>' => out.append("&gt;")
      case '"' => out.append("&quot;")
      case '\'' => out.append("&apos;")
      case c => out.append(c)
    }
    out.toString

  /** Rewrites entity references, stopping once the result passes `maxChars`. */
  def resolveBounded(text: String, declared: Map[String, String], maxChars: Int): Resolution =
    val out = new java.lang.StringBuilder(text.length)
    var last = 0
    var failure = Option.empty[Resolution]
    val matches = SectionOrReference.findAllMatchIn(text)
    while failure.isEmpty && matches.hasNext do
      val m = matches.next()
      out.append(text, last, m.start)
      last = m.end
      val name = m.group(1)
      if name == null || Predefined(name) then out.append(m.matched)
      else if declared.contains(name) then out.append(asText(declared(name)))
      else
        Latin1.get(name) match
          case Some(code) => out.append("&#").append(code).append(';')
          case None => failure = Some(Resolution.Undefined(name))
      if out.length > maxChars then failure = Some(Resolution.TooLarge)
    failure.getOrElse {
      out.append(text, last, text.length)
      if out.length > maxChars then Resolution.TooLarge else Resolution.Resolved(out.toString)
    }

  /** [[resolveBounded]] without a cap: the rewritten text, or the first undefined name. */
  def resolve(text: String, declared: Map[String, String]): Either[String, String] =
    resolveBounded(text, declared, Int.MaxValue) match
      case Resolution.Resolved(t) => Right(t)
      case Resolution.Undefined(name) => Left(name)
      case Resolution.TooLarge => throw IllegalStateException("no limit was set")

  private val Declaration =
    "<!ENTITY\\s+([A-Za-z_][A-Za-z0-9._-]*)\\s+(\"([^\"]*)\"|'([^']*)')\\s*>".r

  private val CommentOrInstruction = "(?s)<!--.*?-->|<\\?.*?\\?>".r

  /** Internal entities declared with a literal value in a document prolog. Parameter entities
    * (`%`) and external entities do not match, so they stay undefined. A value holding `<` or an
    * entity reference other than a character reference is ignored, on the expectation that a value
    * dblp uses is plain text. That expectation was not checked against `dblp.dtd`.
    */
  def declaredIn(prolog: String): Map[String, String] =
    Declaration
      .findAllMatchIn(CommentOrInstruction.replaceAllIn(prolog, " "))
      .flatMap { m =>
        val value = Option(m.group(3)).getOrElse(m.group(4))
        val markup = value.contains('<') || Reference.findFirstIn(value).isDefined
        if markup then None else Some(m.group(1) -> value)
      }
      .toMap

  /** The text before the first record, out of the first bytes of a file. */
  def prologOf(bytes: Array[Byte], length: Int, charset: Charset): String =
    val end = DblpRecordScanner.firstRecordOffset(bytes, length).fold(length)(_.toInt)
    new String(bytes, 0, end, charset)

  private val DeclaredEncoding = "^\\s*<\\?xml[^>]*?\\bencoding\\s*=\\s*[\"']([^\"']+)[\"']".r

  /** The encoding in a document's XML declaration, if it has one. */
  def declaredEncoding(prologBytes: Array[Byte]): Option[String] =
    val head =
      new String(prologBytes, 0, math.min(prologBytes.length, 512), StandardCharsets.ISO_8859_1)
    DeclaredEncoding.findFirstMatchIn(head.stripPrefix("\u00ef\u00bb\u00bf")).map(_.group(1))
