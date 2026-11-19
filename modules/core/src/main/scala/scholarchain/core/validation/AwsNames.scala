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
  *     `/_+=.@-`) or the ARN of one.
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
  def isSecretId(s: String): Boolean = ok(s, SecretIdShape)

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
