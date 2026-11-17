package scholarchain.spark.phase6

import org.apache.spark.sql.functions.*
import org.apache.spark.sql.types.*
import org.apache.spark.sql.{DataFrame, Row, SparkSession}
import scholarchain.core.ids.{SourceKey, StableIds}
import scholarchain.core.model.SourceType

import scala.collection.mutable

/** Researcher clustering of Round 1.
  *
  * Input: every author mention with its Phase 5 cluster, and a set of accepted mention pairs that
  * are allowed to merge. Only pairs whose two ends are in the same Phase 5 cluster are used, so a
  * result cluster never spans two Phase 5 clusters and no cluster is built from scratch. Each
  * connected component of the allowed pairs inside one Phase 5 cluster is one canonical
  * researcher; a mention with no allowed pair is a singleton.
  *
  * The component key is the smallest mention ID in it. The researcher ID is core's
  * [[StableIds.researcherId]] of the anchor that core's [[StableIds.selectResearcherAnchor]] picks
  * from the members' ORCID iDs and source author keys. Core has no rule for a component with no
  * such anchor, or for two components that select the same anchor; both use the fallback anchor
  * `(source of the key mention, key mention ID)` and say so in `anchorKind` (reported as an open
  * contract question for domain-engineer).
  */
object RefinedClustering:

  final case class Member(
      mentionId: String,
      source: String,
      orcid: Option[String],
      sourceAuthorKey: Option[String],
      rawName: String
  )

  final case class Assignment(
      mentionId: String,
      refinedKey: String,
      componentSize: Int,
      primaryAnchorSource: Option[String],
      primaryAnchorKey: Option[String],
      primaryResearcherId: Option[String],
      fallbackAnchorSource: String,
      fallbackAnchorKey: String,
      fallbackResearcherId: String,
      displayName: String,
      invalidAnchorCount: Int
  )

  /** Connected components of `edges` over `members`; maps each member to the smallest member ID
    * of its component. Edges must join two listed members.
    */
  def components(members: Seq[String], edges: Seq[(String, String)]): Map[String, String] =
    val ids = members.distinct.sorted.toIndexedSeq
    val index = ids.zipWithIndex.toMap
    val parent = Array.tabulate(ids.size)(identity)
    def find(x0: Int): Int =
      var x = x0
      while parent(x) != x do
        parent(x) = parent(parent(x))
        x = parent(x)
      x
    edges.foreach { (a, b) =>
      val ia = index.getOrElse(a, throw IllegalArgumentException(s"edge end $a is not a member"))
      val ib = index.getOrElse(b, throw IllegalArgumentException(s"edge end $b is not a member"))
      val ra = find(ia)
      val rb = find(ib)
      // Union by smaller index, so the root is always the smallest member ID of the component.
      if ra != rb then parent(math.max(ra, rb)) = math.min(ra, rb)
    }
    ids.indices.map(i => ids(i) -> ids(find(i))).toMap

  private def anchorsOf(m: Member): Seq[Either[String, SourceKey]] =
    val orcid = m.orcid.toSeq.map(o => SourceKey.of(SourceType.Orcid, o).left.map(_.toString))
    val key = m.sourceAuthorKey.toSeq.map { k =>
      SourceType
        .fromWire(m.source)
        .flatMap(s => SourceKey.of(s, k))
        .left
        .map(_.toString)
    }
    orcid ++ key

  /** Assigns every member of one Phase 5 cluster to its component, with anchors. */
  def assign(members: Seq[Member], edges: Seq[(String, String)]): Seq[Assignment] =
    val comp = components(members.map(_.mentionId), edges)
    members.groupBy(m => comp(m.mentionId)).toSeq.flatMap { (key, ms) =>
      val anchors = ms.flatMap(anchorsOf)
      val valid = anchors.collect { case Right(k) => k }
      val primary = StableIds.selectResearcherAnchor(valid).toOption
      val keyMember = ms.find(_.mentionId == key).get
      val fallback = SourceType
        .fromWire(keyMember.source)
        .flatMap(s => SourceKey.of(s, key))
        .fold(e => throw IllegalStateException(s"fallback anchor for $key: $e"), identity)
      val names = ms.groupMapReduce(_.rawName)(_ => 1)(_ + _)
      val display = names.toSeq.sortBy((n, c) => (-c, n)).head._1
      ms.map { m =>
        Assignment(
          m.mentionId,
          key,
          ms.size,
          primary.map(_.source.wire),
          primary.map(_.key),
          primary.map(a => StableIds.researcherId(a).value),
          fallback.source.wire,
          fallback.key,
          StableIds.researcherId(fallback).value,
          display,
          anchors.count(_.isLeft)
        )
      }
    }

  val AssignmentSchema: StructType = StructType(
    Seq(
      StructField("mentionId", StringType, nullable = false),
      StructField("phase5ClusterId", StringType, nullable = false),
      StructField("refinedKey", StringType, nullable = false),
      StructField("componentSize", IntegerType, nullable = false),
      StructField("primaryAnchorSource", StringType, nullable = true),
      StructField("primaryAnchorKey", StringType, nullable = true),
      StructField("primaryResearcherId", StringType, nullable = true),
      StructField("fallbackAnchorSource", StringType, nullable = false),
      StructField("fallbackAnchorKey", StringType, nullable = false),
      StructField("fallbackResearcherId", StringType, nullable = false),
      StructField("displayName", StringType, nullable = false),
      StructField("invalidAnchorCount", IntegerType, nullable = false)
    )
  )

  /** Distributed refinement. `mentions`: mentionId, phase5ClusterId, source, orcid,
    * sourceAuthorKey, rawName. `mergePairs`: lowId, highId (both mention IDs). Pairs that cross
    * Phase 5 clusters are ignored here (the caller counts them). Each Phase 5 cluster is processed
    * in one task after a cogroup shuffle keyed by cluster ID, so nothing is collected on the
    * driver. Returns [[AssignmentSchema]] plus the resolved `researcherId` and `anchorKind`.
    */
  def refine(
      spark: SparkSession,
      mentions: DataFrame,
      mergePairs: DataFrame,
      numPartitions: Int
  ): DataFrame =
    val cluster = mentions.select(col("mentionId"), col("phase5ClusterId"))
    val intra = mergePairs
      .join(
        cluster
          .withColumnRenamed("mentionId", "lowId")
          .withColumnRenamed("phase5ClusterId", "lowCluster"),
        "lowId"
      )
      .join(
        cluster
          .withColumnRenamed("mentionId", "highId")
          .withColumnRenamed("phase5ClusterId", "highCluster"),
        "highId"
      )
      .where(col("lowCluster") === col("highCluster"))
      .select(col("lowCluster").as("phase5ClusterId"), col("lowId"), col("highId"))
    val memberRdd = mentions
      .select("phase5ClusterId", "mentionId", "source", "orcid", "sourceAuthorKey", "rawName")
      .rdd
      .map(r =>
        (
          r.getString(0),
          Member(
            r.getString(1),
            r.getString(2),
            Option(r.getString(3)),
            Option(r.getString(4)),
            r.getString(5)
          )
        )
      )
    val edgeRdd = intra.rdd.map(r => (r.getString(0), (r.getString(1), r.getString(2))))
    val assigned = memberRdd.cogroup(edgeRdd, numPartitions).flatMap { case (cid, (ms, es)) =>
      assign(ms.toSeq, es.toSeq).map { a =>
        Row(
          a.mentionId,
          cid,
          a.refinedKey,
          a.componentSize,
          a.primaryAnchorSource.orNull,
          a.primaryAnchorKey.orNull,
          a.primaryResearcherId.orNull,
          a.fallbackAnchorSource,
          a.fallbackAnchorKey,
          a.fallbackResearcherId,
          a.displayName,
          a.invalidAnchorCount
        )
      }
    }
    val df = spark.createDataFrame(assigned, AssignmentSchema)
    resolveIds(df)

  /** Chooses the researcher ID per component: the primary anchor when it exists and no other
    * component selected the same anchor, otherwise the fallback.
    */
  def resolveIds(assigned: DataFrame): DataFrame =
    val sharing = assigned
      .where(col("primaryResearcherId").isNotNull)
      .select("refinedKey", "primaryResearcherId")
      .distinct()
      .groupBy("primaryResearcherId")
      .agg(count(lit(1)).as("componentsSharingAnchor"))
    assigned
      .join(sharing, Seq("primaryResearcherId"), "left")
      .withColumn(
        "anchorKind",
        when(col("primaryResearcherId").isNull, lit("mention-fallback-no-anchor"))
          .when(col("componentsSharingAnchor") > 1, lit("mention-fallback-shared-anchor"))
          .when(col("primaryAnchorSource") === SourceType.Orcid.wire, lit("orcid"))
          .otherwise(lit("source-author-key"))
      )
      .withColumn(
        "researcherId",
        when(col("anchorKind").startsWith("mention-fallback"), col("fallbackResearcherId"))
          .otherwise(col("primaryResearcherId"))
      )
      .withColumn(
        "anchorSource",
        when(col("anchorKind").startsWith("mention-fallback"), col("fallbackAnchorSource"))
          .otherwise(col("primaryAnchorSource"))
      )
      .withColumn(
        "anchorKey",
        when(col("anchorKind").startsWith("mention-fallback"), col("fallbackAnchorKey"))
          .otherwise(col("primaryAnchorKey"))
      )
      .withColumn("componentsSharingAnchor", coalesce(col("componentsSharingAnchor"), lit(0L)))

  /** Conflict pairs (`lowId`, `highId` mention IDs) whose two mentions resolve to one researcher
    * in `assigned` (`mentionId`, `researcherId`). Must be empty.
    */
  def conflictsSharingResearcher(conflictPairs: DataFrame, assigned: DataFrame): DataFrame =
    val rid = assigned.select("mentionId", "researcherId")
    conflictPairs
      .select("lowId", "highId")
      .join(
        rid.withColumnRenamed("mentionId", "lowId").withColumnRenamed("researcherId", "r1"),
        "lowId"
      )
      .join(
        rid.withColumnRenamed("mentionId", "highId").withColumnRenamed("researcherId", "r2"),
        "highId"
      )
      .where(col("r1") === col("r2"))

  /** The size buckets of Phase 5's cluster report, for a like-for-like distribution. */
  val Buckets: Seq[(String, Int, Int)] = scholarchain.er.pipeline.ClusterStage.Buckets

  def bucketOf(size: org.apache.spark.sql.Column): org.apache.spark.sql.Column =
    Buckets.foldLeft(lit(null).cast("string")) { case (acc, (label, lo, hi)) =>
      when(size >= lo && size <= hi, lit(label)).otherwise(acc)
    }
