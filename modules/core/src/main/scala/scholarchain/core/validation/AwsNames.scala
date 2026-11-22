package scholarchain.core.validation

/** Pure shape rules for AWS resource names and references used by the configuration and record
  * contracts. Shape only: no rule here proves that a resource exists, and none performs I/O.
  *
  * Sources and assumptions (checked against public AWS documentation when written, 2026-11):
  *   - S3 general-purpose bucket: 3 to 63 characters of lowercase letters, digits, dots, and
  *     hyphens, beginning and ending with a letter or digit.
  *   - S3 Vectors vector bucket: 3 to 63 characters of lowercase letters, digits, and hyphens,
  *     beginning and ending with a letter or digit (no dots).
  *   - S3 Vectors vector index: 3 to 63 characters of lowercase letters, digits, hyphens, and
  *     dots, unique within its vector bucket. Beginning and ending with a letter or digit is
  *     assumed (the rule applied to S3 bucket names); it is stricter than or equal to the service.
  *   - DynamoDB table: 3 to 255 characters of letters, digits, `_`, `-`, and `.`.
  *   - IAM role ARN: `arn:<partition>:iam::<12-digit account>:role/<path and name>`.
  *   - Secrets Manager secret ID: a secret name (1 to 512 characters of letters, digits, and
  *     `/_+=.@-`) or the ARN of one. A value of that shape that looks like a pasted API key is
  *     refused as well (see [[secretIdProblem]]), so a key is never sent to AWS as a `SecretId`
  *     and recorded in CloudTrail.
  */
object AwsNames:
  private val S3BucketShape = "^[a-z0-9][a-z0-9.-]{1,61}[a-z0-9]$".r
  private val VectorBucketShape = "^[a-z0-9][a-z0-9-]{1,61}[a-z0-9]$".r
  private val VectorIndexShape = "^[a-z0-9][a-z0-9.-]{1,61}[a-z0-9]$".r
  private val DynamoDbTableShape = "^[A-Za-z0-9_.-]{3,255}$".r
  private val IamRoleArnShape =
    "^arn:aws(-[a-z]+)*:iam::[0-9]{12}:role/[A-Za-z0-9+=,.@_/-]{1,512}$".r
  private val SecretName = "[A-Za-z0-9/_+=.@-]{1,512}"
  private val SecretIdShape =
    s"^(arn:aws(-[a-z]+)*:secretsmanager:[a-z]{2}(-[a-z]+)+-[0-9]+:[0-9]{12}:secret:)?$SecretName$$".r
  private val S3UriShape = "^s3://[a-z0-9][a-z0-9.-]{1,61}[a-z0-9](/[^\\s\\p{Cc}\\p{Cs}]*)?$".r
  private val HostLabel = "[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?"
  private val HostNameShape = s"^$HostLabel(\\.$HostLabel)*$$".r
  private val PrefixSegment = "[a-z0-9][a-z0-9._-]*"
  private val KeyPrefixShape = s"^$PrefixSegment(/$PrefixSegment)*$$".r

  private def ok(s: String, shape: scala.util.matching.Regex): Boolean =
    s != null && shape.matches(s)

  def isS3Bucket(s: String): Boolean = ok(s, S3BucketShape)
  def isVectorBucket(s: String): Boolean = ok(s, VectorBucketShape)
  def isVectorIndex(s: String): Boolean = ok(s, VectorIndexShape)
  def isDynamoDbTable(s: String): Boolean = ok(s, DynamoDbTableShape)
  def isIamRoleArn(s: String): Boolean = ok(s, IamRoleArnShape)

  /** True if `s` is a Secrets Manager secret name or ARN that does not look like an API key. */
  def isSecretId(s: String): Boolean = secretIdProblem(s).isEmpty

  /** Why `s` is not accepted as a secret ID, or `None` if it is. The reason never contains `s`,
    * because a refused value may be a pasted key.
    *
    * Key-shaped values are refused (Phase 9, 2026-11-21). The rule is a deterministic heuristic
    * applied to the secret name (the whole value, or the part after `:secret:` of an ARN):
    *   1. Known key prefixes: the name starts with `sk-` (Anthropic and OpenAI style, which
    *      covers `sk-ant-`) or `pa-` (Voyage style), in any letter case.
    *   2. A long opaque run: the name contains a run of 32 or more letters and digits with no
    *      separator. Secret names are made of words; hex and base64 tokens are not.
    *   3. A long opaque token: the value is not an ARN, has no `/`, is 40 or more characters
    *      from the base64url alphabet `[A-Za-z0-9_-]`, and contains a run of 16 or more letters
    *      and digits that mixes at least two of upper case, lower case, and digits.
    *
    * Accepted examples: `scholarchain/llm/anthropic`, `scholarchain-voyage-key`,
    * `scholarchain-voyage-key-AbCdEf` (the 6-character Secrets Manager suffix), full Secrets
    * Manager ARNs, and `scholarchain-voyage-key-not-read-by-rag-mains`. Known false positive: a
    * name of 40 or more characters without `/` containing a 16-character mixed-case word such as
    * `ScholarChainProduction`; use a path-style name (with `/`) instead.
    */
  def secretIdProblem(s: String): Option[String] =
    if !ok(s, SecretIdShape) then Some(SecretIdShapeRule)
    else if looksLikeApiKey(s) then Some(SecretIdKeyShapedRule)
    else None

  val SecretIdShapeRule: String = "expected a Secrets Manager secret name or ARN (value not shown)"
  val SecretIdKeyShapedRule: String =
    "looks like an API key, not a Secrets Manager secret name or ARN; store the key in Secrets " +
      "Manager and set its name or ARN here (value not shown)"

  private val KeyPrefixes = List("sk-", "pa-")
  private val AlnumRun = "[A-Za-z0-9]+".r
  private val Base64UrlToken = "^[A-Za-z0-9_-]+$".r
  private val ArnSecretMarker = ":secret:"
  private val LongOpaqueRun = 32
  private val OpaqueTokenLength = 40
  private val MixedRun = 16

  private def classes(run: String): Int =
    List(run.exists(_.isUpper), run.exists(_.isLower), run.exists(_.isDigit)).count(identity)

  private def looksLikeApiKey(s: String): Boolean =
    val isArn = s.startsWith("arn:")
    val name =
      if isArn then s.substring(s.indexOf(ArnSecretMarker) + ArnSecretMarker.length) else s
    val lower = name.toLowerCase(java.util.Locale.ROOT)
    val runs = AlnumRun.findAllIn(name).toList
    KeyPrefixes.exists(lower.startsWith) ||
    runs.exists(_.length >= LongOpaqueRun) ||
    (!isArn && !s.contains('/') && s.length >= OpaqueTokenLength && Base64UrlToken.matches(s) &&
      runs.exists(r => r.length >= MixedRun && classes(r) >= 2))

  /** `s3://<bucket>` optionally followed by `/<key prefix>`, with no whitespace or control
    * character.
    */
  def isS3Uri(s: String): Boolean = ok(s, S3UriShape)

  /** A DNS host name in lowercase, without scheme, port, or path, at most 253 characters. */
  def isHostName(s: String): Boolean = ok(s, HostNameShape) && s.length <= 253

  /** A relative S3 key prefix: lowercase segments of `[a-z0-9._-]` separated by single `/`, each
    * starting with a letter or digit, with no leading or trailing `/` and no `..` segment, at
    * most 256 characters.
    */
  def isKeyPrefix(s: String): Boolean = ok(s, KeyPrefixShape) && s.length <= 256

  val VectorIndexRule: String =
    "3 to 63 lowercase letters, digits, hyphens, or dots, beginning and ending with a letter or digit"
