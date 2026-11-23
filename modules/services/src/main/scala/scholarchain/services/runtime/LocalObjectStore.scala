package scholarchain.services.runtime

import scholarchain.storage.StorageError
import scholarchain.storage.ports.{ObjectInfo, ObjectStore, PutOutcome}

import java.nio.ByteBuffer
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.{
  AccessDeniedException,
  FileSystemException,
  Files,
  LinkOption,
  NoSuchFileException,
  Path,
  StandardOpenOption
}
import scala.util.control.NonFatal

/** A read-only [[ObjectStore]] over one local snapshot run directory (LOCAL runs only; review
  * m10). It replaces storage's in-memory test fake in production code. It is not an AWS adapter:
  * it reads local files and builds no client.
  *
  *   - `manifestKey` (the run prefix plus `snapshot-manifest.json`) maps to `root`'s manifest
  *     file; a key below `prefix` maps to `root` plus the key's relative path; any other key is
  *     absent.
  *   - A relative path with an empty, `.` or `..` segment is absent, and the resolved file must
  *     stay below `root` after normalisation, so no key reaches outside the run directory.
  *   - `get` (gap 25) opens the file itself with `NOFOLLOW_LINKS`, so a final path component
  *     that is (or is swapped for) a symbolic link is never opened, and checks that the real path
  *     of the file's directory lies below the real root both before and after opening. It then
  *     reads through a bounded loop on the opened channel and refuses (`TooLarge`) a file whose
  *     size or whose bytes actually read exceed `maxBytes`, so a file that grows or is replaced
  *     after the size check is never returned above the bound.
  *   - Writes and listing are refused (`Unsupported`). Errors name the failure class only.
  */
final class LocalObjectStore(root: Path, prefix: String, manifestKey: String, maxBytes: Long)
    extends ObjectStore:
  private val base = root.toAbsolutePath.normalize()
  private lazy val realBase = base.toRealPath()
  val bucket: String = "local-snapshot"

  /** The lexical file of `key`, below `base`; no file-system access. */
  private def lexical(key: String): Option[Path] =
    if key == null then None
    else
      val rel =
        if key == manifestKey then Some(manifestKey.drop(prefix.length))
        else if key.startsWith(prefix) then Some(key.drop(prefix.length))
        else None
      rel
        .filter(LocalObjectStore.relativeOk)
        .map(r => base.resolve(r).normalize())
        .filter(p => p.startsWith(base) && p != base)

  /** Whether the real (link-resolved) directory of `p` lies below the real root. */
  private def directoryInside(p: Path): Boolean =
    val dir = p.getParent
    dir != null && Files.isDirectory(dir) && dir.toRealPath().startsWith(realBase)

  private def fileOf(key: String): Option[Path] =
    lexical(key)
      // Review m-2: a symbolic link anywhere on the path must not lead outside the run
      // directory; the real (link-resolved) path must stay below the real root.
      .filter(p => Files.exists(p) && p.toRealPath().startsWith(realBase))

  private def failed(op: String, e: Throwable) =
    Left(StorageError.ServiceFailure(s"local:$op", e.getClass.getSimpleName))

  def head(key: String): Either[StorageError, Option[ObjectInfo]] =
    try
      Right(
        fileOf(key)
          .filter(Files.isRegularFile(_, LinkOption.NOFOLLOW_LINKS))
          .map(f => ObjectInfo(key, Files.size(f), None))
      )
    catch case NonFatal(e) => failed("head", e)

  def get(key: String): Either[StorageError, Option[Array[Byte]]] =
    try
      lexical(key).filter(directoryInside) match
        case None => Right(None)
        case Some(f) =>
          LocalObjectStore.readBounded(f, maxBytes, () => directoryInside(f)) match
            case LocalObjectStore.Read.Absent => Right(None)
            case LocalObjectStore.Read.Over(n) =>
              Left(StorageError.TooLarge("local", "get", n, maxBytes))
            case LocalObjectStore.Read.Bytes(b) => Right(Some(b))
    catch case NonFatal(e) => failed("get", e)

  def putImmutable(
      key: String,
      bytes: Array[Byte],
      contentType: String
  ): Either[StorageError, PutOutcome] =
    Left(StorageError.Unsupported("the local snapshot store is read-only"))

  def list(prefix: String, maxKeys: Int): Either[StorageError, Seq[String]] =
    Left(StorageError.Unsupported("the local snapshot store does not list"))

  override def toString: String = "LocalObjectStore(<local run directory>)"

object LocalObjectStore:
  /** A non-empty relative path with no empty, `.` or `..` segment and no backslash. */
  def relativeOk(rel: String): Boolean =
    rel != null && rel.nonEmpty && !rel.contains('\\') &&
      rel.split("/", -1).forall(s => s.nonEmpty && s != "." && s != "..")

  /** The outcome of [[readBounded]]. */
  enum Read:
    /** The whole file, at most `maxBytes` long. */
    case Bytes(bytes: Array[Byte])

    /** Missing, not a regular file, a symbolic link, or outside the allowed directory. */
    case Absent

    /** More than `maxBytes`: the size seen (at least `maxBytes + 1`). */
    case Over(bytes: Long)

  private val Chunk = 64 * 1024

  /** Reads `p` without following a symbolic link in its final component and without reading more
    * than `maxBytes + 1` bytes (gap 25).
    *
    *   1. `p` must be a regular file, read without following links; otherwise [[Read.Absent]].
    *   2. The file is opened with `NOFOLLOW_LINKS` (`O_NOFOLLOW`): if it was swapped for a link
    *      after step 1, the open fails and the result is [[Read.Absent]]. A refused permission is
    *      an error, not absence.
    *   3. `stillInside` is checked after opening (for example the real path of the directory
    *      below a root); `false` gives [[Read.Absent]].
    *   4. The opened channel is read in chunks; once more than `maxBytes` bytes have been read
    *      (or its size already exceeds `maxBytes`) the result is [[Read.Over]], whatever the size
    *      seen before opening.
    */
  def readBounded(p: Path, maxBytes: Long, stillInside: () => Boolean = () => true): Read =
    val attrs =
      try Some(Files.readAttributes(p, classOf[BasicFileAttributes], LinkOption.NOFOLLOW_LINKS))
      catch case _: NoSuchFileException => None
    if !attrs.exists(_.isRegularFile) then Read.Absent
    else
      val opened =
        try Some(Files.newByteChannel(p, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS))
        catch
          case e: AccessDeniedException => throw e
          // ELOOP (a link in the final component) or the file vanished: it was swapped.
          case _: FileSystemException => None
      opened match
        case None => Read.Absent
        case Some(ch) =>
          try
            if !stillInside() then Read.Absent
            else
              val size = ch.size()
              if size > maxBytes then Read.Over(size)
              else
                val limit = if maxBytes == Long.MaxValue then maxBytes else maxBytes + 1
                val initial = math.min(math.min(size + 1, limit), 1L << 20).toInt.max(16)
                val out = java.io.ByteArrayOutputStream(initial)
                val buf = ByteBuffer.allocate(Chunk)
                var total = 0L
                var eof = false
                while !eof && total < limit do
                  buf.clear()
                  buf.limit(math.min(Chunk.toLong, limit - total).toInt)
                  val n = ch.read(buf)
                  if n < 0 then eof = true
                  else
                    out.write(buf.array(), 0, n)
                    total += n
                if total > maxBytes then Read.Over(total) else Read.Bytes(out.toByteArray)
          finally ch.close()
