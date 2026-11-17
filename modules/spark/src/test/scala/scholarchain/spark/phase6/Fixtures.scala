package scholarchain.spark.phase6

import org.apache.spark.sql.types.*
import org.apache.spark.sql.{DataFrame, Row}
import scholarchain.spark.LocalSpark

import scala.jdk.CollectionConverters.*

/** Small hand-checkable fixtures. IDs have core's wire shape (`<prefix>:<32 hex>`). */
object Fixtures:
  def id(prefix: String, n: Int): String = f"$prefix:$n%032x"
  def mnt(n: Int): String = id("mnt", n)
  def work(n: Int): String = id("work", n)
  def res(n: Int): String = id("res", n)

  def df(schema: StructType, rows: Seq[Any]*): DataFrame =
    LocalSpark.session.createDataFrame(rows.map(r => Row.fromSeq(r)).asJava, schema)

  def schema(fields: (String, DataType)*): StructType =
    StructType(fields.map((n, t) => StructField(n, t, nullable = true)))

  def rows(d: DataFrame): List[Row] = d.collectAsList().asScala.toList
