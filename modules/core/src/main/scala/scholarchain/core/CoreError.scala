package scholarchain.core

/** Typed validation and decode errors for core contracts.
  *
  * Validation in core returns these as values (`Either[List[CoreError], A]`). The only place an
  * exception is used is inside upickle readers at the decode boundary (see
  * [[CoreErrorException]]); [[scholarchain.core.wire.Wire.decode]] converts it back to a value.
  */
enum CoreError:
  /** The input is not syntactically valid JSON. */
  case MalformedJson(message: String)

  /** The JSON is well formed but does not have the shape of the record. */
  case DecodeFailure(recordType: String, message: String)

  /** `schemaVersion` is missing (`found = None`) or not one of the supported versions. */
  case UnsupportedSchemaVersion(recordType: String, found: Option[Int], supported: List[Int])

  /** A data-transformation record has no provenance (absent or null). */
  case MissingProvenance(recordType: String)

  /** A confidence or score is NaN or outside the closed interval [0, 1]. */
  case ConfidenceOutOfRange(field: String, value: Double)

  /** A stable identifier does not match `<prefix>:<32 lowercase hex>` for the expected kind, or
    * an external identifier (DOI, ORCID, ROR, source key) is malformed.
    */
  case MalformedId(expectedKind: String, value: String, reason: String)

  /** A stored stable identifier is well formed but differs from the one recomputed from the
    * record's own identifying fields.
    */
  case IdMismatch(field: String, expected: String, found: String)

  /** An undirected pair has the same identifier on both ends. */
  case SelfPair(id: String)

  /** An undirected pair is not in canonical order (`low < high`). */
  case NonCanonicalPair(low: String, high: String)

  /** A time window has `startYear > endYear`. */
  case InvalidTimeWindow(startYear: Int, endYear: Int)

  /** A wire name that is not a member of the enum. */
  case UnknownEnumValue(enumName: String, value: String)

  /** Any other field-level rule violation. */
  case InvalidField(field: String, reason: String)

/** Carries a [[CoreError]] out of a upickle reader. Used only at the decode boundary and always
  * converted back to a value by [[scholarchain.core.wire.Wire.decode]].
  */
final class CoreErrorException(val error: CoreError)
    extends RuntimeException(error.toString)
    with scala.util.control.NoStackTrace

object CoreErrorException:
  /** Finds a [[CoreErrorException]] anywhere in a cause chain. */
  def find(t: Throwable): Option[CoreError] =
    Iterator
      .iterate(t)(_.getCause)
      .takeWhile(_ != null)
      .take(32)
      .collectFirst { case e: CoreErrorException => e.error }
