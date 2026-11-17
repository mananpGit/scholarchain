package scholarchain.spark.phase6

import org.apache.spark.sql.DataFrame
import org.apache.spark.sql.functions.*

/** Job 5: shortest paths between selected researchers by distributed multi-source BFS.
  *
  * The graph is only `COAUTHORED_WITH` edges (`coauthor_edge`); possible-same links are never
  * edges. All sources expand together, one hop per iteration: the frontier joins the edge list,
  * unvisited neighbours get distance + 1 and a parent. Equal-length alternatives are resolved
  * deterministically: a node's parent is the smallest researcher ID among its predecessors at the
  * previous level (per source). What this guarantees: the reconstructed path is a shortest path,
  * the same on every run, partitioning and input order, and at every node, walking from the
  * target back to the source, it steps to the smallest-ID predecessor on a shortest path. Read
  * from the target back to the source, it is therefore the lexicographically smallest node
  * sequence among all shortest paths. It is not, in general, the lexicographically smallest
  * shortest path read from the source to the target. Nothing is collected on the driver except
  * counts; no all-pairs computation is done.
  */
object ShortestPaths:
  final case class Bfs(visited: DataFrame, iterations: Int, frontierSizes: Seq[Long])

  /** `edges`: src, dst (undirected). `sources`: source. Output `visited`: source, id, dist,
    * parent (null at the source). Stops when no source reaches a new node or at `maxIterations`.
    */
  def bfs(edges: DataFrame, sources: DataFrame, maxIterations: Int, checkpointEvery: Int): Bfs =
    val directed = GraphIteration.directed(edges)
    var visited = sources
      .select(
        col("source"),
        col("source").as("id"),
        lit(0).as("dist"),
        lit(null).cast("string").as("parent")
      )
      .distinct()
      .localCheckpoint(eager = true)
    visited = GraphIteration.truncate(visited)
    var level = 0
    var added = 1L
    val sizes = Seq.newBuilder[Long]
    while added > 0 && level < maxIterations do
      val frontier = visited.where(col("dist") === level).select(col("source"), col("id").as("a"))
      val next = frontier
        .join(directed, "a")
        .groupBy(col("source"), col("b").as("id"))
        .agg(min(col("a")).as("parent"))
        .join(visited.select("source", "id"), Seq("source", "id"), "left_anti")
        .select(col("source"), col("id"), lit(level + 1).as("dist"), col("parent"))
      val grown = visited.unionByName(next)
      level += 1
      visited = GraphIteration.truncate(
        if checkpointEvery > 0 && level % checkpointEvery == 0 then grown.checkpoint(eager = true)
        else grown.localCheckpoint(eager = true)
      )
      added = visited.where(col("dist") === level).count()
      sizes += added
    Bfs(visited, level, sizes.result())

  /** Reconstructs the path of every pair (`pairId`, `source`, `target`) whose target was reached.
    * Output: pairId, source, target, length, nodes (array, source first). Pairs whose target was
    * not reached are absent.
    */
  def paths(visited: DataFrame, pairs: DataFrame, maxLength: Int): DataFrame =
    var state = pairs
      .join(
        visited.select(col("source"), col("id").as("target"), col("dist").as("length")),
        Seq("source", "target")
      )
      .select(
        col("pairId"),
        col("source"),
        col("target"),
        col("length"),
        col("target").as("current"),
        array(col("target")).as("nodes")
      )
      .localCheckpoint(eager = true)
    state = GraphIteration.truncate(state)
    var i = 0
    while i < maxLength && state.where(col("current") =!= col("source")).count() > 0 do
      i += 1
      state = state
        .join(
          visited.select(col("source"), col("id").as("current"), col("parent")),
          Seq("source", "current"),
          "left"
        )
        .select(
          col("pairId"),
          col("source"),
          col("target"),
          col("length"),
          when(col("current") === col("source"), col("current"))
            .otherwise(col("parent"))
            .as("current"),
          when(col("current") === col("source"), col("nodes"))
            .otherwise(concat(array(col("parent")), col("nodes")))
            .as("nodes")
        )
        .localCheckpoint(eager = true)
      state = GraphIteration.truncate(state)
    state.select("pairId", "source", "target", "length", "nodes")

  /** Hops (from [[hops]]) with their pair in canonical order (lowResearcherId, highResearcherId)
    * and the coauthor `edgeId` of that pair, null when the pair is not in `edges` (src, dst,
    * edgeId; src < dst). A hop with a null edgeId was not taken over a coauthor edge.
    */
  def hopEdgeIds(hops: DataFrame, edges: DataFrame): DataFrame =
    hops
      .withColumn("lowResearcherId", least(col("fromResearcherId"), col("toResearcherId")))
      .withColumn("highResearcherId", greatest(col("fromResearcherId"), col("toResearcherId")))
      .join(
        edges.select(
          col("src").as("lowResearcherId"),
          col("dst").as("highResearcherId"),
          col("edgeId")
        ),
        Seq("lowResearcherId", "highResearcherId"),
        "left"
      )

  /** One row per hop: pairId, hopIndex (0-based), fromResearcherId, toResearcherId. */
  def hops(paths: DataFrame): DataFrame =
    paths
      .where(size(col("nodes")) > 1)
      .select(
        col("pairId"),
        posexplode(
          transform(
            sequence(lit(1), size(col("nodes")) - 1),
            i =>
              struct(
                element_at(col("nodes"), i).as("from"),
                element_at(col("nodes"), i + 1).as("to")
              )
          )
        ).as(Seq("hopIndex", "hop"))
      )
      .select(
        col("pairId"),
        col("hopIndex"),
        col("hop.from").as("fromResearcherId"),
        col("hop.to").as("toResearcherId")
      )

  /** Distance histogram of each source: source, dist, reachable (dist > 0 only). */
  def histogram(visited: DataFrame): DataFrame =
    visited.where(col("dist") > 0).groupBy("source", "dist").agg(count(lit(1)).as("reachable"))

  final case class PathLength(
      averagePathLength: Double,
      standardError: Double,
      effectiveDiameter: Double,
      maxObserved: Int,
      pairs: Long
  )

  /** Estimates from a sampled histogram (collected; at most sources x diameter rows).
    * `averagePathLength` = mean distance over all (sampled source, reachable target) pairs;
    * `standardError` = standard deviation of the per-source means / sqrt(sources);
    * `effectiveDiameter` = interpolated 90th percentile of the distance distribution.
    */
  def estimate(hist: Seq[(String, Int, Long)]): PathLength =
    val total = hist.map(_._3).sum
    val apl = if total == 0 then 0.0 else hist.map((_, d, n) => d.toDouble * n).sum / total
    val perSource = hist
      .groupBy(_._1)
      .values
      .map(h => h.map((_, d, n) => d.toDouble * n).sum / h.map(_._3).sum)
      .toSeq
    val k = perSource.size
    val se =
      if k < 2 then 0.0
      else
        val mean = perSource.sum / k
        math.sqrt(perSource.map(x => (x - mean) * (x - mean)).sum / (k - 1)) / math.sqrt(k.toDouble)
    val byDist = hist.groupBy(_._2).view.mapValues(_.map(_._3).sum).toSeq.sortBy(_._1)
    var cum = 0.0
    var prevF = 0.0
    var prevD = 0
    var ed = 0.0
    var found = false
    byDist.foreach { (d, n) =>
      cum += n
      val f = cum / total
      if !found && f >= 0.9 then
        ed = prevD + (0.9 - prevF) / (f - prevF) * (d - prevD)
        found = true
      prevF = f
      prevD = d
    }
    PathLength(apl, se, ed, byDist.lastOption.map(_._1).getOrElse(0), total)
