package scholarchain.spark.tools

import org.apache.spark.sql.SparkSession

/** Read-only: prints the Parquet footer schema of each `<base>/tables/<table>` given as
  * `<base>::<table>` arguments. Writes nothing. Used to write the explicit Round 4 read schemas.
  */
object SchemaInspect:
  def main(args: Array[String]): Unit =
    val spark = SparkSession
      .builder()
      .master("local[2]")
      .appName("phase6-schema-inspect")
      .config("spark.ui.enabled", "false")
      .config("spark.driver.host", "127.0.0.1")
      .config("spark.driver.bindAddress", "127.0.0.1")
      .getOrCreate()
    try
      args.foreach { a =>
        val Array(base, table) = a.split("::", 2)
        val s = spark.read.parquet(s"$base/tables/$table").schema
        println(
          s"SCHEMA $table ${s.fields.map(f => s"${f.name}:${f.dataType.simpleString}").mkString(", ")}"
        )
      }
    finally spark.stop()
