package scholarchain.storage.ports

import scholarchain.storage.StorageError

import java.util.Locale

/** A parameter value of a graph read query. Values never become query text. */
enum GraphParam:
  case Str(value: String)
  case IntP(value: Long)
  case Dbl(value: Double)
  case Bool(value: Boolean)
  case StrList(values: Seq[String])

  def toJson: ujson.Value = this match
    case Str(v) => ujson.Str(v)
    case IntP(v) => ujson.Num(v.toDouble)
    case Dbl(v) => ujson.Num(v)
    case Bool(v) => ujson.Bool(v)
    case StrList(vs) => ujson.Arr.from(vs.map(ujson.Str(_)))

/** A parameterised, read-only openCypher query. Constructed only by [[ReadQuery.of]], which
  * refuses the query unless:
  *   - it contains no quote character (`'`, `"`, or a backtick), so no value can be inlined as a
  *     literal: every value must arrive as a `$parameter`;
  *   - it contains no comment (a line comment or a block comment opener, that is two slashes or
  *     a slash followed by a star), which could hide a LIMIT or a RETURN from this check;
  *   - it contains none of the clauses that write or load data: `CREATE`, `MERGE`, `SET`,
  *     `DELETE`, `DETACH`, `REMOVE`, `DROP`, `LOAD CSV` (any `LOAD`), `FOREACH`, and `CALL`
  *     (procedures can write), matched as whole words in any case;
  *   - every `$name` it uses is supplied, and every supplied parameter is used;
  *   - it is bounded: it has no `UNION` and exactly one `RETURN`, which ends with `LIMIT <n>` or
  *     `LIMIT $p` where `n` (or the integer value of `p`) is in `[1, MaxLimit]`; and every
  *     variable-length relationship pattern (`-[...*...]-`) has an explicit upper bound of at most
  *     `MaxHops` (`*1..3`, `*2`; never a bare `*`, `*2..` or `*..`). A `*` outside a relationship
  *     pattern (`count(*)`, arithmetic) is not a quantifier and is allowed.
  *
  * The query text itself comes from a fixed catalogue ([[scholarchain.storage.neptune.GraphQueries]])
  * and is never assembled by concatenating strings. The IAM policy of the runtime role (read
  * actions only) is the control that holds even if this check were bypassed.
  */
final case class ReadQuery private (text: String, parameters: Map[String, GraphParam]):
  def parametersJson: String =
    ujson.write(ujson.Obj.from(parameters.toSeq.sortBy(_._1).map((k, v) => k -> v.toJson)))

object ReadQuery:
  val ForbiddenClauses: Seq[String] =
    Seq("CREATE", "MERGE", "SET", "DELETE", "DETACH", "REMOVE", "DROP", "LOAD", "FOREACH", "CALL")

  /** Largest result set a read may ask for. */
  val MaxLimit: Int = 500

  /** Largest upper bound of a variable-length relationship pattern. */
  val MaxHops: Int = 4

  private val ParamRef = "\\$([A-Za-z_][A-Za-z0-9_]*)".r
  private val Word = "[A-Za-z_]+".r
  private val TrailingLimit = "(?is).*\\bLIMIT\\s+(\\$[A-Za-z_][A-Za-z0-9_]*|[0-9]+)\\s*$".r
  private val Star = "\\*\\s*(?:([0-9]+)\\s*)?(?:(\\.\\.)\\s*([0-9]+)?)?".r

  /** A relationship pattern: `[...]` directly after `-` (as in `-[r:T*1..3]-` or `<-[...]-`). A
    * `*` anywhere else (`count(*)`, arithmetic, a list comprehension) is not a path quantifier.
    */
  private val RelPattern = "-\\s*\\[([^\\]]*)\\]".r

  private def bounded(text: String, parameters: Map[String, GraphParam]): Option[String] =
    val words = Word.findAllIn(text).map(_.toUpperCase(Locale.ROOT)).toSeq
    if words.contains("UNION") then
      return Some("UNION is refused: every RETURN branch must be bounded by its own LIMIT")
    if words.count(_ == "RETURN") != 1 then
      return Some("exactly one RETURN is allowed (multi-part queries cannot be bounded)")
    val limit = text match
      case TrailingLimit(v) if v.startsWith("$") =>
        parameters.get(v.drop(1)) match
          case Some(GraphParam.IntP(n)) if n >= 1 && n <= MaxLimit => None
          case _ => Some(s"LIMIT $v must be an integer parameter in [1, $MaxLimit]")
      case TrailingLimit(v) =>
        v.toIntOption.filter(n => n >= 1 && n <= MaxLimit) match
          case Some(_) => None
          case None => Some(s"LIMIT $v must be in [1, $MaxLimit]")
      case _ => Some(s"query must end with LIMIT n (n <= $MaxLimit)")
    val patterns = RelPattern.findAllMatchIn(text).map(_.group(1)).toSeq
    val stars = patterns.flatMap(Star.findAllMatchIn).flatMap { m =>
      val lower = Option(m.group(1))
      val range = Option(m.group(2)).isDefined
      val upper = Option(m.group(3))
      val bound = if range then upper else lower
      bound.flatMap(_.toIntOption) match
        case Some(u) if u <= MaxHops => None
        case Some(u) => Some(s"variable-length upper bound $u exceeds $MaxHops")
        case None => Some("unbounded '*' (a variable-length pattern needs an upper bound)")
    }
    (limit.toSeq ++ stars).headOption

  def of(text: String, parameters: Map[String, GraphParam]): Either[StorageError, ReadQuery] =
    if text == null || text.isBlank then Left(StorageError.QueryRefused("empty query"))
    else if text.exists(c => c == '\'' || c == '"' || c == '`') then
      Left(StorageError.QueryRefused("query text must not contain literals; use $parameters"))
    else if text.contains("//") || text.contains("/*") then
      // A comment could hide a LIMIT, split a relationship pattern, or hold a RETURN, so the
      // bounds check could not see what the database runs.
      Left(StorageError.QueryRefused("query text must not contain comments (// or /*)"))
    else
      val words = Word.findAllIn(text).map(_.toUpperCase(Locale.ROOT)).toSet
      val forbidden = ForbiddenClauses.filter(words)
      val used = ParamRef.findAllMatchIn(text).map(_.group(1)).toSet
      val missing = used -- parameters.keySet
      val unused = parameters.keySet -- used
      if forbidden.nonEmpty then
        Left(StorageError.QueryRefused(s"not a read query: ${forbidden.mkString(", ")}"))
      else if missing.nonEmpty then
        Left(
          StorageError.QueryRefused(s"missing parameters: ${missing.toList.sorted.mkString(", ")}")
        )
      else if unused.nonEmpty then
        Left(
          StorageError.QueryRefused(s"unused parameters: ${unused.toList.sorted.mkString(", ")}")
        )
      else
        bounded(text, parameters) match
          case Some(reason) => Left(StorageError.QueryRefused(reason))
          case None => Right(ReadQuery(text, parameters))

/** Port: read-only access to the scholarly graph (Neptune openCypher). Each result row is a JSON
  * object keyed by the query's `RETURN` aliases.
  */
trait GraphReader:
  def read(query: ReadQuery): Either[StorageError, Seq[ujson.Obj]]
