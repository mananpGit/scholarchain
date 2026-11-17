package scholarchain.spark.phase6

import org.apache.spark.sql.DataFrame
import org.apache.spark.sql.functions.*

/** Shared driver loop for the iterative graph jobs (components, coreness). Each iteration builds
  * the next state from the previous one. The lineage is cut every iteration (local checkpoint),
  * and every `checkpointEvery` iterations the state is reliably checkpointed to the SparkContext
  * checkpoint directory, which must be set. Convergence = an iteration that changes no node. Only
  * counts reach the driver.
  */
object GraphIteration:
  final case class Result(
      state: DataFrame,
      iterations: Int,
      converged: Boolean,
      changesPerIteration: Seq[Long]
  )

  /** `step(state)` gets the state without its `changed` column and must return the next state
    * with a boolean column `changed`. The returned state has no `changed` column.
    */
  def run(
      initial: DataFrame,
      step: DataFrame => DataFrame,
      maxIterations: Int,
      checkpointEvery: Int,
      log: (Int, Long) => Unit
  ): Result =
    // Every state is truncated: a local checkpoint (executor storage) each iteration, so a state
    // never depends on an earlier cache, and a reliable checkpoint every `checkpointEvery`.
    var state = truncate(initial.withColumn("changed", lit(false)).localCheckpoint(eager = true))
    var it = 0
    var changed = -1L
    val history = Seq.newBuilder[Long]
    while changed != 0 && it < maxIterations do
      it += 1
      val next0 = step(state.drop("changed"))
      state = truncate(
        if checkpointEvery > 0 && it % checkpointEvery == 0 then next0.checkpoint(eager = true)
        else next0.localCheckpoint(eager = true)
      )
      changed = state.where(col("changed")).count()
      history += changed
      log(it, changed)
    Result(state.drop("changed"), it, changed == 0, history.result())

  /** Re-wraps a checkpointed DataFrame so that it no longer carries its origin plan's size
    * statistics. A checkpoint keeps those statistics, and Spark's size-only estimate of a join is
    * the product of its children's sizes, so across iterations the estimate squares itself until
    * `BigInteger` overflows (Round 3 full run 1, label propagation iteration 26). The data and the
    * lineage cut are unchanged.
    */
  def truncate(checkpointed: DataFrame): DataFrame =
    checkpointed.sparkSession.createDataFrame(checkpointed.rdd, checkpointed.schema)

  /** Both orientations of undirected `edges` (`src`, `dst`): columns `a`, `b`. */
  def directed(edges: DataFrame): DataFrame =
    edges
      .select(col("src").as("a"), col("dst").as("b"))
      .unionByName(edges.select(col("dst").as("a"), col("src").as("b")))
