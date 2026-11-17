package scholarchain.spark

import org.apache.spark.sql.Row
import org.apache.spark.sql.functions.*
import org.apache.spark.sql.types.*

import java.nio.charset.StandardCharsets
import java.nio.file.Files
import scala.jdk.CollectionConverters.*

/** Round 1 step 0 spike: Spark 4.1.1 (_2.13 artifacts) under Scala 3 on the local JDK. Reads a
  * small TSV with an explicit schema, groups, writes Parquet, reads it back, and checks equality.
  * No encoders and no spark.implicits.
  */
class SparkSpikeSuite extends munit.FunSuite:

  test("TSV -> groupBy -> Parquet -> read back is lossless") {
    val spark = LocalSpark.session
    val dir = LocalSpark.tempDir("spark-spike")
    val tsv = dir.resolve("in.tsv")
    Files.write(
      tsv,
      Seq("a\t1", "a\t2", "b\t5", "c\t7", "c\t1", "c\t1")
        .mkString("\n")
        .getBytes(StandardCharsets.UTF_8)
    )
    val schema = StructType(
      Seq(
        StructField("k", StringType, nullable = false),
        StructField("v", IntegerType, nullable = false)
      )
    )
    val in = spark.read.option("sep", "\t").schema(schema).csv(tsv.toUri.toString)
    val grouped = in.groupBy(col("k")).agg(sum(col("v")).as("total"), count(lit(1)).as("n"))
    val out = dir.resolve("out.parquet").toUri.toString
    grouped.write.mode("errorifexists").parquet(out)
    val back = spark.read.parquet(out).orderBy(col("k")).collectAsList().asScala.toList
    val expected = List(Row("a", 3L, 2L), Row("b", 5L, 1L), Row("c", 9L, 3L))
    assertEquals(back, expected)
    assertEquals(spark.version, "4.1.1")
    assert(sys.props("java.specification.version") == "17", sys.props("java.version"))
    println(
      s"SPIKE spark=${spark.version} scala=${scala.util.Properties.versionNumberString} " +
        s"java=${sys.props("java.version")} vendor=${sys.props("java.vendor")} " +
        s"cpus=${Runtime.getRuntime.availableProcessors} maxHeapMiB=${Runtime.getRuntime.maxMemory / 1048576}"
    )
  }
