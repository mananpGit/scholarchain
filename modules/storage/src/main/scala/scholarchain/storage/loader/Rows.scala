package scholarchain.storage.loader

/** Typed access to one export row read as JSON. Missing and JSON-null both read as `None`. */
extension (o: ujson.Obj)
  def getStr(k: String): Option[String] = o.value.get(k).collect { case ujson.Str(s) => s }
  def getLong(k: String): Option[Long] =
    o.value.get(k).collect { case ujson.Num(n) if n.isWhole => n.toLong }
  def getInt(k: String): Option[Int] =
    o.value.get(k).collect { case ujson.Num(n) if n.isWhole && n.isValidInt => n.toInt }
  def getDbl(k: String): Option[Double] = o.value.get(k).collect { case ujson.Num(n) => n }
  def getBool(k: String): Option[Boolean] = o.value.get(k).collect { case ujson.Bool(b) => b }
  def getStrs(k: String): Seq[String] = o.value.get(k) match
    case Some(ujson.Arr(xs)) => xs.collect { case ujson.Str(s) => s }.toSeq
    case _ => Nil
