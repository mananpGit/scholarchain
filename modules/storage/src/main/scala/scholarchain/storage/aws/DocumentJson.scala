package scholarchain.storage.aws

import software.amazon.awssdk.core.SdkNumber
import software.amazon.awssdk.core.document.Document

import scala.jdk.CollectionConverters.*

/** Conversion between SDK `Document` values (S3 Vectors metadata and filters, Neptune query
  * results) and ujson values.
  */
object DocumentJson:
  def toJson(d: Document): ujson.Value =
    if d == null || d.isNull then ujson.Null
    else if d.isString then ujson.Str(d.asString())
    else if d.isBoolean then ujson.Bool(d.asBoolean())
    else if d.isNumber then ujson.Num(d.asNumber().doubleValue())
    else if d.isList then ujson.Arr.from(d.asList().asScala.map(toJson))
    else if d.isMap then ujson.Obj.from(d.asMap().asScala.map((k, v) => k -> toJson(v)))
    else ujson.Null

  def fromJson(v: ujson.Value): Document = v match
    case ujson.Str(s) => Document.fromString(s)
    case ujson.Bool(b) => Document.fromBoolean(b)
    case ujson.Num(n) =>
      if n.isWhole && math.abs(n) < 9.007199254740992e15 then
        Document.fromNumber(SdkNumber.fromLong(n.toLong))
      else Document.fromNumber(SdkNumber.fromDouble(n))
    case ujson.Arr(xs) => Document.fromList(xs.map(fromJson).asJava)
    case ujson.Obj(m) => Document.fromMap(m.map((k, x) => k -> fromJson(x)).toMap.asJava)
    case ujson.Null => Document.fromNull()
