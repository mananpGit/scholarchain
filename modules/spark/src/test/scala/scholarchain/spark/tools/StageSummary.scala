package scholarchain.spark.tools

import java.nio.file.{Files, Paths}
import scala.jdk.CollectionConverters.*

/** Read-only: aggregates a `stage-metrics.tsv` per step (stages, tasks, duration, shuffle read and
  * write, memory spill, disk spill), longest first. Writes nothing. Usage: StageSummary <stage-metrics.tsv> [top N]
  */
object StageSummary:
  def main(args: Array[String]): Unit =
    val lines = Files.readAllLines(Paths.get(args(0))).asScala.toSeq
    val top = args.lift(1).flatMap(_.toIntOption).getOrElse(40)
    val h = lines.head.split("\t").zipWithIndex.toMap
    val rows = lines.tail.map(_.split("\t", -1))
    def l(r: Array[String], c: String) = r(h(c)).toLong
    val agg = rows
      .groupBy(_(h("step")))
      .view
      .mapValues(rs =>
        (
          rs.size,
          rs.map(l(_, "tasks")).sum,
          rs.map(l(_, "durationMs")).sum,
          rs.map(l(_, "shuffleReadBytes")).sum,
          rs.map(l(_, "shuffleWriteBytes")).sum,
          // Memory spill and disk spill are separate figures; they are never added together.
          rs.map(l(_, "memorySpillBytes")).sum,
          rs.map(l(_, "diskSpillBytes")).sum
        )
      )
      .toSeq
      .sortBy(-_._2._3)
    println(s"STAGES total=${rows.size} steps=${agg.size}")
    println(
      f"TOTAL shuffleReadMB=${rows.map(l(_, "shuffleReadBytes")).sum / 1e6}%.1f shuffleWriteMB=${rows.map(l(_, "shuffleWriteBytes")).sum / 1e6}%.1f " +
        f"memorySpillMB=${rows.map(l(_, "memorySpillBytes")).sum / 1e6}%.1f diskSpillMB=${rows.map(l(_, "diskSpillBytes")).sum / 1e6}%.1f"
    )
    agg.take(top).foreach { case (s, (n, t, d, rd, wr, ms, ds)) =>
      println(
        f"STEP ms=$d%d stages=$n%d tasks=$t%d shuffleReadMB=${rd / 1e6}%.1f shuffleWriteMB=${wr / 1e6}%.1f memorySpillMB=${ms / 1e6}%.1f diskSpillMB=${ds / 1e6}%.1f | $s"
      )
    }
