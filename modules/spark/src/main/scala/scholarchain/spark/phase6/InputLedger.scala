package scholarchain.spark.phase6

import org.apache.spark.sql.SparkSession

import scala.collection.mutable

/** How an input is read, so it can be counted again independently. */
enum InputKind:
  /** A Parquet table: records = rows. */
  case Parquet

  /** Text files under a directory matching `glob`: records = lines (JSON lines decoded by core). */
  case Lines(glob: String)

  /** A tab-separated text file with one header line: records = lines - 1. */
  case TsvWithHeader

  /** Identity evidence (a run manifest or an upstream provenance sidecar): not a record input. */
  case Identity

/** Every input a run reads (review findings R3, R4, R6, Round 5c).
  *
  * Every read of input data goes through a recording point: the runners' table readers,
  * `Decode.lines`, `Inputs.decisions`, `Inputs.erTsv`, and the manifest and sidecar readers. The
  * ledger therefore knows what was read, independently of the `inputUris` each runner declares.
  * At the end of a run:
  *   - read but not declared, or declared but not read, is a hard failure
  *     (`provenance-inputs-declared`, `provenance-inputs-read`);
  *   - [[recount]] counts every record input again by a fresh read from storage, and every written
  *     sidecar's `inputRecordCount` must equal that independent total
  *     (`provenance-input-record-count`).
  *
  * One definition in every round: `inputRecordCount` = the number of records of every record input
  * the run reads (all of the run's `inputUris` except identity evidence), counted on the whole input
  * as stored, before any mode filter. Every sidecar of a run lists the same run-level `inputUris`.
  */
final class InputLedger:
  private val kinds = mutable.LinkedHashMap.empty[String, InputKind]
  private val checked = mutable.LinkedHashMap.empty[String, Long]

  def read(uri: String, kind: InputKind): Unit = synchronized {
    kinds.get(uri) match
      case Some(k) if k != kind =>
        throw IllegalStateException(s"$uri read as $k and as $kind")
      case _ => kinds(uri) = kind
  }

  /** The count the run itself checked for `uri` (decoded rows, or rows compared with a manifest). */
  def checkedCount(uri: String, n: Long): Unit = synchronized { checked(uri) = n }

  def readUris: Seq[String] = synchronized(kinds.keys.toSeq)
  def kindOf(uri: String): Option[InputKind] = synchronized(kinds.get(uri))
  def checkedCounts: Map[String, Long] = synchronized(checked.toMap)

  /** Record inputs that were read but not declared, and declared URIs that were never read. */
  def undeclared(declared: Seq[String]): Seq[String] = readUris.filterNot(declared.contains)
  def unread(declared: Seq[String]): Seq[String] = declared.filterNot(readUris.contains)

  /** Fresh record counts of every record input, read again from storage (not the run's counts). */
  def recount(spark: SparkSession): Map[String, Long] =
    readUris.flatMap { uri =>
      kindOf(uri).collect {
        case InputKind.Parquet => uri -> spark.read.parquet(uri).count()
        case InputKind.Lines(glob) =>
          uri -> spark.read.option("pathGlobFilter", glob).text(uri).count()
        case InputKind.TsvWithHeader => uri -> (spark.read.text(uri).count() - 1L)
      }
    }.toMap

object InputLedger:
  @volatile private var current: Option[InputLedger] = None

  /** A new ledger for this run; shared readers (Decode, Inputs) record into it. */
  def start(): InputLedger =
    val l = InputLedger()
    current = Some(l)
    l

  /** Records a read in the current run's ledger (no-op outside a run, for example in tests). */
  def note(uri: String, kind: InputKind): Unit = current.foreach(_.read(uri, kind))
