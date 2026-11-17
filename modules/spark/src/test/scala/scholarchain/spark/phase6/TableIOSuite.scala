package scholarchain.spark.phase6

import org.apache.spark.sql.functions.lit
import org.apache.spark.sql.types.{IntegerType, StringType}
import scholarchain.spark.LocalSpark
import scholarchain.spark.phase6.Fixtures.*

class TableIOSuite extends munit.FunSuite:

  private val s = schema("mentionId" -> StringType, "position" -> IntegerType)

  test("an empty partitioned table writes and reads back with zero rows and its schema") {
    val empty = df(s).withColumn("includeProbabilisticMerges", lit(false))
    val uri = LocalSpark.tempDir("tableio-empty").resolve("t").toUri.toString
    val back =
      TableIO.writeAndReadBack(LocalSpark.session, empty, uri, Seq("includeProbabilisticMerges"))
    assertEquals(back.count(), 0L)
    assertEquals(back.columns.toSeq, Seq("mentionId", "position", "includeProbabilisticMerges"))
  }

  test("a non-empty partitioned table round-trips") {
    val one = df(s, Seq(mnt(1), 3)).withColumn("includeProbabilisticMerges", lit(true))
    val uri = LocalSpark.tempDir("tableio-one").resolve("t").toUri.toString
    val back =
      TableIO.writeAndReadBack(LocalSpark.session, one, uri, Seq("includeProbabilisticMerges"))
    assertEquals(
      rows(back).map(r => (r.getString(0), r.getInt(1), r.getBoolean(2))),
      List((mnt(1), 3, true))
    )
  }
