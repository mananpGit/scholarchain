package scholarchain.storage.provenance

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path}

/** One rejected input record: where it came from, its key, and every reason. */
final case class Rejection(source: String, key: String, reasons: Seq[String]):
  def toJson: ujson.Obj = ujson.Obj(
    "source" -> source,
    "key" -> key,
    "reasons" -> ujson.Arr.from(reasons.map(ujson.Str(_)))
  )

/** Rejected-records file: JSON Lines sorted by `(source, key)`, followed by nothing else, plus a
  * summary of counts per `(source, reason)` for the load report.
  */
object RejectedRecords:
  def render(rs: Seq[Rejection]): String =
    rs.sortBy(r => (r.source, r.key, r.reasons.mkString("|")))
      .map(r => ujson.write(r.toJson))
      .mkString("", "\n", if rs.isEmpty then "" else "\n")

  def write(path: Path, rs: Seq[Rejection]): Path =
    Option(path.getParent).foreach(Files.createDirectories(_))
    Files.write(path, render(rs).getBytes(UTF_8))

  /** Counts keyed `<source>:<reason code>`, where the code is the reason text up to the first ':'. */
  def summary(rs: Seq[Rejection]): Map[String, Long] =
    rs.flatMap(r => r.reasons.map(reason => s"${r.source}:${reason.takeWhile(_ != ':')}"))
      .groupBy(identity)
      .view
      .mapValues(_.size.toLong)
      .toMap
