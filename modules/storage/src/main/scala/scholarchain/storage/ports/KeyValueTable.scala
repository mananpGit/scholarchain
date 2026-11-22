package scholarchain.storage.ports

import scholarchain.storage.{Sha256, StorageError}
import scholarchain.storage.retry.CallDeadline

import java.nio.charset.StandardCharsets.UTF_8

/** An attribute value, independent of the AWS SDK so that the in-memory fake and the DynamoDB
  * adapter share one item model. Numbers are kept as canonical decimal text (DynamoDB `N`).
  */
enum AttrValue:
  case S(value: String)
  case N(value: String)
  case Bool(value: Boolean)
  case L(values: Seq[AttrValue])
  case M(values: Map[String, AttrValue])
  case Null

  /** Canonical JSON used for content hashing (maps sorted by key, numbers in
    * [[AttrValue.canonicalNumber]] form, so `1.0` and `1` hash alike).
    */
  def canonical: ujson.Value = this match
    case S(v) => ujson.Obj("S" -> v)
    case N(v) => ujson.Obj("N" -> AttrValue.canonicalNumber(v))
    case Bool(v) => ujson.Obj("BOOL" -> v)
    case L(vs) => ujson.Obj("L" -> ujson.Arr.from(vs.map(_.canonical)))
    case M(m) =>
      ujson.Obj("M" -> ujson.Obj.from(m.toSeq.sortBy(_._1).map((k, v) => k -> v.canonical)))
    case Null => ujson.Obj("NULL" -> true)

  /** A conservative upper bound of the stored size in bytes, following the DynamoDB item-size rules
    * (string: UTF-8 bytes; number: at most 21 bytes; list or map: 3 bytes plus 1 per element plus
    * the elements, and map keys).
    */
  def sizeBound: Long = this match
    case S(v) => v.getBytes(UTF_8).length.toLong
    case N(v) => math.min(21L, v.length.toLong + 1L)
    case Bool(_) | Null => 1L
    case L(vs) => 3L + vs.map(v => 1L + v.sizeBound).sum
    case M(m) => 3L + m.map((k, v) => 1L + k.getBytes(UTF_8).length + v.sizeBound).sum

  /** Every number, at any depth, that DynamoDB would refuse, with its path and reason. */
  def numberErrors(path: String): Seq[String] = this match
    case N(v) => AttrValue.checkNumber(v).left.toSeq.map(e => s"$path: $e")
    case L(vs) => vs.zipWithIndex.flatMap((v, i) => v.numberErrors(s"$path[$i]"))
    case M(m) => m.toSeq.sortBy(_._1).flatMap((k, v) => v.numberErrors(s"$path.$k"))
    case _ => Nil

  /** The same value with every number, at any depth, in [[AttrValue.canonicalNumber]] form. */
  def normalised: AttrValue = this match
    case N(v) => N(AttrValue.canonicalNumber(v))
    case L(vs) => L(vs.map(_.normalised))
    case M(m) => M(m.map((k, v) => k -> v.normalised))
    case other => other

object AttrValue:
  /** DynamoDB number limits, from
    * https://docs.aws.amazon.com/amazondynamodb/latest/developerguide/HowItWorks.NamingRulesDataTypes.html
    * : at most 38 significant digits; a nonzero magnitude from `1E-130` to
    * `9.9999999999999999999999999999999999999E+125` (the same range negative); zero allowed. With
    * at most 38 digits, "magnitude in range" is "decimal exponent in `[-130, 125]`".
    */
  val MaxNumberDigits: Int = 38
  val MinNumberExponent: Long = -130L
  val MaxNumberExponent: Long = 125L

  /** Longest number text accepted at all. The longest in-range canonical text is under 180
    * characters, so this only refuses absurd input before it is parsed.
    */
  val MaxNumberTextLength: Int = 1000

  /** Checks number text against DynamoDB's limits. `Right(canonical text)` (the text DynamoDB
    * stores and returns: no exponent, no leading zeros, no trailing fractional zeros, zero as
    * `0`; observed against DynamoDB Local: `1.0` -> `1`, `007` -> `7`, `1E+2` -> `100`, `-0.0`
    * -> `0`), else `Left(reason)`.
    *
    * Total: it never throws (a scale overflow such as `100E+2147483647` is a `Left`), and the
    * range is checked before `toPlainString`, so `1E+999999999` never becomes a huge string.
    * Whitespace is not trimmed: ` 1` is not a number.
    */
  def checkNumber(text: String): Either[String, String] =
    if text == null then Left("number text is null")
    else if text.length > MaxNumberTextLength then
      Left(s"number text is longer than $MaxNumberTextLength characters")
    else
      try
        val b = java.math.BigDecimal(text)
        if b.signum == 0 then Right("0")
        else
          val s = b.stripTrailingZeros
          val digits = s.precision
          val exponent = digits.toLong - s.scale.toLong - 1L
          if digits > MaxNumberDigits then
            Left(s"$digits significant digits; DynamoDB allows at most $MaxNumberDigits")
          else if exponent < MinNumberExponent || exponent > MaxNumberExponent then
            Left(
              s"magnitude about 1E$exponent is outside DynamoDB's range 1E-130 to 9.9999999999999999999999999999999999999E+125"
            )
          else Right(s.toPlainString)
      catch
        case _: NumberFormatException => Left("not a number")
        case _: ArithmeticException => Left("exponent outside the representable range")

  /** The canonical text of a valid number; **invalid text is returned unchanged**, so comparison
    * and hashing stay total. Invalid text never reaches DynamoDB: every write path refuses it
    * first with `InvalidRecord` ([[KeyValueTable.checkNumbers]]).
    */
  def canonicalNumber(text: String): String = checkNumber(text).getOrElse(text)

  /** A finite double within DynamoDB's number range, as canonical text; else `Left(reason)`. */
  def checkDouble(d: Double): Either[String, String] =
    if d.isNaN || d.isInfinite then Left(s"not finite: $d")
    else checkNumber(java.math.BigDecimal.valueOf(d).toString)

  def num(n: Long): AttrValue = N(n.toString)
  def num(n: Int): AttrValue = N(n.toString)

  /** A finite double as canonical decimal text (`1.0` is written `1`, as DynamoDB stores it).
    * Refuses (IllegalArgumentException) a value DynamoDB cannot store (`1e300`, `1e-200`);
    * codecs check with [[checkDouble]] first and return `InvalidRecord` instead.
    */
  def num(d: Double): AttrValue =
    checkDouble(d).fold(e => throw IllegalArgumentException(s"$d: $e"), N(_))

  def strings(xs: Seq[String]): AttrValue = L(xs.map(S(_)))

/** One item: attribute name to value. */
final case class Item(attrs: Map[String, AttrValue]):
  def string(name: String): Option[String] = attrs.get(name).collect { case AttrValue.S(v) => v }
  def long(name: String): Option[Long] =
    attrs.get(name).collect { case AttrValue.N(v) => v }.flatMap(_.toLongOption)
  def double(name: String): Option[Double] =
    attrs.get(name).collect { case AttrValue.N(v) => v }.flatMap(_.toDoubleOption)
  def bool(name: String): Option[Boolean] = attrs.get(name).collect { case AttrValue.Bool(v) => v }
  def strings(name: String): Option[Seq[String]] = attrs.get(name).collect { case AttrValue.L(vs) =>
    vs.collect { case AttrValue.S(s) => s }
  }

  def sizeBound: Long = attrs.map((k, v) => k.getBytes(UTF_8).length.toLong + v.sizeBound).sum

  def +(kv: (String, AttrValue)): Item = Item(attrs + kv)

  /** The item as DynamoDB stores it: every number in canonical form ([[AttrValue.normalised]]). */
  def normalised: Item = Item(attrs.map((k, v) => k -> v.normalised))

object Item:
  /** Attribute holding the content hash of an item's business attributes. */
  val ContentHashAttr = "contentSha256"

  /** Attribute holding a caller-supplied monotonic version (versioned upserts). */
  val VersionAttr = "dataVersion"

  /** DynamoDB maximum item size: 400 KB including attribute names. */
  val MaxItemBytes: Long = 400L * 1024L

  /** Attributes that are not part of the content hash: the hash itself, the version, and
    * bookkeeping such as TTL.
    */
  val NonContentAttrs: Set[String] = Set(ContentHashAttr, VersionAttr, "expiresAt", "runStartedKey")

  def contentHash(attrs: Map[String, AttrValue]): String =
    val content = attrs.filterNot((k, _) => NonContentAttrs(k)).toSeq.sortBy(_._1)
    Sha256.ofText(ujson.write(ujson.Obj.from(content.map((k, v) => k -> v.canonical))))

  /** Builds an item and adds its content hash. */
  def withHash(attrs: Map[String, AttrValue]): Item =
    Item(attrs + (ContentHashAttr -> AttrValue.S(contentHash(attrs))))

/** The condition attached to a single-item write. */
enum WriteCondition:
  /** Create-once records: write if the key is absent; identical content is a no-op; different
    * content is a [[StorageError.Conflict]]. DynamoDB: `attribute_not_exists(pk) OR contentSha256
    * = :h`.
    */
  case CreateOnce

  /** Versioned upserts: write if absent or the stored `dataVersion` is lower; the same version
    * with the same content is a no-op; anything else (an older version, or the same version with
    * different content) is a conflict. DynamoDB: `attribute_not_exists(pk) OR dataVersion < :v OR
    * (dataVersion = :v AND contentSha256 = :h)`.
    */
  case Versioned(version: Long)

  /** State transitions: the item must exist and `attr` must hold one of `from` and, with `owner =
    * Some((ownerAttr, mine))`, `ownerAttr` must equal `mine` (the writer still owns the item);
    * replaying the same content is accepted. DynamoDB: `attribute_exists(pk) AND ((attr IN (:f..)
    * [AND ownerAttr = :mine]) OR contentSha256 = :h)`. A refusal because the owner differs has a
    * reason starting with [[WriteCondition.LeaseLostReason]].
    */
  case Transition(attr: String, from: Set[String], owner: Option[(String, String)] = None)

  /** Create, or replace an item whose `attr` holds one of `from`, or (with `stale`) one whose `attr`
    * is `stale.status` and whose `stale.keyAttr` sorts before `stale.before` (an expired lease);
    * identical content is accepted. Used to restart a run whose ledger entry is `failed`, or
    * `started` by a run that died. DynamoDB: `attribute_not_exists(pk) OR attr IN (:f..) OR
    * contentSha256 = :h [OR (attr = :stale AND keyAttr < :before)]`.
    */
  case CreateOrReplaceWhen(attr: String, from: Set[String], stale: Option[StaleLease] = None)

object WriteCondition:
  val LeaseLostReason = "lease-lost"

/** A lease on an in-progress state: an item whose `status` is `status` and whose fixed-width
  * string `keyAttr` is lower than `before` may be taken over.
  */
final case class StaleLease(status: String, keyAttr: String, before: String)

/** What a conditional write did (see `ConditionSemantics.classify`). */
enum WriteOutcome:
  case Created, Updated, Unchanged

/** Sort order of a query on the sort key. */
enum SortOrder:
  case Ascending, Descending

/** Partition and optional sort key attribute names, and secondary indexes, of one table. */
final case class GlobalIndex(name: String, partitionKey: String, sortKey: Option[String])

final case class TableSpec(
    logicalName: String,
    partitionKey: String,
    sortKey: Option[String],
    globalIndexes: Seq[GlobalIndex],
    ttlAttribute: Option[String]
):
  def keyOf(item: Item): Either[StorageError, ItemKey] =
    for
      pk <- item.string(partitionKey).toRight(missing(partitionKey))
      sk <- sortKey match
        case None => Right(None)
        case Some(s) => item.string(s).map(Some(_)).toRight(missing(s))
    yield ItemKey(pk, sk)

  private def missing(a: String) =
    StorageError.InvalidRecord(logicalName, List(s"key attribute $a is missing or not a string"))

/** The key of one item: partition key value and optional sort key value (both strings). */
final case class ItemKey(partition: String, sort: Option[String]):
  def render: String = sort.fold(partition)(s => s"$partition|$s")

/** Result of an unconditional batch write. */
final case class BatchWriteResult(written: Int, calls: Int, unprocessedRetries: Int)

/** Port: one DynamoDB table, through the generic item model. Typed stores
  * ([[scholarchain.storage.dynamodb.Stores]]) are built on it, so the in-memory fake and the
  * DynamoDB adapter run the same codecs and the same condition semantics.
  */
trait KeyValueTable:
  def spec: TableSpec

  /** One conditional write. Refuses items over [[Item.MaxItemBytes]] before sending. */
  def put(item: Item, condition: WriteCondition): Either[StorageError, WriteOutcome]

  def get(key: ItemKey): Either[StorageError, Option[Item]]

  /** [[put]] as one sub-call of a port call bounded by `deadline` (STORAGE-DESIGN.md section
    * 17.1): not started once `deadline` has passed, and a failure at or after it is
    * `CallDeadline.exceeded`. This default suits a table that answers at once (the in-memory
    * fake). The DynamoDB adapter overrides it: it also gives the SDK at most the time left, and
    * runs the conflict read of a refused condition inside the same deadline.
    */
  def put(
      item: Item,
      condition: WriteCondition,
      deadline: CallDeadline
  ): Either[StorageError, WriteOutcome] =
    CallDeadline.guard(deadline, s"PutItem ${spec.logicalName}")(put(item, condition))

  /** [[get]] as one sub-call of a port call bounded by `deadline` (see the bounded [[put]]). */
  def get(key: ItemKey, deadline: CallDeadline): Either[StorageError, Option[Item]] =
    CallDeadline.guard(deadline, s"GetItem ${spec.logicalName}")(get(key))

  /** Items of one partition, optionally restricted to sort keys starting with `sortPrefix`, in sort
    * key order (UTF-8 byte order, as DynamoDB), at most `limit`.
    */
  def query(
      partition: String,
      sortPrefix: Option[String],
      limit: Int,
      order: SortOrder = SortOrder.Ascending
  ): Either[StorageError, Seq[Item]]

  /** Items of one partition of a global secondary index, in the index's sort key order, at most
    * `limit`. Sparse: an item without the index's partition key, or without its sort key when the
    * index has one, is not in the index.
    */
  def queryIndex(
      index: String,
      partition: String,
      limit: Int,
      order: SortOrder = SortOrder.Ascending
  ): Either[StorageError, Seq[Item]]

  /** [[query]] as one port call bounded by `deadline` (STORAGE-DESIGN.md section 17.1): every
    * page shares the deadline, no page starts after it, and a failure at or after it is
    * `CallDeadline.exceeded`. This default suits a table that answers at once (the in-memory
    * fake). The DynamoDB adapter overrides it: it also gives each page's SDK request at most the
    * time left and refuses a call that would need more than
    * `DynamoKvTable.RequestPathMaxQueryPages` pages.
    */
  def query(
      partition: String,
      sortPrefix: Option[String],
      limit: Int,
      order: SortOrder,
      deadline: CallDeadline
  ): Either[StorageError, Seq[Item]] =
    CallDeadline.guard(deadline, s"Query ${spec.logicalName}")(
      query(partition, sortPrefix, limit, order)
    )

  /** [[queryIndex]] as one port call bounded by `deadline` (see the bounded [[query]]). */
  def queryIndex(
      index: String,
      partition: String,
      limit: Int,
      order: SortOrder,
      deadline: CallDeadline
  ): Either[StorageError, Seq[Item]] =
    CallDeadline.guard(deadline, s"Query ${spec.logicalName}/$index")(
      queryIndex(index, partition, limit, order)
    )

  /** Unconditional writes in batches of at most 25 (the BatchWriteItem limit), retrying unprocessed
    * items with the shared retry policy. Only for tables whose items are a pure function of their
    * input (see STORAGE-DESIGN.md, EntityLinkCache), because BatchWriteItem accepts no condition.
    * Refuses input that holds two items with the same key (DynamoDB rejects such a request);
    * callers deduplicate with [[KeyValueTable.dedupeByKey]].
    */
  def batchPut(items: Seq[Item]): Either[StorageError, BatchWriteResult]

object KeyValueTable:
  /** BatchWriteItem accepts at most 25 put or delete requests per call. */
  val MaxBatchItems: Int = 25

  /** Orders strings by their UTF-8 bytes (unsigned), the order DynamoDB uses for `S` keys. */
  val Utf8Order: Ordering[String] = (a: String, b: String) =>
    java.util.Arrays.compareUnsigned(a.getBytes(UTF_8), b.getBytes(UTF_8))

  /** Collapses items with the same key: identical copies (every attribute equal once numbers are
    * canonicalised, [[Item.normalised]]) become one, in
    * first-seen order; two different items under one key are refused.
    */
  def dedupeByKey(spec: TableSpec, items: Seq[Item]): Either[StorageError, Seq[Item]] =
    items
      .foldLeft[Either[StorageError, (Vector[Item], Map[ItemKey, Item])]](
        Right((Vector.empty, Map.empty))
      ) { (acc, i) =>
        acc.flatMap { (out, seen) =>
          spec.keyOf(i).flatMap { k =>
            seen.get(k) match
              case None => Right((out :+ i, seen + (k -> i)))
              // Compared as DynamoDB stores them: `1.0` and `1` are the same number.
              case Some(prev) if prev.normalised.attrs == i.normalised.attrs => Right((out, seen))
              case Some(_) =>
                Left(
                  StorageError.Conflict(
                    spec.logicalName,
                    k.render,
                    "two different items for one key in one batch"
                  )
                )
          }
        }
      }
      .map(_._1)

  /** Refuses a batch with a repeated key, as DynamoDB BatchWriteItem does. */
  def checkUniqueKeys(spec: TableSpec, items: Seq[Item]): Either[StorageError, Unit] =
    val keys = items.flatMap(spec.keyOf(_).toOption)
    val dup = keys.groupBy(identity).collectFirst { case (k, ks) if ks.size > 1 => k }
    dup match
      case Some(k) =>
        Left(
          StorageError.ServiceFailure(
            s"BatchWriteItem ${spec.logicalName}",
            s"ValidationException: Provided list of item keys contains duplicates (${k.render})"
          )
        )
      case None => Right(())

  /** Refuses an item with a number DynamoDB cannot store (not a number, more than 38 significant
    * digits, or a magnitude outside 1E-130 to 9.99...E+125), at any depth. Shared by the adapter
    * and the fake, on single and batch writes, so both refuse the same values with the same
    * `InvalidRecord`, before any call.
    */
  def checkNumbers(spec: TableSpec, item: Item): Either[StorageError, Unit] =
    val errors = item.attrs.toSeq.sortBy(_._1).flatMap((k, v) => v.numberErrors(k))
    if errors.isEmpty then Right(())
    else Left(StorageError.InvalidRecord(spec.logicalName, errors.toList))

  /** Every check a write makes before any call: a valid key, the size bound, and numbers. */
  def checkWritable(spec: TableSpec, item: Item): Either[StorageError, ItemKey] =
    for
      key <- spec.keyOf(item)
      _ <- checkSize(spec, item)
      _ <- checkNumbers(spec, item)
    yield key

  def checkSize(spec: TableSpec, item: Item): Either[StorageError, Unit] =
    val size = item.sizeBound
    if size > Item.MaxItemBytes then
      Left(
        StorageError.TooLarge(
          spec.logicalName,
          spec.keyOf(item).map(_.render).getOrElse("?"),
          size,
          Item.MaxItemBytes
        )
      )
    else Right(())
