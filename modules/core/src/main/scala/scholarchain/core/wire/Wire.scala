package scholarchain.core.wire

import scholarchain.core.{CoreError, CoreErrorException}
import upickle.default.ReadWriter

import scala.util.control.NonFatal

/** Serialization and validation contract of one versioned record type. */
trait RecordContract[A]:
  def recordType: String
  def currentVersion: Int
  def supportedVersions: Set[Int]

  /** True for data-transformation outputs, which must carry a `provenance` field. */
  def requiresProvenance: Boolean
  def readWriter: ReadWriter[A]
  def schemaVersionOf(a: A): Int

  /** Record-specific rules, not including the schema-version check. */
  protected def rules(a: A): List[CoreError]

  final def checkVersion(found: Option[Int]): List[CoreError] =
    if found.exists(supportedVersions) then Nil
    else
      List(CoreError.UnsupportedSchemaVersion(recordType, found, supportedVersions.toList.sorted))

  /** Full validation: schema version plus record rules (which include nested records).
    *
    * JSON `null` in a non-Option field decodes to a null reference. Rules that would dereference
    * it are caught here and reported as [[CoreError.DecodeFailure]] rather than thrown.
    */
  final def validate(a: A): List[CoreError] =
    if a == null then List(CoreError.DecodeFailure(recordType, "record is null"))
    else
      try checkVersion(Some(schemaVersionOf(a))) ++ rules(a)
      catch
        case NonFatal(e) =>
          List(CoreError.DecodeFailure(recordType, s"null or invalid field value: $e"))

object RecordContract:
  def apply[A](using c: RecordContract[A]): RecordContract[A] = c

  def of[A](
      name: String,
      version: SchemaVersions.Entry,
      provenance: Boolean
  )(versionOf: A => Int)(validateRules: A => List[CoreError])(using
      rw: ReadWriter[A]
  ): RecordContract[A] =
    new RecordContract[A]:
      val recordType = name
      val currentVersion = version.current
      val supportedVersions = version.supported
      val requiresProvenance = provenance
      def readWriter = rw
      def schemaVersionOf(a: A) = versionOf(a)
      protected def rules(a: A) = validateRules(a)

/** Encode and decode entry points for every versioned core record.
  *
  * `decode` is the only supported way to read a record from the wire. It runs, in order:
  *   1. JSON parsing ([[CoreError.MalformedJson]]);
  *   2. envelope checks on the raw object: `schemaVersion` present and supported, and
  *      `provenance` present and non-null for data-transformation records;
  *   3. structural decoding, during which malformed stable IDs, non-canonical pairs, and unknown
  *      enum names are rejected;
  *   4. record validation (confidence ranges, time windows, ID recomputation, nested records).
  *
  * Plain `upickle.default.read` performs only step 3.
  */
object Wire:
  def encode[A](a: A)(using c: RecordContract[A]): String =
    upickle.default.write(a)(using c.readWriter)

  /** Validates before encoding, so invalid records never reach the wire. */
  def encodeValidated[A](a: A)(using c: RecordContract[A]): Either[List[CoreError], String] =
    validate(a).map(encode)

  def validate[A](a: A)(using c: RecordContract[A]): Either[List[CoreError], A] =
    c.validate(a) match
      case Nil => Right(a)
      case errors => Left(errors)

  def decode[A](json: String)(using c: RecordContract[A]): Either[List[CoreError], A] =
    for
      value <- parse(json)
      _ <- envelope(value, c)
      record <- structural(value, c)
      valid <- validate(record)
    yield valid

  private def parse(json: String): Either[List[CoreError], ujson.Value] =
    try Right(ujson.read(json))
    catch case NonFatal(e) => Left(List(CoreError.MalformedJson(e.getMessage)))

  private def envelope(value: ujson.Value, c: RecordContract[?]): Either[List[CoreError], Unit] =
    value match
      case obj: ujson.Obj =>
        val version = obj.value.get("schemaVersion").flatMap {
          case ujson.Num(n) if n.isWhole && n >= Int.MinValue && n <= Int.MaxValue =>
            Some(n.toInt)
          case _ => None
        }
        val versionErrors = c.checkVersion(version)
        val provenanceErrors =
          if c.requiresProvenance && obj.value.get("provenance").forall(_ == ujson.Null) then
            List(CoreError.MissingProvenance(c.recordType))
          else Nil
        (versionErrors ++ provenanceErrors) match
          case Nil => Right(())
          case errors => Left(errors)
      case _ =>
        Left(List(CoreError.DecodeFailure(c.recordType, "expected a JSON object")))

  private def structural[A](value: ujson.Value, c: RecordContract[A]): Either[List[CoreError], A] =
    try Right(upickle.default.read[A](value)(using c.readWriter))
    catch
      case NonFatal(e) =>
        Left(List(CoreErrorException.find(e).getOrElse {
          CoreError.DecodeFailure(c.recordType, describe(e))
        }))

  /** The messages of a cause chain joined with ": ", outermost first. upickle wraps reader
    * failures in an exception whose own message is only the JSON path (for example `$`), so the
    * cause (for example `missing keys in dictionary: ...`) must be kept to be diagnosable.
    */
  private def describe(e: Throwable): String =
    Iterator
      .iterate(e)(_.getCause)
      .takeWhile(_ != null)
      .take(32)
      .map(t => Option(t.getMessage).filter(_.nonEmpty).getOrElse(t.getClass.getName))
      .toSeq
      .distinct
      .mkString(": ")
