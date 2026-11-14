package scholarchain.er.pipeline

import scholarchain.core.model.MatchDecision
import scholarchain.core.wire.Wire
import scholarchain.er.exact.ConflictRecord
import scholarchain.er.io.JsonLines

import java.nio.file.{Files, Path, Paths}
import scala.collection.mutable
import scala.jdk.CollectionConverters.*

/** Read-only inspection of run outputs.
  *
  *   - Decisions: `--file <path or directory> [--n 3] [--grep <s1>,<s2>,...]` prints records of
  *     (gzip) JSON Lines decision files, decoding each through core's `MatchDecision` codec. A
  *     directory is read recursively (`*.jsonl.gz`); a line is shown when it contains every
  *     `--grep` substring.
  *   - Conflict parts: `--conflict-parts <identifier-conflicts.jsonl> --clusters <clusters.tsv.gz>`
  *     splits every blocking conflict group into its parts (as the exact-identifier stage does)
  *     and prints the resolved cluster of each part's members, flagging any two parts that share
  *     a cluster.
  */
object Inspect:
  def main(args: Array[String]): Unit =
    val m =
      args.toSeq.grouped(2).collect { case Seq(k, v) if k.startsWith("--") => k.drop(2) -> v }.toMap
    (m.get("conflict-parts"), m.get("compare-a")) match
      case (Some(report), _) =>
        val clusters = Paths.get(m.getOrElse("clusters", sys.error("--clusters required")))
        conflictParts(Paths.get(report), clusters).foreach(println)
      case (None, Some(a)) =>
        val b = Paths.get(m.getOrElse("compare-b", sys.error("--compare-b required")))
        val (lines, same) = compareDecisions(Paths.get(a), b)
        lines.foreach(println)
        if !same then sys.exit(1)
      case _ => decisions(m)

  /** A decision record as canonical JSON with `decidedAt` and `provenance` removed (keys sorted).
    * Every other field, including the decision ID, features, reasons, rules, and run ID, is kept.
    */
  def canonical(line: String): String =
    def sorted(v: ujson.Value): ujson.Value = v match
      case o: ujson.Obj => ujson.Obj.from(o.value.toSeq.sortBy(_._1).map((k, x) => k -> sorted(x)))
      case a: ujson.Arr => ujson.Arr.from(a.value.map(sorted))
      case x => x
    val o = ujson.read(line).obj
    o.remove("decidedAt")
    o.remove("provenance")
    ujson.write(sorted(o))

  /** An order-independent digest of a multiset of lines: the count and the sum, modulo 2^256, of
    * the lines' SHA-256 values (as unsigned integers), in hex.
    */
  final class MultisetDigest:
    private val Mod = BigInt(1) << 256
    private var sum = BigInt(0)
    var count = 0L
    def add(s: String): Unit =
      val h = java.security.MessageDigest.getInstance("SHA-256").digest(s.getBytes("UTF-8"))
      sum = (sum + BigInt(1, h)) % Mod
      count += 1
    def hex: String = s"$count:${sum.toString(16)}"

  /** Compares the four decision sets of two run directories (`<run>/decisions/<set>/`), streaming:
    * per set, the multiset digest of the raw lines and of the canonical records (without
    * `decidedAt` and `provenance`). Returns report lines and whether every set's canonical records
    * match.
    *
    * A set is compared only when its directory exists on both sides and at least one side holds a
    * record. Otherwise it is reported as `MISSING` (a directory is absent) or `EMPTY` (no record on
    * either side), and the verdict is `INCOMPLETE`, never `UNCHANGED`: two runs without decisions
    * are not evidence that decisions are unchanged.
    */
  def compareDecisions(a: Path, b: Path): (Seq[String], Boolean) =
    def dirOf(run: Path, set: String): Path = run.resolve("decisions").resolve(set)
    def digests(run: Path, set: String): (MultisetDigest, MultisetDigest) =
      val raw = MultisetDigest()
      val canon = MultisetDigest()
      val dir = dirOf(run, set)
      if Files.isDirectory(dir) then
        val walk = Files.list(dir)
        val parts =
          try
            walk.iterator.asScala.filter(_.toString.endsWith(".jsonl.gz")).toSeq.sortBy(_.toString)
          finally walk.close()
        parts.foreach(f =>
          JsonLines.foreachLine(f) { (l, _) =>
            raw.add(l)
            canon.add(canonical(l))
          }
        )
      (raw, canon)
    var changed = false
    val incomplete = mutable.ArrayBuffer.empty[String]
    val lines = Seq("accepted", "rejected", "unresolved", "conflict").map { set =>
      val (hasA, hasB) = (Files.isDirectory(dirOf(a, set)), Files.isDirectory(dirOf(b, set)))
      if !hasA || !hasB then
        incomplete += set
        val where = if !hasA && !hasB then "both runs" else if !hasA then "run a" else "run b"
        s"$set: MISSING (decisions/$set absent in $where); not compared"
      else
        val (ra, ca) = digests(a, set)
        val (rb, cb) = digests(b, set)
        if ra.count == 0L && rb.count == 0L then
          incomplete += set
          s"$set: EMPTY (0 records in both runs); not compared"
        else
          val rawSame = ra.hex == rb.hex
          val canonSame = ca.hex == cb.hex
          if !canonSame then changed = true
          s"$set: records ${ra.count} vs ${rb.count}; raw-lines multiset ${
              if rawSame then "equal"
              else "DIFFER"
            } (${ra.hex} vs ${rb.hex}); canonical multiset ${
              if canonSame then "equal"
              else "DIFFER"
            } (${ca.hex} vs ${cb.hex})"
    }
    val verdict =
      if changed then "CHANGED"
      else if incomplete.nonEmpty then
        s"INCOMPLETE (missing or empty: ${incomplete.mkString(", ")})"
      else "UNCHANGED"
    (lines :+ s"[compare] decision sets $verdict", !changed && incomplete.isEmpty)

  /** The parts of a blocking conflict group: members without a conflicting claim first (the
    * core), then one part per distinct claim signature, in signature order.
    */
  def partsOf(c: ConflictRecord): Seq[Seq[String]] =
    val sig: Map[String, Seq[(String, String)]] =
      c.conflictingClaims
        .groupBy(_.recordId)
        .view
        .mapValues(cs => cs.map(x => x.identifierType -> x.identifierValue).distinct.sorted)
        .toMap
    val ids = c.members.map(_.recordId).distinct
    val core = ids.filterNot(sig.contains)
    (if core.nonEmpty then Seq(core) else Nil) ++
      ids.filter(sig.contains).groupBy(sig).toSeq.sortBy(_._1.toString).map(_._2)

  /** One report line per part of every blocking group, then one verdict line per group. */
  def conflictParts(report: Path, clustersFile: Path): Seq[String] =
    val groups = mutable.ArrayBuffer.empty[ConflictRecord]
    JsonLines.foreachLine(report) { (line, _) =>
      val c = upickle.default.read[ConflictRecord](line)
      if c.blocking then groups += c
    }
    val wanted = groups.flatMap(_.members.map(_.recordId)).toSet
    val clusterOf = mutable.HashMap.empty[String, String]
    JsonLines.foreachLine(clustersFile) { (line, n) =>
      if n > 1 then
        val cells = line.split("\t", -1)
        // researcher-clusters: cluster_id, cluster_size, mention_id, ...; work: ..., work_id, ...
        if cells.length > 2 && wanted(cells(2)) then clusterOf(cells(2)) = cells(0)
    }
    val out = mutable.ArrayBuffer.empty[String]
    var merged = 0
    groups.foreach { c =>
      val parts = partsOf(c)
      val clustersByPart = parts.map(_.map(id => clusterOf.getOrElse(id, "(absent)")).toSet)
      parts.zipWithIndex.foreach { (p, i) =>
        out += s"group ${c.identifierType}:${c.identifierValue} part $i${
            if i == 0 then " (head)"
            else ""
          } size ${p.size} rep ${p.min} clusters ${clustersByPart(i).toSeq.sorted.mkString(",")}"
      }
      val shared = for
        i <- parts.indices
        j <- (i + 1) until parts.size
        if clustersByPart(i).exists(clustersByPart(j))
      yield (i, j)
      shared.foreach { (i, j) =>
        merged += 1
        val kind = if i == 0 then "head-part" else "non-head-parts"
        out += s"MERGED ($kind) group ${c.identifierValue}: part $i and part $j share cluster(s) ${clustersByPart(i).intersect(clustersByPart(j)).toSeq.sorted.mkString(",")}"
      }
    }
    out += s"[inspect] ${groups.size} blocking conflict groups; $merged part pairs share a cluster"
    out.toSeq

  private def decisions(m: Map[String, String]): Unit =
    val root = Paths.get(m.getOrElse("file", sys.error("--file required")))
    val files =
      if Files.isDirectory(root) then
        val walk = Files.walk(root)
        try walk.iterator.asScala.filter(_.toString.endsWith(".jsonl.gz")).toSeq.sortBy(_.toString)
        finally walk.close()
      else Seq(root)
    val n = m.get("n").fold(3)(_.toInt)
    val needles = m.get("grep").toSeq.flatMap(_.split(',')).filter(_.nonEmpty)
    var shown = 0
    var valid = 0L
    var invalid = 0L
    files.foreach { file =>
      JsonLines.foreachLine(file) { (line, _) =>
        Wire.decode[MatchDecision](line) match
          case Right(_) => valid += 1
          case Left(e) =>
            invalid += 1
            if invalid <= 3 then println(s"INVALID: $e")
        if shown < n && needles.forall(line.contains) then
          println(s"${root.relativize(file)}: $line")
          shown += 1
      }
    }
    println(
      s"[inspect] $root (${files.size} files): $valid valid MatchDecision records, $invalid invalid"
    )
