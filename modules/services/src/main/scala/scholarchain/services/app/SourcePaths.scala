package scholarchain.services.app

/** Clients never see raw `s3://` URIs (review m8): a bucket name is deployment detail, and a URI
  * invites clients to fetch objects directly. Every URI is shown as its logical path, the
  * object key relative to the bucket (for example
  * `semantic-context/researcher-profile/ada/0.txt`), which names the dataset artefact without
  * the bucket.
  *
  * [[logical]] converts one value; [[scrub]] rewrites every string of a JSON body, and the
  * router applies it to every JSON response, so a URI inside a workflow field (an evidence
  * `pointer`, a metric's maximum-team works URI) or inside text is removed too.
  */
object SourcePaths:
  /** `s3://<bucket>/` with an S3 bucket name (3 to 63 lowercase letters, digits, `.`, `-`). */
  private val BucketPrefix = "s3://[a-z0-9][a-z0-9.-]{1,61}[a-z0-9]/".r

  /** The object key of an `s3://bucket/key` URI; `None` for an `s3://` value without a key;
    * other values unchanged.
    */
  def logical(value: String): Option[String] =
    if value == null then None
    else if !value.startsWith("s3://") then Some(value)
    else BucketPrefix.findPrefixOf(value).map(p => value.drop(p.length)).filter(_.nonEmpty)

  /** `text` with every `s3://<bucket>/` prefix removed, and any other `s3://` remnant cut. */
  def scrubText(text: String): String =
    def strip(replacement: String) =
      val noBucket = BucketPrefix.replaceAllIn(text, replacement)
      if noBucket.contains("s3://") then noBucket.replace("s3://", replacement) else noBucket
    val joined = strip("")
    // Review m-1: removal must never create a fence word (`UNTRUSTE` + `s3://b/` + `D_...`
    // would rebuild `UNTRUSTED_`). If it would, every URI is replaced by a space instead, which
    // cannot join the text around it.
    if fenceWords(joined) > fenceWords(text) then strip(" ") else joined

  private val FenceWord = "(?i)untrusted_".r
  private def fenceWords(s: String): Int = FenceWord.findAllMatchIn(s).size

  /** A copy of `v` in which every string (values, not keys) is [[scrubText]]-ed. */
  def scrub(v: ujson.Value): ujson.Value = v match
    case ujson.Str(s) if s.contains("s3://") => ujson.Str(scrubText(s))
    case o: ujson.Obj => ujson.Obj.from(o.value.map((k, x) => k -> scrub(x)))
    case a: ujson.Arr => ujson.Arr.from(a.value.map(scrub))
    case other => other
