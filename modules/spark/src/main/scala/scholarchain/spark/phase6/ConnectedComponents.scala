package scholarchain.spark.phase6

import org.apache.spark.sql.functions.*
import org.apache.spark.sql.DataFrame

/** Job 4: connected components of an undirected graph by minimum-label propagation.
  *
  * Every node starts with its own ID as label; each iteration a node takes the smallest label among
  * itself and its neighbours. It converges when no label changes; the number of iterations is at
  * most the largest component's diameter plus one. At the fixed point every node carries the
  * smallest node ID of its component.
  *
  * Component ID rule: `componentId` = the smallest researcher ID (`String` order, which for ASCII
  * `res:<hex>` IDs is byte order) in the component. It depends only on component membership, not
  * on partitioning, input order, or iteration count, so reruns give the same IDs, and a component
  * keeps its ID across runs as long as its smallest member stays in it.
  */
object ConnectedComponents:
  final case class Result(
      components: DataFrame,
      iterations: Int,
      converged: Boolean,
      changes: Seq[Long]
  )

  /** `nodes`: id. `edges`: src, dst (undirected, one row per pair). Output: id, componentId,
    * componentSize.
    */
  def run(
      nodes: DataFrame,
      edges: DataFrame,
      maxIterations: Int,
      checkpointEvery: Int,
      log: (Int, Long) => Unit = (_, _) => ()
  ): Result =
    val directed = GraphIteration.directed(edges)
    val step: DataFrame => DataFrame = labels =>
      val candidates = directed
        .join(labels.select(col("id").as("a"), col("label").as("neighbourLabel")), "a")
        .groupBy(col("b").as("id"))
        .agg(min(col("neighbourLabel")).as("candidate"))
      labels
        .join(candidates, Seq("id"), "left")
        .select(
          col("id"),
          least(col("label"), coalesce(col("candidate"), col("label"))).as("label"),
          coalesce(col("candidate") < col("label"), lit(false)).as("changed")
        )
    val r = GraphIteration.run(
      nodes.select(col("id"), col("id").as("label")),
      step,
      maxIterations,
      checkpointEvery,
      log
    )
    val withSize = r.state
      .withColumnRenamed("label", "componentId")
      .withColumn(
        "componentSize",
        count(lit(1)).over(org.apache.spark.sql.expressions.Window.partitionBy("componentId"))
      )
    Result(withSize, r.iterations, r.converged, r.changesPerIteration)
