package scholarchain.services.runtime

import scholarchain.storage.StorageError
import scholarchain.storage.ports.{ObjectInfo, ObjectStore, PutOutcome}

import java.nio.file.{Files, Path}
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
  *   - `get` refuses a file above `maxBytes` before reading it.
  *   - Writes and listing are refused (`Unsupported`). Errors name the failure class only.
  */
final class LocalObjectStore(root: Path, prefix: String, manifestKey: String, maxBytes: Long)
    extends ObjectStore:
  private val base = root.toAbsolutePath.normalize()
  private lazy val realBase = base.toRealPath()
  val bucket: String = "local-snapshot"

  private def fileOf(key: String): Option[Path] =
    if key == null then None
    else
      val rel =
        if key == manifestKey then Some(manifestKey.drop(prefix.length))
        else if key.startsWith(prefix) then Some(key.drop(prefix.length))
        else None
      rel
        .filter(LocalObjectStore.relativeOk)
        .map(r => base.resolve(r).normalize())
        .filter(_.startsWith(base))
        // Review m-2: a symbolic link anywhere on the path must not lead outside the run
        // directory; the real (link-resolved) path must stay below the real root.
        .filter(p => Files.exists(p) && p.toRealPath().startsWith(realBase))

  private def failed(op: String, e: Throwable) =
    Left(StorageError.ServiceFailure(s"local:$op", e.getClass.getSimpleName))

  def head(key: String): Either[StorageError, Option[ObjectInfo]] =
    try
      Right(
        fileOf(key).filter(Files.isRegularFile(_)).map(f => ObjectInfo(key, Files.size(f), None))
      )
    catch case NonFatal(e) => failed("head", e)

  def get(key: String): Either[StorageError, Option[Array[Byte]]] =
    try
      fileOf(key).filter(Files.isRegularFile(_)) match
        case None => Right(None)
        case Some(f) if Files.size(f) > maxBytes =>
          Left(StorageError.TooLarge("local", "get", Files.size(f), maxBytes))
        case Some(f) => Right(Some(Files.readAllBytes(f)))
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
