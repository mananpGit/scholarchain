package scholarchain.er.io

/** Minimal tab-separated tables: one header row, no quoting. Cells must not contain tabs or line
  * breaks; [[clean]] replaces them with spaces.
  */
object Tsv:
  def clean(s: String): String =
    if s == null then "" else s.map(c => if c == '\t' || c == '\n' || c == '\r' then ' ' else c)

  def row(cells: Seq[String]): String = cells.map(clean).mkString("\t")

  /** Parses a table into rows keyed by header name. Short rows are padded with empty cells. */
  def parse(text: String): Either[String, (Seq[String], Seq[Map[String, String]])] =
    val lines = text.split("\r?\n", -1).toSeq.filter(_.nonEmpty)
    lines.headOption match
      case None => Left("empty table")
      case Some(h) =>
        val header = h.split("\t", -1).toSeq
        if header.distinct.size != header.size then Left("duplicate header names")
        else
          val rows = lines.tail.map { l =>
            val cells = l.split("\t", -1).toSeq
            header.zipAll(cells, "", "").filter(_._1.nonEmpty).toMap
          }
          Right((header, rows))
