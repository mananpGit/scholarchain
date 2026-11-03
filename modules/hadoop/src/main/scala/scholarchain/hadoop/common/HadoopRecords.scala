package scholarchain.hadoop.common

import scholarchain.core.CoreError
import scholarchain.core.model.{BlockKey, ExactIdentifierEntry, IdentifierClaim}
import scholarchain.core.model.{MatchEntityKind, RecordRef}
import scholarchain.core.validation.Checks
import scholarchain.core.wire.CanonicalMaps.given
import scholarchain.core.wire.{RecordContract, SchemaVersions}
import upickle.default.ReadWriter

/** Line formats private to the Hadoop stage: [[RejectedRecord]], which is Hadoop's by assignment,
  * and the internal records of J04, J05, and J06, which never leave this module. Everything another
  * stage reads uses a core contract.
  */
object HadoopRecords:
  val V1: SchemaVersions.Entry = SchemaVersions.Entry(current = 1, supported = Set(1))

/** Why a record, or a field of a record, was refused. `wire` is the reason in the rejected file. */
enum RejectReason(val wire: String):
  case MalformedJson extends RejectReason("malformed-json")
  case MalformedXml extends RejectReason("malformed-xml")
  case UndefinedEntity extends RejectReason("undefined-entity")
  case TruncatedRecord extends RejectReason("truncated-record")
  case RecordTooLarge extends RejectReason("record-too-large")
  case UnsupportedRecordType extends RejectReason("unsupported-record-type")
  case MissingKey extends RejectReason("missing-key")
  case MissingTitle extends RejectReason("missing-title")
  case InvalidTitle extends RejectReason("invalid-title")
  case MissingYear extends RejectReason("missing-year")
  case YearOutOfRange extends RejectReason("year-out-of-range")
  case MissingAuthorName extends RejectReason("missing-author-name")
  case MissingName extends RejectReason("missing-name")
  case InvalidIdentifier extends RejectReason("invalid-identifier")
  case SelfCitation extends RejectReason("self-citation")
  case SchemaFailure extends RejectReason("schema-failure")
  case DuplicateSuperseded extends RejectReason("duplicate-superseded")
  case OrphanMention extends RejectReason("orphan-mention")
  case OversizeTeamNotExpanded extends RejectReason("oversize-team-not-expanded")
  case OversizeExactGroup extends RejectReason("oversize-exact-group")

/** `record`: the whole source record was refused. `field`: the record was kept without one value. */
enum RejectScope(val wire: String):
  case Record extends RejectScope("record")
  case Field extends RejectScope("field")

/** One line of `<job output>/rejected/v1/part-r-*`, version 1 of the rejected-record format.
  *
  *   - `job`, `runId`, `datasetId`: the job that refused it.
  *   - `sourceUri`, `sourceOffset`: where it came from. The offset is the byte offset of the record
  *     in the input stream given to the record reader, so for gzip input it is an offset into the
  *     decompressed stream. For a job that reads an earlier job's output it is that line's offset.
  *   - `reason`: a [[RejectReason]] wire name. `scope`: a [[RejectScope]] wire name.
  *   - `detail`: a short deterministic explanation.
  *   - `rawSha256`: `sha256:<hex>` of the entire raw record. `raw`: its first
  *     [[RejectedRecord.MaxRawChars]] characters; `rawTruncated` says whether the rest was cut.
  */
final case class RejectedRecord(
    schemaVersion: Int,
    job: String,
    runId: String,
    datasetId: String,
    sourceUri: String,
    sourceOffset: Long,
    reason: String,
    scope: String,
    detail: String,
    rawSha256: String,
    raw: String,
    rawTruncated: Boolean
) derives ReadWriter

object RejectedRecord:
  val MaxRawChars: Int = 16384

  private val reasons = RejectReason.values.map(_.wire).toSet
  private val scopes = RejectScope.values.map(_.wire).toSet

  private def rules(r: RejectedRecord): List[CoreError] =
    Checks.nonBlank("job", r.job) ++ Checks.nonBlank("datasetId", r.datasetId) ++
      Checks.uri("sourceUri", r.sourceUri) ++ Checks.nonNegative("sourceOffset", r.sourceOffset) ++
      (if reasons(r.reason) then Nil else List(CoreError.InvalidField("reason", r.reason))) ++
      (if scopes(r.scope) then Nil else List(CoreError.InvalidField("scope", r.scope)))

  given contract: RecordContract[RejectedRecord] =
    RecordContract.of[RejectedRecord]("RejectedRecord", HadoopRecords.V1, provenance = false)(
      _.schemaVersion
    )(rules)

/** Internal to J05 and J06: what blocking and candidate features read about one record. */
final case class BlockMember(
    schemaVersion: Int,
    entityKind: MatchEntityKind,
    ref: RecordRef,
    normalizedName: Option[String],
    homonymSuffix: Option[String],
    initials: Option[String],
    surname: Option[String],
    orcid: Option[String],
    sourceAuthorKey: Option[String],
    year: Option[Int],
    venue: Option[String],
    normalizedTitle: Option[String],
    doi: Option[String],
    arxivId: Option[String],
    peerSurnames: Seq[String],
    affiliationTokens: Seq[String]
) derives ReadWriter

/** Internal to J05 and J06: a member under one block key. */
final case class KeyedMember(
    schemaVersion: Int,
    key: BlockKey,
    member: BlockMember
) derives ReadWriter

/** Internal to J04: an index entry with every identifier its record holds. */
final case class ClaimedEntry(
    schemaVersion: Int,
    entry: ExactIdentifierEntry,
    claims: Seq[IdentifierClaim]
) derives ReadWriter

/** Internal to J06: one pair found under one block key, with its features. */
final case class KeyedPair(
    schemaVersion: Int,
    entityKind: MatchEntityKind,
    left: RecordRef,
    right: RecordRef,
    key: BlockKey,
    numericFeatures: Map[String, Double],
    categoricalFeatures: Map[String, String]
) derives ReadWriter
