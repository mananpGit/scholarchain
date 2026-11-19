package scholarchain.storage.vectors

import java.nio.charset.StandardCharsets.UTF_8

/** The S3 Vectors record rules that are documented by AWS or confirmed against the live service,
  * in one place, so the writer's pre-send check ([[VectorMetadataCodec.preSendViolations]]), the
  * in-memory fake, and the in-process test endpoint apply the same rules.
  *
  * Sources (checked 2026-11-18):
  *   - L: https://docs.aws.amazon.com/AmazonS3/latest/userguide/s3-vectors-limitations.html
  *   - F: https://docs.aws.amazon.com/AmazonS3/latest/userguide/s3-vectors-metadata-filtering.html
  *   - P: https://docs.aws.amazon.com/AmazonS3/latest/API/API_S3VectorBuckets_PutInputVector.html
  *   - X: https://docs.aws.amazon.com/AmazonS3/latest/userguide/s3-vectors-indexes.html
  *   - CONFIRMED: the Phase 7 bounded AWS integration run (PutVectors answered
  *     `ValidationException: Invalid record for key ...: Empty arrays are not allowed in metadata`,
  *     fieldList path `vectors[0].metadata`). This rule is not in the documentation.
  *
  * Only those rules are here. Shapes the documentation is silent on (null values, nested objects,
  * empty strings, list item types, non-finite metadata numbers) are not treated as service rules;
  * the writer avoids them with its own conservative check instead.
  *
  * How the service counts metadata bytes is not documented. [[filterableBytes]] and
  * [[totalBytes]] count the UTF-8 bytes of the compact JSON, which includes quoting and
  * punctuation, so they over-estimate; a fake that applies them is at least as strict as the
  * service for these limits.
  */
object S3VectorsRules:

  /** P: key "Minimum length of 1. Maximum length of 1024." */
  val MaxVectorKeyChars: Int = 1024

  /** L: "Total metadata keys per vector: Up to 50". */
  val MaxMetadataKeys: Int = 50

  /** L: "Filterable metadata per vector: Up to 2 KB". */
  val MaxFilterableBytes: Int = 2048

  /** L: "Total metadata per vector: Up to 100 KB on `ENHANCED` indexes, 40 KB on `CLASSIC`". */
  val MaxTotalMetadataBytesClassic: Int = 40 * 1024
  val MaxTotalMetadataBytesEnhanced: Int = 100 * 1024

  /** L: "Non-filterable metadata keys per vector index: Up to 10". */
  val MaxNonFilterableKeys: Int = 10

  /** X: "Non-filterable metadata keys must be 1 to 63 characters long." */
  val MaxNonFilterableKeyChars: Int = 63

  /** CONFIRMED service message (not documented). */
  val EmptyArrayMessage: String = "Empty arrays are not allowed in metadata"

  /** One refused field: the `fieldList` path and message, as in a `ValidationException`. */
  final case class Violation(path: String, message: String)

  /** The total-metadata limit for an index mode. An unknown mode gets the stricter CLASSIC limit.
    */
  def maxTotalBytes(indexMode: Option[String]): Int =
    if indexMode.exists(_.equalsIgnoreCase("ENHANCED")) then MaxTotalMetadataBytesEnhanced
    else MaxTotalMetadataBytesClassic

  private def bytes(v: ujson.Value): Int = ujson.write(v).getBytes(UTF_8).length

  /** Estimated filterable bytes: compact JSON of every key not declared non-filterable. */
  def filterableBytes(metadata: ujson.Obj, nonFilterable: Set[String]): Int =
    bytes(ujson.Obj.from(metadata.value.filterNot((k, _) => nonFilterable(k))))

  /** Estimated total metadata bytes: compact JSON of the whole document. */
  def totalBytes(metadata: ujson.Obj): Int = bytes(metadata)

  /** Index configuration rules (X, L). Terraform creates indexes; the fake applies these when an
    * index is declared, as CreateIndex would.
    */
  def indexViolations(nonFilterable: Set[String]): List[String] =
    (if nonFilterable.size > MaxNonFilterableKeys then
       List(s"${nonFilterable.size} non-filterable keys (limit $MaxNonFilterableKeys)")
     else Nil) ++
      nonFilterable.toList.sorted
        .filter(k => k.isEmpty || k.length > MaxNonFilterableKeyChars)
        .map(k => s"non-filterable key '$k' must be 1 to $MaxNonFilterableKeyChars characters")

  /** The documented and confirmed rules for one vector of a PutVectors request, in request order.
    * `i` is the vector's position in the request, for the `vectors[i]` path. The dimension is
    * checked by the caller (it is index configuration).
    */
  def vectorViolations(
      i: Int,
      key: String,
      data: Array[Float],
      metadata: Option[ujson.Obj],
      distanceMetric: String,
      nonFilterable: Set[String],
      indexMode: Option[String]
  ): List[Violation] =
    def invalid(path: String, what: String) =
      Violation(path, s"Invalid record for key $key: $what")
    val keyRules =
      Option
        .when(key.isEmpty || key.length > MaxVectorKeyChars)(
          invalid(s"vectors[$i].key", s"key must be 1 to $MaxVectorKeyChars characters")
        )
        .toList
    val dataRules =
      // P: "Invalid values such as NaN (Not a Number) or Infinity aren't allowed."
      Option
        .when(data.exists(f => f.isNaN || f.isInfinite))(
          invalid(s"vectors[$i].data", "vector data must contain only finite values")
        )
        .toList ++
        // P: "For the `cosine` distance metric, zero vectors (vectors containing all zeros)
        // aren't allowed."
        Option
          .when(distanceMetric.equalsIgnoreCase("cosine") && data.forall(_ == 0.0f))(
            invalid(s"vectors[$i].data", "zero vectors are not allowed for the cosine metric")
          )
          .toList
    val metadataRules = metadata.toList.flatMap { md =>
      val path = s"vectors[$i].metadata"
      val empty = md.value.collectFirst { case (_, ujson.Arr(xs)) if xs.isEmpty => () }
      val total = totalBytes(md)
      val filterable = filterableBytes(md, nonFilterable)
      val limit = maxTotalBytes(indexMode)
      List(
        empty.map(_ => invalid(path, EmptyArrayMessage)),
        Option.when(md.value.size > MaxMetadataKeys)(
          invalid(path, s"${md.value.size} metadata keys (limit $MaxMetadataKeys)")
        ),
        Option.when(filterable > MaxFilterableBytes)(
          invalid(path, s"filterable metadata is $filterable bytes (limit $MaxFilterableBytes)")
        ),
        Option.when(total > limit)(invalid(path, s"metadata is $total bytes (limit $limit)"))
      ).flatten
    }
    keyRules ++ dataRules ++ metadataRules
