package scholarchain.spark.tools

import scholarchain.spark.LocalSpark

/** Read-only: prints the SQL settings the test SparkSession runs with (to confirm that a
  * `-Dspark.sql.ansi.enabled=...` Test javaOption reaches it). Writes nothing.
  */
object AnsiProbe:
  def main(args: Array[String]): Unit =
    val s = LocalSpark.session
    try
      println(s"ANSI spark.sql.ansi.enabled=${s.conf.get("spark.sql.ansi.enabled")}")
      println(s"ANSI spark.sql.legacy.sizeOfNull=${s.conf.get("spark.sql.legacy.sizeOfNull")}")
      println(s"ANSI size(null)=${s.sql("select size(cast(null as array<int>))").head().get(0)}")
    finally s.stop()
