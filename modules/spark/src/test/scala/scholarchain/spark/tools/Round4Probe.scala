package scholarchain.spark.tools

import org.apache.spark.sql.SparkSession
import org.apache.spark.sql.functions.*

/** Read-only probe of Round 1 tables used to design the Round 4 export (endpoint kinds of the
  * mode-independent edges, topic and institution coverage). Writes nothing. Usage: Round4Probe
  * <round-1 base URI>
  */
object Round4Probe:
  def main(args: Array[String]): Unit =
    val base = args(0)
    val spark = SparkSession
      .builder()
      .master("local[8]")
      .appName("phase6-round4-probe")
      .config("spark.sql.shuffle.partitions", "64")
      .config("spark.ui.enabled", "false")
      .config("spark.driver.host", "127.0.0.1")
      .config("spark.driver.bindAddress", "127.0.0.1")
      .getOrCreate()
    def t(n: String) = spark.read.parquet(s"$base/tables/$n")
    def say(s: String): Unit = println(s"PROBE $s")
    try
      val work = t("work").where(col("includeProbabilisticMerges") === "false")
      val canon = work.select("workId")
      val member = t("work_member")
      for e <- Seq("published_in", "has_topic") do
        val d = t(e)
        say(
          s"$e rows=${d.count()} workIdNotCanonical=${d.join(canon, Seq("workId"), "left_anti").count()} " +
            s"workIdNotMember=${d.join(member.select("workId"), Seq("workId"), "left_anti").count()}"
        )
      say(s"canonical works (false)=${canon.count()} members=${member.count()}")
      say(s"works with topicIds (false)=${work.where(size(col("topicIds")) > 0).count()}")
      say(s"works with venueIds (false)=${work.where(size(col("venueIds")) > 0).count()}")
      say(s"works with null year (false)=${work.where(col("year").isNull).count()}")
      val r = t("researcher").where(col("includeProbabilisticMerges") === "false")
      say(s"researchers (false)=${r.count()} withInstitution=${r
          .where(size(col("institutionIds")) > 0)
          .count()} withOrcid=${r.where(col("orcid").isNotNull).count()} workCount0=${r
          .where(col("workCount") === 0)
          .count()}")
      val ce = t("coauthor_edge").where(col("includeProbabilisticMerges") === "false")
      ce.select("supportingWorksUri").limit(1).collect().foreach(x => say(s"uri ${x.getString(0)}"))
      t("authored").select("edgeId").limit(1).collect().foreach(x => say(s"authored edge ${x}"))
    finally spark.stop()
