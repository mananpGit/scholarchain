package scholarchain.spark.phase6

import org.apache.spark.sql.DataFrame
import org.apache.spark.sql.functions.*

/** Job 7: bridge measures from community membership (exact, no sampling).
  *
  * For researcher i with degree k_i (coauthor edges in the window) and k_is edges to community s:
  *   - `participationCoefficient` P_i = 1 - sum over s of (k_is / k_i)^2 (Guimera and Amaral
  *     2005), in [0, 1): 0 when every neighbour is in one community, closer to 1 the more evenly
  *     the neighbours spread over many communities. 0 for an isolated researcher.
  *   - `crossCommunityDegree` = edges to communities other than i's own.
  *   - `distinctNeighbourCommunities` = communities among i's neighbours;
  *     `distinctOtherCommunities` = those other than i's own (the communities i connects to
  *     directly).
  * Unweighted. Limitation: the measures inherit every limitation of the community method, and a
  * researcher with degree 1 or 2 can reach a high coefficient, so selection uses a minimum degree.
  */
object Bridges:

  /** `members`: id, communityId. `edges`: src, dst (undirected, one row per pair). Output per
    * member: id, communityId, degree, crossCommunityDegree, distinctNeighbourCommunities,
    * distinctOtherCommunities, participationCoefficient.
    */
  def measures(members: DataFrame, edges: DataFrame): DataFrame =
    val directed = GraphIteration.directed(edges)
    val perCommunity = directed
      .join(members.select(col("id").as("b"), col("communityId").as("neighbourCommunity")), "b")
      .groupBy(col("a").as("id"), col("neighbourCommunity"))
      .agg(count(lit(1)).as("k"))
      .join(members.select(col("id"), col("communityId")), "id")
    val agg = perCommunity
      .groupBy("id")
      .agg(
        sum(col("k")).as("degree"),
        sum(when(col("neighbourCommunity") =!= col("communityId"), col("k")).otherwise(lit(0L)))
          .as("crossCommunityDegree"),
        count(lit(1)).as("distinctNeighbourCommunities"),
        sum(when(col("neighbourCommunity") =!= col("communityId"), 1).otherwise(0))
          .cast("long")
          .as("distinctOtherCommunities"),
        sum(col("k") * col("k")).as("sumK2")
      )
    members
      .select("id", "communityId")
      .join(agg, Seq("id"), "left")
      .select(
        col("id"),
        col("communityId"),
        coalesce(col("degree"), lit(0L)).as("degree"),
        coalesce(col("crossCommunityDegree"), lit(0L)).as("crossCommunityDegree"),
        coalesce(col("distinctNeighbourCommunities"), lit(0L)).as("distinctNeighbourCommunities"),
        coalesce(col("distinctOtherCommunities"), lit(0L)).as("distinctOtherCommunities"),
        when(col("degree") > 0, lit(1.0) - col("sumK2") / (col("degree") * col("degree")))
          .otherwise(lit(0.0))
          .as("participationCoefficient")
      )

  /** Top `k` researchers by participation (then cross-community degree, then ID) among those with
    * degree >= `minDegree`; adds `bridgeRank` (1-based) and `selected`.
    */
  def select(m: DataFrame, minDegree: Int, k: Int): DataFrame =
    val order =
      Seq(col("participationCoefficient").desc, col("crossCommunityDegree").desc, col("id").asc)
    // Distributed top-k (TakeOrderedAndProject), then a rank over the k rows only.
    val ranked = m
      .where(col("degree") >= minDegree)
      .orderBy(order*)
      .limit(k)
      .withColumn(
        "bridgeRank",
        row_number().over(org.apache.spark.sql.expressions.Window.orderBy(order*))
      )
      .select("id", "bridgeRank")
    m.join(ranked, Seq("id"), "left").withColumn("selected", col("bridgeRank").isNotNull)
