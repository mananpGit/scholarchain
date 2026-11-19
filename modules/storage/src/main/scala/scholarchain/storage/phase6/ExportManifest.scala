package scholarchain.storage.phase6

import scholarchain.storage.{Sha256, StorageError}

import java.nio.file.{Files, Path}
import scala.util.control.NonFatal

/** One table of the Phase 6 export, as listed in `export-manifest.json`. */
final case class ExportTable(
    name: String,
    kind: String,
    key: Seq[String],
    windowed: Boolean,
    rows: Long,
    partitionColumns: Seq[String],
    columns: Seq[(String, String)]
):
  def columnType(c: String): Option[String] = columns.find(_._1 == c).map(_._2)

/** The parts of the Phase 6 export manifest the loaders rely on. The `sha256` of the manifest file
  * is the `manifestChecksum` of every load run's provenance.
  */
final case class ExportManifest(
    stage: String,
    runId: String,
    configHash: String,
    gitCommit: String,
    primaryRole: String,
    primaryIncludesProbabilisticMerges: Boolean,
    tables: Map[String, ExportTable],
    loaderRules: Seq[String],
    sha256: String,
    targetUri: String
):
  def table(name: String): Either[StorageError, ExportTable] =
    tables
      .get(name)
      .toRight(
        StorageError
          .InputFailure("export-manifest.json", s"table $name is not listed for $primaryRole")
      )

object ExportManifest:
  /** The only role loaded into Neptune and DynamoDB. `secondary-full` stays in S3. */
  val PrimaryRole: String = "primary-refined"

  def read(path: Path): Either[StorageError, ExportManifest] =
    try
      parse(
        new String(Files.readAllBytes(path), java.nio.charset.StandardCharsets.UTF_8),
        Sha256.ofFile(path)
      )
    catch
      case NonFatal(e) =>
        Left(StorageError.InputFailure(path.toString, String.valueOf(e.getMessage)))

  def parse(json: String, sha256: String): Either[StorageError, ExportManifest] =
    try
      val j = ujson.read(json)
      val primary = j("primary")
      val role = primary("role").str
      if role != PrimaryRole then
        Left(
          StorageError
            .InputFailure("export-manifest.json", s"primary role is $role, expected $PrimaryRole")
        )
      else
        val tables = primary("tables").arr.map { t =>
          val cols = t("columns").arr.map { c =>
            val s = c.str
            val i = s.indexOf(':')
            (s.substring(0, i), s.substring(i + 1))
          }
          t("table").str -> ExportTable(
            t("table").str,
            t("kind").str,
            t("key").arr.map(_.str).toSeq,
            t("windowed").bool,
            t("rows").num.toLong,
            t("partitionColumns").arr.map(_.str).toSeq,
            cols.toSeq
          )
        }
        Right(
          ExportManifest(
            j("stage").str,
            j("runId").str,
            j("configHash").str,
            j("gitCommit").str,
            role,
            primary("includeProbabilisticMerges").bool,
            tables.toMap,
            j.obj.get("loaderRules").map(_.arr.map(_.str).toSeq).getOrElse(Nil),
            sha256,
            j("targetUri").str
          )
        )
    catch
      case NonFatal(e) =>
        Left(StorageError.InputFailure("export-manifest.json", String.valueOf(e.getMessage)))

/** A parsed partition URI with a key fragment, the accepted Phase 6 convention:
  * `<target>/<role>/<table>/includeProbabilisticMerges=<m>/windowStart=<s>/windowEnd=<e>#<key>=<value>`.
  */
final case class PartitionPointer(
    role: String,
    table: String,
    includeProbabilisticMerges: Boolean,
    windowStart: Int,
    windowEnd: Int,
    fragmentKey: String,
    fragmentValue: String
)

object PartitionPointer:
  private val Shape =
    "^[a-z][a-z0-9+.-]*://[^#\\s]+/([a-z0-9-]+)/([a-z0-9_]+)/includeProbabilisticMerges=(true|false)/windowStart=(-?[0-9]+)/windowEnd=(-?[0-9]+)/?#([A-Za-z]+)=([^#\\s]+)$".r

  def parse(uri: String): Either[String, PartitionPointer] =
    if uri == null || uri.isBlank then Left("missing")
    else if uri.takeWhile(_ != '#').split('/').contains("..") then Left(s"'..' segment in $uri")
    else
      uri match
        case Shape(role, table, m, s, e, k, v) =>
          (s.toIntOption, e.toIntOption) match
            case (Some(ws), Some(we)) =>
              Right(PartitionPointer(role, table, m.toBoolean, ws, we, k, v))
            case _ => Left(s"malformed window in $uri")
        case _ => Left(s"malformed partition pointer: $uri")

/** Structural checks of the researcher maximum-team pointer, the same way coauthor pointers are
  * checked: a `researcher_max_team_work` partition of the expected role, merge flag and window,
  * with a `#researcherId=<id>` fragment naming the owning row's researcher, and no `..` segment.
  */
object TeamWorksPointer:
  def check(
      uri: String,
      role: String,
      includeProbabilisticMerges: Boolean,
      windowStart: Int,
      windowEnd: Int,
      researcherId: String
  ): Either[String, PartitionPointer] =
    PartitionPointer.parse(uri).left.map(e => s"malformed-maximum-team-works-uri: $e").flatMap {
      p =>
        val problems = Seq(
          Option.when(p.role != role)(s"role ${p.role}"),
          Option.when(p.table != "researcher_max_team_work")(s"table ${p.table}"),
          Option.when(p.includeProbabilisticMerges != includeProbabilisticMerges)(
            "includeProbabilisticMerges"
          ),
          Option.when(p.windowStart != windowStart || p.windowEnd != windowEnd)(
            s"window ${p.windowStart}-${p.windowEnd}"
          ),
          Option.when(p.fragmentKey != "researcherId" || p.fragmentValue != researcherId)(
            s"fragment ${p.fragmentKey}=${p.fragmentValue}"
          )
        ).flatten
        if problems.isEmpty then Right(p)
        else Left(s"maximum-team-works-uri-mismatch: ${problems.mkString(", ")}")
    }

/** Maps an evidence pointer written by Phase 6 to where the data really is.
  *
  * KNOWN ISSUE (Phase 6, not edited here): the manifest's `targetUri`, and every
  * `supportingWorksUri` / `maximumTeamWorksUri` in the rows, point at
  * `.../scholarchain/phase-06/export/...`, while the Round 4 files live under
  * `.../scholarchain/phase-06/stage-b/a01/round-4/export/...`. The loaders never store a manifest
  * pointer as if it were a location: they replace the manifest target root with the actual export
  * root (a CLI argument, never a committed value) and keep the partition path and the `#key=value`
  * fragment. The original value is kept only as provenance.
  *
  * Both roots are normalised to `s3://` (`s3a://` is the Spark spelling).
  */
final case class PointerMapping private (manifestTargetRoot: String, actualExportRoot: String):
  /** The pointer under the actual export root, or `Left(reason)` if it is not under the manifest
    * target root.
    */
  def map(pointer: String): Either[String, String] =
    val p = PointerMapping.norm(pointer)
    val from = manifestTargetRoot + "/"
    if p.startsWith(from) then Right(actualExportRoot + "/" + p.substring(from.length))
    else Left(s"not under the manifest target root $manifestTargetRoot")

  def toJson: ujson.Obj =
    ujson.Obj("manifestTargetRoot" -> manifestTargetRoot, "actualExportRoot" -> actualExportRoot)

object PointerMapping:
  private val Root = "^s3://[a-z0-9][a-z0-9.-]{1,61}[a-z0-9](/[A-Za-z0-9._=-]+)*$".r

  private[phase6] def norm(u: String): String =
    if u.startsWith("s3a://") then "s3://" + u.stripPrefix("s3a://") else u

  /** `actualExportRoot` is the S3 prefix of the Round 4 export (for example
    * `s3://<phase6-bucket>/scholarchain/phase-06/stage-b/a01/round-4/export`); it must differ from
    * the manifest's `targetUri`.
    */
  def of(
      manifestTargetUri: String,
      actualExportRoot: String
  ): Either[StorageError, PointerMapping] =
    val from = norm(manifestTargetUri).stripSuffix("/")
    val to = norm(actualExportRoot).stripSuffix("/")
    if !Root.matches(from) then
      Left(StorageError.InputFailure("targetUri", s"not an s3 prefix: $manifestTargetUri"))
    else if !Root.matches(to) || to.split('/').contains("..") then
      Left(StorageError.InputFailure("actual export root", s"not an s3 prefix: $actualExportRoot"))
    else if from == to then
      Left(
        StorageError.InputFailure(
          "actual export root",
          "equals the manifest targetUri; pass the real Round 4 export prefix"
        )
      )
    else Right(PointerMapping(from, to))
