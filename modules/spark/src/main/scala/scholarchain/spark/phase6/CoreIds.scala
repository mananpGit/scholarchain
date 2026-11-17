package scholarchain.spark.phase6

import org.apache.spark.sql.api.java.{UDF2, UDF5}
import org.apache.spark.sql.expressions.UserDefinedFunction
import org.apache.spark.sql.functions.udf
import org.apache.spark.sql.types.StringType
import scholarchain.core.ids.*
import scholarchain.core.model.{EdgeType, TimeWindow}

/** Spark UDFs that compute edge IDs with core's formulas ([[StableIds]]), so no ID is ever
  * re-derived in Spark. Java UDF interfaces with an explicit return type are used because Scala 3
  * has no TypeTags for the typed Scala `udf`. A malformed endpoint fails the task.
  */
object CoreIds:
  private def fail(e: Any): Nothing = throw IllegalArgumentException(e.toString)

  private def ref(s: String): StableRef = StableRef.parse(s).fold(fail, identity)

  def unwindowed(edgeType: EdgeType, from: String, to: String): String =
    StableIds.edgeId(edgeType, ref(from), ref(to)).fold(fail, _.value)

  private final class Unwindowed(edgeType: EdgeType) extends UDF2[String, String, String]:
    def call(from: String, to: String): String = unwindowed(edgeType, from, to)

  val authoredEdgeId: UserDefinedFunction = udf(Unwindowed(EdgeType.Authored), StringType)
  val publishedInEdgeId: UserDefinedFunction = udf(Unwindowed(EdgeType.PublishedIn), StringType)
  val hasTopicEdgeId: UserDefinedFunction = udf(Unwindowed(EdgeType.HasTopic), StringType)
  val affiliatedWithEdgeId: UserDefinedFunction =
    udf(Unwindowed(EdgeType.AffiliatedWith), StringType)
  val resolvesToEdgeId: UserDefinedFunction = udf(Unwindowed(EdgeType.ResolvesTo), StringType)

  /** Core [[StableIds.graphEdgeId]] with no window and no policy version (the identity of an
    * unwindowed fact). Returns `ERROR: <core error>` instead of failing, so a check can count it.
    */
  def graphEdgeIdNoWindow(edgeType: EdgeType, from: String, to: String): String =
    (for
      f <- StableRef.parse(from)
      t <- StableRef.parse(to)
      id <- StableIds.graphEdgeId(edgeType, f, t, None, None)
    yield id.value).fold(e => s"ERROR: $e", identity)

  private final class NoWindow(edgeType: EdgeType) extends UDF2[String, String, String]:
    def call(from: String, to: String): String =
      if from == null || to == null then "ERROR: null endpoint"
      else graphEdgeIdNoWindow(edgeType, from, to)

  /** UDF of [[graphEdgeIdNoWindow]] for one edge type. */
  def graphEdgeIdNoWindowUdf(edgeType: EdgeType): UserDefinedFunction =
    udf(NoWindow(edgeType), StringType)

  /** `COAUTHORED_WITH` edge ID of a canonical pair in a window under a policy version. Rejects a
    * pair that is not in canonical order.
    */
  def coauthorEdgeId(
      low: String,
      high: String,
      start: Int,
      end: Int,
      policyVersion: String
  ): String =
    val lo = ResearcherId.parse(low).fold(fail, identity)
    val hi = ResearcherId.parse(high).fold(fail, identity)
    (for
      pair <- ResearcherPair.canonical(lo, hi)
      id <- StableIds.coauthorEdgeId(pair, TimeWindow(start, end), policyVersion)
    yield id.value).fold(fail, identity)

  private final class CoauthorId extends UDF5[String, String, Integer, Integer, String, String]:
    def call(low: String, high: String, start: Integer, end: Integer, pv: String): String =
      coauthorEdgeId(low, high, start, end, pv)

  val coauthorEdgeIdUdf: UserDefinedFunction = udf(CoauthorId(), StringType)
