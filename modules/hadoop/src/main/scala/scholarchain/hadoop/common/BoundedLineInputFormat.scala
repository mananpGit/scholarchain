package scholarchain.hadoop.common

import org.apache.hadoop.fs.{FSDataInputStream, Path}
import org.apache.hadoop.io.compress.{CompressionCodecFactory, Decompressor}
import org.apache.hadoop.io.{LongWritable, Text}
import org.apache.hadoop.mapreduce.lib.input.{FileSplit, TextInputFormat}
import org.apache.hadoop.mapreduce.{InputSplit, JobContext, RecordReader, TaskAttemptContext}
import org.apache.hadoop.util.LineReader

import java.io.InputStream

/** Line input with a length cap that never loses a line, unlike Hadoop's own cap (`mapreduce.input.
  * linerecordreader.line.maxlength`), which skips a long line with only a log message.
  *
  * A line longer than [[ConfKeys.MaxLineBytes]] arrives cut to the cap, so memory stays bounded. A
  * value exactly at the cap therefore means "too long", and J02's mapper rejects it as
  * `record-too-large`. A later job's input is this pipeline's own output: a cut line fails its
  * contract and is refused there, or fails the task, and is never dropped.
  *
  * A compressed file is one split.
  */
final class BoundedLineInputFormat extends TextInputFormat:
  override protected def isSplitable(context: JobContext, file: Path): Boolean =
    new CompressionCodecFactory(context.getConfiguration).getCodec(file) == null

  override def createRecordReader(
      split: InputSplit,
      context: TaskAttemptContext
  ): RecordReader[LongWritable, Text] = new BoundedLineRecordReader

object BoundedLineInputFormat:
  val DefaultMaxLineBytes: Int = 64 * 1024 * 1024

final class BoundedLineRecordReader extends RecordReader[LongWritable, Text]:
  private val Bom: Array[Byte] = Array(0xef.toByte, 0xbb.toByte, 0xbf.toByte)
  private var reader: LineReader = scala.compiletime.uninitialized
  private var stream: InputStream = scala.compiletime.uninitialized
  private var decompressor: Decompressor = null
  private var cap = 0
  private var start = 0L
  private var end = 0L
  private var position = 0L
  private val key = new LongWritable()
  private val value = new Text()

  override def initialize(split: InputSplit, context: TaskAttemptContext): Unit =
    val fileSplit = split.asInstanceOf[FileSplit]
    val conf = context.getConfiguration
    cap = conf.getInt(ConfKeys.MaxLineBytes, BoundedLineInputFormat.DefaultMaxLineBytes)
    val path = fileSplit.getPath
    val in: FSDataInputStream = path.getFileSystem(conf).open(path)
    val codec = new CompressionCodecFactory(conf).getCodec(path)
    start = fileSplit.getStart
    if codec != null then
      decompressor = org.apache.hadoop.io.compress.CodecPool.getDecompressor(codec)
      stream = codec.createInputStream(in, decompressor)
      end = Long.MaxValue
      reader = new LineReader(stream, conf)
    else
      end = start + fileSplit.getLength
      stream = in
      in.seek(start)
      reader = new LineReader(in, conf)
      // A line that began in the previous split belongs to it. A previous split reads a line that
      // starts exactly at its end, so this always skips one, which keeps every line in one split.
      if start != 0 then start += reader.readLine(new Text(), 0, Int.MaxValue).toLong
    position = start
    // An empty split owns no line, not even one that starts exactly at its end.
    if codec == null && fileSplit.getLength == 0 then end = position - 1

  override def nextKeyValue(): Boolean =
    if position > end then false
    else if position == 0 then readFirstLine()
    else
      key.set(position)
      val consumed = reader.readLine(value, cap, Int.MaxValue)
      position += consumed
      consumed > 0

  /** A UTF-8 byte order mark at the start of a file is not part of its first line, which Hadoop's own
    * `LineRecordReader` also skips. Three bytes of room keep the cap exact either way. The key is
    * where the line itself starts, so that a reject's offset locates its raw text.
    */
  private def readFirstLine(): Boolean =
    val room = if cap > Int.MaxValue - Bom.length then cap else cap + Bom.length
    val consumed = reader.readLine(value, room, Int.MaxValue)
    position += consumed
    val bytes = value.getBytes
    val hasBom = value.getLength >= Bom.length &&
      java.util.Arrays.equals(bytes, 0, Bom.length, Bom, 0, Bom.length)
    if hasBom then
      value.set(value.copyBytes().drop(Bom.length))
      key.set(Bom.length.toLong)
    else
      key.set(0L)
      if value.getLength > cap then value.set(value.copyBytes().take(cap))
    consumed > 0

  override def getCurrentKey: LongWritable = key
  override def getCurrentValue: Text = value

  override def getProgress: Float =
    if end == start || end == Long.MaxValue then 0f
    else math.min(1f, (position - start).toFloat / (end - start).toFloat)

  override def close(): Unit =
    if reader != null then reader.close()
    if decompressor != null then
      org.apache.hadoop.io.compress.CodecPool.returnDecompressor(decompressor)
