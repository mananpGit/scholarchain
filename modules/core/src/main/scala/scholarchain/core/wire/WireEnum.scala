package scholarchain.core.wire

import scholarchain.core.{CoreError, CoreErrorException}
import upickle.default.{ReadWriter, readwriter}

/** Companion mix-in for enums with stable wire names.
  *
  * Casing: lowercase kebab-case by default. UPPER_SNAKE for `MatchOutcome` and
  * `VerificationStatus` (human directive) and for the graph vocabulary `NodeType` and `EdgeType`
  * (the specification's `COAUTHORED_WITH`). `EnumWireSuite` pins each enum to one casing.
  *
  * Wire names are part of the serialization contract. Renaming one is a breaking change.
  * Adding a value is backward compatible for readers of old data, but an old reader rejects the
  * new value, so it must ship with a schema-version note in [[SchemaVersions]].
  *
  * Decoding is exact and case-sensitive. Unknown names are rejected with
  * [[CoreError.UnknownEnumValue]].
  */
trait WireEnumCompanion[E]:
  def enumName: String
  def all: Seq[E]
  def wireName(e: E): String

  private lazy val byWire: Map[String, E] = all.map(e => wireName(e) -> e).toMap

  final def fromWire(s: String): Either[CoreError, E] =
    byWire.get(s).toRight(CoreError.UnknownEnumValue(enumName, s))

  final def wireNames: Seq[String] = all.map(wireName)

  given wireEnumReadWriter: ReadWriter[E] =
    readwriter[String].bimap[E](
      e => wireName(e),
      s => fromWire(s).fold(err => throw CoreErrorException(err), identity)
    )
