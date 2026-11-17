package scholarchain.spark.phase6

/** Checks that cannot fail on the data of a run into a fresh output folder, because the code
  * builds the checked property directly (review findings M6, R1). They still run and still fail
  * the run if they ever report a violation, but they are reported as construction guards, apart
  * from the hard and soft invariants, so a PASS is never read as evidence about the data.
  *
  * Fresh-folder dependency: several guards run on tables that `TableIO.writeAndReadBack` re-reads
  * from the whole output directory. With dynamic partition overwrite, partitions left in a reused
  * folder by an earlier run (another mode, window or role) are read back too, and these guards
  * could then fail. Every Phase 6 run of record writes into a new folder.
  */
object ConstructionGuards:
  private val FreshFolder =
    "on a fresh output folder; it reads the table back from the whole output directory (TableIO.writeAndReadBack), so stale partitions left by an earlier run in a reused folder could make it fail"

  /** (invariant name, scope predicate, why it cannot fail). */
  private val Guards: Seq[(String, String => Boolean, String)] = Seq(
    (
      "no-possible-same-table-exported",
      _ => true,
      "counts export table names in a fixed list that does not contain possible_same; it cannot fail"
    ),
    (
      "export-edge-is-coauthor-edge",
      _.endsWith("/coauthor_edge"),
      s"the exported coauthor_edge is the input coauthor_edge plus columns, so it cannot fail $FreshFolder"
    ),
    (
      "no-possible-same-edge",
      _.endsWith("/coauthor_edge"),
      s"a subset of export-edge-is-coauthor-edge on the same rows; it cannot fail $FreshFolder"
    ),
    (
      "export-role-matches-mode",
      _ => true,
      s"each role is written from rows filtered to that role's mode, with exportRole derived from the mode; it cannot fail $FreshFolder"
    ),
    (
      "baseline-not-a-peer-window",
      _ => true,
      "Round4Config.parse already refuses these windows, so a running job always passes"
    ),
    (
      "peer-comparison-excludes-baseline",
      _ => true,
      s"comparison rows are built only from Round4Config.peerPairs of the comparable windows; it cannot fail $FreshFolder"
    ),
    (
      "peer-comparison-windows-are-comparable",
      _ => true,
      s"comparison rows are built only from Round4Config.peerPairs of the comparable windows; it cannot fail $FreshFolder"
    ),
    (
      "flagged-rows-kept",
      _ => true,
      "Round 2: the flags are added as columns to the same rows (CollaborationStats.flagCoreContract maps each row to one row), and the check compares the in-memory flagged frame's row count with the node count; no row is filtered"
    ),
    (
      "degree-equals-distinct-coauthors",
      _ => true,
      "Round 2: both sides are computed from the same edge rows"
    ),
    (
      "coauthor-canonical-order",
      _ => true,
      "Round 1: pairs are stored with least/greatest of the two IDs"
    ),
    (
      "path-hop-not-possible-same-only",
      _ => true,
      "Round 3: a subset of path-hop-is-coauthor-edge (same null-edge rows, further filtered)"
    ),
    (
      "summary-number-has-source",
      _ => true,
      "Summaries.Words refuses digits, and Value and Counted parts are fact values. The Computed parts (the path-summary outcome and hop text, SummaryTables.path) are built from the same pair and hop columns as the path facts and hop facts. So the check can fail only if that code builds the hop text from a column that is not also a fact: it tests code consistency, not the data"
    )
  )

  def isGuard(name: String, scope: String): Boolean =
    Guards.exists((n, p, _) => n == name && p(scope))

  def reason(name: String): String =
    Guards.find(_._1 == name).map(_._3).getOrElse("")

  /** Names of all construction guards (for the schema doc and tests). */
  def names: Seq[String] = Guards.map(_._1).distinct
