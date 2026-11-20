package scholarchain.rag.ingest

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path, StandardOpenOption}
import scala.util.Try

/** The `--report-out` file of the rag entry points. A report is run evidence, so it is never
  * overwritten and never lost silently:
  *
  *   - [[precheck]] runs before any work: an existing file or a missing parent directory is
  *     refused (the mains exit 2), so a run never starts whose report could not be kept;
  *   - [[write]] creates the file (`CREATE_NEW`); if that still fails (for example a file created
  *     meanwhile), the main reports it and exits 1 even when the run itself succeeded.
  */
object ReportOut:
  def precheck(path: Option[Path]): Either[String, Unit] = path match
    case None => Right(())
    case Some(p) if Files.exists(p) =>
      Left(s"--report-out $p already exists; reports are never overwritten, choose a new file")
    case Some(p) =>
      val parent = Option(p.toAbsolutePath.getParent)
      if parent.forall(Files.isDirectory(_)) then Right(())
      else Left(s"--report-out $p: the parent directory does not exist")

  def write(path: Option[Path], json: String): Either[String, Unit] = path match
    case None => Right(())
    case Some(p) =>
      Try(Files.write(p, json.getBytes(UTF_8), StandardOpenOption.CREATE_NEW)).toEither.left
        .map(e =>
          s"report NOT written to $p (${e.getClass.getSimpleName}); the run's JSON is on stdout only"
        )
        .map(_ => ())
