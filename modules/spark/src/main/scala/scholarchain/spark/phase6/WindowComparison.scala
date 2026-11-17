package scholarchain.spark.phase6

import org.apache.spark.sql.DataFrame
import org.apache.spark.sql.expressions.Window
import org.apache.spark.sql.functions.*

/** Job 9: comparison of two peer windows by membership overlap.
  *
  * Groups (connected components, label-propagation communities) are compared by their member sets,
  * never by ID equality. A component ID is the smallest researcher ID of the component in that
  * window and a community ID is the label that won label propagation in that window; both are
  * window-local names. The same group can get another ID in the next window (its smallest member
  * left, or another label won), and an equal ID can name a different member set. Equal IDs
  * therefore say nothing about continuity, and member overlap does.
  *
  * Inclusion rule for group comparisons: only researchers present in both windows (a row in both
  * windows' membership tables) take part. A researcher who appears in one window only cannot be
  * "kept together" or "split", so including them would mix turnover into the membership measure;
  * turnover is reported separately by [[setOverlap]].
  */
object WindowComparison:

  /** Overlap of two key sets. */
  final case class SetOverlap(sizeA: Long, sizeB: Long, intersection: Long):
    def union: Long = sizeA + sizeB - intersection
    def jaccard: Double = if union == 0 then Double.NaN else intersection.toDouble / union
    def retainedShareOfA: Double = if sizeA == 0 then Double.NaN else intersection.toDouble / sizeA

  /** `a`, `b`: rows of the same key columns (duplicates are removed first). */
  def setOverlap(a: DataFrame, b: DataFrame): SetOverlap =
    val da = a.distinct()
    val db = b.distinct()
    SetOverlap(da.count(), db.count(), da.join(db, da.columns.toSeq, "inner").count())

  /** Partition agreement over the researchers present in both windows. */
  final case class GroupAgreement(
      retained: Long,
      groupsA: Long,
      groupsB: Long,
      pairsTogetherA: Long,
      pairsTogetherB: Long,
      pairsTogetherBoth: Long,
      weightedBestMatchJaccardAtoB: Double,
      weightedBestMatchJaccardBtoA: Double
  ):
    private def c2(n: Long): Double = n.toDouble * (n - 1) / 2

    /** Of the retained researcher pairs in one group in A, the share still in one group in B. */
    def shareOfAPairsKeptTogether: Double =
      if pairsTogetherA == 0 then Double.NaN else pairsTogetherBoth.toDouble / pairsTogetherA

    /** Of the retained researcher pairs in one group in B, the share already together in A. */
    def shareOfBPairsAlreadyTogether: Double =
      if pairsTogetherB == 0 then Double.NaN else pairsTogetherBoth.toDouble / pairsTogetherB

    /** Hubert and Arabie adjusted Rand index of the two partitions of the retained researchers. */
    def adjustedRandIndex: Double =
      val total = c2(retained)
      if total == 0 then Double.NaN
      else
        val expected = pairsTogetherA.toDouble * pairsTogetherB / total
        val maxIndex = (pairsTogetherA + pairsTogetherB) / 2.0
        if maxIndex == expected then Double.NaN
        else (pairsTogetherBoth - expected) / (maxIndex - expected)

  /** Contingency counts of `a` and `b` (columns `researcherId`, `groupId`) over the researchers in
    * both: `groupA`, `groupB`, `n` (members of both), `nA` and `nB` (retained group sizes).
    */
  def contingency(a: DataFrame, b: DataFrame): DataFrame =
    val retained = a
      .select(col("researcherId"), col("groupId").as("groupA"))
      .join(b.select(col("researcherId"), col("groupId").as("groupB")), Seq("researcherId"))
    retained
      .groupBy("groupA", "groupB")
      .agg(count(lit(1)).as("n"))
      .withColumn("nA", sum(col("n")).over(Window.partitionBy("groupA")))
      .withColumn("nB", sum(col("n")).over(Window.partitionBy("groupB")))

  /** For each retained group of `from` (columns of [[contingency]] with `from`/`to` named), its
    * best match: the `to` group with the most shared retained members, ties by higher Jaccard, then
    * by the smaller group ID. Output: groupId, retainedSize, bestMatchGroupId,
    * bestMatchRetainedSize, overlap, jaccard (shared / union of the two retained member sets),
    * shareKeptTogether (shared / retainedSize).
    */
  def bestMatch(cont: DataFrame, fromCol: String, toCol: String): DataFrame =
    val fromSize = if fromCol == "groupA" then "nA" else "nB"
    val toSize = if toCol == "groupA" then "nA" else "nB"
    cont
      .select(
        col(fromCol).as("groupId"),
        col(fromSize).as("retainedSize"),
        col(toCol).as("bestMatchGroupId"),
        col(toSize).as("bestMatchRetainedSize"),
        col("n").as("overlap")
      )
      .withColumn(
        "jaccard",
        col("overlap") / (col("retainedSize") + col("bestMatchRetainedSize") - col("overlap"))
      )
      .withColumn(
        "rank",
        row_number().over(
          Window
            .partitionBy("groupId")
            .orderBy(col("overlap").desc, col("jaccard").desc, col("bestMatchGroupId").asc)
        )
      )
      .where(col("rank") === 1)
      .drop("rank")
      .withColumn("shareKeptTogether", col("overlap") / col("retainedSize"))

  private def pairs(c: org.apache.spark.sql.Column) = c * (c - 1) / 2

  /** Agreement of two memberships (`researcherId`, `groupId`) and the best-match tables in both
    * directions (A to B, B to A).
    */
  def compare(a: DataFrame, b: DataFrame): (GroupAgreement, DataFrame, DataFrame) =
    val cont = contingency(a, b).cache()
    val ab = bestMatch(cont, "groupA", "groupB").cache()
    val ba = bestMatch(cont, "groupB", "groupA").cache()
    val totals = cont
      .agg(
        coalesce(sum(col("n")), lit(0L)),
        coalesce(sum(pairs(col("n"))), lit(0L)).cast("long"),
        countDistinct(col("groupA")),
        countDistinct(col("groupB"))
      )
      .head()
    val sizeA = cont.select("groupA", "nA").distinct()
    val sizeB = cont.select("groupB", "nB").distinct()
    def pairSum(d: DataFrame, c: String) =
      Option(d.agg(sum(pairs(col(c)))).head().get(0)).fold(0L)(_.asInstanceOf[Number].longValue)
    def weighted(d: DataFrame) =
      Option(
        d.agg(sum(col("retainedSize") * col("jaccard")) / sum(col("retainedSize"))).head().get(0)
      )
        .fold(Double.NaN)(_.asInstanceOf[Number].doubleValue)
    val g = GroupAgreement(
      totals.getLong(0),
      totals.getLong(2),
      totals.getLong(3),
      pairSum(sizeA, "nA"),
      pairSum(sizeB, "nB"),
      totals.getLong(1),
      weighted(ab),
      weighted(ba)
    )
    cont.unpersist()
    (g, ab, ba)
