package scholarchain.core.ids

import scholarchain.core.{CoreError, CoreErrorException}
import upickle.default.ReadWriter

/** Shared companion behaviour for opaque stable-ID types.
  *
  * Values are created only by [[StableIds]] (which hashes normalised inputs) or by `parse`
  * (which validates the wire form). The ReadWriter rejects malformed IDs on decode.
  */
trait IdCompanion[T]:
  def kind: IdKind
  protected def wrap(s: String): T
  protected def unwrapId(t: T): String

  /** Validates `<prefix>:<32 lowercase hex>` for this kind. */
  final def parse(s: String): Either[CoreError, T] = StableHash.validate(kind, s).map(wrap)

  private[ids] final def fromParts(parts: Seq[String]): T = wrap(StableHash.format(kind, parts))

  extension (id: T)
    def value: String = unwrapId(id)
    def asRef: StableRef = StableRef.trusted(unwrapId(id), kind)

  given idReadWriter: ReadWriter[T] =
    StringCodec.readWriter.bimap[T](
      unwrapId,
      s => parse(s).fold(e => throw CoreErrorException(e), identity)
    )

  given idOrdering: Ordering[T] = Ordering.by(unwrapId)

/** Canonical researcher: `res:<hex>`. Formula: [[StableIds.researcherId]]. */
opaque type ResearcherId = String
object ResearcherId extends IdCompanion[ResearcherId]:
  val kind = IdKind.Researcher
  protected def wrap(s: String): ResearcherId = s
  protected def unwrapId(t: ResearcherId): String = t

/** Work (paper): `work:<hex>`. Formula: [[StableIds.workId]]. */
opaque type WorkId = String
object WorkId extends IdCompanion[WorkId]:
  val kind = IdKind.Work
  protected def wrap(s: String): WorkId = s
  protected def unwrapId(t: WorkId): String = t

/** Author mention (one author slot on one source work): `mnt:<hex>`. */
opaque type MentionId = String
object MentionId extends IdCompanion[MentionId]:
  val kind = IdKind.Mention
  protected def wrap(s: String): MentionId = s
  protected def unwrapId(t: MentionId): String = t

/** Venue: `ven:<hex>`. */
opaque type VenueId = String
object VenueId extends IdCompanion[VenueId]:
  val kind = IdKind.Venue
  protected def wrap(s: String): VenueId = s
  protected def unwrapId(t: VenueId): String = t

/** Institution: `inst:<hex>`. */
opaque type InstitutionId = String
object InstitutionId extends IdCompanion[InstitutionId]:
  val kind = IdKind.Institution
  protected def wrap(s: String): InstitutionId = s
  protected def unwrapId(t: InstitutionId): String = t

/** Topic: `topic:<hex>`. */
opaque type TopicId = String
object TopicId extends IdCompanion[TopicId]:
  val kind = IdKind.Topic
  protected def wrap(s: String): TopicId = s
  protected def unwrapId(t: TopicId): String = t

/** Graph edge: `edge:<hex>`. Formula: [[StableIds.edgeId]]. */
opaque type EdgeId = String
object EdgeId extends IdCompanion[EdgeId]:
  val kind = IdKind.Edge
  protected def wrap(s: String): EdgeId = s
  protected def unwrapId(t: EdgeId): String = t

/** Evidence item: `evd:<hex>`. Formula: [[StableIds.evidenceId]]. */
opaque type EvidenceId = String
object EvidenceId extends IdCompanion[EvidenceId]:
  val kind = IdKind.Evidence
  protected def wrap(s: String): EvidenceId = s
  protected def unwrapId(t: EvidenceId): String = t

/** Evidence bundle: `bnd:<hex>`. Formula: [[StableIds.bundleId]]. */
opaque type BundleId = String
object BundleId extends IdCompanion[BundleId]:
  val kind = IdKind.Bundle
  protected def wrap(s: String): BundleId = s
  protected def unwrapId(t: BundleId): String = t

/** Pipeline run: `run:<hex>`. Formula: [[StableIds.runId]]. */
opaque type RunId = String
object RunId extends IdCompanion[RunId]:
  val kind = IdKind.Run
  protected def wrap(s: String): RunId = s
  protected def unwrapId(t: RunId): String = t

/** Text chunk or profile document: `chk:<hex>`. Formula: [[StableIds.chunkId]]. */
opaque type ChunkId = String
object ChunkId extends IdCompanion[ChunkId]:
  val kind = IdKind.Chunk
  protected def wrap(s: String): ChunkId = s
  protected def unwrapId(t: ChunkId): String = t

/** Dataset snapshot: `snap:<hex>`. Formula: [[StableIds.snapshotId]]. */
opaque type SnapshotId = String
object SnapshotId extends IdCompanion[SnapshotId]:
  val kind = IdKind.Snapshot
  protected def wrap(s: String): SnapshotId = s
  protected def unwrapId(t: SnapshotId): String = t

/** Answer claim: `clm:<hex>`. Formula: [[StableIds.claimId]]. */
opaque type ClaimId = String
object ClaimId extends IdCompanion[ClaimId]:
  val kind = IdKind.Claim
  protected def wrap(s: String): ClaimId = s
  protected def unwrapId(t: ClaimId): String = t

/** Match decision: `mdec:<hex>`. Formula: [[StableIds.decisionId]]. */
opaque type DecisionId = String
object DecisionId extends IdCompanion[DecisionId]:
  val kind = IdKind.Decision
  protected def wrap(s: String): DecisionId = s
  protected def unwrapId(t: DecisionId): String = t

/** Match candidate: `mcand:<hex>`. Formula: [[StableIds.candidateId]].
  *
  * Deliberately not an [[IdCompanion]]: it has no `asRef`, because a candidate is never a generic
  * [[StableRef]] (see [[IdKind]]).
  */
opaque type CandidateId = String
object CandidateId:
  val kind: IdKind = IdKind.Candidate

  /** Validates `mcand:<32 lowercase hex>`. */
  def parse(s: String): Either[CoreError, CandidateId] = StableHash.validate(kind, s)

  private[ids] def fromParts(parts: Seq[String]): CandidateId = StableHash.format(kind, parts)

  extension (id: CandidateId) def value: String = id

  given candidateIdReadWriter: ReadWriter[CandidateId] =
    StringCodec.readWriter.bimap[CandidateId](
      id => id,
      s => parse(s).fold(e => throw CoreErrorException(e), identity)
    )

  given candidateIdOrdering: Ordering[CandidateId] = Ordering.String

/** S3 Vectors key of one embedded document chunk: `vec:<hex>`. Formula: [[StableIds.vectorKey]].
  *
  * Not an [[IdCompanion]] and not referable, like [[CandidateId]]: it addresses one vector in one
  * index and is never a graph node, an evidence source, or a query target.
  */
opaque type VectorKey = String
object VectorKey:
  val kind: IdKind = IdKind.Vector

  /** Validates `vec:<32 lowercase hex>`. */
  def parse(s: String): Either[CoreError, VectorKey] = StableHash.validate(kind, s)

  private[ids] def fromParts(parts: Seq[String]): VectorKey = StableHash.format(kind, parts)

  extension (key: VectorKey) def value: String = key

  given vectorKeyReadWriter: ReadWriter[VectorKey] =
    StringCodec.readWriter.bimap[VectorKey](
      k => k,
      s => parse(s).fold(e => throw CoreErrorException(e), identity)
    )

  given vectorKeyOrdering: Ordering[VectorKey] = Ordering.String

/** A stable ID of any referable kind (for example a graph node or an evidence source record). On
  * the wire it is the plain ID string; decoding validates the prefix and digest.
  */
opaque type StableRef = String
object StableRef:
  def parse(s: String): Either[CoreError, StableRef] = StableHash.validateAny(s).map(_ => s)

  private[ids] def trusted(s: String, kind: IdKind): StableRef = s

  extension (ref: StableRef)
    def value: String = ref

    /** Total because every StableRef was validated on construction. */
    def kind: IdKind =
      IdKind
        .fromPrefix(ref.takeWhile(_ != ':'))
        .getOrElse(throw IllegalStateException(s"unvalidated StableRef: $ref"))

  given stableRefReadWriter: ReadWriter[StableRef] =
    StringCodec.readWriter.bimap[StableRef](
      r => r,
      s => parse(s).fold(e => throw CoreErrorException(e), identity)
    )

  given stableRefOrdering: Ordering[StableRef] = Ordering.String
