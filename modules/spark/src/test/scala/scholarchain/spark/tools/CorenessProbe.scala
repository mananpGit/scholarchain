package scholarchain.spark.tools

import org.apache.spark.sql.SparkSession
import org.apache.spark.sql.functions.*

/** Read-only: per mode and window of a Round 2 output, nodes of degree 0 and their coreness, and
  * any negative coreness. Writes nothing. Usage: CorenessProbe <round-2 output URI>
  */
object CorenessProbe:
  def main(args: Array[String]): Unit =
    val spark = SparkSession
      .builder()
      .master("local[4]")
      .appName("phase6-coreness-probe")
      .config("spark.ui.enabled", "false")
      .config("spark.driver.host", "127.0.0.1")
      .config("spark.driver.bindAddress", "127.0.0.1")
      .getOrCreate()
    try
      spark.read
        .parquet(s"${args(0)}/tables/researcher_coreness")
        .groupBy("includeProbabilisticMerges", "windowStart", "windowEnd")
        .agg(
          sum(when(col("degree") === 0, 1L).otherwise(0L)).as("degree0"),
          sum(when(col("degree") === 0 && col("coreness") === 0, 1L).otherwise(0L))
            .as("degree0Coreness0"),
          sum(when(col("coreness") < 0, 1L).otherwise(0L)).as("negativeCoreness")
        )
        .orderBy("includeProbabilisticMerges", "windowStart")
        .collect()
        .foreach(r => println(s"CORE ${r.mkString(" ")}"))
    finally spark.stop()
