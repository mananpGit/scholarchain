package scholarchain.core.ids

import scholarchain.core.CoreError

import java.nio.charset.StandardCharsets.{US_ASCII, UTF_8}
import java.security.MessageDigest

/** Kinds of stable identifier. Each has a wire prefix and a hash domain tag.
  *
  * The domain tag is the first hashed part, so the same inputs under two kinds never produce
  * the same digest. The `v1` in a tag is the ID-formula version. Changing a formula means a new
  * tag (`.../v2`), which changes every ID of that kind and is a breaking change.
  *
  * Tag history
  *   - `edge` v1 -> v2: edge-type wire names became UPPER_SNAKE (`COAUTHORED_WITH`), and
  *     windowed edge types now also hash their time window and policy version (see
  *     [[StableIds.graphEdgeId]]). Every v1 edge ID is retired.
  *   - `run` v1 -> v2: the run configuration hash ([[StableIds.runConfigHash]]) became an input
  *     of the run ID. Every v1 run ID is retired.
  *
  * `referable` says whether IDs of this kind may appear as a generic [[StableRef]]. The candidate
  * kind may not: candidates are a batch-stage exchange format, never a graph node, an evidence
  * source, or a query target, so adding the kind leaves the set of valid payloads of every existing
  * record unchanged. A [[CandidateId]] therefore has no `asRef`, and [[StableHash.validateAny]]
  * rejects its prefix. The vector-key kind (`vec:`) is not referable for the same reason: it is
  * the key of one embedding in one S3 Vectors index, a storage address rather than a record.
  */
enum IdKind(val prefix: String, val tag: String, val referable: Boolean = true):
  case Researcher extends IdKind("res", "scholarchain/researcher/v1")
  case Work extends IdKind("work", "scholarchain/work/v1")
  case Mention extends IdKind("mnt", "scholarchain/mention/v1")
  case Venue extends IdKind("ven", "scholarchain/venue/v1")
  case Institution extends IdKind("inst", "scholarchain/institution/v1")
  case Topic extends IdKind("topic", "scholarchain/topic/v1")
  case Edge extends IdKind("edge", "scholarchain/edge/v2")
  case Evidence extends IdKind("evd", "scholarchain/evidence/v1")
  case Bundle extends IdKind("bnd", "scholarchain/bundle/v1")
  case Run extends IdKind("run", "scholarchain/run/v2")
  case Chunk extends IdKind("chk", "scholarchain/chunk/v1")
  case Snapshot extends IdKind("snap", "scholarchain/dataset-snapshot/v1")
  case Claim extends IdKind("clm", "scholarchain/claim/v1")
  case Decision extends IdKind("mdec", "scholarchain/match-decision/v1")
  case Candidate extends IdKind("mcand", "scholarchain/match-candidate/v1", referable = false)
  case Vector extends IdKind("vec", "scholarchain/vector-key/v1", referable = false)

object IdKind:
  def fromPrefix(prefix: String): Option[IdKind] = values.find(_.prefix == prefix)

/** The hash construction shared by every stable ID.
  *
  * {{{
  * encode(parts) = concat over p in parts of ( ascii(decimal UTF-8 byte length of p) ++ ":" ++ utf8(p) )
  * digest(kind, parts) = lowercase hex of the first 16 bytes of SHA-256(encode(kind.tag +: parts))
  * id(kind, parts) = kind.prefix ++ ":" ++ digest(kind, parts)
  * }}}
  *
  * Length-prefixing makes the encoding injective (no separator can be forged by field content).
  * The digest is 128 bits, written as 32 lowercase hex characters. The construction uses only
  * UTF-8 and SHA-256, so it is the same on every JVM, locale, and machine.
  */
object StableHash:
  val DigestBytes: Int = 16
  val HexLength: Int = DigestBytes * 2

  private val HexDigest = "^[0-9a-f]{32}$".r

  /** Known limitation, to be settled before RAG work starts: this encoding is not injective on
    * ill-formed text, because UTF-8 writes a lone surrogate as `?`. The human deferred refusing it at
    * this level. Today it is stopped earlier, by [[Normalization.sourceKey]], [[Normalization.token]],
    * and record validation of claim text, evidence statements, questions, URIs, and `Provenance`
    * stage, dataset ID, and manifest version. An ID or hash function called directly with free text
    * (`claimId`, `evidenceId`, `bundleId`, `chunkId`, `textSha256`, `runId`) and `runConfigHash` still
    * collide. `IllFormedTextSuite` pins this.
    */
  def encode(parts: Seq[String]): Array[Byte] =
    val out = new java.io.ByteArrayOutputStream()
    parts.foreach { p =>
      val bytes = p.getBytes(UTF_8)
      out.write(s"${bytes.length}:".getBytes(US_ASCII))
      out.write(bytes)
    }
    out.toByteArray

  def digestHex(kind: IdKind, parts: Seq[String]): String =
    val md = MessageDigest.getInstance("SHA-256")
    val hash = md.digest(encode(kind.tag +: parts))
    hash.take(DigestBytes).map(b => f"${b & 0xff}%02x").mkString

  def format(kind: IdKind, parts: Seq[String]): String = s"${kind.prefix}:${digestHex(kind, parts)}"

  /** `sha256:` followed by the full 64 lowercase hex characters of SHA-256 over the UTF-8 bytes
    * of `text`, exactly as given (no normalisation, no trimming).
    */
  def textSha256(text: String): String =
    val hash = MessageDigest.getInstance("SHA-256").digest(text.getBytes(UTF_8))
    "sha256:" + hash.map(b => f"${b & 0xff}%02x").mkString

  private val Sha256Ref = "^sha256:[0-9a-f]{64}$".r

  def isSha256Ref(s: String): Boolean = s != null && Sha256Ref.matches(s)

  /** Accepts exactly `<kind.prefix>:<32 lowercase hex>`. */
  def validate(kind: IdKind, s: String): Either[CoreError, String] =
    if s == null then Left(CoreError.MalformedId(kind.prefix, "null", "identifier is null"))
    else
      val expectedPrefix = kind.prefix + ":"
      if !s.startsWith(expectedPrefix) then
        Left(CoreError.MalformedId(kind.prefix, s, s"expected prefix '$expectedPrefix'"))
      else if HexDigest.matches(s.substring(expectedPrefix.length)) then Right(s)
      else
        Left(
          CoreError.MalformedId(kind.prefix, s, s"expected $HexLength lowercase hex characters")
        )

  /** Accepts a stable ID of any [[IdKind.referable]] kind and returns its kind. */
  def validateAny(s: String): Either[CoreError, IdKind] =
    if s == null then Left(CoreError.MalformedId("any", "null", "identifier is null"))
    else
      s.indexOf(':') match
        case -1 => Left(CoreError.MalformedId("any", s, "missing '<prefix>:'"))
        case i =>
          IdKind.fromPrefix(s.substring(0, i)) match
            case None => Left(CoreError.MalformedId("any", s, "unknown identifier prefix"))
            case Some(kind) if !kind.referable =>
              Left(CoreError.MalformedId("any", s, "not usable as a generic record reference"))
            case Some(kind) => validate(kind, s).map(_ => kind)

/** The plain String codec, resolved outside any opaque-type scope so that it can never resolve
  * to an ID type's own ReadWriter.
  */
private[ids] object StringCodec:
  val readWriter: upickle.default.ReadWriter[String] = upickle.default.readwriter[String]
