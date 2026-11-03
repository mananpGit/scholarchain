package scholarchain.hadoop.dblp

import org.apache.hadoop.conf.Configuration
import org.apache.hadoop.fs.Path
import org.apache.hadoop.io.{LongWritable, Text}
import org.apache.hadoop.mapreduce.lib.input.{FileInputFormat, FileSplit}
import org.apache.hadoop.mapreduce.{InputSplit, JobContext, RecordReader, TaskAttemptContext}
import scholarchain.hadoop.common.{ConfKeys, Counters, TaskFailures}

import java.io.{EOFException, FilterInputStream, InputStream}
import java.nio.charset.{Charset, StandardCharsets}
import java.util.zip.GZIPInputStream

/** Reads complete dblp records. Key: the record's byte offset in the (decompressed) input stream.
  * Value: [[DblpRecordValue]]-encoded text, carrying the record's completeness and declared
  * entities so that a mapper can reject without reparsing.
  *
  * Plain XML is splittable; see [[DblpRecordScanner]] for why the same records come out at every
  * split, and what that costs. Gzip is not, so a gzip file is one split, including dblp's bounded
  * raw prefix named `*.xml.gz.bytes-<from>-<to>`.
  */
final class DblpXmlInputFormat extends FileInputFormat[LongWritable, Text]:
  override protected def isSplitable(context: JobContext, file: Path): Boolean =
    !DblpXmlInputFormat.isGzip(file)

  override def createRecordReader(
      split: InputSplit,
      context: TaskAttemptContext
  ): RecordReader[LongWritable, Text] = new DblpXmlRecordReader

object DblpXmlInputFormat:
  val DefaultMaxRecordBytes: Int = 16 * 1024 * 1024
  val DefaultMaxPrologBytes: Int = DblpRecordScanner.DefaultMaxPrologBytes

  private val MarkupCharacters = "<>/!?-[]=\"'&#;:_ abcxyzABCXYZ0189\n\t"

  /** True if the encoding writes every character of XML markup as its one ASCII byte. */
  def asciiCompatible(charset: Charset): Boolean =
    charset.canEncode &&
      java.util.Arrays.equals(
        MarkupCharacters.getBytes(charset),
        MarkupCharacters.getBytes(StandardCharsets.US_ASCII)
      )

  def isGzip(file: Path): Boolean =
    val name = file.getName
    name.endsWith(".gz") || name.contains(".gz.bytes-")

/** The mapper's input value. The first line is a status, and the rest is the record text. A
  * too-large record's status line also carries its full size and checksum, and its text is a preview.
  */
object DblpRecordValue:
  val Complete = "complete"
  val Truncated = "truncated"
  val TooLarge = "too-large"

  def encode(
      status: String,
      entityLines: Seq[String],
      xml: String,
      rawBytes: Long = 0L,
      rawSha256: String = ""
  ): String =
    (s"$status\t$rawBytes\t$rawSha256" +: entityLines.size.toString +: entityLines :+ xml)
      .mkString("\n")

  final case class Decoded(
      status: String,
      declared: Map[String, String],
      xml: String,
      rawBytes: Long,
      rawSha256: String
  )

  def decode(value: String): Decoded =
    val first = value.indexOf('\n')
    val second = value.indexOf('\n', first + 1)
    val header = value.substring(0, first).split("\t", -1)
    val count = value.substring(first + 1, second).toInt
    var cursor = second + 1
    val declared = Map.newBuilder[String, String]
    var i = 0
    while i < count do
      val end = value.indexOf('\n', cursor)
      val line = value.substring(cursor, end)
      val tab = line.indexOf('\t')
      declared += line.substring(0, tab) -> line.substring(tab + 1)
      cursor = end + 1
      i += 1
    Decoded(header(0), declared.result(), value.substring(cursor), header(1).toLong, header(2))

/** See [[DblpXmlInputFormat]]. A truncated gzip tail ends the stream only when
  * [[ConfKeys.AllowTruncatedGzip]] is set, for dblp's deliberately cut raw prefix; otherwise it
  * fails the task, because a damaged file must not look like a short one.
  *
  * The encoding is the document's XML declaration when it has one, which outranks
  * [[ConfKeys.Encoding]], and a declaration this JVM does not support fails the task. Without one, a
  * UTF-8 byte order mark means UTF-8, and otherwise the option applies. The scanner reads markup as
  * ASCII bytes, so anything else fails the task: a UTF-16 byte order mark, a NUL in the first four
  * bytes, or an encoding, declared or chosen, that is not ASCII-compatible.
  */
final class DblpXmlRecordReader extends RecordReader[LongWritable, Text]:
  private var stream: InputStream = scala.compiletime.uninitialized
  private var scanner: DblpRecordScanner = scala.compiletime.uninitialized
  private var charset: Charset = null
  private var entityLines: Seq[String] = Nil
  private var context: TaskAttemptContext = scala.compiletime.uninitialized
  private var optionCharset: Charset = scala.compiletime.uninitialized
  private var bomUtf8 = false
  private val key = new LongWritable()
  private val value = new Text()
  private var length = 0L
  private var start = 0L
  private var consumed = 0L

  override def initialize(split: InputSplit, ctx: TaskAttemptContext): Unit =
    context = ctx
    try open(split.asInstanceOf[FileSplit], ctx.getConfiguration)
    catch
      case e: Throwable =>
        TaskFailures.record(ctx.getConfiguration, ctx.getTaskAttemptID.toString, e)
        throw e

  private def open(fileSplit: FileSplit, conf: Configuration): Unit =
    val path = fileSplit.getPath
    optionCharset = Charset.forName(conf.get(ConfKeys.Encoding, "ISO-8859-1"))
    val maxRecord = conf.getInt(ConfKeys.MaxRecordBytes, DblpXmlInputFormat.DefaultMaxRecordBytes)
    val maxProlog = conf.getInt(ConfKeys.MaxPrologBytes, DblpXmlInputFormat.DefaultMaxPrologBytes)
    start = fileSplit.getStart
    length = fileSplit.getLength
    consumed = start

    val allowTruncated = conf.getBoolean(ConfKeys.AllowTruncatedGzip, false)
    def fromStart(): InputStream =
      val raw = path.getFileSystem(conf).open(path)
      if DblpXmlInputFormat.isGzip(path) then gunzip(raw, allowTruncated) else raw

    val head = fromStart()
    val first =
      try head.readNBytes(4)
      finally head.close()
    def startsWith(bytes: Int*) =
      first.length >= bytes.size && bytes.zipWithIndex.forall((b, i) => (first(i) & 0xff) == b)
    if startsWith(0xfe, 0xff) || startsWith(0xff, 0xfe) then
      throw IllegalArgumentException(s"$path is UTF-16, which the dblp reader does not support")
    // No XML text in an ASCII-compatible encoding holds a NUL, and UTF-16 or UTF-32 markup holds one
    // within its first four bytes, with or without a byte order mark.
    if first.contains(0.toByte) then
      throw IllegalArgumentException(
        s"$path has a NUL byte in its first four bytes, so it looks like UTF-16 or UTF-32, " +
          "which the dblp reader does not support"
      )
    bomUtf8 = startsWith(0xef, 0xbb, 0xbf)

    stream = fromStart()
    if DblpXmlInputFormat.isGzip(path) then
      scanner = new DblpRecordScanner(stream, 0L, Long.MaxValue, maxRecord, maxProlog)
    else
      scanner = new DblpRecordScanner(
        stream,
        fileSplit.getStart,
        fileSplit.getStart + fileSplit.getLength,
        maxRecord,
        maxProlog
      )

  /** Read once the scanner has passed the prolog, which it has when it returns a record. */
  private def readProlog(): Unit =
    val prolog = scanner.prologBytes
    charset = DblpEntities
      .declaredEncoding(prolog)
      .map(Charset.forName)
      .getOrElse(if bomUtf8 then StandardCharsets.UTF_8 else optionCharset)
    if !DblpXmlInputFormat.asciiCompatible(charset) then
      throw IllegalArgumentException(
        s"the encoding ${charset.name} cannot be right: the scanner reads markup as ASCII bytes, and " +
          "this file's markup was readable as those. UTF-16 and other such encodings are not supported"
      )
    entityLines = DblpEntities
      .declaredIn(new String(prolog, charset))
      .toSeq
      .sortBy(_._1)
      .map((k, v) => s"$k\t${v.replace('\n', ' ').replace('\r', ' ')}")

  private def gunzip(raw: InputStream, allowTruncated: Boolean): InputStream =
    val gz = new GZIPInputStream(raw, 65536)
    if !allowTruncated then gz
    else
      new FilterInputStream(gz):
        private def noteTruncation(): Unit =
          if context != null then
            context.getCounter(Counters.Detail, "DBLP_GZIP_TRUNCATED_TAIL").setValue(1L)

        override def read(): Int =
          try super.read()
          catch
            case _: EOFException =>
              noteTruncation()
              -1

        override def read(b: Array[Byte], off: Int, len: Int): Int =
          try super.read(b, off, len)
          catch
            case _: EOFException =>
              noteTruncation()
              -1

  override def nextKeyValue(): Boolean =
    scanner.next() match
      case None =>
        if charset == null then readProlog()
        if scanner.endedInsideMarkup && context != null then
          context.getCounter(Counters.Detail, "DBLP_INPUT_ENDED_INSIDE_MARKUP").setValue(1L)
        false
      case Some(r) =>
        if charset == null then readProlog()
        key.set(r.offset)
        consumed = r.offset
        if r.tooLarge then
          value.set(
            DblpRecordValue.encode(
              DblpRecordValue.TooLarge,
              entityLines,
              new String(r.preview, charset),
              r.byteCount,
              r.sha256.getOrElse("")
            )
          )
        else
          val status = if r.complete then DblpRecordValue.Complete else DblpRecordValue.Truncated
          value.set(DblpRecordValue.encode(status, entityLines, new String(r.bytes, charset)))
        true

  override def getCurrentKey: LongWritable = key
  override def getCurrentValue: Text = value

  /** Progress only, and read by nothing that affects output. */
  override def getProgress: Float =
    if length <= 0 then 0f
    else math.max(0f, math.min(1f, (consumed - start).toFloat / length.toFloat))

  override def close(): Unit = if stream != null then stream.close()
