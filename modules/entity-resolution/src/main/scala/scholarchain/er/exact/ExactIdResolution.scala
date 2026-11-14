package scholarchain.er.exact

import scholarchain.core.model.{
  ExactIdentifierMatch,
  ExactMatchOutcome,
  IdentifierClaim,
  IdentifierType,
  MatchEntityKind,
  MatchOutcome,
  RecordRef
}
import scholarchain.er.decision.ExactView
import scholarchain.er.policy.IdentifierPolicy
import upickle.default.ReadWriter

import scala.collection.mutable

/** One pair decided from an exact-identifier group, before scoring. */
final case class ExactPair(
    left: RecordRef,
    right: RecordRef,
    entityKind: MatchEntityKind,
    outcome: MatchOutcome,
    identifierType: IdentifierType,
    identifierValue: String,
    groupSize: Int,
    reasonCodes: Seq[String],
    rulesFired: Seq[String],
    sameRecord: Boolean = false
):
  def key: String = ExactPair.key(left.recordId.value, right.recordId.value)

object ExactPair:
  def key(a: String, b: String): String = if a <= b then s"$a|$b" else s"$b|$a"

final case class ClaimRow(identifierType: String, identifierValue: String, recordId: String)
    derives ReadWriter

final case class MemberRow(recordId: String, source: String, sourceKey: String) derives ReadWriter

/** One identifier disagreement observed by core (`ExactIdentifierMatch` with outcome `conflict`)
  * and what er-policy-v1 does with it.
  */
final case class ConflictRecord(
    conflictId: String,
    origin: String,
    policyKind: String,
    entityKind: String,
    identifierType: String,
    identifierValue: String,
    members: Seq[MemberRow],
    conflictingClaims: Seq[ClaimRow],
    blocking: Boolean,
    resolution: String,
    conflictDecisionPairs: Int,
    acceptedDecisionPairs: Int,
    bypassedByTransitivity: Boolean,
    policyVersion: String
) derives ReadWriter

/** Union-find over record IDs, remembering which identifier types joined each cluster. */
final class UnionFind:
  private val parent = mutable.HashMap.empty[String, String]
  private val types = mutable.HashMap.empty[String, Set[String]]

  def find(x: String): String =
    var r = x
    while parent.get(r).exists(_ != r) do r = parent(r)
    var c = x
    while c != r do
      val next = parent.getOrElse(c, r)
      parent(c) = r
      c = next
    r

  def contains(x: String): Boolean = parent.contains(x)
  def keys: Iterable[String] = parent.keys

  def union(a: String, b: String, t: String): Unit =
    parent.getOrElseUpdate(a, a)
    parent.getOrElseUpdate(b, b)
    val ra = find(a)
    val rb = find(b)
    val merged = types.getOrElse(ra, Set.empty) ++ types.getOrElse(rb, Set.empty) + t
    if ra != rb then
      val (keep, drop) = if ra < rb then (ra, rb) else (rb, ra)
      parent(drop) = keep
      types.remove(drop)
      types(keep) = merged
    else types(ra) = merged

  def typesOf(x: String): Set[String] =
    if contains(x) then types.getOrElse(find(x), Set.empty) else Set.empty

/** The exact-identifier stage of er-policy-v1. It runs before any candidate is scored:
  *
  *   - An `exact-match` group whose identifier decides a match (authoritative or secondary) links
  *     its distinct record IDs (star from the smallest) as ACCEPTED, path `exact-id`.
  *   - A `conflict` group is split by the members' values of the disagreeing types. Members with no
  *     such value form the core. Within each part the members are ACCEPTED; between parts the
  *     representatives get a CONFLICT decision when the disagreement is blocking, or are ACCEPTED
  *     when it is not.
  *
  * Blocking rules (documented policy, see [[IdentifierPolicy]]):
  *   - kind A, work identifier shared but OpenAlex work IDs differ: non-blocking. DOI decides; the
  *     OpenAlex IDs are aliases. (Members usually already share one DOI-anchored work ID.)
  *   - kind B, ORCID shared but OpenAlex author IDs differ: blocking. Researcher merges propagate
  *     into the collaboration graph, and OpenAlex asserts both values, so there is no independent
  *     tie-breaker: the parts are held apart and routed to review as CONFLICT.
  *   - kind C, OpenAlex author ID shared but ORCIDs differ: blocking (ORCID is authoritative).
  *   - any other authoritative disagreement: blocking.
  */
final class ExactIdResolution(
    groups: Seq[ExactIdentifierMatch],
    policyVersion: String,
    sameRecordRule: Boolean = false
):
  val unionFind = UnionFind()
  private val pairsBuilder = Vector.newBuilder[ExactPair]
  private val conflictsBuilder = Vector.newBuilder[ConflictRecord]
  private val blockingPartsBuilder = Vector.newBuilder[(MatchEntityKind, Vector[Vector[String]])]

  /** Researcher groups in which two members are author mentions of one source work record (two
    * coauthors carrying one identifier), counted under the v2 same-record rule.
    */
  var sameRecordGroups: Long = 0L
  var sameRecordMembers: Long = 0L

  /** Representative pairs between parts of a conflict group that are coauthors of one source
    * record, decided REJECTED by the same-record rule instead of CONFLICT or ACCEPTED.
    */
  var sameRecordRepresentativePairs: Long = 0L

  private def recordKey(r: RecordRef): String = s"${r.source.wire}\u0000${r.sourceKey}"

  /** For conflict groups: group key -> (record ID -> part index). */
  private val conflictParts = mutable.HashMap.empty[String, Map[String, Int]]
  private val groupsOfRecord = mutable.HashMap.empty[String, List[String]]
  var skippedSingleRecordGroups: Long = 0L
  var supportingOnlyGroups: Long = 0L

  private def groupKey(g: ExactIdentifierMatch): String =
    s"${g.entityKind.wire}|${g.identifierType.wire}|${g.identifierValue}"

  private def policyKind(g: ExactIdentifierMatch, disagreeing: Set[IdentifierType]): String =
    (g.entityKind, g.identifierType) match
      case (MatchEntityKind.Work, _) if disagreeing == Set(IdentifierType.OpenAlex) =>
        "A-work-identifier-shared-openalex-work-ids-differ"
      case (MatchEntityKind.Researcher, IdentifierType.Orcid)
          if disagreeing == Set(IdentifierType.OpenAlex) =>
        "B-orcid-shared-openalex-author-ids-differ"
      case (MatchEntityKind.Researcher, IdentifierType.OpenAlex)
          if disagreeing.contains(IdentifierType.Orcid) =>
        "C-openalex-author-id-shared-orcids-differ"
      case _ => "other-identifier-disagreement"

  private def blocking(g: ExactIdentifierMatch, disagreeing: Set[IdentifierType]): Boolean =
    g.entityKind match
      case MatchEntityKind.Researcher => true
      case k => disagreeing.exists(t => IdentifierPolicy.blocksMerge(t, k))

  /** Links `refs` as a star from the smallest record ID. Under the same-record rule, researcher
    * members that share one source work record with another member are held out of the star:
    * every pair of them gets a REJECTED same-record pair instead (a cannot-link), because two
    * coauthors of one paper are two people, and the identifier cannot say which of them holds it.
    */
  private def star(
      refs: Seq[RecordRef],
      g: ExactIdentifierMatch,
      outcome: MatchOutcome,
      reasons: Seq[String],
      rules: Seq[String]
  ): Int =
    val all = refs.groupBy(_.recordId.value).toSeq.sortBy(_._1).map(_._2.min)
    val distinct =
      if !(sameRecordRule && g.entityKind == MatchEntityKind.Researcher) then all
      else
        val byRecord = all.groupBy(recordKey)
        val shared = byRecord.values.filter(_.size > 1).toSeq
        if shared.isEmpty then all
        else
          sameRecordGroups += 1
          sameRecordMembers += shared.map(_.size).sum
          shared.foreach { ms =>
            val sorted = ms.sortBy(_.recordId.value)
            for
              i <- sorted.indices
              j <- (i + 1) until sorted.size
            do
              pairsBuilder += ExactPair(
                sorted(i),
                sorted(j),
                g.entityKind,
                MatchOutcome.Rejected,
                g.identifierType,
                g.identifierValue,
                g.members.size,
                Seq(s"shared-${g.identifierType.wire}"),
                Seq(s"exact-id-${g.identifierType.wire}"),
                sameRecord = true
              )
          }
          val held = shared.flatten.map(_.recordId.value).toSet
          all.filterNot(r => held(r.recordId.value))
    distinct.headOption.fold(0) { rep =>
      distinct.tail.foreach { m =>
        val (l, r) = if rep.recordId.value < m.recordId.value then (rep, m) else (m, rep)
        pairsBuilder += ExactPair(
          l,
          r,
          g.entityKind,
          outcome,
          g.identifierType,
          g.identifierValue,
          g.members.size,
          reasons,
          rules
        )
        if outcome == MatchOutcome.Accepted then
          unionFind.union(l.recordId.value, r.recordId.value, g.identifierType.wire)
      }
      distinct.size - 1
    }

  private def resolve(g: ExactIdentifierMatch): Unit =
    val t = g.identifierType.wire
    val distinctIds = g.members.map(_.recordId.value).distinct
    if !IdentifierPolicy.decidesMatch(g.identifierType, g.entityKind) then supportingOnlyGroups += 1
    else if g.outcome == ExactMatchOutcome.ExactMatch then
      if distinctIds.size < 2 then skippedSingleRecordGroups += 1
      star(g.members, g, MatchOutcome.Accepted, Seq(s"shared-$t"), Seq(s"exact-id-$t"))
    else
      val claims: Seq[IdentifierClaim] = g.conflictingClaims
      val disagreeing = claims.map(_.identifierType).toSet
      val signature: Map[RecordRef, Seq[(String, String)]] =
        claims
          .groupBy(_.record)
          .view
          .mapValues(cs => cs.map(c => c.identifierType.wire -> c.identifierValue).distinct.sorted)
          .toMap
      val core = g.members.filterNot(signature.contains)
      val parts: Seq[Seq[RecordRef]] =
        (if core.nonEmpty then Seq(core) else Nil) ++
          g.members
            .filter(signature.contains)
            .groupBy(signature)
            .toSeq
            .sortBy(_._1.toString)
            .map(_._2)
      val block = blocking(g, disagreeing)
      val kind = policyKind(g, disagreeing)
      var accepted = 0
      var conflicts = 0
      parts.foreach { p =>
        accepted += star(p, g, MatchOutcome.Accepted, Seq(s"shared-$t"), Seq(s"exact-id-$t-part"))
      }
      val reps = parts.filter(_.nonEmpty).map(_.minBy(_.recordId.value))
      reps.headOption.foreach { head =>
        reps.tail.foreach { other =>
          if head.recordId.value != other.recordId.value then
            val (l, r) =
              if head.recordId.value < other.recordId.value then (head, other) else (other, head)
            if sameRecordRule && g.entityKind == MatchEntityKind.Researcher &&
              recordKey(l) == recordKey(r)
            then
              // Two coauthors of one source record are two people: the same-record rule decides
              // the representative pair as it does inside a part (REJECTED, not CONFLICT).
              pairsBuilder += ExactPair(
                l,
                r,
                g.entityKind,
                MatchOutcome.Rejected,
                g.identifierType,
                g.identifierValue,
                g.members.size,
                Seq(s"shared-$t"),
                Seq(s"exact-id-$t"),
                sameRecord = true
              )
              sameRecordRepresentativePairs += 1
            else if block then
              pairsBuilder += ExactPair(
                l,
                r,
                g.entityKind,
                MatchOutcome.Conflict,
                g.identifierType,
                g.identifierValue,
                g.members.size,
                Seq(s"shared-$t") ++ disagreeing.toSeq
                  .map(d => s"${d.wire}-disagree")
                  .sorted :+ kind,
                Seq("exact-id-conflict-hold-back")
              )
              conflicts += 1
            else
              pairsBuilder += ExactPair(
                l,
                r,
                g.entityKind,
                MatchOutcome.Accepted,
                g.identifierType,
                g.identifierValue,
                g.members.size,
                Seq(s"shared-$t", "non-blocking-alias-disagreement", kind),
                Seq(s"exact-id-$t-non-blocking")
              )
              unionFind.union(l.recordId.value, r.recordId.value, t)
              accepted += 1
        }
      }
      val key = groupKey(g)
      if block then
        blockingPartsBuilder += (
          (g.entityKind, parts.map(_.map(_.recordId.value).distinct.sorted.toVector).toVector)
        )
        val partOf = parts.zipWithIndex.flatMap((p, i) => p.map(_.recordId.value -> i)).toMap
        conflictParts(key) = partOf
        partOf.keys.foreach(id => groupsOfRecord(id) = key :: groupsOfRecord.getOrElse(id, Nil))
      val resolution =
        if block then
          s"blocking: parts held apart; $conflicts CONFLICT decision(s) between part representatives, " +
            s"$accepted ACCEPTED within parts; routed to the review queue"
        else if distinctIds.size < 2 then
          "non-blocking: all members already share one stable record ID (DOI-anchored); the " +
            "disagreeing values are recorded as aliases; no pair decision is possible or needed"
        else s"non-blocking: $accepted ACCEPTED decision(s); disagreeing values recorded as aliases"
      conflictsBuilder += ConflictRecord(
        conflictId = scholarchain.core.ids.StableHash.textSha256(key),
        origin = "J04b-ExactIdentifierJoin",
        policyKind = kind,
        entityKind = g.entityKind.wire,
        identifierType = t,
        identifierValue = g.identifierValue,
        members = g.members.map(m => MemberRow(m.recordId.value, m.source.wire, m.sourceKey)),
        conflictingClaims = claims.map(c =>
          ClaimRow(c.identifierType.wire, c.identifierValue, c.record.recordId.value)
        ),
        blocking = block,
        resolution = resolution,
        conflictDecisionPairs = conflicts,
        acceptedDecisionPairs = accepted,
        bypassedByTransitivity = false,
        policyVersion = policyVersion
      )

  groups.sortBy(groupKey).foreach(resolve)

  /** The blocking conflict group whose parts hold `a` and `b` apart, if any. The same test as
    * `view.conflictBetween`, read from the maps once every group has been resolved.
    */
  private def heldApart(a: String, b: String): Option[String] =
    val gb = groupsOfRecord.getOrElse(b, Nil).toSet
    groupsOfRecord
      .getOrElse(a, Nil)
      .find(g => gb(g) && conflictParts(g).get(a) != conflictParts(g).get(b))

  /** ACCEPTED exact pairs (from any group, any emission path) that a blocking conflict group holds
    * apart and that were turned into CONFLICT decisions (code-review finding 1).
    */
  var acceptedHeldBackByConflict: Long = 0L

  /** Of those, pairs not written a second time because the exact stage already has a CONFLICT for
    * the same record pair (one decision ID per pair).
    */
  var acceptedHeldBackAlreadyConflict: Long = 0L

  /** Every exact pair decision. An ACCEPTED pair is checked against the blocking conflict groups
    * only after all groups are resolved, because a group that sorts before the conflict group
    * cannot see its parts yet. A pair across two parts is written as CONFLICT with the same reason
    * and rule as the candidate path ([[scholarchain.er.decision.DecisionEngine]]), so no record
    * pair is both ACCEPTED and CONFLICT. The union-find is unchanged: the bypass is still reported
    * by `bypassedByTransitivity`, and the cluster stage holds the parts apart.
    */
  val pairs: Vector[ExactPair] =
    val raw = pairsBuilder.result()
    val conflictKeys =
      mutable.HashSet.from(raw.iterator.filter(_.outcome == MatchOutcome.Conflict).map(_.key))
    raw.flatMap { p =>
      if p.outcome != MatchOutcome.Accepted || p.sameRecord then Some(p)
      else
        heldApart(p.left.recordId.value, p.right.recordId.value) match
          case None => Some(p)
          case Some(_) =>
            acceptedHeldBackByConflict += 1
            if !conflictKeys.add(p.key) then
              acceptedHeldBackAlreadyConflict += 1
              None
            else
              Some(
                p.copy(
                  outcome = MatchOutcome.Conflict,
                  reasonCodes = Seq("exact-group-identifier-disagreement"),
                  rulesFired = Seq("exact-id-conflict-hold-back")
                )
              )
    }

  /** Every blocking conflict group as its entity kind and its parts (sorted record IDs), in group
    * order. CONFLICT decisions exist only between the head part's representative and each other
    * part's; the cluster stage uses these parts to hold every pair of parts apart.
    */
  val blockingParts: Vector[(MatchEntityKind, Vector[Vector[String]])] =
    blockingPartsBuilder.result()

  /** Conflict records, with `bypassedByTransitivity` set when accepted links from other groups put
    * two held-apart parts into one cluster anyway.
    */
  val conflicts: Vector[ConflictRecord] =
    conflictsBuilder.result().map { c =>
      val key = s"${c.entityKind}|${c.identifierType}|${c.identifierValue}"
      conflictParts.get(key) match
        case Some(partOf) =>
          val rootsByPart = partOf.toSeq
            .filter((id, _) => unionFind.contains(id))
            .groupBy(_._2)
            .view
            .mapValues(_.map((id, _) => unionFind.find(id)).toSet)
            .values
            .toSeq
          val bypassed = rootsByPart.indices.exists { i =>
            (i + 1 until rootsByPart.size).exists(j => rootsByPart(i).exists(rootsByPart(j)))
          }
          c.copy(bypassedByTransitivity = bypassed)
        case None => c
    }

  /** Frozen cluster roots, so the view is safe to read from many threads (no path compression). */
  private val rootOf: Map[String, String] =
    unionFind.keys.toVector.map(k => k -> unionFind.find(k)).toMap
  private val typesOfRoot: Map[String, String] =
    rootOf.values.toSeq.distinct
      .map(r => r -> unionFind.typesOf(r).toSeq.sorted.mkString("+"))
      .toMap
  private val frozenParts: Map[String, Map[String, Int]] = conflictParts.toMap
  private val frozenGroups: Map[String, List[String]] = groupsOfRecord.toMap

  val view: ExactView = new ExactView:
    def sameCluster(a: String, b: String): Option[String] =
      (rootOf.get(a), rootOf.get(b)) match
        case (Some(x), Some(y)) if x == y => typesOfRoot.get(x)
        case _ => None

    def conflictBetween(a: String, b: String): Option[String] =
      val ga = frozenGroups.getOrElse(a, Nil)
      if ga.isEmpty then None
      else
        val gb = frozenGroups.getOrElse(b, Nil).toSet
        ga.find(g => gb(g) && frozenParts(g).get(a) != frozenParts(g).get(b))
