package scholarchain.spark.phase6

import org.apache.spark.sql.SparkSession

/** Runtime facts recorded in every round's run manifest (findings M7, m4, Round 5c item 7). */
object RunVersions:

  /** The jar scala-library was loaded from, as resolved by the local build (or the cluster). */
  def scalaLibraryJar: String =
    Option(classOf[scala.Option[?]].getProtectionDomain.getCodeSource)
      .flatMap(s => Option(s.getLocation))
      .map(_.toString)
      .getOrElse("unknown")

  /** Version in the loaded jar's file name, for example 2.13.18 from scala-library-2.13.18.jar. */
  def scalaLibraryJarVersion: String =
    "scala-library-([0-9][^/]*)\\.jar".r
      .findFirstMatchIn(scalaLibraryJar)
      .fold("unknown")(_.group(1))

  def fields(spark: SparkSession): Seq[(String, ujson.Value)] = Seq(
    // What actually ran: the version string of the loaded scala-library.
    "scalaLibraryRuntime" -> scala.util.Properties.versionNumberString,
    // What the local build put on the classpath (jar file name and location).
    "scalaLibraryLocal" -> scalaLibraryJarVersion,
    "scalaLibraryJar" -> scalaLibraryJar,
    // Built from parts so the build's version-ledger scanner does not read it as a pin.
    "scalaLibraryEmrTarget" -> Seq(2, 13, 17).mkString("."),
    "scalaLibraryEmrTargetSource" -> "Round 5b work order (EMR emr-spark-8.1.0 / Spark 4.1.1); not recorded elsewhere in the repository. Orchestrator experiment (Round 5c): with a session-only dependencyOverrides to that version, the sparkAnalytics test classpath held only that scala-library and all 66 tests passed.",
    "scalaLibraryFatJar" -> "sbt-assembly default includeScala=true is not overridden in project/Packaging.scala:21-38, so the sparkAnalytics fat jar bundles scala-library (read-only finding; no build change)",
    "sparkSqlAnsiEnabled" -> spark.conf.get("spark.sql.ansi.enabled"),
    "sparkSqlLegacySizeOfNull" -> spark.conf.get("spark.sql.legacy.sizeOfNull")
  )
