package scholarchain.core.model

import scholarchain.core.CoreError
import scholarchain.core.ids.*
import scholarchain.core.validation.Checks
import scholarchain.core.wire.CanonicalMaps.given
import scholarchain.core.wire.{RecordContract, SchemaVersions}
import upickle.default.ReadWriter

/** A reference to one source record before entity resolution. Versioned by its enclosing record.
  *
  * `recordId` alone does not name a source record, because all records of a DOI-anchored work share
  * one `work:` ID. `source` and `sourceKey` (stored normalised for `source`) name the record: a
  * work's `sourceWorkKey`, the `sourceWorkKey` of the work a mention is on, or an institution's
  * `sourceInstitutionKey`.
  */
final case class RecordRef(recordId: StableRef, source: SourceType, sourceKey: String)
    derives ReadWriter

object RecordRef:
  def ofWork(r: WorkRecord): RecordRef = RecordRef(r.workId.asRef, r.source, r.sourceWorkKey)

  def ofMention(r: AuthorMention): RecordRef =
    RecordRef(r.mentionId.asRef, r.source, r.sourceWorkKey)

  def ofInstitution(r: Institution): RecordRef =
    RecordRef(r.institutionId.asRef, r.source, r.sourceInstitutionKey)

  /** Canonical order: by record ID, then source wire name, then source key. */
  given recordRefOrdering: Ordering[RecordRef] =
    Ordering.by(r => (r.recordId.value, r.source.wire, r.sourceKey))

  private[model] def check(field: String, r: RecordRef, kind: MatchEntityKind): List[CoreError] =
    Checks.kindIs(s"$field.recordId", r.recordId, kind.idKind) ++
      Rules.normalisedKey(s"$field.sourceKey", r.source, r.sourceKey)

/** A blocking key: its family and value. Versioned by its enclosing record.
  *
  * `keyValue` is computed by the blocking stage. Core checks only its shape, the
  * [[Normalization.sourceKey]] form (NFC, no surrounding whitespace, no control characters, at most
  * 1024 characters), so a key function must shorten or hash anything longer.
  */
final case class BlockKey(keyType: BlockingKeyType, keyValue: String) derives ReadWriter

object BlockKey:
  /** Canonical order: by key-type wire name, then key value. */
  given blockKeyOrdering: Ordering[BlockKey] = Ordering.by(k => (k.keyType.wire, k.keyValue))

  private[model] def check(field: String, k: BlockKey): List[CoreError] =
    Rules.normalisedOptional(s"$field.keyValue", Some(k.keyValue), Normalization.sourceKey)

/** One pair of records in at least one block, with deterministic features and no judgement.
  *
  * Produced by the candidate-join stage and consumed by entity resolution, which alone assigns
  * scores and decisions. By design this record has no outcome, score, confidence, or threshold.
  *
  *   - `candidateId` = [[StableIds.candidateId]] of `(entityKind, left, right, featureSetVersion)`.
  *   - `entityKind` must be blockable, and both references must have its ID kind.
  *   - `left` and `right` are in canonical order: `left.recordId < right.recordId`.
  *   - `blockingKeys` are all the keys that produced the pair: non-empty, distinct, and sorted
  *     ([[BlockKey.blockKeyOrdering]]).
  *   - `featureSetVersion` is a token naming the feature set that produced the values.
  *   - `numericFeatures` (finite) and `categoricalFeatures` (token values) are keyed by feature
  *     name (tokens). JSON keys are written in ascending order. A name is in at most one of the
  *     two maps, and there is at least one feature. Which names exist is not defined by core.
  *   - `provenance` describes this record's own transformation, not its run's totals (see
  *     [[Provenance]]).
  */
final case class MatchCandidate(
    schemaVersion: Int,
    candidateId: CandidateId,
    entityKind: MatchEntityKind,
    left: RecordRef,
    right: RecordRef,
    blockingKeys: Seq[BlockKey],
    featureSetVersion: String,
    numericFeatures: Map[String, Double],
    categoricalFeatures: Map[String, String],
    provenance: Provenance
) derives ReadWriter

object MatchCandidate:
  /** Builds a current-version candidate: orders the pair, sorts and de-duplicates the blocking
    * keys, and computes the ID. Either argument order gives the same record.
    */
  def create(
      entityKind: MatchEntityKind,
      a: RecordRef,
      b: RecordRef,
      blockingKeys: Seq[BlockKey],
      featureSetVersion: String,
      numericFeatures: Map[String, Double],
      categoricalFeatures: Map[String, String],
      provenance: Provenance
  ): Either[List[CoreError], MatchCandidate] =
    StableIds
      .candidateId(entityKind, a, b, featureSetVersion)
      .left
      .map(List(_))
      .flatMap { id =>
        val (left, right) = if a.recordId.value < b.recordId.value then (a, b) else (b, a)
        val c = MatchCandidate(
          SchemaVersions.MatchCandidate.current,
          id,
          entityKind,
          left,
          right,
          blockingKeys.distinct.sorted,
          featureSetVersion,
          numericFeatures,
          categoricalFeatures,
          provenance
        )
        contract.validate(c) match
          case Nil => Right(c)
          case errors => Left(errors)
      }

  private def rules(r: MatchCandidate): List[CoreError] =
    val kind =
      if r.entityKind.blockable then Nil
      else
        List(CoreError.InvalidField("entityKind", s"${r.entityKind.wire} records are not blocked"))
    val refs = RecordRef.check("left", r.left, r.entityKind) ++
      RecordRef.check("right", r.right, r.entityKind)
    val order = r.left.recordId.value.compareTo(r.right.recordId.value) match
      case 0 => List(CoreError.SelfPair(r.left.recordId.value))
      case c if c > 0 =>
        List(CoreError.NonCanonicalPair(r.left.recordId.value, r.right.recordId.value))
      case _ => Nil
    val keys = r.blockingKeys
    val keyRules =
      Checks.nonEmpty("blockingKeys", keys) ++
        keys.toList.flatMap(BlockKey.check("blockingKeys", _)) ++
        Checks.distinct("blockingKeys", keys) ++
        (if keys != keys.sorted then
           List(CoreError.InvalidField("blockingKeys", "must be sorted by key type, then value"))
         else Nil)
    val versionErrors = Checks.token("featureSetVersion", r.featureSetVersion)
    val shared = r.numericFeatures.keySet.intersect(r.categoricalFeatures.keySet)
    val featureRules =
      r.numericFeatures.toList.sortBy(_._1).flatMap { (k, v) =>
        Checks.token("numericFeatures.key", k) ++ Checks.finite(s"numericFeatures.$k", v)
      } ++
        r.categoricalFeatures.toList.sortBy(_._1).flatMap { (k, v) =>
          Checks.token("categoricalFeatures.key", k) ++ Checks.token(s"categoricalFeatures.$k", v)
        } ++
        (if shared.nonEmpty then
           List(
             CoreError.InvalidField(
               "categoricalFeatures",
               s"names also in numericFeatures: ${shared.toList.sorted.mkString(", ")}"
             )
           )
         else Nil) ++
        (if r.numericFeatures.isEmpty && r.categoricalFeatures.isEmpty then
           List(CoreError.InvalidField("numericFeatures", "a candidate needs at least one feature"))
         else Nil)
    // Dependent rule: runs only when its inputs are valid, so one fault gives one error.
    val idErrors =
      if refs.nonEmpty || order.nonEmpty || versionErrors.nonEmpty then Nil
      else
        StableIds
          .candidateId(r.entityKind, r.left, r.right, r.featureSetVersion)
          .fold(List(_), id => Checks.sameId("candidateId", id.value, r.candidateId.value))
    kind ++ refs ++ order ++ keyRules ++ versionErrors ++ featureRules ++ idErrors ++
      Rules.embeddedProvenance(r.provenance, r)

  given contract: RecordContract[MatchCandidate] =
    RecordContract.of[MatchCandidate](
      "MatchCandidate",
      SchemaVersions.MatchCandidate,
      provenance = true
    )(_.schemaVersion)(rules)
