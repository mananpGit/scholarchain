package scholarchain.spark.phase6

import org.apache.spark.sql.functions.*
import org.apache.spark.sql.types.{ArrayType, IntegerType}
import org.apache.spark.sql.{Column, DataFrame}

/** Job 8: k-core number (coreness) of every node of an undirected simple graph.
  *
  * Algorithm: distributed h-index iteration (Lu et al. 2016; Montresor, De Pellegrini and Miorandi
  * 2013). Every node starts at its degree; each iteration it becomes
  * `min(own value, h-index of its neighbours' values)`, where the h-index of a list is the largest
  * h such that at least h values are >= h. Values never increase, and the fixed point is exactly
  * the coreness: the largest k such that the node is in a subgraph in which every node has degree
  * >= k. An isolated node has coreness 0.
  *
  * Why coreness rather than degree: degree counts neighbours, coreness counts neighbours that are
  * themselves well connected. A star centre has high degree but coreness 1; a member of a clique
  * of size k + 1 has coreness k. Edge weights are not used (an edge is one coauthor relation in the
  * window).
  */
object KCore:
  final case class Result(
      coreness: DataFrame,
      iterations: Int,
      converged: Boolean,
      changes: Seq[Long]
  )

  /** h-index of an array of non-negative integers. A missing array (no neighbours) is treated as
    * empty and gives 0, independent of ANSI mode: with ANSI off, `size(null)` is -1 (legacy
    * `sizeOfNull`), which made an isolated node's coreness -1 (review finding M7).
    */
  def hIndex(values: Column): Column =
    val sorted = sort_array(coalesce(values, array().cast(ArrayType(IntegerType))), asc = false)
    when(size(sorted) === 0, lit(0)).otherwise(
      size(filter(zip_with(sequence(lit(1), size(sorted)), sorted, (i, x) => x >= i), b => b))
    )

  /** `nodes`: id. `edges`: src, dst (undirected, one row per pair, no self loops). Output: id,
    * degree, coreness.
    */
  def run(
      nodes: DataFrame,
      edges: DataFrame,
      maxIterations: Int,
      checkpointEvery: Int,
      log: (Int, Long) => Unit = (_, _) => ()
  ): Result =
    val directed = GraphIteration.directed(edges)
    val degree = directed.groupBy(col("a").as("id")).agg(count(lit(1)).cast("int").as("degree"))
    val initial = nodes
      .select("id")
      .join(degree, Seq("id"), "left")
      .select(
        col("id"),
        coalesce(col("degree"), lit(0)).as("degree"),
        coalesce(col("degree"), lit(0)).as("core")
      )
    val step: DataFrame => DataFrame = est =>
      val neighbours = directed
        .join(est.select(col("id").as("b"), col("core").as("neighbourCore")), "b")
        .groupBy(col("a").as("id"))
        .agg(collect_list(col("neighbourCore")).as("neighbourCores"))
      est
        .join(neighbours, Seq("id"), "left")
        .withColumn("h", hIndex(col("neighbourCores")))
        .select(
          col("id"),
          col("degree"),
          least(col("core"), col("h")).as("core"),
          (col("h") < col("core")).as("changed")
        )
    val r = GraphIteration.run(initial, step, maxIterations, checkpointEvery, log)
    Result(
      r.state.withColumnRenamed("core", "coreness"),
      r.iterations,
      r.converged,
      r.changesPerIteration
    )

  /** Nodes that break the k-core fixed point: coreness below 0 or null, coreness above degree, or
    * fewer than `coreness` neighbours with coreness >= it. Must be empty. `cores`: id, degree,
    * coreness.
    */
  def violations(cores: DataFrame, edges: DataFrame): DataFrame =
    val directed = GraphIteration.directed(edges)
    val support = directed
      .join(cores.select(col("id").as("a"), col("coreness").as("own")), "a")
      .join(cores.select(col("id").as("b"), col("coreness").as("other")), "b")
      .where(col("other") >= col("own"))
      .groupBy(col("a").as("id"))
      .agg(count(lit(1)).as("support"))
    cores
      .join(support, Seq("id"), "left")
      .where(
        col("coreness").isNull || col("coreness") < 0 || col("coreness") > col("degree") ||
          coalesce(col("support"), lit(0L)) < col("coreness")
      )
