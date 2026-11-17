package scholarchain.spark.phase6

import org.apache.spark.sql.DataFrame
import org.apache.spark.sql.expressions.Window
import org.apache.spark.sql.functions.*

/** Job 6: collaboration communities by deterministic, synchronous, weighted label propagation.
  *
  * Every researcher starts with its own ID as label. In each iteration every node counts votes:
  * one vote for its own current label of weight `selfWeight` x its largest incident edge weight,
  * and, for each coauthor edge, the
  * neighbour's current label with the edge weight (joint publications in the window). It takes the
  * label with the highest total; ties go to the smallest label (`String` order). All nodes update
  * at once (synchronous). The run stops when no label changes or at `maxIterations`.
  *
  * Labels only travel along edges, so a community never leaves its connected component; the
  * community ID is the winning label, a researcher ID inside the community.
  *
  * Limitations: label propagation optimises nothing global (it is not modularity), and results
  * depend on the update rule. The usual non-determinism (random order, random tie-breaks) is
  * removed by synchronous updates and the smallest-label tie-break, so reruns are identical; the
  * price is a bias towards small IDs on ties. Synchronous updates can oscillate (two labels
  * swapping, typical on bipartite-like structures); the self vote damps this, and if the cap is
  * reached the last state is kept and the run is reported as not converged. Resolution is fixed by
  * the method: it tends to find dense groups and may merge loosely joined groups or split long
  * chains; there is no resolution parameter. One label may in rare cases cover two
  * non-adjacent groups of the same component.
  */
object Communities:
  final case class Result(
      communities: DataFrame,
      iterations: Int,
      converged: Boolean,
      changes: Seq[Long]
  )

  /** `nodes`: id. `edges`: src, dst, weight (undirected, one row per pair). Output: id,
    * communityId, communitySize.
    */
  def run(
      nodes: DataFrame,
      edges: DataFrame,
      selfWeight: Double,
      maxIterations: Int,
      checkpointEvery: Int,
      log: (Int, Long) => Unit = (_, _) => ()
  ): Result =
    val directed = edges
      .select(col("src").as("a"), col("dst").as("b"), col("weight"))
      .unionByName(edges.select(col("dst").as("a"), col("src").as("b"), col("weight")))
    // The self vote is `selfWeight` times the node's largest incident edge weight, so no single
    // neighbour can outvote a node's own label. With a fixed self vote below the edge weights, two
    // nodes joined by a heavy edge swap labels forever under synchronous updates (Round 3 full run
    // 1: 5,741 nodes oscillating from iteration 17).
    val selfVote = directed
      .groupBy(col("a").as("id"))
      .agg((max(col("weight")) * lit(selfWeight)).as("selfVote"))
    val step: DataFrame => DataFrame = state =>
      val votes = directed
        .join(state.select(col("id").as("a"), col("label")), "a")
        .select(col("b").as("id"), col("label"), col("weight"))
        .unionByName(state.select(col("id"), col("label"), col("selfVote").as("weight")))
      val best = votes
        .groupBy("id", "label")
        .agg(sum(col("weight")).as("score"))
        .withColumn(
          "rank",
          row_number().over(Window.partitionBy("id").orderBy(col("score").desc, col("label").asc))
        )
        .where(col("rank") === 1)
        .select(col("id"), col("label").as("newLabel"))
      state
        .join(best, Seq("id"))
        .select(
          col("id"),
          col("newLabel").as("label"),
          col("selfVote"),
          (col("newLabel") =!= col("label")).as("changed")
        )
    val r = GraphIteration.run(
      nodes
        .select(col("id"), col("id").as("label"))
        .join(selfVote, Seq("id"), "left")
        .withColumn("selfVote", coalesce(col("selfVote"), lit(selfWeight))),
      step,
      maxIterations,
      checkpointEvery,
      log
    )
    val out = r.state
      .drop("selfVote")
      .withColumnRenamed("label", "communityId")
      .withColumn("communitySize", count(lit(1)).over(Window.partitionBy("communityId")))
    Result(out, r.iterations, r.converged, r.changesPerIteration)
