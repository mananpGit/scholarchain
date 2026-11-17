package scholarchain.spark.phase6

import org.apache.spark.rdd.RDD
import org.apache.spark.sql.types.*
import org.apache.spark.sql.{DataFrame, Row, SparkSession}
import org.apache.spark.storage.StorageLevel
import scholarchain.core.CoreError

/** Decodes JSON-lines records through core's codec ([[scholarchain.core.wire.Wire.decode]]), which
  * runs envelope, structural, and contract validation on every record, and projects each valid
  * record onto an explicit Spark schema. Nothing is inferred and nothing is dropped silently:
  * every line that fails to decode is returned in `errors` with the core error text.
  *
  * `decode` and `project` must be lambdas that capture nothing but static paths, so Spark can ship
  * them to executors.
  */
object Decode:
  final case class Decoded(rows: DataFrame, errors: DataFrame)

  val ErrorSchema: StructType = StructType(
    Seq(
      StructField("table", StringType, nullable = false),
      StructField("error", StringType, nullable = false),
      StructField("line", StringType, nullable = false)
    )
  )

  /** Reads every file under `uri` whose name matches `glob` (text, gzip by extension). */
  def lines(spark: SparkSession, uri: String, glob: String): RDD[String] =
    InputLedger.note(uri, InputKind.Lines(glob))
    spark.read
      .option("pathGlobFilter", glob)
      .option("recursiveFileLookup", "false")
      .text(uri)
      .rdd
      .map(_.getString(0))

  def apply[A](
      spark: SparkSession,
      table: String,
      input: RDD[String],
      schema: StructType,
      decode: String => Either[List[CoreError], A],
      project: A => Row
  ): Decoded =
    val tagged: RDD[Either[Row, Row]] = input.map { line =>
      decode(line) match
        case Right(a) => Right(project(a))
        case Left(errors) =>
          Left(Row(table, errors.map(_.toString).mkString("; ").take(2000), line.take(2000)))
    }
    // Decoding recomputes stable IDs (SHA-256), so it runs once and both outputs read the cache.
    tagged.setName(s"decoded-$table").persist(StorageLevel.MEMORY_AND_DISK)
    Decoded(
      spark.createDataFrame(tagged.flatMap(_.toOption), schema),
      spark.createDataFrame(tagged.flatMap(_.left.toOption), ErrorSchema)
    )
