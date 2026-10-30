package scholarchain.core.wire

import scholarchain.core.{CoreError, CoreErrorException}
import upickle.default.{ReadWriter, readwriter}

/** Deterministic JSON codecs for string-keyed maps.
  *
  * A Scala `Map` iterates in insertion order up to four entries and in hash order above that, so
  * the default codec could write the same map two different ways. These codecs always write the
  * keys in ascending `String.compareTo` order (UTF-16 code units), which keeps golden files and
  * content hashes stable. Records with map fields import the givens they need from here.
  */
object CanonicalMaps:
  private def sortedObj[V](m: Map[String, V])(value: V => ujson.Value): ujson.Value =
    ujson.Obj.from(m.toSeq.sortBy(_._1).map((k, v) => k -> value(v)))

  private def readObj[V](what: String)(value: PartialFunction[ujson.Value, V])(
      j: ujson.Value
  ): Map[String, V] = j match
    case o: ujson.Obj =>
      o.value.iterator.map { (k, v) =>
        k -> value.applyOrElse(
          v,
          _ => throw CoreErrorException(CoreError.InvalidField(k, s"expected a $what value"))
        )
      }.toMap
    case _ => throw CoreErrorException(CoreError.InvalidField("map", "expected a JSON object"))

  given stringMapReadWriter: ReadWriter[Map[String, String]] =
    readwriter[ujson.Value].bimap[Map[String, String]](
      m => sortedObj(m)(ujson.Str(_)),
      readObj("string") { case ujson.Str(s) => s }
    )

  given doubleMapReadWriter: ReadWriter[Map[String, Double]] =
    readwriter[ujson.Value].bimap[Map[String, Double]](
      m => sortedObj(m)(ujson.Num(_)),
      readObj("number") { case ujson.Num(d) => d }
    )
