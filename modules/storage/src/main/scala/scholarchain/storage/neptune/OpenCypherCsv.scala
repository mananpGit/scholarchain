package scholarchain.storage.neptune

import java.nio.charset.StandardCharsets.UTF_8

/** Neptune openCypher bulk-load CSV (RFC 4180, UTF-8), following
  * https://docs.aws.amazon.com/neptune/latest/userguide/bulk-load-tutorial-format-opencypher.html
  *
  *   - Node files: `:ID`, `:LABEL`, then `name:Type` property columns.
  *   - Relationship files: `:ID` (user-provided edge IDs), `:START_ID`, `:END_ID`, `:TYPE`, then
  *     property columns.
  *   - Types used: `String`, `Int`, `Long`, `Double`, `Bool`. An empty field is "no value".
  *   - Neptune openCypher has no list-valued properties
  *     (https://docs.aws.amazon.com/neptune/latest/userguide/migration-opencypher-rewrites.html), so
  *     a list is stored as one comma-joined `String` (read back with `split(x, ',')`). Every list
  *     here holds core IDs, which never contain a comma.
  *   - Strings are always double-quoted, with `"` doubled.
  */
enum CsvType(val suffix: String):
  case Str extends CsvType("String")
  case IntT extends CsvType("Int")
  case LongT extends CsvType("Long")
  case Dbl extends CsvType("Double")
  case BoolT extends CsvType("Bool")

/** A cell value. `Empty` is a missing value. */
enum Cell:
  case Text(v: String)
  case Whole(v: Long)
  case Real(v: Double)
  case Flag(v: Boolean)
  case Empty

  def render: String = this match
    case Text(v) => "\"" + v.replace("\"", "\"\"") + "\""
    case Whole(v) => v.toString
    case Real(v) =>
      require(!v.isNaN && !v.isInfinite, s"non-finite double $v")
      java.math.BigDecimal.valueOf(v).toPlainString
    case Flag(v) => if v then "true" else "false"
    case Empty => ""

object Cell:
  def opt(v: Option[String]): Cell = v.fold(Empty)(Text(_))
  def list(vs: Seq[String]): Cell =
    vs.find(_.contains(','))
      .foreach(v => throw IllegalArgumentException(s"list element contains a comma: $v"))
    if vs.isEmpty then Empty else Text(vs.mkString(","))

/** A column header: a system column (`:ID`, `:LABEL`, `:START_ID`, `:END_ID`, `:TYPE`) or a typed
  * property.
  */
enum Column:
  case System(name: String)
  case Property(name: String, tpe: CsvType)

  def header: String = this match
    case System(n) => n
    case Property(n, t) =>
      require(n.matches("[A-Za-z][A-Za-z0-9_]*"), s"invalid property name $n")
      s"$n:${t.suffix}"

/** One CSV file: header and rows, rows sorted by the first column (the ID) for byte-identical
  * output on every run.
  */
final case class CsvFile(columns: Seq[Column], rows: Seq[Seq[Cell]]):
  rows.foreach(r =>
    require(r.size == columns.size, s"row has ${r.size} cells, header ${columns.size}")
  )

  def render: String =
    val sb = new StringBuilder
    sb.append(columns.map(_.header).mkString(",")).append("\n")
    rows.sortBy(_.headOption.map(_.render).getOrElse("")).foreach { r =>
      sb.append(r.map(_.render).mkString(",")).append("\n")
    }
    sb.toString

  def bytes: Array[Byte] = render.getBytes(UTF_8)

object CsvFile:
  val NodeSystem: Seq[Column] = Seq(Column.System(":ID"), Column.System(":LABEL"))
  val EdgeSystem: Seq[Column] =
    Seq(
      Column.System(":ID"),
      Column.System(":START_ID"),
      Column.System(":END_ID"),
      Column.System(":TYPE")
    )

  /** A minimal RFC 4180 reader, used by tests and by the load-plan verifier to read files back. */
  def parse(text: String): Seq[Seq[String]] =
    val rows = Vector.newBuilder[Vector[String]]
    var row = Vector.newBuilder[String]
    val field = new StringBuilder
    var i = 0
    var quoted = false
    var any = false
    while i < text.length do
      val c = text.charAt(i)
      if quoted then
        if c == '"' then
          if i + 1 < text.length && text.charAt(i + 1) == '"' then
            field.append('"'); i += 1
          else quoted = false
        else field.append(c)
      else if c == '"' then quoted = true
      else if c == ',' then
        row += field.toString; field.clear()
      else if c == '\n' then
        row += field.toString; field.clear()
        rows += row.result(); row = Vector.newBuilder[String]
      else if c != '\r' then field.append(c)
      any = true
      i += 1
    if any && (field.nonEmpty || text.lastOption.exists(_ != '\n')) then
      row += field.toString
      rows += row.result()
    rows.result()
