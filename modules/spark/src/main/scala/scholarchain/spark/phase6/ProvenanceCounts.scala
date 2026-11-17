package scholarchain.spark.phase6

/** `inputRecordCount` of a provenance sidecar (review findings M3, R3, R4).
  *
  * One rule in every round (see [[InputLedger]]): the sum of the record counts of the record inputs
  * listed in the run's `inputUris`, counted on the whole input as stored, before any mode filter.
  * Identity evidence (a run manifest `.../run-manifest.json` or an upstream sidecar
  * `.../_provenance.json`) is listed but is not a record input. Every listed record input must have
  * a count; a URI without one is reported, never silently counted as 0.
  */
object ProvenanceCounts:
  /** The rule, as written into every run manifest. */
  val Rule: String =
    "inputUris = every input the run reads (identity evidence such as upstream run manifests and sidecars, and every record input); every sidecar of a run lists the same run-level inputUris. inputRecordCount = the number of records of every record input in inputUris (Parquet rows; JSON lines; TSV lines minus the header), counted on the whole input as stored, before any mode filter. The input ledger records every read; at the end of the run it fails if a read input is missing from inputUris or a listed input was not read, recounts every record input by a fresh read, and compares every written sidecar's inputRecordCount with that recount."

  def isRecordInput(uri: String): Boolean =
    !uri.endsWith("/run-manifest.json") && !uri.endsWith("/_provenance.json")

  /** Right(sum) or Left(record-input URIs without a count). */
  def inputRecordCount(
      uris: Seq[String],
      counts: collection.Map[String, Long]
  ): Either[Seq[String], Long] =
    val records = uris.filter(isRecordInput)
    val missing = records.filterNot(counts.contains)
    if missing.nonEmpty then Left(missing) else Right(records.map(counts).sum)

  /** `inputRecordCount` of a written sidecar (core `Provenance` JSON). */
  def sidecarInputRecordCount(json: String): Long =
    ujson.read(json)("inputRecordCount") match
      case ujson.Num(n) => n.toLong
      case ujson.Str(s) => s.toLong
      case other => throw IllegalStateException(s"inputRecordCount is not a count: $other")

  /** `inputUris` of a written sidecar. */
  def sidecarInputUris(json: String): Seq[String] =
    ujson.read(json)("inputUris").arr.map(_.str).toSeq

  /** One end-of-run audit result (recorded as a hard invariant by the runner). */
  final case class Audit(name: String, violations: Long, description: String, examples: Seq[String])

  /** The end-of-run provenance audit shared by every round.
    *
    * `declared`: the run's `inputUris`. `sidecars`: (table name, sidecar URI) of every sidecar the
    * run wrote. Returns the audit results and the independent record total.
    */
  def audit(
      spark: org.apache.spark.sql.SparkSession,
      ledger: InputLedger,
      declared: Seq[String],
      sidecars: Seq[(String, String)],
      readText: String => String
  ): (Seq[Audit], Long) =
    val recounted = ledger.recount(spark)
    val total = inputRecordCount(declared, recounted)
    val checked = ledger.checkedCounts
    val countDiffs = recounted.toSeq.sortBy(_._1).collect {
      case (u, n) if !checked.get(u).contains(n) =>
        s"$u: run checked ${checked.get(u).fold("nothing")(_.toString)}, recount $n"
    }
    val sidecarDiffs =
      sidecarMismatches(sidecars.map((n, u) => n -> readText(u)), total.getOrElse(-1L), declared)
    val results = Seq(
      Audit(
        "provenance-inputs-declared",
        ledger.undeclared(declared).size.toLong,
        "inputs the run read (recorded by the input ledger) that are missing from the declared inputUris",
        ledger.undeclared(declared)
      ),
      Audit(
        "provenance-inputs-read",
        ledger.unread(declared).size.toLong,
        "declared inputUris the run never read",
        ledger.unread(declared)
      ),
      Audit(
        "provenance-input-uris-counted",
        total.left.getOrElse(Nil).size.toLong,
        "declared record inputs with no independent recount",
        total.left.getOrElse(Nil)
      ),
      Audit(
        "provenance-checked-equals-recount",
        countDiffs.size.toLong,
        "record inputs whose in-run checked count differs from a fresh recount from storage",
        countDiffs
      ),
      Audit(
        "provenance-input-record-count",
        sidecarDiffs.size.toLong,
        "written sidecars (read back) whose inputRecordCount differs from the independent recount, or whose inputUris differ from the declared list",
        sidecarDiffs
      )
    )
    (results, total.getOrElse(-1L))

  /** Written sidecars (name, JSON) whose `inputRecordCount` differs from `expectedCount` (the
    * independent recount) or whose `inputUris` differ from `declared`. One message per mismatch.
    */
  def sidecarMismatches(
      sidecars: Seq[(String, String)],
      expectedCount: Long,
      declared: Seq[String]
  ): Seq[String] =
    sidecars.flatMap { (name, json) =>
      val n = sidecarInputRecordCount(json)
      val uris = sidecarInputUris(json)
      (if n != expectedCount then Seq(s"$name: inputRecordCount=$n recount=$expectedCount")
       else Nil) ++
        (if uris.toSet != declared.toSet then
           Seq(
             s"$name: inputUris differ (missing ${declared.diff(uris).mkString(",")}; extra ${uris.diff(declared).mkString(",")})"
           )
         else Nil)
    }
