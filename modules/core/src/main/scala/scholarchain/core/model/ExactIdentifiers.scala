package scholarchain.core.model

import scholarchain.core.CoreError
import scholarchain.core.ids.Normalization
import scholarchain.core.validation.Checks
import scholarchain.core.wire.{RecordContract, SchemaVersions}
import upickle.default.ReadWriter

private[model] object IdentifierRules:
  def fits(field: String, t: IdentifierType, kind: MatchEntityKind): List[CoreError] =
    if t.entityKinds.contains(kind) then Nil
    else List(CoreError.InvalidField(field, s"${kind.wire} records cannot hold a ${t.wire} ID"))

  def value(field: String, t: IdentifierType, v: String): List[CoreError] =
    Rules.normalisedOptional(field, Some(v), Normalization.identifier(t, _))

  /** `repository-url` was added in v2 of both exact-identifier records; a v1 payload cannot hold
    * it.
    */
  def definedIn(field: String, schemaVersion: Int, t: IdentifierType): List[CoreError] =
    if schemaVersion == 1 && t == IdentifierType.RepositoryUrl then
      List(CoreError.InvalidField(field, s"${t.wire} is not defined in schema version 1"))
    else Nil

/** One record holding one external identifier: a row of an exact-identifier index.
  *
  * The join key is `(entityKind, identifierType, identifierValue)`. The entity kind is part of it
  * because one value can name different things under one type (a Semantic Scholar corpus ID can
  * equal an author ID). `identifierValue` is stored normalised ([[Normalization.identifier]]), and
  * `entityKind` must be one that `identifierType` allows and match the ID kind of `record`.
  */
final case class ExactIdentifierEntry(
    schemaVersion: Int,
    entityKind: MatchEntityKind,
    identifierType: IdentifierType,
    identifierValue: String,
    record: RecordRef,
    provenance: Provenance
) derives ReadWriter

object ExactIdentifierEntry:
  /** Builds a current-version entry, normalising `rawValue` under `identifierType`. */
  def create(
      entityKind: MatchEntityKind,
      identifierType: IdentifierType,
      rawValue: String,
      record: RecordRef,
      provenance: Provenance
  ): Either[List[CoreError], ExactIdentifierEntry] =
    Normalization.identifier(identifierType, rawValue).left.map(List(_)).flatMap { v =>
      val e = ExactIdentifierEntry(
        SchemaVersions.ExactIdentifierEntry.current,
        entityKind,
        identifierType,
        v,
        record,
        provenance
      )
      contract.validate(e) match
        case Nil => Right(e)
        case errors => Left(errors)
    }

  private def rules(r: ExactIdentifierEntry): List[CoreError] =
    IdentifierRules.definedIn("identifierType", r.schemaVersion, r.identifierType) ++
      IdentifierRules.fits("identifierType", r.identifierType, r.entityKind) ++
      IdentifierRules.value("identifierValue", r.identifierType, r.identifierValue) ++
      RecordRef.check("record", r.record, r.entityKind) ++ Rules.embeddedProvenance(r.provenance, r)

  given contract: RecordContract[ExactIdentifierEntry] =
    RecordContract.of[ExactIdentifierEntry](
      "ExactIdentifierEntry",
      SchemaVersions.ExactIdentifierEntry,
      provenance = true
    )(_.schemaVersion)(rules)

/** One identifier value held by one member of an exact match. Versioned by its enclosing record. */
final case class IdentifierClaim(
    identifierType: IdentifierType,
    identifierValue: String,
    record: RecordRef
) derives ReadWriter

object IdentifierClaim:
  /** Canonical order: by identifier-type wire name, then value, then record. */
  given identifierClaimOrdering: Ordering[IdentifierClaim] =
    Ordering.by(c => (c.identifierType.wire, c.identifierValue, c.record))

/** The result of joining the index on one key: two or more source records that share an identifier.
  *
  * This records an observation. It is not a [[MatchDecision]]; entity resolution decides what an
  * exact match or a conflict means.
  *
  *   - `members`: at least two, distinct, sorted ([[RecordRef.recordRefOrdering]]). Members may
  *     share a `recordId`, because a DOI-anchored work ID covers all records with that DOI.
  *   - Two members disagree on an identifier type when both hold at least one value of it and they
  *     have no value of it in common. A record can legitimately hold several values of one type, so
  *     several values on one record, a member holding none, and overlapping values are not
  *     disagreement.
  *   - `conflictingClaims`: for each other identifier type on which any two members disagree, every
  *     value of that type each member holds, including members not part of the disagreement. Sorted
  *     and distinct. Each claim's record must be a member.
  *   - `outcome` is `conflict` exactly when `conflictingClaims` is non-empty.
  */
final case class ExactIdentifierMatch(
    schemaVersion: Int,
    entityKind: MatchEntityKind,
    identifierType: IdentifierType,
    identifierValue: String,
    members: Seq[RecordRef],
    outcome: ExactMatchOutcome,
    conflictingClaims: Seq[IdentifierClaim],
    provenance: Provenance
) derives ReadWriter

object ExactIdentifierMatch:
  /** Whether any two records among `claims` (all of one identifier type) disagree. Identical value
    * sets are collapsed first, so a large group of agreeing records costs one comparison.
    */
  private def disagree(claims: Seq[IdentifierClaim]): Boolean =
    val holdings =
      claims.groupMap(_.record)(_.identifierValue).values.map(_.toSet).toVector.distinct
    holdings.indices.exists { i =>
      (i + 1 until holdings.size).exists(j => !holdings(i).exists(holdings(j)))
    }

  /** Builds a current-version match from the members and all the other identifiers they hold, so
    * every stage detects conflicts the same way. Sorts and de-duplicates. Keeps the claims of each
    * identifier type on which two members disagree and derives `outcome` from them. Claims of
    * `identifierType` itself are ignored, because the members already agree on it. A claim from a
    * record that is not a member is refused.
    */
  def create(
      entityKind: MatchEntityKind,
      identifierType: IdentifierType,
      identifierValue: String,
      members: Seq[RecordRef],
      memberClaims: Seq[IdentifierClaim],
      provenance: Provenance
  ): Either[List[CoreError], ExactIdentifierMatch] =
    val memberSet = members.toSet
    val strangers = memberClaims.map(_.record).filterNot(memberSet).map(_.recordId.value).distinct
    if strangers.nonEmpty then
      Left(
        List(
          CoreError.InvalidField(
            "memberClaims",
            s"claims from records that are not members: ${strangers.sorted.mkString(", ")}"
          )
        )
      )
    else
      val conflicting = memberClaims
        .filter(_.identifierType != identifierType)
        .groupBy(_.identifierType)
        .values
        .filter(disagree)
        .flatten
        .toSeq
        .distinct
        .sorted
      val m = ExactIdentifierMatch(
        SchemaVersions.ExactIdentifierMatch.current,
        entityKind,
        identifierType,
        identifierValue,
        members.distinct.sorted,
        if conflicting.isEmpty then ExactMatchOutcome.ExactMatch else ExactMatchOutcome.Conflict,
        conflicting,
        provenance
      )
      contract.validate(m) match
        case Nil => Right(m)
        case errors => Left(errors)

  private def claimRules(r: ExactIdentifierMatch): List[CoreError] =
    val members = r.members.toSet
    val claims = r.conflictingClaims
    val each = claims.toList.flatMap { c =>
      IdentifierRules.definedIn(
        "conflictingClaims.identifierType",
        r.schemaVersion,
        c.identifierType
      ) ++ IdentifierRules.fits(
        "conflictingClaims.identifierType",
        c.identifierType,
        r.entityKind
      ) ++
        IdentifierRules.value(
          "conflictingClaims.identifierValue",
          c.identifierType,
          c.identifierValue
        ) ++
        (if c.identifierType == r.identifierType then
           List(
             CoreError.InvalidField(
               "conflictingClaims.identifierType",
               s"members already agree on ${r.identifierType.wire}"
             )
           )
         else Nil) ++
        (if members.contains(c.record) then Nil
         else
           List(
             CoreError.InvalidField(
               "conflictingClaims.record",
               s"${c.record.recordId.value} is not a member"
             )
           ))
    }
    val agreeing = claims
      .groupBy(_.identifierType)
      .collect { case (t, cs) if !disagree(cs) => t.wire }
      .toList
      .sorted
    val disagreement =
      if agreeing.isEmpty then Nil
      else
        List(
          CoreError.InvalidField(
            "conflictingClaims",
            s"no disagreement on: ${agreeing.mkString(", ")}"
          )
        )
    each ++ disagreement ++ Checks.distinct("conflictingClaims", claims) ++
      (if claims != claims.sorted then
         List(CoreError.InvalidField("conflictingClaims", "must be sorted"))
       else Nil)

  private def rules(r: ExactIdentifierMatch): List[CoreError] =
    val outcome = (r.outcome, r.conflictingClaims.isEmpty) match
      case (ExactMatchOutcome.Conflict, true) =>
        List(CoreError.InvalidField("conflictingClaims", "a conflict must carry its claims"))
      case (ExactMatchOutcome.ExactMatch, false) =>
        List(CoreError.InvalidField("outcome", "conflicting claims require outcome conflict"))
      case _ => Nil
    IdentifierRules.definedIn("identifierType", r.schemaVersion, r.identifierType) ++
      IdentifierRules.fits("identifierType", r.identifierType, r.entityKind) ++
      IdentifierRules.value("identifierValue", r.identifierType, r.identifierValue) ++
      Checks.atLeast("members.size", r.members.size, 2) ++
      r.members.toList.flatMap(RecordRef.check("members", _, r.entityKind)) ++
      Checks.distinct("members", r.members) ++
      (if r.members != r.members.sorted then
         List(CoreError.InvalidField("members", "must be sorted"))
       else Nil) ++
      outcome ++ claimRules(r) ++ Rules.embeddedProvenance(r.provenance, r)

  given contract: RecordContract[ExactIdentifierMatch] =
    RecordContract.of[ExactIdentifierMatch](
      "ExactIdentifierMatch",
      SchemaVersions.ExactIdentifierMatch,
      provenance = true
    )(_.schemaVersion)(rules)
