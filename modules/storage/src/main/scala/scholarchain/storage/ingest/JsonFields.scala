package scholarchain.storage.ingest

import scala.collection.mutable

/** Strict field reader for the ingest JSON formats. Every missing or mistyped field is recorded in
  * `errors` with its path, and the accessor returns `None`, so a decoder reads every field and then
  * reports every problem at once. Optional fields accept an absent key or `null` as "no value";
  * list fields must be present (an empty list is written as `[]`).
  */
private[storage] final class JsonFields(
    o: ujson.Obj,
    val errors: mutable.ListBuffer[String],
    path: String = ""
):
  private def at(k: String) = if path.isEmpty then k else s"$path.$k"
  private def bad(k: String, what: String): None.type =
    errors += s"${at(k)}: $what"
    None

  private def whole(n: Double, min: Double, max: Double): Boolean =
    n.isWhole && n >= min && n <= max

  def str(k: String): Option[String] = o.value.get(k) match
    case Some(ujson.Str(s)) => Some(s)
    case Some(_) => bad(k, "expected a string")
    case None => bad(k, "missing")

  def optStr(k: String): Option[Option[String]] = o.value.get(k) match
    case None | Some(ujson.Null) => Some(None)
    case Some(ujson.Str(s)) => Some(Some(s))
    case Some(_) => bad(k, "expected a string or null")

  def int(k: String): Option[Int] = o.value.get(k) match
    case Some(ujson.Num(n)) if whole(n, Int.MinValue, Int.MaxValue) => Some(n.toInt)
    case Some(_) => bad(k, "expected an integer")
    case None => bad(k, "missing")

  def optInt(k: String): Option[Option[Int]] = o.value.get(k) match
    case None | Some(ujson.Null) => Some(None)
    case Some(ujson.Num(n)) if whole(n, Int.MinValue, Int.MaxValue) => Some(Some(n.toInt))
    case Some(_) => bad(k, "expected an integer or null")

  def long(k: String): Option[Long] = o.value.get(k) match
    case Some(ujson.Num(n)) if whole(n, -9.007199254740991e15, 9.007199254740991e15) =>
      Some(n.toLong)
    case Some(_) => bad(k, "expected an integer")
    case None => bad(k, "missing")

  def optLong(k: String): Option[Option[Long]] = o.value.get(k) match
    case None | Some(ujson.Null) => Some(None)
    case Some(ujson.Num(n)) if whole(n, -9.007199254740991e15, 9.007199254740991e15) =>
      Some(Some(n.toLong))
    case Some(_) => bad(k, "expected an integer or null")

  def optDouble(k: String): Option[Option[Double]] = o.value.get(k) match
    case None | Some(ujson.Null) => Some(None)
    case Some(ujson.Num(n)) if !n.isNaN && !n.isInfinite => Some(Some(n))
    case Some(_) => bad(k, "expected a finite number or null")

  def bool(k: String): Option[Boolean] = o.value.get(k) match
    case Some(ujson.Bool(b)) => Some(b)
    case Some(_) => bad(k, "expected a boolean")
    case None => bad(k, "missing")

  def strs(k: String): Option[Seq[String]] = o.value.get(k) match
    case Some(ujson.Arr(xs)) if xs.forall(_.strOpt.isDefined) => Some(xs.map(_.str).toVector)
    case Some(_) => bad(k, "expected a list of strings")
    case None => bad(k, "missing")

  def objs[A](k: String)(f: JsonFields => Option[A]): Option[Seq[A]] = o.value.get(k) match
    case Some(ujson.Arr(xs)) =>
      val parsed = xs.zipWithIndex.map {
        case (x: ujson.Obj, i) => f(JsonFields(x, errors, s"${at(k)}[$i]"))
        case (_, i) => errors += s"${at(k)}[$i]: expected an object"; None
      }
      if parsed.forall(_.isDefined) then Some(parsed.flatten.toVector) else None
    case Some(_) => bad(k, "expected a list of objects")
    case None => bad(k, "missing")

  def obj[A](k: String)(f: JsonFields => Option[A]): Option[A] = o.value.get(k) match
    case Some(x: ujson.Obj) => f(JsonFields(x, errors, at(k)))
    case Some(_) => bad(k, "expected an object")
    case None => bad(k, "missing")

  def optObj[A](k: String)(f: JsonFields => Option[A]): Option[Option[A]] = o.value.get(k) match
    case None | Some(ujson.Null) => Some(None)
    case Some(x: ujson.Obj) => f(JsonFields(x, errors, at(k))).map(Some(_))
    case Some(_) => bad(k, "expected an object or null")

  def strMap(k: String): Option[Map[String, String]] = o.value.get(k) match
    case Some(x: ujson.Obj) =>
      val m = x.value.toSeq.map {
        case (kk, ujson.Str(s)) => Some(kk -> s)
        case (kk, _) => errors += s"${at(k)}.$kk: expected a string"; None
      }
      if m.forall(_.isDefined) then Some(m.flatten.toMap) else None
    case Some(_) => bad(k, "expected an object")
    case None => bad(k, "missing")

  def intMap(k: String): Option[Map[String, Int]] = o.value.get(k) match
    case Some(x: ujson.Obj) =>
      val m = x.value.toSeq.map {
        case (kk, ujson.Num(n)) if whole(n, 0, Int.MaxValue) => Some(kk -> n.toInt)
        case (kk, _) => errors += s"${at(k)}.$kk: expected a non-negative integer"; None
      }
      if m.forall(_.isDefined) then Some(m.flatten.toMap) else None
    case Some(_) => bad(k, "expected an object")
    case None => bad(k, "missing")

  /** Fails unless the object's `schemaVersion` (or `manifestVersion`) equals `expected`. */
  def version(k: String, expected: Int): Option[Int] = int(k).flatMap { v =>
    if v == expected then Some(v) else bad(k, s"unsupported version $v (expected $expected)")
  }

private[storage] object JsonFields:
  /** Runs a decoder over a parsed value: `Right` only if it produced a value and recorded no error.
    */
  def decode[A](v: ujson.Value)(f: JsonFields => Option[A]): Either[List[String], A] = v match
    case o: ujson.Obj =>
      val errors = mutable.ListBuffer.empty[String]
      val r = f(JsonFields(o, errors))
      (r, errors.toList) match
        case (Some(a), Nil) => Right(a)
        case (_, Nil) => Left(List("could not be decoded"))
        case (_, es) => Left(es)
    case _ => Left(List("expected a JSON object"))

  /** Parses one JSON text, then decodes it. */
  def parse[A](text: String)(f: JsonFields => Option[A]): Either[List[String], A] =
    try decode(ujson.read(text))(f)
    catch case scala.util.control.NonFatal(e) => Left(List(s"not JSON: ${e.getMessage}"))

  def opt[A](v: Option[A])(f: A => ujson.Value): ujson.Value = v.fold[ujson.Value](ujson.Null)(f)
  def strArr(xs: Seq[String]): ujson.Arr = ujson.Arr.from(xs.map(ujson.Str(_)))
