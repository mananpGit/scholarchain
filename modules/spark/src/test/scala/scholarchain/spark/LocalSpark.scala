package scholarchain.spark

import org.apache.spark.sql.SparkSession

import java.nio.file.{Files, Path}

/** One local SparkSession per test JVM, with small fixed settings so results are deterministic. */
object LocalSpark:
  lazy val session: SparkSession =
    SparkSession
      .builder()
      .master("local[2]")
      .appName("scholarchain-spark-tests")
      .config("spark.sql.shuffle.partitions", "4")
      .config("spark.default.parallelism", "4")
      .config("spark.ui.enabled", "false")
      .config("spark.sql.session.timeZone", "UTC")
      .config("spark.driver.host", "127.0.0.1")
      .config("spark.driver.bindAddress", "127.0.0.1")
      .getOrCreate()

  def tempDir(prefix: String): Path = Files.createTempDirectory(prefix)
