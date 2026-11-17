package scholarchain.spark.phase6

import org.apache.spark.sql.functions.*
import org.apache.spark.sql.types.*
import org.apache.spark.sql.{DataFrame, Row, SparkSession}
import scholarchain.core.model.*
import scholarchain.core.wire.Wire

/** Round 1 inputs. Every JSON record is read through core's codec (see [[Decode]]); the two
  * Phase 5 TSV tables are read with explicit all-string schemas and their header is checked
  * against the expected column list before use.
  */
object Inputs:
  private def boxed(o: Option[Int]): java.lang.Integer = o.map(Int.box).orNull
  private def str(name: String, nullable: Boolean = false) = StructField(name, StringType, nullable)
  private def int(name: String, nullable: Boolean = false) =
    StructField(name, IntegerType, nullable)
  private def strings(name: String) =
    StructField(name, ArrayType(StringType, containsNull = false), nullable = false)

  // ---- Phase 5 match decisions (core MatchDecision) --------------------------------------

  val DecisionSchema: StructType = StructType(
    Seq(
      str("decisionId"),
      str("sourceId"),
      str("targetId"),
      str("decision"),
      StructField("confidence", DoubleType, nullable = false),
      strings("rulesFired"),
      strings("reasonCodes"),
      str("policyVersion"),
      str("runId"),
      str("file")
    )
  )

  /** Decodes one decision set. The part-file name is kept for audit only; it never decides the
    * path or the record kind.
    */
  def decisions(spark: SparkSession, dirUri: String, table: String): Decode.Decoded =
    InputLedger.note(dirUri, InputKind.Lines("part-*.jsonl.gz"))
    val withFile = spark.read
      .option("pathGlobFilter", "part-*.jsonl.gz")
      .text(dirUri)
      .select(col("value"), col("_metadata.file_name").as("file"))
      .rdd
      .map(r => r.getString(1) + "\u0000" + r.getString(0))
    Decode[(String, MatchDecision)](
      spark,
      table,
      withFile,
      DecisionSchema,
      line =>
        val cut = line.indexOf('\u0000')
        Wire.decode[MatchDecision](line.substring(cut + 1)).map(d => (line.substring(0, cut), d))
      ,
      (file, d) =>
        Row(
          d.decisionId.value,
          d.sourceId.value,
          d.targetId.value,
          d.decision.wire,
          d.confidence,
          d.rulesFired,
          d.reasonCodes,
          d.policyVersion,
          d.runId.value,
          file
        )
    )

  // ---- Hadoop J09 graph-candidate export --------------------------------------------------

  val AuthorPaperSchema: StructType = StructType(
    Seq(
      str("mentionId"),
      str("workId"),
      str("source"),
      str("sourceWorkKey"),
      int("position"),
      int("year", nullable = true),
      str("inputRunId")
    )
  )

  def authorPapers(spark: SparkSession, dirUri: String): Decode.Decoded =
    Decode[AuthorPaperRecord](
      spark,
      "author-paper",
      Decode.lines(spark, dirUri, "part-r-*"),
      AuthorPaperSchema,
      line => Wire.decode[AuthorPaperRecord](line),
      r =>
        Row(
          r.mentionId.value,
          r.workId.value,
          r.source.wire,
          r.sourceWorkKey,
          r.position,
          boxed(r.year),
          r.provenance.runId.value
        )
    )

  val MentionSchema: StructType = StructType(
    Seq(
      str("mentionId"),
      str("workId"),
      str("source"),
      str("sourceWorkKey"),
      int("position"),
      str("rawName"),
      str("orcid", nullable = true),
      str("sourceAuthorKey", nullable = true),
      str("inputRunId")
    )
  )

  def mentions(spark: SparkSession, dirUri: String): Decode.Decoded =
    Decode[AuthorMention](
      spark,
      "author-mention",
      Decode.lines(spark, dirUri, "part-r-*"),
      MentionSchema,
      line => Wire.decode[AuthorMention](line),
      m =>
        Row(
          m.mentionId.value,
          m.workId.value,
          m.source.wire,
          m.sourceWorkKey,
          m.position,
          m.rawName,
          m.orcid.orNull,
          m.sourceAuthorKey.orNull,
          m.provenance.runId.value
        )
    )

  val WorkSchema: StructType = StructType(
    Seq(
      str("workId"),
      str("source"),
      str("sourceWorkKey"),
      str("doi", nullable = true),
      str("arxivId", nullable = true),
      str("title"),
      int("year", nullable = true),
      str("venueId", nullable = true),
      strings("topicIds"),
      str("inputRunId")
    )
  )

  def works(spark: SparkSession, dirUri: String): Decode.Decoded =
    Decode[WorkRecord](
      spark,
      "work",
      Decode.lines(spark, dirUri, "part-r-*"),
      WorkSchema,
      line => Wire.decode[WorkRecord](line),
      w =>
        Row(
          w.workId.value,
          w.source.wire,
          w.sourceWorkKey,
          w.doi.orNull,
          w.arxivId.orNull,
          w.title,
          boxed(w.year),
          w.venueId.map(_.value).orNull,
          w.topicIds.map(_.value),
          w.provenance.runId.value
        )
    )

  val TeamSchema: StructType = StructType(
    Seq(
      str("workId"),
      str("source"),
      str("sourceWorkKey"),
      int("year", nullable = true),
      int("teamSize"),
      str("inputRunId")
    )
  )

  def teams(spark: SparkSession, dirUri: String): Decode.Decoded =
    Decode[MentionTeamRecord](
      spark,
      "team",
      Decode.lines(spark, dirUri, "part-r-*"),
      TeamSchema,
      line => Wire.decode[MentionTeamRecord](line),
      t =>
        Row(
          t.workId.value,
          t.source.wire,
          t.sourceWorkKey,
          boxed(t.year),
          t.teamSize,
          t.provenance.runId.value
        )
    )

  val PairSchema: StructType = StructType(
    Seq(
      str("workId"),
      str("source"),
      str("sourceWorkKey"),
      int("year", nullable = true),
      int("teamSize"),
      str("leftMentionId"),
      int("leftPosition"),
      str("rightMentionId"),
      int("rightPosition"),
      StructField("sameAuthorKey", BooleanType, nullable = false),
      StructField("oversizeTeam", BooleanType, nullable = false),
      str("inputRunId")
    )
  )

  /** Coauthor slot pairs (core `MentionPairCandidate`, J08 via the J09 export): two author
    * positions on one source work. These are real coauthorships, not entity-resolution
    * candidates (those are `MatchCandidate`, J06b).
    */
  def pairs(spark: SparkSession, dirUri: String): Decode.Decoded =
    Decode[MentionPairCandidate](
      spark,
      "pair-candidate",
      Decode.lines(spark, dirUri, "part-r-*"),
      PairSchema,
      line => Wire.decode[MentionPairCandidate](line),
      p =>
        Row(
          p.workId.value,
          p.source.wire,
          p.sourceWorkKey,
          boxed(p.year),
          p.teamSize,
          p.left.mentionId.value,
          p.left.position,
          p.right.mentionId.value,
          p.right.position,
          p.sameAuthorKey,
          p.oversizeTeam,
          p.provenance.runId.value
        )
    )

  val VenueSchema: StructType = StructType(
    Seq(
      str("venueId"),
      str("source"),
      str("sourceVenueKey"),
      str("name"),
      str("acronym", nullable = true),
      str("inputRunId")
    )
  )

  def venues(spark: SparkSession, dirUri: String): Decode.Decoded =
    Decode[Venue](
      spark,
      "venue",
      Decode.lines(spark, dirUri, "part-r-*"),
      VenueSchema,
      line => Wire.decode[Venue](line),
      v =>
        Row(
          v.venueId.value,
          v.source.wire,
          v.sourceVenueKey,
          v.name,
          v.acronym.orNull,
          v.provenance.runId.value
        )
    )

  val TopicSchema: StructType = StructType(
    Seq(
      str("topicId"),
      str("source"),
      str("sourceTopicKey"),
      str("name"),
      str("parentTopicId", nullable = true),
      str("inputRunId")
    )
  )

  def topics(spark: SparkSession, dirUri: String): Decode.Decoded =
    Decode[Topic](
      spark,
      "topic",
      Decode.lines(spark, dirUri, "part-r-*"),
      TopicSchema,
      line => Wire.decode[Topic](line),
      t =>
        Row(
          t.topicId.value,
          t.source.wire,
          t.sourceTopicKey,
          t.name,
          t.parentTopicId.map(_.value).orNull,
          t.provenance.runId.value
        )
    )

  val InstitutionSchema: StructType = StructType(
    Seq(
      str("institutionId"),
      str("source"),
      str("sourceInstitutionKey"),
      str("name"),
      str("rorId", nullable = true),
      str("countryCode", nullable = true),
      str("inputRunId")
    )
  )

  def institutions(spark: SparkSession, dirUri: String): Decode.Decoded =
    Decode[Institution](
      spark,
      "institution",
      Decode.lines(spark, dirUri, "part-r-*"),
      InstitutionSchema,
      line => Wire.decode[Institution](line),
      i =>
        Row(
          i.institutionId.value,
          i.source.wire,
          i.sourceInstitutionKey,
          i.name,
          i.rorId.orNull,
          i.countryCode.orNull,
          i.provenance.runId.value
        )
    )

  val MentionInstitutionSchema: StructType =
    StructType(Seq(str("mentionId"), str("institutionId"), str("inputRunId")))

  def mentionInstitutions(spark: SparkSession, dirUri: String): Decode.Decoded =
    Decode[MentionInstitutionRecord](
      spark,
      "enrichment-mention-institution",
      Decode.lines(spark, dirUri, "part-r-*"),
      MentionInstitutionSchema,
      line => Wire.decode[MentionInstitutionRecord](line),
      m => Row(m.mentionId.value, m.institutionId.value, m.provenance.runId.value)
    )

  // ---- Phase 5 resolved-entity TSV tables ---------------------------------------------------

  val ResearcherClusterColumns: Seq[String] = Seq(
    "cluster_id",
    "cluster_size",
    "mention_id",
    "source",
    "source_work_key",
    "position",
    "raw_name",
    "orcid"
  )

  val WorkClusterColumns: Seq[String] =
    Seq(
      "cluster_id",
      "cluster_size_work_ids",
      "work_id",
      "source",
      "source_work_key",
      "doi",
      "title"
    )

  /** Reads an ER TSV (one header row, no quoting, empty cell = missing). Fails if the header is
    * not exactly `columns`.
    */
  def erTsv(spark: SparkSession, fileUri: String, columns: Seq[String]): DataFrame =
    InputLedger.note(fileUri, InputKind.TsvWithHeader)
    val header = spark.read.text(fileUri).head().getString(0).split("\t", -1).toSeq
    if header != columns then
      throw IllegalStateException(
        s"$fileUri header is ${header.mkString(",")}, expected ${columns.mkString(",")}"
      )
    spark.read
      .option("header", "true")
      .option("sep", "\t")
      .option("quote", "\u0000")
      .option("mode", "FAILFAST")
      .schema(StructType(columns.map(c => StructField(c, StringType, nullable = true))))
      .csv(fileUri)
