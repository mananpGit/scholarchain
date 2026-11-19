package scholarchain.storage.dynamodb

import scholarchain.storage.ports.{AttrValue, Item, WriteCondition, WriteOutcome}

/** The meaning of each [[WriteCondition]], evaluated against the stored item. The in-memory fake
  * uses it directly; the DynamoDB adapter renders the same rule as a ConditionExpression
  * ([[ConditionSemantics.expression]]), and the shared contract suite runs against both.
  *
  * A condition only accepts or refuses. When it accepts, the whole incoming item is written (as
  * DynamoDB PutItem does), and the outcome is [[classify]] of the old and new item, the same
  * function in the fake and in the adapter (which reads the old item with `ReturnValues=ALL_OLD`).
  */
object ConditionSemantics:
  private def hash(i: Item): Option[String] = i.string(Item.ContentHashAttr)

  /** `Right(())` if the write is accepted, else `Left(reason)`. */
  def evaluate(
      existing: Option[Item],
      incoming: Item,
      condition: WriteCondition
  ): Either[String, Unit] =
    val same = existing.exists(e => hash(e).isDefined && hash(e) == hash(incoming))
    def notOneOf(e: Item, attr: String, from: Set[String]) =
      s"$attr is ${e.string(attr).getOrElse("absent")}, not one of ${from.toList.sorted.mkString(", ")}"
    condition match
      case WriteCondition.CreateOnce =>
        existing match
          case None => Right(())
          case Some(_) if same => Right(())
          case Some(_) => Left("create-once key exists with different content")
      case WriteCondition.Versioned(v) =>
        existing match
          case None => Right(())
          case Some(e) =>
            e.long(Item.VersionAttr) match
              case Some(old) if old < v => Right(())
              case Some(old) if old == v && same => Right(())
              case Some(old) if old == v => Left(s"version $v exists with different content")
              case Some(old) => Left(s"stored version $old is newer than $v")
              case None => Left("stored item has no dataVersion")
      case WriteCondition.Transition(attr, from, owner) =>
        existing match
          case None => Left("item does not exist")
          case Some(_) if same => Right(())
          case Some(e) if e.string(attr).exists(from) =>
            owner match
              case Some((o, mine)) if !e.string(o).contains(mine) =>
                Left(
                  s"${WriteCondition.LeaseLostReason}: $o is ${e.string(o).getOrElse("absent")}, this writer holds $mine (another run took over)"
                )
              case _ => Right(())
          case Some(e) => Left(notOneOf(e, attr, from))
      case WriteCondition.CreateOrReplaceWhen(attr, from, stale) =>
        existing match
          case None => Right(())
          case Some(_) if same => Right(())
          case Some(e) if e.string(attr).exists(from) => Right(())
          case Some(e)
              if stale.exists(s =>
                e.string(attr).contains(s.status) && e.string(s.keyAttr).exists(_ < s.before)
              ) =>
            Right(())
          case Some(e) =>
            val lease = stale.fold("")(s =>
              s"; a ${s.status} entry is taken over only when ${s.keyAttr} < ${s.before} (lease expired), stored ${e.string(s.keyAttr).getOrElse("absent")}"
            )
            Left(notOneOf(e, attr, from) + lease)

  /** The outcome of an accepted write: `Created` if there was no item, `Unchanged` if every stored
    * attribute equals the incoming one, else `Updated` (including a new `dataVersion` or a new
    * non-content attribute such as `expiresAt` with identical business content).
    *
    * Both sides are compared in DynamoDB's stored form ([[Item.normalised]]): DynamoDB returns
    * numbers canonicalised (`1.0` comes back as `1`), so comparing raw text would turn every
    * identical replay of an item with such a number into `Updated`.
    */
  def classify(old: Option[Item], incoming: Item): WriteOutcome = old match
    case None => WriteOutcome.Created
    case Some(o) if o.normalised.attrs == incoming.normalised.attrs => WriteOutcome.Unchanged
    case Some(_) => WriteOutcome.Updated

  /** A rendered DynamoDB condition: expression, attribute names, and attribute values. */
  final case class Expression(
      text: String,
      names: Map[String, String],
      values: Map[String, AttrValue]
  )

  def expression(partitionKey: String, incoming: Item, condition: WriteCondition): Expression =
    val h = AttrValue.S(incoming.string(Item.ContentHashAttr).getOrElse(""))
    val baseNames = Map("#pk" -> partitionKey, "#h" -> Item.ContentHashAttr)
    def inList(attr: String, from: Set[String]) =
      val vals = from.toList.sorted.zipWithIndex.map((f, i) => s":f$i" -> AttrValue.S(f))
      (s"#a IN (${vals.map(_._1).mkString(", ")})", Map("#a" -> attr), vals.toMap)
    condition match
      case WriteCondition.CreateOnce =>
        Expression("attribute_not_exists(#pk) OR #h = :h", baseNames, Map(":h" -> h))
      case WriteCondition.Versioned(v) =>
        Expression(
          "attribute_not_exists(#pk) OR #v < :v OR (#v = :v AND #h = :h)",
          baseNames + ("#v" -> Item.VersionAttr),
          Map(":h" -> h, ":v" -> AttrValue.num(v))
        )
      case WriteCondition.Transition(attr, from, None) =>
        val (in, n, v) = inList(attr, from)
        Expression(s"attribute_exists(#pk) AND ($in OR #h = :h)", baseNames ++ n, v + (":h" -> h))
      case WriteCondition.Transition(attr, from, Some((ownerAttr, mine))) =>
        val (in, n, v) = inList(attr, from)
        Expression(
          s"attribute_exists(#pk) AND (($in AND #o = :mine) OR #h = :h)",
          baseNames ++ n + ("#o" -> ownerAttr),
          v + (":h" -> h) + (":mine" -> AttrValue.S(mine))
        )
      case WriteCondition.CreateOrReplaceWhen(attr, from, None) =>
        val (in, n, v) = inList(attr, from)
        Expression(s"attribute_not_exists(#pk) OR $in OR #h = :h", baseNames ++ n, v + (":h" -> h))
      case WriteCondition.CreateOrReplaceWhen(attr, from, Some(s)) =>
        val (in, n, v) = inList(attr, from)
        Expression(
          s"attribute_not_exists(#pk) OR $in OR #h = :h OR (#a = :stale AND #k < :before)",
          baseNames ++ n + ("#k" -> s.keyAttr),
          v + (":h" -> h) + (":stale" -> AttrValue.S(s.status)) + (":before" -> AttrValue.S(
            s.before
          ))
        )
