package scholarchain.storage.vectors

import scholarchain.core.ids.*
import scholarchain.core.model.{VectorDocumentType, VectorMetadata}
import scholarchain.core.wire.Wire

import java.nio.charset.StandardCharsets.UTF_8

/** The per-vector metadata layout of every ScholarChain index, fixed in code because S3 Vectors
  * cannot change non-filterable keys after an index is created
  * (https://docs.aws.amazon.com/AmazonS3/latest/userguide/s3-vectors-metadata-filtering.html).
  *
  * Filterable (at most 2 KB per vector in total): `documentType`, `researcherId`, `windowStart`,
  * `windowEnd`, `sourceDataset`, `topicIds`, `institutionIds`, `communityId`.
  *
  * Non-filterable (7 of the 10 allowed per index): `textUri`, `textSha256`,
  * `embeddingModelVersion`, `runId`, `entityId`, `chunkOrdinal`, `schemaVersion`.
  *
  * No text is ever stored in metadata: `textUri` points to the text in ordinary S3 and
  * `textSha256` pins it.
  *
  * A list-valued key with no values is **omitted**, never sent as `[]`: S3 Vectors refuses an empty
  * array in metadata (`ValidationException: Invalid record for key ...: Empty arrays are not
  * allowed in metadata`, confirmed by the Phase 7 AWS integration run; not in the documentation).
  * So "a missing list key means no values": [[decode]] reads a missing `topicIds` or
  * `institutionIds` as the empty list. Filters see the same thing: `$eq`/`$in` on the key never
  * match such a vector, `$exists: false` does (see STORAGE-DESIGN.md section 6).
  */
object VectorMetadataCodec:
  val FilterableKeys: Seq[String] = Seq(
    "documentType",
    "researcherId",
    "windowStart",
    "windowEnd",
    "sourceDataset",
    "topicIds",
    "institutionIds",
    "communityId"
  )

  val NonFilterableKeys: Seq[String] =
    Seq(
      "textUri",
      "textSha256",
      "embeddingModelVersion",
      "runId",
      "entityId",
      "chunkOrdinal",
      "schemaVersion"
    )

  /** The list-valued keys. Each is omitted when it has no values. */
  val ListKeys: Seq[String] = Seq("topicIds", "institutionIds")

  /** S3 Vectors: filterable metadata per vector, up to 2 KB. */
  val MaxFilterableBytes: Int = S3VectorsRules.MaxFilterableBytes

  /** S3 Vectors: up to 50 metadata keys per vector and 10 non-filterable keys per index. */
  val MaxKeys: Int = S3VectorsRules.MaxMetadataKeys
  val MaxNonFilterableKeys: Int = S3VectorsRules.MaxNonFilterableKeys

  /** Hard cap on each ID list before the byte budget is applied. */
  val MaxListItems: Int = 16

  /** Removes every key whose value is an empty JSON array (S3 Vectors refuses `[]` in metadata).
    * Applied to every document this codec produces, so a list-valued key added later is covered
    * too, filterable or not.
    */
  def omitEmptyLists(o: ujson.Obj): ujson.Obj =
    ujson.Obj.from(o.value.filterNot {
      case (_, ujson.Arr(xs)) => xs.isEmpty
      case _ => false
    })

  def filterable(m: VectorMetadata): ujson.Obj =
    val o = ujson.Obj(
      "documentType" -> m.documentType.wire,
      "windowStart" -> m.windowStart,
      "windowEnd" -> m.windowEnd,
      "sourceDataset" -> m.sourceDataset,
      "topicIds" -> ujson.Arr.from(m.topicIds.map(t => ujson.Str(t.value))),
      "institutionIds" -> ujson.Arr.from(m.institutionIds.map(i => ujson.Str(i.value)))
    )
    m.researcherId.foreach(r => o("researcherId") = r.value)
    m.communityId.foreach(c => o("communityId") = c)
    omitEmptyLists(o)

  def nonFilterable(m: VectorMetadata): ujson.Obj = omitEmptyLists(
    ujson.Obj(
      "textUri" -> m.textUri,
      "textSha256" -> m.textSha256,
      "embeddingModelVersion" -> m.embeddingModelVersion,
      "runId" -> m.runId.value,
      "entityId" -> m.entityId,
      "chunkOrdinal" -> m.chunkOrdinal,
      "schemaVersion" -> m.schemaVersion
    )
  )

  /** The full metadata document written with the vector. Never holds `null` (absent options are
    * left out) or an empty array (empty lists are left out).
    */
  def encode(m: VectorMetadata): ujson.Obj =
    val all = filterable(m)
    nonFilterable(m).value.foreach((k, v) => all(k) = v)
    omitEmptyLists(all)

  /** The writer's pre-send check of an encoded metadata document, run before every PutVectors.
    *
    * It applies the documented and confirmed service rules of [[S3VectorsRules]] (empty arrays,
    * 50 keys, 2 KB filterable, and the stricter 40 KB CLASSIC total, since the writer does not
    * know the index mode), plus these **conservative writer rules, which the AWS documentation
    * does not state** (the writer avoids an undocumented shape instead of finding out whether the
    * service accepts it): no `null`; no nested object; top-level values are only string, number,
    * boolean, or list (the documented types); list items are strings, numbers, or booleans, all of
    * one type; no empty string, at top level or in a list; numbers are finite; key names are 1 to
    * 63 characters (documented for non-filterable keys only). [[encode]] cannot produce any of
    * these today; the check guards a future field.
    */
  def preSendViolations(key: String, doc: ujson.Obj): List[String] =
    val service = S3VectorsRules
      .vectorViolations(0, key, Array(1f), Some(doc), "euclidean", NonFilterableKeys.toSet, None)
      .map(_.message)
    def primitive(v: ujson.Value): Option[String] = v match
      case ujson.Str("") => Some("an empty string")
      case _: ujson.Str => None
      case ujson.Num(n) if n.isNaN || n.isInfinite => Some("a non-finite number")
      case _: ujson.Num | _: ujson.Bool => None
      case ujson.Null => Some("null")
      case _: ujson.Obj => Some("a nested object")
      case _: ujson.Arr => Some("a nested list")
    def kind(v: ujson.Value): String = v match
      case _: ujson.Str => "string"
      case _: ujson.Num => "number"
      case _ => "boolean"
    val writer = doc.value.toList.flatMap { (k, v) =>
      val name =
        Option.when(k.isEmpty || k.length > S3VectorsRules.MaxNonFilterableKeyChars)(
          s"$k: key name must be 1 to ${S3VectorsRules.MaxNonFilterableKeyChars} characters"
        )
      val value = v match
        case ujson.Arr(xs) =>
          xs.toList.flatMap(x => primitive(x).map(p => s"$k: list holds $p")).distinct ++
            Option
              .when(xs.forall(primitive(_).isEmpty) && xs.map(kind).distinct.size > 1)(
                s"$k: list mixes item types"
              )
              .toList
        case other => primitive(other).map(p => s"$k: value is $p").toList
      name.toList ++ value
    }
    service ++ writer

  /** Estimated filterable size: the UTF-8 bytes of the compact JSON of the filterable keys. JSON
    * quoting and punctuation make this an over-estimate of the service's count.
    */
  def filterableBytes(m: VectorMetadata): Int = ujson.write(filterable(m)).getBytes(UTF_8).length

  /** Result of fitting metadata into the filterable budget. */
  final case class Fitted(
      metadata: VectorMetadata,
      droppedTopicIds: Int,
      droppedInstitutionIds: Int
  ):
    def truncated: Boolean = droppedTopicIds + droppedInstitutionIds > 0

  /** Fits the filterable budget by a stated, deterministic rule, never silently:
    *   1. sort each ID list ascending and keep at most [[MaxListItems]];
    *   2. while over [[MaxFilterableBytes]], drop the last element of the longer list (`topicIds` on
    *      a tie);
    *   3. if both lists are empty and it is still over budget, reject.
    * The caller records every drop in its load report.
    */
  def fit(m: VectorMetadata, limit: Int = MaxFilterableBytes): Either[String, Fitted] =
    val topics0 = m.topicIds.sortBy(_.value)
    val insts0 = m.institutionIds.sortBy(_.value)
    var topics = topics0.take(MaxListItems)
    var insts = insts0.take(MaxListItems)
    def current = m.copy(topicIds = topics, institutionIds = insts)
    while filterableBytes(current) > limit && (topics.nonEmpty || insts.nonEmpty) do
      if topics.size >= insts.size then topics = topics.dropRight(1) else insts = insts.dropRight(1)
    val size = filterableBytes(current)
    if size > limit then
      Left(s"filterable metadata is $size bytes after dropping every list element (limit $limit)")
    else Right(Fitted(current, topics0.size - topics.size, insts0.size - insts.size))

  /** Decodes stored metadata. Missing or malformed keys are reported, never defaulted; the result is
    * then validated by the core contract.
    *
    * The one exception is a list key ([[ListKeys]]): it is omitted when it has no values, so a
    * missing list key decodes to the empty list (a decided contract, not a default). A list key
    * that is present must hold a non-empty list of strings: a non-list, a list with a non-string
    * item, or an explicit empty list `[]` is malformed. `[]` is refused because the service
    * cannot hold it (PutVectors refuses empty arrays), because it would be a second spelling of
    * "no values" that filters treat differently (`$exists: false` matches an omitted key, not a
    * present one), and because reporting it lets the writer rewrite the vector in the one
    * canonical form (listed in `replaced`).
    */
  def decode(doc: ujson.Value): Either[List[String], VectorMetadata] =
    doc match
      case o: ujson.Obj =>
        val v = o.value
        val errors = List.newBuilder[String]
        def str(k: String): Option[String] = v.get(k) match
          case Some(ujson.Str(s)) => Some(s)
          case Some(other) =>
            errors += s"$k: expected a string, got ${other.getClass.getSimpleName}"; None
          case None => errors += s"$k: missing"; None
        def optStr(k: String): Option[Option[String]] = v.get(k) match
          case None | Some(ujson.Null) => Some(None)
          case Some(ujson.Str(s)) => Some(Some(s))
          case Some(_) => errors += s"$k: expected a string"; None
        def int(k: String): Option[Int] = v.get(k) match
          case Some(ujson.Num(n)) if n.isWhole && n.isValidInt => Some(n.toInt)
          case Some(_) => errors += s"$k: expected an integer"; None
          case None => errors += s"$k: missing"; None
        def strs(k: String): Option[Seq[String]] = v.get(k) match
          case Some(ujson.Arr(xs)) if xs.isEmpty =>
            errors += s"$k: empty list (a list key with no values is omitted)"; None
          case Some(ujson.Arr(xs)) if xs.forall(_.strOpt.isDefined) => Some(xs.map(_.str).toSeq)
          case Some(_) => errors += s"$k: expected a list of strings"; None
          case None => Some(Nil) // a missing list key means no values
        def parsed[A](
            k: String,
            s: Option[String],
            p: String => Either[scholarchain.core.CoreError, A]
        ): Option[A] =
          s.flatMap(x => p(x).fold(e => { errors += s"$k: $e"; None }, Some(_)))
        val docType = str("documentType").flatMap { w =>
          VectorDocumentType.values.find(_.wire == w).orElse {
            errors += s"documentType: unknown '$w'"; None
          }
        }
        val researcher = optStr("researcherId").flatMap {
          case None => Some(None)
          case Some(r) => parsed("researcherId", Some(r), ResearcherId.parse).map(Some(_))
        }
        val topics =
          strs("topicIds").map(_.flatMap(t => parsed("topicIds", Some(t), TopicId.parse)))
        val insts = strs("institutionIds").map(
          _.flatMap(i => parsed("institutionIds", Some(i), InstitutionId.parse))
        )
        val run = parsed("runId", str("runId"), RunId.parse)
        // Every field is read before combining, so every problem is reported at once.
        val sv0 = int("schemaVersion"); val entity0 = str("entityId");
        val chunk0 = int("chunkOrdinal")
        val ws0 = int("windowStart"); val we0 = int("windowEnd"); val src0 = str("sourceDataset")
        val c0 = optStr("communityId"); val model0 = str("embeddingModelVersion")
        val sha0 = str("textSha256"); val uri0 = str("textUri")
        val result = for
          sv <- sv0
          dt <- docType
          entity <- entity0
          chunk <- chunk0
          r <- researcher
          ws <- ws0
          we <- we0
          src <- src0
          ts <- topics
          is <- insts
          c <- c0
          model <- model0
          sha <- sha0
          rid <- run
          uri <- uri0
        yield VectorMetadata(sv, dt, entity, chunk, r, ws, we, src, ts, is, c, model, sha, rid, uri)
        val errs = errors.result()
        (result, errs) match
          case (Some(m), Nil) => Wire.validate(m).left.map(_.map(_.toString))
          case (_, es) if es.nonEmpty => Left(es)
          case _ => Left(List("metadata could not be decoded"))
      case _ => Left(List("metadata is not an object"))
