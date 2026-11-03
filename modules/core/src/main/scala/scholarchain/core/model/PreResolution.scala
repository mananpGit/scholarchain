package scholarchain.core.model

import scholarchain.core.CoreError
import scholarchain.core.ids.*
import scholarchain.core.validation.Checks
import scholarchain.core.wire.{RecordContract, SchemaVersions}
import upickle.default.ReadWriter

/** Pre-resolution stage-exchange records: source facts about works and author slots, written before
  * entity resolution and read by graph construction.
  *
  * They hold no researcher ID, match outcome, or confidence, because none of those exist yet. The
  * resolved records ([[PublicationTeam]], [[AuthorshipRecord]], [[CoauthorPairCandidate]]) are
  * produced from them after mentions are mapped to researchers.
  *
  * A `workId` alone does not name a source record, because a DOI-anchored ID is shared across
  * sources. These records are therefore identified by `(source, sourceWorkKey)` and a position.
  *
  * `position` is the 0-based author slot on the source record. Positions may have gaps, because a
  * slot that was refused (for example one with no name) produces no mention. A team's size is its
  * number of mentions, not its largest position.
  *
  * Every embedded provenance follows the per-record rule ([[Rules.embeddedProvenance]]).
  */
private[model] object PreResolutionRules:
  def mentionSlot(
      field: String,
      mentionId: MentionId,
      source: SourceType,
      sourceWorkKey: String,
      position: Int
  ): List[CoreError] =
    SourceKey
      .of(source, sourceWorkKey)
      .flatMap(StableIds.mentionId(_, position))
      .fold(_ => Nil, id => Checks.sameId(field, id.value, mentionId.value))

  def authorIds(
      prefix: String,
      orcid: Option[String],
      sourceAuthorKey: Option[String]
  ): List[CoreError] =
    Rules.normalisedOptional(s"$prefix.orcid", orcid, Normalization.orcid) ++
      Rules.normalisedOptional(
        s"$prefix.sourceAuthorKey",
        sourceAuthorKey,
        Normalization.sourceKey
      )

/** One author slot in a [[MentionTeamRecord]]. Versioned by its enclosing record. */
final case class MentionTeamMember(
    mentionId: MentionId,
    position: Int,
    rawName: String,
    orcid: Option[String],
    sourceAuthorKey: Option[String]
) derives ReadWriter

object MentionTeamMember:
  def of(m: AuthorMention): MentionTeamMember =
    MentionTeamMember(m.mentionId, m.position, m.rawName, m.orcid, m.sourceAuthorKey)

/** The ordered author mentions of one retained source work. One record per retained work, including
  * a work with no authors (`members` empty).
  *
  *   - `members` are in strictly ascending `position`, and each `mentionId` must be the
  *     [[StableIds.mentionId]] of `((source, sourceWorkKey), position)`.
  *   - `teamSize` equals the number of members.
  */
final case class MentionTeamRecord(
    schemaVersion: Int,
    workId: WorkId,
    source: SourceType,
    sourceWorkKey: String,
    year: Option[Int],
    teamSize: Int,
    members: Seq[MentionTeamMember],
    provenance: Provenance
) derives ReadWriter

object MentionTeamRecord:
  /** Builds a current-version team: sorts the members by position and sets `teamSize`. */
  def create(
      workId: WorkId,
      source: SourceType,
      sourceWorkKey: String,
      year: Option[Int],
      members: Seq[MentionTeamMember],
      provenance: Provenance
  ): Either[List[CoreError], MentionTeamRecord] =
    val team = MentionTeamRecord(
      SchemaVersions.MentionTeamRecord.current,
      workId,
      source,
      sourceWorkKey,
      year,
      members.size,
      members.sortBy(_.position),
      provenance
    )
    contract.validate(team) match
      case Nil => Right(team)
      case errors => Left(errors)

  private def rules(r: MentionTeamRecord): List[CoreError] =
    val positions = r.members.map(_.position)
    val ascending = positions.zip(positions.drop(1)).forall((a, b) => a < b)
    Rules.normalisedKey("sourceWorkKey", r.source, r.sourceWorkKey) ++
      Rules.year("year", r.year) ++
      (if r.teamSize != r.members.size then
         List(
           CoreError.InvalidField("teamSize", s"${r.teamSize} but ${r.members.size} members")
         )
       else Nil) ++
      (if ascending then Nil
       else List(CoreError.InvalidField("members", "positions must be strictly ascending"))) ++
      r.members.toList.flatMap { m =>
        Checks.nonNegative("members.position", m.position.toLong) ++
          PreResolutionRules.mentionSlot(
            "members.mentionId",
            m.mentionId,
            r.source,
            r.sourceWorkKey,
            m.position
          ) ++
          Checks.nonBlank("members.rawName", m.rawName) ++
          PreResolutionRules.authorIds("members", m.orcid, m.sourceAuthorKey)
      } ++
      Rules.embeddedProvenance(r.provenance, r)

  given contract: RecordContract[MentionTeamRecord] =
    RecordContract.of[MentionTeamRecord](
      "MentionTeamRecord",
      SchemaVersions.MentionTeamRecord,
      provenance = true
    )(_.schemaVersion)(rules)

/** One author mention on one source work, keyed by `(mentionId, workId)`. `mentionId` must be the
  * [[StableIds.mentionId]] of `((source, sourceWorkKey), position)`.
  */
final case class AuthorPaperRecord(
    schemaVersion: Int,
    mentionId: MentionId,
    workId: WorkId,
    source: SourceType,
    sourceWorkKey: String,
    position: Int,
    year: Option[Int],
    provenance: Provenance
) derives ReadWriter

object AuthorPaperRecord:
  /** Builds a current-version record from a mention and the year of its work. */
  def create(
      mention: AuthorMention,
      year: Option[Int],
      provenance: Provenance
  ): Either[List[CoreError], AuthorPaperRecord] =
    val r = AuthorPaperRecord(
      SchemaVersions.AuthorPaperRecord.current,
      mention.mentionId,
      mention.workId,
      mention.source,
      mention.sourceWorkKey,
      mention.position,
      year,
      provenance
    )
    contract.validate(r) match
      case Nil => Right(r)
      case errors => Left(errors)

  private def rules(r: AuthorPaperRecord): List[CoreError] =
    Rules.normalisedKey("sourceWorkKey", r.source, r.sourceWorkKey) ++
      Checks.nonNegative("position", r.position.toLong) ++
      PreResolutionRules.mentionSlot(
        "mentionId",
        r.mentionId,
        r.source,
        r.sourceWorkKey,
        r.position
      ) ++
      Rules.year("year", r.year) ++ Rules.embeddedProvenance(r.provenance, r)

  given contract: RecordContract[AuthorPaperRecord] =
    RecordContract.of[AuthorPaperRecord](
      "AuthorPaperRecord",
      SchemaVersions.AuthorPaperRecord,
      provenance = true
    )(_.schemaVersion)(rules)

/** One end of a [[MentionPairCandidate]]. Versioned by its enclosing record. */
final case class MentionPairEnd(
    mentionId: MentionId,
    position: Int,
    orcid: Option[String],
    sourceAuthorKey: Option[String]
) derives ReadWriter

object MentionPairEnd:
  def of(m: MentionTeamMember): MentionPairEnd =
    MentionPairEnd(m.mentionId, m.position, m.orcid, m.sourceAuthorKey)

/** An unordered pair of two author positions on one source work, before entity resolution.
  *
  * The identity of a pair is `(source, sourceWorkKey, left.position, right.position)`, so a team of
  * `n` mentions has exactly `n * (n - 1) / 2` distinct pairs. A person listed twice on a work is two
  * positions, and that pair is valid here. Removing it, and consolidating pairs across works, needs
  * resolved researchers and happens later ([[CoauthorPairCandidate]]).
  *
  *   - `left.position < right.position` is the canonical order. Equal positions are a self-pair.
  *   - Each `mentionId` must be the [[StableIds.mentionId]] of its slot.
  *   - `teamSize` is the number of mentions on the work, at least 2.
  *   - `sameAuthorKey` is true exactly when both ends carry the same ORCID iD or the same source
  *     author key. It repeats what the source said and is not an identity decision.
  *   - `oversizeTeam` records that the producing stage counted the team as oversize under its
  *     configured threshold, which is in the run's `configHash`.
  */
final case class MentionPairCandidate(
    schemaVersion: Int,
    workId: WorkId,
    source: SourceType,
    sourceWorkKey: String,
    year: Option[Int],
    teamSize: Int,
    left: MentionPairEnd,
    right: MentionPairEnd,
    sameAuthorKey: Boolean,
    oversizeTeam: Boolean,
    provenance: Provenance
) derives ReadWriter

object MentionPairCandidate:
  /** The `sameAuthorKey` rule. */
  def sharesAuthorKey(a: MentionPairEnd, b: MentionPairEnd): Boolean =
    (a.orcid.isDefined && a.orcid == b.orcid) ||
      (a.sourceAuthorKey.isDefined && a.sourceAuthorKey == b.sourceAuthorKey)

  /** Builds a current-version pair from two members of `team`, in either order. Work fields and
    * `teamSize` come from the team, the order is canonicalised, and `sameAuthorKey` is derived.
    */
  def create(
      team: MentionTeamRecord,
      a: MentionTeamMember,
      b: MentionTeamMember,
      oversizeTeam: Boolean,
      provenance: Provenance
  ): Either[List[CoreError], MentionPairCandidate] =
    val (first, second) = if a.position <= b.position then (a, b) else (b, a)
    val left = MentionPairEnd.of(first)
    val right = MentionPairEnd.of(second)
    val pair = MentionPairCandidate(
      SchemaVersions.MentionPairCandidate.current,
      team.workId,
      team.source,
      team.sourceWorkKey,
      team.year,
      team.teamSize,
      left,
      right,
      sharesAuthorKey(left, right),
      oversizeTeam,
      provenance
    )
    contract.validate(pair) match
      case Nil => Right(pair)
      case errors => Left(errors)

  private def end(field: String, r: MentionPairCandidate, e: MentionPairEnd): List[CoreError] =
    Checks.nonNegative(s"$field.position", e.position.toLong) ++
      PreResolutionRules.mentionSlot(
        s"$field.mentionId",
        e.mentionId,
        r.source,
        r.sourceWorkKey,
        e.position
      ) ++
      PreResolutionRules.authorIds(field, e.orcid, e.sourceAuthorKey)

  private def rules(r: MentionPairCandidate): List[CoreError] =
    val order =
      if r.left.position == r.right.position then List(CoreError.SelfPair(r.left.mentionId.value))
      else if r.left.position > r.right.position then
        List(CoreError.NonCanonicalPair(r.left.mentionId.value, r.right.mentionId.value))
      else Nil
    val flag =
      if r.sameAuthorKey == sharesAuthorKey(r.left, r.right) then Nil
      else
        List(
          CoreError.InvalidField(
            "sameAuthorKey",
            "must be true exactly when both ends share an ORCID iD or source author key"
          )
        )
    Rules.normalisedKey("sourceWorkKey", r.source, r.sourceWorkKey) ++
      Rules.year("year", r.year) ++ Checks.atLeast("teamSize", r.teamSize.toLong, 2L) ++
      order ++ end("left", r, r.left) ++ end("right", r, r.right) ++ flag ++
      Rules.embeddedProvenance(r.provenance, r)

  given contract: RecordContract[MentionPairCandidate] =
    RecordContract.of[MentionPairCandidate](
      "MentionPairCandidate",
      SchemaVersions.MentionPairCandidate,
      provenance = true
    )(_.schemaVersion)(rules)

/** A source-specific value that no core field holds, kept so that it is not lost.
  *
  *   - `record` is a work, mention, venue, institution, or topic source record.
  *   - `scheme` is `<source wire name>-<name>`, lowercase, for example `dblp-publtype`. The set of
  *     schemes is open, because it follows the sources' own vocabularies. A record can hold several
  *     values of one scheme, so the identity is `(record, scheme, value)`.
  *   - `value` is verbatim and non-blank.
  *
  * Consumers should use [[SourceAttributeRecord.Schemes]] for the schemes they read. In
  * particular, `openalex-is-retracted` is reported by OpenAlex only, so its absence does not mean a
  * work is not retracted.
  */
final case class SourceAttributeRecord(
    schemaVersion: Int,
    record: RecordRef,
    scheme: String,
    value: String,
    provenance: Provenance
) derives ReadWriter

object SourceAttributeRecord:
  /** The schemes with a meaning that other stages may depend on. */
  object Schemes:
    val DblpRecordType = "dblp-record-type"
    val DblpPublType = "dblp-publtype"
    val DblpEditor = "dblp-editor"
    val OpenAlexIsRetracted = "openalex-is-retracted"

  private val AttributedKinds: Set[IdKind] =
    Set(IdKind.Work, IdKind.Mention, IdKind.Venue, IdKind.Institution, IdKind.Topic)

  private val SchemeName = "^[a-z0-9]+([_-][a-z0-9]+)*$".r

  private def schemeRules(r: SourceAttributeRecord): List[CoreError] =
    val prefix = r.record.source.wire + "-"
    val shape =
      if r.scheme != null && r.scheme.startsWith(prefix) &&
        SchemeName.matches(r.scheme.substring(prefix.length))
      then Nil
      else List(CoreError.InvalidField("scheme", s"expected $prefix<lowercase name>: ${r.scheme}"))
    val retraction =
      if r.scheme == Schemes.OpenAlexIsRetracted && r.value != "true" && r.value != "false" then
        List(CoreError.InvalidField("value", s"${r.scheme} must be true or false"))
      else Nil
    shape ++ retraction

  private def rules(r: SourceAttributeRecord): List[CoreError] =
    Checks.kindIn("record.recordId", r.record.recordId, AttributedKinds) ++
      Rules.normalisedKey("record.sourceKey", r.record.source, r.record.sourceKey) ++
      schemeRules(r) ++ Checks.nonBlank("value", r.value) ++
      Rules.embeddedProvenance(r.provenance, r)

  given contract: RecordContract[SourceAttributeRecord] =
    RecordContract.of[SourceAttributeRecord](
      "SourceAttributeRecord",
      SchemaVersions.SourceAttributeRecord,
      provenance = true
    )(_.schemaVersion)(rules)

/** A link that a source stated between an author slot and an institution. [[AuthorMention]] holds
  * only raw affiliation strings, so this keeps the identifier link.
  */
final case class MentionInstitutionRecord(
    schemaVersion: Int,
    mentionId: MentionId,
    institutionId: InstitutionId,
    provenance: Provenance
) derives ReadWriter

object MentionInstitutionRecord:
  given contract: RecordContract[MentionInstitutionRecord] =
    RecordContract.of[MentionInstitutionRecord](
      "MentionInstitutionRecord",
      SchemaVersions.MentionInstitutionRecord,
      provenance = true
    )(_.schemaVersion)(r => Rules.embeddedProvenance(r.provenance, r))

/** The abstract of one source work: the text that `WorkRecord.abstractTextRef` locates. `text` is
  * verbatim and non-blank. The identity is `(source, sourceWorkKey)`.
  */
final case class AbstractTextRecord(
    schemaVersion: Int,
    workId: WorkId,
    source: SourceType,
    sourceWorkKey: String,
    text: String,
    provenance: Provenance
) derives ReadWriter

object AbstractTextRecord:
  private def rules(r: AbstractTextRecord): List[CoreError] =
    Rules.normalisedKey("sourceWorkKey", r.source, r.sourceWorkKey) ++
      Checks.nonBlank("text", r.text) ++ Rules.embeddedProvenance(r.provenance, r)

  given contract: RecordContract[AbstractTextRecord] =
    RecordContract.of[AbstractTextRecord](
      "AbstractTextRecord",
      SchemaVersions.AbstractTextRecord,
      provenance = true
    )(_.schemaVersion)(rules)
