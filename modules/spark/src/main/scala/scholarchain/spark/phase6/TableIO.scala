package scholarchain.spark.phase6

import org.apache.spark.sql.{DataFrame, SparkSession}

/** Parquet table output. */
object TableIO:

  /** Writes `df` to `uri` (overwriting the partitions it holds, under dynamic partition overwrite)
    * and reads it back with the written schema. The schema is given explicitly because an empty
    * partitioned table has no Parquet file to infer one from (Round 1 full run 1 failed on this).
    */
  def writeAndReadBack(
      spark: SparkSession,
      df: DataFrame,
      uri: String,
      partitionCols: Seq[String]
  ): DataFrame =
    df.write.mode("overwrite").partitionBy(partitionCols*).parquet(uri)
    spark.read.schema(df.schema).parquet(uri)
