package scholarchain.hadoop.normalize

import scholarchain.core.model.{Provenance, RecordRef, SourceAttributeRecord}
import scholarchain.core.wire.{RecordContract, SchemaVersions, Wire}
import scholarchain.hadoop.common.{Digests, Outputs, RejectReason, Rejects}

import java.text.Normalizer
import java.util.Locale

/** Year rule: outside `[min, max]` is rejected. A dblp work with no year is rejected too. An enrichment
  * source's work with no year is kept with `year = None`, and counted as `WORK_WITHOUT_YEAR`. The
  * bounds are job parameters, not the clock, so that a rerun gives the same answer.
  */
final case class YearPolicy(min: Int, max: Int)

/** What a normalizer needs to know beyond its input line. */
final case class NormalizeContext(provenance: Provenance, years: YearPolicy, outputUri: String)

/** A record from many source lines that is kept once (a venue, an institution, a topic). `rank` is
  * compared first, so that a stronger source of the same key wins whatever order lines arrive in.
  */
final case class Enrichment(output: String, id: String, rank: String, json: String)

/** The output of one source record.
  *
  * `primary` is written only if this record survives deduplication on `dedupeKey`, so a superseded
  * version of a record leaves no orphan mention behind. `dedupeRank` decides the survivor (lowest
  * first; ties fall to the payload hash). `fieldRejects` are values refused inside a kept record.
  */
final case class NormalizedBundle(
    dedupeKey: String,
    dedupeRank: String,
    primary: Seq[(String, String)],
    enrichment: Seq[Enrichment],
    fieldRejects: Seq[Rejects.Rejection],
    details: Seq[String] = Nil
)

/** The wire form of one source record's primary output in the shuffle. */
object BundlePayload:
  /** First line `<offset>\t<sourceUri>`, then `<output>\t<json>` per record. JSON has no raw line
    * break or tab, because upickle escapes both inside strings.
    */
  def encode(sourceUri: String, offset: Long, raw: String, primary: Seq[(String, String)]): String =
    val header = s"$offset\t$sourceUri\t${ujson.write(ujson.Str(raw))}"
    (header +: primary.map((o, j) => s"$o\t$j")).mkString("\n")

  final case class Decoded(
      sourceUri: String,
      offset: Long,
      raw: String,
      primary: Seq[(String, String)]
  )

  def decode(payload: String): Decoded =
    val lines = payload.split('\n').toVector
    val header = lines.head.split("\t", 3)
    Decoded(
      header(1),
      header(0).toLong,
      ujson.read(header(2)).str,
      lines.tail.map { l =>
        val t = l.indexOf('\t')
        l.substring(0, t) -> l.substring(t + 1)
      }
    )

object Norm:
  type Result = Either[Rejects.Rejection, NormalizedBundle]

  /** Encodes through core's validated codec; a contract failure rejects the whole source record. */
  def encode[A](a: A)(using c: RecordContract[A]): Either[Rejects.Rejection, String] =
    Wire.encodeValidated(a).left.map { errors =>
      Rejects.record(RejectReason.SchemaFailure, s"${c.recordType}: ${errors.mkString("; ")}")
    }

  def sequence[A](xs: Seq[Either[Rejects.Rejection, A]]): Either[Rejects.Rejection, Seq[A]] =
    xs.collectFirst { case Left(r) => r }.toLeft(xs.collect { case Right(a) => a })

  def year(value: Option[Int], policy: YearPolicy): Either[Rejects.Rejection, Int] =
    value match
      case None => Left(Rejects.record(RejectReason.MissingYear, "no year"))
      case Some(y) if y < policy.min || y > policy.max =>
        Left(
          Rejects.record(
            RejectReason.YearOutOfRange,
            s"year $y is outside ${policy.min}-${policy.max}"
          )
        )
      case Some(y) => Right(y)

  val WorkWithoutYear = "WORK_WITHOUT_YEAR"

  /** A year in an enrichment source. Absent or `null` is simply unknown. Any other value that is not
    * a number states no year, so the work is kept without one and the value is reported. A number
    * outside the range, or a fractional one, rejects the record rather than being truncated.
    */
  def enrichmentYear(
      value: Option[ujson.Value],
      policy: YearPolicy
  ): Either[Rejects.Rejection, (Option[Int], Seq[Rejects.Rejection])] =
    value.filter(_ != ujson.Null) match
      case None => Right((None, Nil))
      case Some(ujson.Num(y)) if y != Math.rint(y) || y.isInfinite =>
        Left(Rejects.record(RejectReason.YearOutOfRange, s"year $y is not a whole number"))
      case Some(ujson.Num(y)) => year(Some(y.toInt), policy).map(v => (Some(v), Nil))
      case Some(_) =>
        Right((None, Seq(Rejects.field(RejectReason.MissingYear, "the year is not a number"))))

  /** Encodes source attributes of one record. An attribute that fails its contract is reported as a
    * field-level reject, so an unexpected value or a scheme a source introduces costs that value
    * and not the whole record. Returns the output lines and the rejects.
    */
  def attributes(
      record: RecordRef,
      values: Seq[(String, String)],
      provenance: Provenance
  ): (Seq[(String, String)], Seq[Rejects.Rejection]) =
    val encoded = values.distinct.map { (scheme, value) =>
      if value.exists(Character.isISOControl) then
        Left(Rejects.field(RejectReason.SchemaFailure, s"attribute $scheme: a control character"))
      else
        Wire
          .encodeValidated(
            SourceAttributeRecord(
              SchemaVersions.SourceAttributeRecord.current,
              record,
              scheme,
              value,
              provenance
            )
          )
          .left
          .map(e =>
            Rejects.field(RejectReason.SchemaFailure, s"attribute $scheme: ${e.mkString("; ")}")
          )
    }
    (
      encoded.collect { case Right(line) => Outputs.Attributes -> line },
      encoded.collect { case Left(rejection) => rejection }
    )

  def nfc(s: String): String =
    Normalizer.normalize(s.strip(), Normalizer.Form.NFC)

  def lower(s: String): String = s.toLowerCase(Locale.ROOT)

  /** A record's text with its provenance removed: the source facts it states, and nothing about the
    * run that made it. A tiebreak hashes this, so a winner cannot depend on the commit or reducers.
    */
  def sourceFacts(json: String): String =
    val v = ujson.read(json)
    v.objOpt.foreach(_.remove("provenance"))
    ujson.write(v)

  /** Deterministic rank from a record's source facts: lowest wins in a tie. */
  def hashRank(json: String): String = Digests.sha256Hex(sourceFacts(json))

  /** ujson helpers that treat JSON `null` and an absent key alike. */
  def str(v: ujson.Value, key: String): Option[String] =
    v.objOpt.flatMap(_.get(key)).flatMap(_.strOpt).map(_.strip()).filter(_.nonEmpty)

  def obj(v: ujson.Value, key: String): Option[ujson.Value] =
    v.objOpt.flatMap(_.get(key)).filter(_.objOpt.isDefined)

  def arr(v: ujson.Value, key: String): Seq[ujson.Value] =
    v.objOpt.flatMap(_.get(key)).flatMap(_.arrOpt).map(_.toSeq).getOrElse(Nil)

  def strings(v: ujson.Value, key: String): Seq[String] =
    arr(v, key).flatMap(_.strOpt).map(_.strip()).filter(_.nonEmpty)

  /** A lone surrogate does not survive encoding to UTF-8, where it silently becomes `?`. */
  private def hasLoneSurrogate(s: String): Boolean =
    var i = 0
    var lone = false
    while i < s.length && !lone do
      val c = s.charAt(i)
      if Character.isHighSurrogate(c) then
        if i + 1 < s.length && Character.isLowSurrogate(s.charAt(i + 1)) then i += 1
        else lone = true
      else if Character.isLowSurrogate(c) then lone = true
      i += 1
    lone

  private def holdsLoneSurrogate(v: ujson.Value): Boolean = v match
    case ujson.Str(s) => hasLoneSurrogate(s)
    case ujson.Arr(items) => items.exists(holdsLoneSurrogate)
    case ujson.Obj(fields) => fields.exists((k, x) => hasLoneSurrogate(k) || holdsLoneSurrogate(x))
    case _ => false

  /** Parses one source line. Only an escape can produce a lone surrogate, because the line itself
    * has already been decoded from UTF-8, so a line with no such escape skips the walk.
    */
  def parseObject(line: String): Either[Rejects.Rejection, ujson.Value] =
    try
      val v = ujson.read(line)
      if v.objOpt.isEmpty then Left(Rejects.record(RejectReason.MalformedJson, "not a JSON object"))
      else if (line.contains("\\ud") || line.contains("\\uD")) && holdsLoneSurrogate(v) then
        Left(Rejects.record(RejectReason.MalformedJson, "a string holds a lone surrogate"))
      else Right(v)
    catch
      case scala.util.control.NonFatal(_) =>
        Left(Rejects.record(RejectReason.MalformedJson, "not valid JSON"))

  def encodeAll[A](output: String, xs: Seq[A])(using
      RecordContract[A]
  ): Either[Rejects.Rejection, Seq[(String, String)]] =
    sequence(xs.map(a => encode(a).map(j => output -> j)))
