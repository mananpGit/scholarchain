package scholarchain.hadoop.dblp

import java.io.{ByteArrayInputStream, ByteArrayOutputStream, InputStream}
import java.security.MessageDigest

/** One top-level record found in the byte stream. `complete` means its own close tag was seen.
  * When `tooLarge`, `bytes` is empty, `sha256` is the checksum of all `byteCount` bytes (no more than
  * the limit is ever held), and `preview` is the first bytes, enough to name the record.
  */
final case class RawDblpRecord(
    offset: Long,
    tag: String,
    bytes: Array[Byte],
    complete: Boolean,
    tooLarge: Boolean,
    byteCount: Long = 0L,
    sha256: Option[String] = None,
    preview: Array[Byte] = Array.emptyByteArray
)

/** Finds top-level dblp records by scanning a document from its first byte. Markup bytes are ASCII
  * in dblp's ISO-8859-1 and in UTF-8, so the scan works on bytes.
  *
  * '''The guarantee.''' The records are a pure function of the file's bytes, because `in` always
  * starts at byte 0, whatever the split. `startOffset` and `endOffset` only choose which records this
  * scanner returns: those whose opening `<` is in `[startOffset, endOffset)`. So every record has
  * exactly one owner at every split point, including for a comment or CDATA section between records
  * holding a record shape, which no reader starting mid-file could recognise. The cost is that a
  * split of a plain XML file reads the file from its start up to its own end. dblp's dump is gzip,
  * which saves only this re-scan: a gzip file is one split, so one mapper reads the whole dump, a
  * scale limit with no run at that size. Bytes before a split's start are scanned but not held.
  *
  * '''What a record is.''' Any element directly under the root, known type or not, so an unknown
  * type reaches the normalizer and is rejected rather than skipped. The first element is the root
  * unless its name is a dblp record type or it has a `key` or `mdate` attribute, and `dblp` is never a
  * record.
  *
  * '''Inside a record.''' Comments, processing instructions, and CDATA are skipped as text. A depth
  * count of the record's own name means a nested tag of that name does not end it. Any other tag only
  * passes through, and the XML parser refuses one that does not balance. A nested tag of the record's
  * own name left unclosed therefore leaves the record incomplete.
  *
  * '''Resynchronising.''' An open tag holding a `key` or `mdate` attribute starts a new record even
  * inside another. This assumes that only dblp's top-level elements have those attributes, which was
  * seen only in the 32 MiB prefix and was not checked against `dblp.dtd`. The record it interrupts
  * ends as incomplete. So, if that assumption holds, a missing close tag costs one record, apart
  * from the limits below. A nested `<book>` with neither attribute is only markup. A `<` inside an attribute value is not legal XML, so it ends
  * the open tag there: an unbalanced quote also costs one record.
  *
  * '''Limits.'''
  *   - A record with no close tag whose successor has neither attribute absorbs that successor. Both
  *     are then refused by the XML parser, and the scan resynchronises at the next open tag with
  *     either attribute.
  *   - A nested element with a `key` or `mdate` attribute splits its record: the host is incomplete,
  *     and what follows is read as records. Telling them from a missing close tag is not possible
  *     here. None occurs in the 32 MiB prefix, but that prefix is 3.0% of the compressed snapshot with
  *     almost no journals, so this is untested on the full distribution. See the README's limits.
  *   - A `key` or `mdate` attribute past the 1 MiB open-tag cap is not seen. Under the root the tag
  *     is a record anyway. After a record with no close tag, it does not interrupt that record, so
  *     the two end as one incomplete record, and the scan resynchronises at the next signal.
  *   - An unterminated comment, instruction, or CDATA section swallows the rest of the file, as XML
  *     gives no way to recover. [[endedInsideMarkup]] says so. An unbalanced quote in the `DOCTYPE` does
  *     the same.
  *
  * Instances are single-threaded and hold no state beyond the current stream.
  */
final class DblpRecordScanner(
    in: InputStream,
    startOffset: Long,
    endOffset: Long,
    maxRecordBytes: Int,
    maxPrologBytes: Int = DblpRecordScanner.DefaultMaxPrologBytes
):
  import DblpRecordScanner.*

  private val buffer = new Array[Byte](65536)
  private var bufferLength = 0
  private var bufferPosition = 0
  private var position = 0L
  private var finished = false
  private var seenElement = false
  private var cutAt = -1L
  private var pending = Option.empty[OpenTag]
  private var sink: RecordSink = null
  private val prolog = new ByteArrayOutputStream()

  /** The bytes before the first element, up to the limit. Complete once a record was returned. */
  def prologBytes: Array[Byte] = prolog.toByteArray

  /** True once the stream has ended inside markup that never closed, at an offset this scanner owns,
    * so one split of a file reports it, however many read that far.
    *
    *   - At top level: a tag name cut short (`<artic`, which could have become anything), the root's
    *     own tag, a comment, an instruction, or a declaration. No record opened, so there is nothing
    *     to reject.
    *   - Inside a record: a comment, an instruction, CDATA, or a declaration. That record is rejected
    *     as incomplete, but every byte after the opening was swallowed, so any records there were
    *     never read. This is the signal for that.
    *
    * A whole record name or any attribute at top level does open a record, which is then incomplete.
    */
  def endedInsideMarkup: Boolean = cutAt >= startOffset && cutAt < endOffset && cutAt >= 0

  private def read(): Int =
    if bufferPosition >= bufferLength then
      bufferLength = in.read(buffer, 0, buffer.length)
      bufferPosition = 0
    if bufferLength <= 0 then -1
    else
      val b = buffer(bufferPosition) & 0xff
      bufferPosition += 1
      position += 1
      if !seenElement && prolog.size < maxPrologBytes then prolog.write(b)
      b

  /** Only the byte just read can be pushed back, and it is still in the buffer. */
  private def pushBack(): Unit =
    bufferPosition -= 1
    position -= 1

  private def emit(b: Int): Unit = if sink != null then sink.add(b)

  /** The next record this scanner owns, or `None` when no more records open before the end. */
  def next(): Option[RawDblpRecord] =
    var result = Option.empty[RawDblpRecord]
    while result.isEmpty && !finished do
      val opened = if pending.isDefined then pending else nextTopLevel()
      pending = None
      opened match
        case None => finished = true
        case Some(t) if t.offset >= endOffset => finished = true
        case Some(t) =>
          val record = capture(t, keep = t.offset >= startOffset)
          if t.offset >= startOffset then result = Some(record)
    result

  /** Reads through `terminator`, copying to the sink. False if the stream ends first. */
  private def readThrough(terminator: Array[Byte]): Boolean =
    var matched = 0
    var found = false
    var eof = false
    while !found && !eof do
      val b = read()
      if b < 0 then eof = true
      else
        emit(b)
        while matched > 0 && b != (terminator(matched) & 0xff) do
          matched = fallback(terminator, matched)
        if b == (terminator(matched) & 0xff) then matched += 1
        if matched == terminator.length then found = true
    found

  /** After `<!`: a comment, a CDATA section, or a declaration. False if the stream ends inside.
    *
    * Only a `DOCTYPE` before the first element has quotes and an internal subset to track. Anything
    * else that starts `<!` ends at its first `>`, so a stray apostrophe in one cannot swallow the
    * records after it.
    */
  private def skipDeclaration(): Boolean =
    val first = read()
    if first < 0 then false
    else
      emit(first)
      if first == '[' then
        // Only the whole `<![CDATA[` opens a section. Any other `<![` ends at its first `>`.
        var matched = 0
        var c = 0
        while matched < CdataStart.length && {
            c = read()
            c == (CdataStart(matched) & 0xff)
          }
        do
          emit(c)
          matched += 1
        if matched == CdataStart.length then readThrough(CdataEnd)
        else if c < 0 then false
        else
          emit(c)
          c == '>' || readThrough(DeclarationEnd)
      else if first == '-' then
        val second = read()
        if second >= 0 then emit(second)
        if second == '-' then readThrough(CommentEnd)
        else second >= 0 && (second == '>' || readThrough(DeclarationEnd))
      else
        val word = new java.lang.StringBuilder()
        var c = first
        while c >= 0 && c != '>' && c != '<' && !isSpace(c) && word.length < MaxNameLength do
          word.append(c.toChar)
          c = read()
          if c >= 0 then emit(c)
        if c < 0 then false
        else if word.toString == "DOCTYPE" && !seenElement then skipDoctype(c)
        else c == '>' || readThrough(DeclarationEnd)

  /** A DOCTYPE, possibly with an internal subset holding its own declarations and comments. */
  private def skipDoctype(first: Int): Boolean =
    var depth = 1
    var quote = -1
    var c = first
    while depth > 0 && c >= 0 do
      if quote >= 0 then { if c == quote then quote = -1 }
      else if c == '"' || c == '\'' then quote = c
      else if c == '>' then depth -= 1
      else if c == '<' then
        val next = read()
        if next >= 0 then emit(next)
        if next == '!' then
          val afterBang = read()
          if afterBang >= 0 then emit(afterBang)
          if afterBang == '-' then
            val second = read()
            if second >= 0 then emit(second)
            if !readThrough(CommentEnd) then c = -1
          else
            depth += 1
            if afterBang == '"' || afterBang == '\'' then quote = afterBang
        else if next == '?' then { if !readThrough(PiEnd) then c = -1 }
        else depth += 1
      if depth > 0 && c >= 0 then
        c = read()
        if c >= 0 then emit(c)
    depth == 0

  /** An open tag, with `<` and the first name byte read. Its bytes are held rather than emitted,
    * because if it starts a new record they belong to that record.
    */
  private def readOpenTag(offset: Long, first: Int): OpenTag =
    val bytes = new ByteArrayOutputStream(64)
    bytes.write('<')
    bytes.write(first)
    val name = new java.lang.StringBuilder().append(first.toChar)
    var c = read()
    while c >= 0 && isNameByte(c) && name.length < MaxNameLength do
      name.append(c.toChar)
      bytes.write(c)
      c = read()

    // Holding stops at the cap, so a huge attribute value cannot hold memory past the limit, and
    // `finishTag` reads the rest. An attribute past the cap is not seen, because by then the tag's
    // bytes would have to be held to give them to a new record.
    val token = new java.lang.StringBuilder()
    var tokenEnded = false
    var signal = false
    var quote = -1
    var previous = -1
    var selfClosed = false
    var eof = false
    var capped = false
    var done = false
    while !done do
      if c < 0 then
        eof = true
        done = true
      else if c == '<' then
        // Never legal in a tag, quoted or not. The open tag ends here, and the `<` is read again.
        pushBack()
        done = true
      else
        bytes.write(c)
        if quote >= 0 then { if c == quote then quote = -1 }
        else if c == '"' || c == '\'' then quote = c
        else if c == '>' then
          selfClosed = previous == '/'
          done = true
        else if c == '=' then
          val attribute = token.toString
          if attribute == "key" || attribute == "mdate" then signal = true
          token.setLength(0)
          tokenEnded = false
        else if isNameByte(c) then
          if tokenEnded then
            token.setLength(0)
            tokenEnded = false
          if token.length < MaxNameLength then token.append(c.toChar)
        else tokenEnded = true
        previous = c
        if !done && bytes.size >= MaxOpenTagBytes then
          capped = true
          done = true
        if !done then c = read()
    OpenTag(
      offset,
      name.toString,
      bytes.toByteArray,
      selfClosed,
      signal,
      eof,
      capped,
      quote,
      previous
    )

  /** The rest of a capped tag, copied to the sink: whether it self-closed, and whether the stream
    * ended first. The rules are those of [[readOpenTag]].
    */
  private def finishTag(tag: OpenTag): (Boolean, Boolean) =
    var quote = tag.quote
    var previous = tag.lastByte
    var selfClosed = false
    var eof = false
    var done = false
    while !done do
      val c = read()
      if c < 0 then
        eof = true
        done = true
      else if c == '<' then
        pushBack()
        done = true
      else
        emit(c)
        if quote >= 0 then { if c == quote then quote = -1 }
        else if c == '"' || c == '\'' then quote = c
        else if c == '>' then
          selfClosed = previous == '/'
          done = true
        previous = c
    (selfClosed, eof)

  /** A close tag, with `</` read and copied. Empty unless its `>` was reached, as a close tag cut
    * short has not closed anything.
    */
  private def readCloseName(): String =
    val name = new java.lang.StringBuilder()
    var c = read()
    while c >= 0 && c != '>' && c != '<' do
      emit(c)
      if isNameByte(c) && name.length <= MaxNameLength then name.append(c.toChar)
      c = read()
    if c == '>' then
      emit(c)
      name.toString
    else
      if c == '<' then pushBack()
      ""

  /** The next element under the root. See [[endedInsideMarkup]] for a stream ending inside markup. */
  private def nextTopLevel(): Option[OpenTag] =
    var result = Option.empty[OpenTag]
    var done = false
    while !done do
      val b = read()
      if b < 0 then done = true
      else if b == '<' then
        val offset = position - 1
        val c = read()
        if c < 0 then
          cutAt = offset
          done = true
        else if c == '!' then
          if !skipDeclaration() then
            cutAt = offset
            done = true
        else if c == '?' then
          if !readThrough(PiEnd) then
            cutAt = offset
            done = true
        else if c == '/' then readCloseName()
        else if isNameByte(c) then
          val tag = readOpenTag(offset, c)
          val nameOnly = tag.eof && tag.bytes.length == tag.name.length + 1
          // A first element is the root unless something says that it is a record.
          val isRoot =
            tag.name == Root || (!seenElement && !RecordTags(tag.name) && !tag.startsRecord)
          if tag.eof && (isRoot || (nameOnly && !RecordTags(tag.name))) then
            cutAt = offset
            done = true
          else
            seenElement = true
            if !isRoot then
              result = Some(tag)
              done = true
            else if tag.capped && finishTag(tag)._2 then
              cutAt = offset
              done = true
        else pushBack()
    result

  /** Reads through the matching close tag, or to where the record has to end. Only the record's own
    * name is tracked, as a depth count, so the cost is linear and nothing grows with nesting. A child
    * left unclosed cannot delay the close of the record it is in.
    */
  private def capture(open: OpenTag, keep: Boolean): RawDblpRecord =
    sink = if keep then new RecordSink(maxRecordBytes) else null
    if sink != null then sink.add(open.bytes)
    val (openSelfClosed, openEof) =
      if open.capped then finishTag(open) else (open.selfClosed, open.eof)
    var complete = openSelfClosed
    var ended = openSelfClosed || openEof
    var depth = 1L
    while !ended do
      val b = read()
      if b < 0 then ended = true
      else if b != '<' then emit(b)
      else
        val offset = position - 1
        val c = read()
        if c < 0 then
          emit('<')
          ended = true
        else if c == '!' then
          emit('<')
          emit('!')
          if !skipDeclaration() then
            cutAt = offset
            ended = true
        else if c == '?' then
          emit('<')
          emit('?')
          if !readThrough(PiEnd) then
            cutAt = offset
            ended = true
        else if c == '/' then
          emit('<')
          emit('/')
          val name = readCloseName()
          if name == open.name then
            depth -= 1
            if depth == 0 then
              complete = true
              ended = true
          else if name == Root then ended = true
        else if isNameByte(c) then
          val tag = readOpenTag(offset, c)
          if tag.startsRecord then
            pending = Some(tag)
            ended = true
          else
            if sink != null then sink.add(tag.bytes)
            val (selfClosed, eof) =
              if tag.capped then finishTag(tag) else (tag.selfClosed, tag.eof)
            if eof then ended = true
            else if !selfClosed && tag.name == open.name then depth += 1
        else
          emit('<')
          pushBack()
    val record =
      if sink == null then
        RawDblpRecord(open.offset, open.name, Array.emptyByteArray, complete, false)
      else sink.result(open.offset, open.name, complete)
    sink = null
    record

object DblpRecordScanner:
  /** Names this module treats as dblp record types: the eight the raw prefix has with a `key` or
    * `mdate` attribute, plus `www` and `person` from the dataset manifest's `work_exclusions`. It was
    * not checked against `dblp.dtd`, which is not in this repository. It only tells a first element
    * from a root: any other element under the root is also a record.
    */
  val RecordTags: Set[String] = Set(
    "article",
    "inproceedings",
    "proceedings",
    "book",
    "incollection",
    "phdthesis",
    "mastersthesis",
    "www",
    "person",
    "data"
  )

  val DefaultMaxPrologBytes: Int = 1024 * 1024

  private val Root = "dblp"
  private val MaxNameLength = 256
  private val PreviewBytes = 1024
  private val MaxOpenTagBytes = 1024 * 1024
  private val CommentEnd = "-->".getBytes("US-ASCII")
  private val CdataStart = "CDATA[".getBytes("US-ASCII")
  private val CdataEnd = "]]>".getBytes("US-ASCII")
  private val PiEnd = "?>".getBytes("US-ASCII")
  private val DeclarationEnd = ">".getBytes("US-ASCII")

  private def isSpace(c: Int): Boolean = c == ' ' || c == '\n' || c == '\t' || c == '\r'

  private def isNameByte(c: Int): Boolean =
    (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') || c == '_' ||
      c == '-' || c == '.' || c == ':' || c >= 0x80

  /** Longest proper prefix of `term[0, matched)` that is also its suffix. */
  private def fallback(term: Array[Byte], matched: Int): Int =
    var k = matched - 1
    while k > 0 && !java.util.Arrays.equals(term, 0, k, term, matched - k, matched) do k -= 1
    k

  private final case class OpenTag(
      offset: Long,
      name: String,
      bytes: Array[Byte],
      selfClosed: Boolean,
      signal: Boolean,
      eof: Boolean,
      capped: Boolean = false,
      quote: Int = -1,
      lastByte: Int = -1
  ):
    def startsRecord: Boolean = signal

  /** Holds a record's bytes up to the limit. Past it, holds a checksum and a preview only. */
  private final class RecordSink(limit: Int):
    private val held = new ByteArrayOutputStream(1024)
    private var count = 0L
    private var digest: MessageDigest = null
    private var preview = Array.emptyByteArray

    def add(b: Int): Unit =
      count += 1
      if digest != null then digest.update(b.toByte)
      else if count > limit then
        digest = MessageDigest.getInstance("SHA-256")
        val so_far = held.toByteArray
        digest.update(so_far)
        digest.update(b.toByte)
        preview = so_far.take(PreviewBytes)
        held.reset()
      else held.write(b)

    def add(bytes: Array[Byte]): Unit = bytes.foreach(b => add(b & 0xff))

    def result(offset: Long, tag: String, complete: Boolean): RawDblpRecord =
      if digest == null then RawDblpRecord(offset, tag, held.toByteArray, complete, false, count)
      else
        val hex = digest.digest().map(b => f"${b & 0xff}%02x").mkString
        RawDblpRecord(
          offset,
          tag,
          Array.emptyByteArray,
          complete,
          true,
          count,
          Some("sha256:" + hex),
          preview
        )

  /** The offset of a document's first record, or `None` if none opens within the bytes given. */
  def firstRecordOffset(bytes: Array[Byte], length: Int): Option[Long] =
    new DblpRecordScanner(new ByteArrayInputStream(bytes, 0, length), 0L, Long.MaxValue, 0)
      .next()
      .map(_.offset)
