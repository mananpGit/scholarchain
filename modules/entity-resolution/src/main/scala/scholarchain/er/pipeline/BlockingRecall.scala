package scholarchain.er.pipeline

import scholarchain.core.model.{
  BlockingKeyRecord,
  ExactIdentifierMatch,
  IdentifierType,
  MatchEntityKind,
  OversizeBlock
}
import scholarchain.core.wire.Wire
import scholarchain.er.io.JsonLines
import scholarchain.er.review.ReviewQueue

import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import scala.collection.mutable
import scala.jdk.CollectionConverters.*

/** Union-find over dense integer IDs. All methods are synchronized, so many candidate readers
  * can feed it.
  */
final class IntUnionFind(n: Int):
  private val parent = Array.tabulate(n)(identity)
  private val rank = new Array[Byte](n)

  def find(x: Int): Int = synchronized(findUnsafe(x))

  private def findUnsafe(x0: Int): Int =
    var x = x0
    while parent(x) != x do
      parent(x) = parent(parent(x))
      x = parent(x)
    x

  def union(a: Int, b: Int): Unit = synchronized {
    val ra = findUnsafe(a)
    val rb = findUnsafe(b)
    if ra != rb then
      if rank(ra) < rank(rb) then parent(ra) = rb
      else if rank(ra) > rank(rb) then parent(rb) = ra
      else
        parent(rb) = ra
        rank(ra) = (rank(ra) + 1).toByte
  }

  def copy(): IntUnionFind = synchronized {
    val c = IntUnionFind(n)
    Array.copy(parent, 0, c.parent, 0, n)
    Array.copy(rank, 0, c.rank, 0, n)
    c
  }

/** Estimates the recall cost of the block-size limit, read-only, from core artifacts.
  *
  * Silver pairs: pairs of distinct author mentions that share an ORCID iD in an exact-identifier
  * group, leaving out mentions that share a source work record with another member (two coauthors
  * cannot be one person, so such a pair is not silver). They are a recall proxy, not labels: no
  * threshold or feature reads them, and they are biased towards records that carry ORCIDs.
  *
  *   - Fuzzy-path recall: the share of silver pairs for which hadoop produced a `MatchCandidate`.
  *     The exact-identifier path links every silver pair by construction, so a recall "with the
  *     exact-ID path" would be 100% and is not reported.
  *   - Person-level connectivity: the share of ORCID groups (two or more distinct mentions) whose
  *     mentions are all connected through candidate pairs between members of the group, at the
  *     current block limit. A group can be connected without every pair being a candidate.
  *   - For each missed pair: whether the two mentions shared a blocking key that was oversize (lost
  *     to the limit) or shared no key at all (lost to key design); and, from that, the recall and
  *     connectivity a larger limit would give (the documented fix that was not applied).
  */
final class BlockingRecall(
    groups: Seq[ExactIdentifierMatch],
    maxPairsPerGroup: Int = 2000,
    seed: String = "blocking-recall-v1"
):
  private def recordKey(r: scholarchain.core.model.RecordRef) =
    s"${r.source.wire}\u0000${r.sourceKey}"

  private val orcidGroups: Seq[IndexedSeq[String]] =
    groups
      .filter(g =>
        g.entityKind == MatchEntityKind.Researcher && g.identifierType == IdentifierType.Orcid
      )
      .sortBy(_.identifierValue)
      .map { g =>
        val distinct = g.members.groupBy(_.recordId.value).values.map(_.head).toSeq
        val shared = distinct.groupBy(recordKey).values.filter(_.size > 1).flatten.toSet
        distinct.filterNot(shared).map(_.recordId.value).sorted.toIndexedSeq
      }
      .filter(_.size >= 2)

  /** Members held out because a coauthor on the same record carries the same ORCID. */
  val sameRecordMembersExcluded: Long =
    groups
      .filter(g =>
        g.entityKind == MatchEntityKind.Researcher && g.identifierType == IdentifierType.Orcid
      )
      .map { g =>
        val distinct = g.members.groupBy(_.recordId.value).values.map(_.head).toSeq
        distinct.groupBy(recordKey).values.filter(_.size > 1).map(_.size.toLong).sum
      }
      .sum

  private val memberIndex: Map[String, Int] =
    orcidGroups.flatten.zipWithIndex.toMap
  private val groupOfMember: Array[Int] =
    val a = new Array[Int](memberIndex.size)
    orcidGroups.zipWithIndex.foreach((ms, gi) => ms.foreach(m => a(memberIndex(m)) = gi))
    a
  private val connectivity = IntUnionFind(memberIndex.size)

  /** Silver pair keys `a|b` (a < b). */
  val silver: Set[String] =
    val b = Set.newBuilder[String]
    orcidGroups.foreach { ids =>
      val all = for
        i <- ids.indices.iterator
        j <- (i + 1 until ids.size).iterator
      yield s"${ids(i)}|${ids(j)}"
      val n = ids.size.toLong * (ids.size - 1) / 2
      if n <= maxPairsPerGroup then all.foreach(b += _)
      else all.toSeq.sortBy(ReviewQueue.priority(seed, _)).take(maxPairsPerGroup).foreach(b += _)
    }
    b.result()

  private val found = ConcurrentHashMap.newKeySet[String]()
  private val inCandidate = ConcurrentHashMap.newKeySet[String]()

  /** Called for every researcher or work candidate pair (left < right). */
  def observe(left: String, right: String): Unit =
    inCandidate.add(left)
    inCandidate.add(right)
    val k = s"$left|$right"
    if silver.contains(k) then found.add(k)
    (memberIndex.get(left), memberIndex.get(right)) match
      case (Some(a), Some(b)) if groupOfMember(a) == groupOfMember(b) => connectivity.union(a, b)
      case _ => ()

  def foundCount: Int = found.size

  private def connectedGroups(uf: IntUnionFind): (Int, Long) =
    var full = 0
    var inLargest = 0L
    orcidGroups.foreach { ms =>
      val roots = ms.map(m => uf.find(memberIndex(m)))
      val sizes = roots.groupBy(identity).values.map(_.size)
      if sizes.size == 1 then full += 1
      inLargest += sizes.max
    }
    (full, inLargest)

  final case class Result(lines: Seq[(String, String)], limits: Seq[Seq[String]])

  /** Runs the analysis after all candidates were observed. Returns `(metric, value)` rows and a
    * per-limit table.
    */
  def analyse(
      primaryOversize: Seq[Path],
      fallbackOversize: Seq[Path],
      primaryKeys: Seq[Path],
      fallbackKeys: Seq[Path],
      totalMembers: Long,
      currentLimit: Long,
      parallel: (Seq[Path], Path => Unit) => Unit,
      log: String => Unit
  ): Result =
    def keyOf(kind: MatchEntityKind, t: String, v: String) = s"${kind.wire}|$t|$v"
    def loadOversize(ps: Seq[Path]): Map[String, OversizeBlock] =
      val m = mutable.HashMap.empty[String, OversizeBlock]
      ps.foreach(p =>
        JsonLines.foreachLine(p) { (line, _) =>
          Wire.decode[OversizeBlock](line).foreach { o =>
            m(keyOf(o.entityKind, o.key.keyType.wire, o.key.keyValue)) = o
          }
        }
      )
      m.toMap
    val primary = loadOversize(primaryOversize)
    val fallback = loadOversize(fallbackOversize)
    log(s"blocking recall: ${primary.size} primary and ${fallback.size} fallback oversize blocks")

    val missed = silver.diff(found.asScala)
    val missedMembers = missed.flatMap(_.split('|')).toSet
    val memberKeys = ConcurrentHashMap[String, java.util.Set[String]]()
    val fallbackOversizeMembers = ConcurrentHashMap.newKeySet[String]()
    val primaryOversizeMembers = ConcurrentHashMap.newKeySet[String]()
    val decodeFailures = java.util.concurrent.atomic.AtomicLong()

    def scan(oversize: Map[String, OversizeBlock], members: java.util.Set[String])(p: Path): Unit =
      JsonLines.foreachLine(p) { (line, _) =>
        Wire.decode[BlockingKeyRecord](line) match
          case Right(r) =>
            val k = keyOf(r.entityKind, r.key.keyType.wire, r.key.keyValue)
            val id = r.member.recordId.value
            if oversize.contains(k) then members.add(id)
            if missedMembers(id) then
              memberKeys.computeIfAbsent(id, _ => ConcurrentHashMap.newKeySet[String]()).add(k)
          case Left(_) => decodeFailures.incrementAndGet()
      }
    parallel(primaryKeys, scan(primary, primaryOversizeMembers))
    parallel(fallbackKeys, scan(fallback, fallbackOversizeMembers))

    def keys(id: String): Set[String] =
      Option(memberKeys.get(id)).fold(Set.empty[String])(_.asScala.toSet)
    def size(k: String): Option[Long] =
      primary.get(k).orElse(fallback.get(k)).map(_.memberCount)

    val classified = missed.toSeq.sorted.map { pair =>
      val Array(a, b) = pair.split('|')
      val shared = keys(a).intersect(keys(b))
      if shared.isEmpty then (pair, "no-shared-blocking-key", None)
      else if shared.forall(k => primary.contains(k) || fallback.contains(k)) then
        (pair, "lost-to-oversize-block", Some(shared.flatMap(size).min))
      else (pair, "shared-expanded-key-without-candidate", None)
    }
    val byClass = classified.groupBy(_._2).view.mapValues(_.size).toMap
    val required = classified.flatMap(_._3)

    val orphans = fallbackOversizeMembers.asScala.count(id => !inCandidate.contains(id))
    val primaryOrphans = primaryOversizeMembers.asScala.count(id => !inCandidate.contains(id))
    def pairs(n: Long) = n * (n - 1) / 2
    val limits = Seq(currentLimit, 100L, 200L, 300L, 500L, 1000L, 2000L, 3000L).distinct.sorted
    val total = silver.size.toDouble
    val nGroups = orcidGroups.size
    val nMembers = memberIndex.size.toLong
    val (connectedNow, largestNow) = connectedGroups(connectivity)
    val limitRows = limits.map { l =>
      val recovered = required.count(_ <= l)
      val addPrimary = primary.values.filter(_.memberCount <= l).map(o => pairs(o.memberCount)).sum
      val addFallback =
        fallback.values.filter(_.memberCount <= l).map(o => pairs(o.memberCount)).sum
      // Connectivity estimate: the current candidate edges plus the missed silver pairs whose
      // shared oversize block would fit under `l` (a lower bound: silver pairs are sampled in
      // groups above `maxPairsPerGroup` pairs, and only pairs inside one group are counted).
      val uf = connectivity.copy()
      classified.foreach { case (pair, _, s) =>
        if s.exists(_ <= l) then
          val Array(a, b) = pair.split('|')
          uf.union(memberIndex(a), memberIndex(b))
      }
      val (connected, _) = if l == currentLimit then (connectedNow, 0L) else connectedGroups(uf)
      Seq(
        l.toString,
        primary.values.count(_.memberCount > l).toString,
        fallback.values.count(_.memberCount > l).toString,
        recovered.toString,
        f"${if total == 0 then 0.0 else (foundCount + recovered) / total}%.4f",
        f"${if nGroups == 0 then 0.0 else connected.toDouble / nGroups}%.4f",
        (addPrimary + addFallback).toString,
        if l == currentLimit then "applied (current limit)" else "documented fix, not applied"
      )
    }
    val lines = Seq(
      "silver-definition" -> "pairs of distinct author mentions sharing an ORCID in an exact-identifier group, excluding coauthors of one record",
      "silver-bias-caveat" -> "silver pairs exist only for mentions that carry an ORCID; ORCID holders are not a random sample of authors, so these figures need not hold for mentions without ORCIDs",
      "silver-pairs" -> silver.size.toString,
      "silver-same-record-members-excluded" -> sameRecordMembersExcluded.toString,
      "silver-pairs-with-candidate" -> foundCount.toString,
      "silver-pairs-missed" -> missed.size.toString,
      "fuzzy-path-silver-recall" -> f"${if total == 0 then 0.0 else foundCount / total}%.4f",
      "orcid-groups-with-2-or-more-mentions" -> nGroups.toString,
      "orcid-group-mentions" -> nMembers.toString,
      "orcid-groups-connected-through-candidates" -> connectedNow.toString,
      "person-level-connectivity" -> f"${
          if nGroups == 0 then 0.0 else connectedNow.toDouble / nGroups
        }%.4f",
      "mentions-in-largest-candidate-component-of-their-group" -> largestNow.toString,
      "mention-level-connectivity" -> f"${
          if nMembers == 0 then 0.0 else largestNow.toDouble / nMembers
        }%.4f",
      "missed-no-shared-blocking-key" -> byClass.getOrElse("no-shared-blocking-key", 0).toString,
      "missed-lost-to-oversize-block" -> byClass.getOrElse("lost-to-oversize-block", 0).toString,
      "missed-shared-expanded-key-without-candidate" ->
        byClass.getOrElse("shared-expanded-key-without-candidate", 0).toString,
      "primary-oversize-blocks" -> primary.size.toString,
      "primary-oversize-member-slots" -> primary.values.map(_.memberCount).sum.toString,
      "primary-oversize-distinct-members" -> primaryOversizeMembers.size.toString,
      "primary-oversize-members-without-any-candidate" -> primaryOrphans.toString,
      "fallback-oversize-blocks-not-expanded" -> fallback.size.toString,
      "fallback-oversize-member-slots" -> fallback.values.map(_.memberCount).sum.toString,
      "fallback-oversize-distinct-members" -> fallbackOversizeMembers.size.toString,
      "fallback-oversize-members-without-any-candidate" -> orphans.toString,
      "total-block-members" -> totalMembers.toString,
      "share-of-members-in-not-expanded-blocks" ->
        f"${
            if totalMembers == 0 then 0.0 else fallbackOversizeMembers.size.toDouble / totalMembers
          }%.4f",
      "share-of-members-orphaned-by-oversize" ->
        f"${if totalMembers == 0 then 0.0 else orphans.toDouble / totalMembers}%.6f",
      "keyed-pairs-not-expanded-upper-bound" -> fallback.values
        .map(o => pairs(o.memberCount))
        .sum
        .toString,
      "largest-not-expanded-block" -> fallback.values
        .map(_.memberCount)
        .maxOption
        .getOrElse(0L)
        .toString,
      "block-key-decode-failures" -> decodeFailures.get.toString
    )
    Result(lines, limitRows)

object BlockingRecall:
  val LimitColumns: Seq[String] = Seq(
    "max_block_size",
    "primary_blocks_over_limit",
    "fallback_blocks_over_limit",
    "missed_silver_pairs_recovered",
    "estimated_fuzzy_path_silver_recall",
    "estimated_person_level_connectivity_lower_bound",
    "added_keyed_pairs_upper_bound",
    "status"
  )
