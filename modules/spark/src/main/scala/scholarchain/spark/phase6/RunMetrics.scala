package scholarchain.spark.phase6

import org.apache.spark.scheduler.{
  SparkListener,
  SparkListenerJobStart,
  SparkListenerStageCompleted
}
import org.apache.spark.sql.execution.QueryExecution
import org.apache.spark.sql.util.QueryExecutionListener

import java.util.concurrent.{ConcurrentHashMap, ConcurrentLinkedQueue}
import scala.jdk.CollectionConverters.*

/** Per-stage task metrics (input, shuffle read and write, spill, duration), labelled with the job
  * description set by the runner for each step.
  */
final class StageMetricsListener extends SparkListener:
  private val descriptionByStage = ConcurrentHashMap[Int, String]()
  private val rows = ConcurrentLinkedQueue[StageMetricsListener.Stage]()

  override def onJobStart(e: SparkListenerJobStart): Unit =
    val d = Option(e.properties)
      .flatMap(p => Option(p.getProperty("spark.job.description")))
      .getOrElse("")
    e.stageIds.foreach(id => descriptionByStage.put(id, d))

  override def onStageCompleted(e: SparkListenerStageCompleted): Unit =
    val i = e.stageInfo
    val m = i.taskMetrics
    val duration = for
      s <- i.submissionTime
      c <- i.completionTime
    yield c - s
    rows.add(
      StageMetricsListener.Stage(
        i.stageId,
        i.attemptNumber(),
        descriptionByStage.getOrDefault(i.stageId, ""),
        i.name,
        i.numTasks,
        duration.getOrElse(-1L),
        i.failureReason.isEmpty,
        m.inputMetrics.bytesRead,
        m.inputMetrics.recordsRead,
        m.shuffleReadMetrics.totalBytesRead,
        m.shuffleReadMetrics.recordsRead,
        m.shuffleWriteMetrics.bytesWritten,
        m.shuffleWriteMetrics.recordsWritten,
        m.outputMetrics.bytesWritten,
        m.memoryBytesSpilled,
        m.diskBytesSpilled
      )
    )

  def stages: Seq[StageMetricsListener.Stage] =
    rows.asScala.toSeq.sortBy(s => (s.stageId, s.attempt))

object StageMetricsListener:
  final case class Stage(
      stageId: Int,
      attempt: Int,
      step: String,
      name: String,
      tasks: Int,
      durationMs: Long,
      succeeded: Boolean,
      inputBytes: Long,
      inputRecords: Long,
      shuffleReadBytes: Long,
      shuffleReadRecords: Long,
      shuffleWriteBytes: Long,
      shuffleWriteRecords: Long,
      outputBytes: Long,
      memorySpillBytes: Long,
      diskSpillBytes: Long
  )

  val Header: String = Seq(
    "stageId",
    "attempt",
    "step",
    "name",
    "tasks",
    "durationMs",
    "succeeded",
    "inputBytes",
    "inputRecords",
    "shuffleReadBytes",
    "shuffleReadRecords",
    "shuffleWriteBytes",
    "shuffleWriteRecords",
    "outputBytes",
    "memorySpillBytes",
    "diskSpillBytes"
  ).mkString("\t")

  def tsv(s: Stage): String =
    s.productIterator.map(v => v.toString.replace('\t', ' ').replace('\n', ' ')).mkString("\t")

/** Keeps the executed physical plan of every successful action, to report join strategies and
  * exchanges (shuffle boundaries).
  */
final class PlanListener extends QueryExecutionListener:
  private val plans = ConcurrentLinkedQueue[(String, String)]()

  override def onSuccess(funcName: String, qe: QueryExecution, durationNs: Long): Unit =
    val d =
      Option(qe.sparkSession.sparkContext.getLocalProperty("spark.job.description")).getOrElse("")
    plans.add((s"$d [$funcName]", qe.executedPlan.toString))

  override def onFailure(funcName: String, qe: QueryExecution, exception: Exception): Unit = ()

  def all: Seq[(String, String)] = plans.asScala.toSeq

  private val Operators = Seq(
    "SortMergeJoin",
    "BroadcastHashJoin",
    "ShuffledHashJoin",
    "BroadcastNestedLoopJoin",
    "CartesianProduct",
    "Exchange hashpartitioning",
    "Exchange rangepartitioning",
    "Exchange SinglePartition",
    "BroadcastExchange"
  )

  /** Operator occurrence counts over all kept plans. */
  def operatorCounts: Seq[(String, Int)] =
    Operators.map(op =>
      op -> all.map((_, p) => p.split(java.util.regex.Pattern.quote(op), -1).length - 1).sum
    )
