package scholarchain.er.io

import java.io.{BufferedReader, BufferedWriter, InputStreamReader, OutputStreamWriter}
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path}
import java.util.zip.{GZIPInputStream, GZIPOutputStream}

/** Line-oriented readers and writers. Gzip output uses the JDK writer, which stores a zero
  * modification time, so equal content gives byte-identical files.
  */
object JsonLines:
  private val Buffer = 1 << 20

  def reader(p: Path): BufferedReader =
    val in = Files.newInputStream(p)
    val stream = if p.getFileName.toString.endsWith(".gz") then GZIPInputStream(in, Buffer) else in
    BufferedReader(InputStreamReader(stream, UTF_8), Buffer)

  /** Calls `f` on every non-empty line of `p`, with its 1-based line number. */
  def foreachLine(p: Path)(f: (String, Long) => Unit): Long =
    val r = reader(p)
    try
      var n = 0L
      var line = r.readLine()
      while line != null do
        n += 1
        if line.nonEmpty then f(line, n)
        line = r.readLine()
      n
    finally r.close()

  def writer(p: Path): BufferedWriter =
    Files.createDirectories(p.getParent)
    val out = Files.newOutputStream(p)
    val stream =
      if p.getFileName.toString.endsWith(".gz") then GZIPOutputStream(out, Buffer) else out
    BufferedWriter(OutputStreamWriter(stream, UTF_8), Buffer)

  def writeLines(p: Path, lines: Iterable[String]): Unit =
    val w = writer(p)
    try lines.foreach { l => w.write(l); w.write('\n') }
    finally w.close()
