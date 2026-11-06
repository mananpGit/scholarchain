package scholarchain.hadoop.pipeline

import org.apache.hadoop.conf.Configuration
import org.apache.hadoop.fs.Path
import scholarchain.core.model.ProvenanceCounter

import java.security.MessageDigest
import scala.util.Using

/** One file a run reads, as the driver found it before any job started. `entry` is `None` only in an
  * unverified run.
  */
final case class CheckedInput(
    uri: String,
    sha256: String,
    bytes: Long,
    entry: Option[ManifestInput]
):
  def synthetic: Boolean = entry.exists(_.synthetic)

  private def facts: String =
    val label = entry.flatMap(_.snapshotLabel).getOrElse("none")
    val parent = entry.flatMap(_.parentSnapshot).getOrElse("none")
    val path = entry.fold(uri)(_.path)
    s"$path|$sha256|label=$label|parent=$parent|synthetic=$synthetic|listed=${entry.isDefined}"

  /** Sits in the sidecar's counters, which are the provenance record's only open-ended list. The
    * value is the file's size in bytes. This run-level counter never goes on an embedded provenance.
    */
  def counter: ProvenanceCounter = ProvenanceCounter(InputVerification.CounterGroup, facts, bytes)

  /** Goes into `configHash`, so a changed file gives a different run ID, even when unverified. */
  def parameter: (String, String) = s"scholarchain.input.$uri" -> s"$sha256 $bytes"

/** One dataset's inputs and the snapshot label its outputs are filed under. */
final case class DatasetInputs(datasetId: String, snapshot: String, inputs: Seq[CheckedInput])

/** Checks every input against the manifest before any job starts. See `modules/hadoop/README.md`,
  * "Input verification".
  */
object InputVerification:
  val CounterGroup = "scholarchain.inputs"

  private def reference(digest: MessageDigest): String =
    "sha256:" + digest.digest().map(b => f"${b & 0xff}%02x").mkString

  /** `sha256:<hex>` of bytes already in memory, such as the manifest. */
  def sha256Reference(bytes: Array[Byte]): String =
    val digest = MessageDigest.getInstance("SHA-256")
    digest.update(bytes)
    reference(digest)

  /** Streams, as a raw input can be larger than an array. */
  private def hash(conf: Configuration, path: Path): (String, Long) =
    val digest = MessageDigest.getInstance("SHA-256")
    var total = 0L
    Using.resource(path.getFileSystem(conf).open(path)) { in =>
      val buffer = new Array[Byte](1 << 20)
      var n = in.read(buffer)
      while n >= 0 do
        digest.update(buffer, 0, n)
        total += n
        n = in.read(buffer)
    }
    (reference(digest), total)

  /** The manifest's paths are relative to the repository root, the parent of its `datasets/`. */
  private def rootOf(manifestUri: String): Either[String, java.nio.file.Path] =
    val uri = new Path(manifestUri).toUri
    val datasets = java.nio.file.Paths.get(uri.getPath).normalize.getParent
    if uri.getScheme != "file" then
      Left(
        s"the manifest $manifestUri is not a file: URI, so no input path can be resolved against it"
      )
    else if datasets == null || datasets.getFileName == null ||
      datasets.getFileName.toString != "datasets" || datasets.getParent == null
    then Left(s"the manifest $manifestUri is not in a repository's datasets/ directory")
    else Right(datasets.getParent)

  private def relativePath(root: java.nio.file.Path, uri: String): Option[String] =
    val file = java.nio.file.Paths.get(new Path(uri).toUri.getPath).normalize
    Option.when(file.startsWith(root))(root.relativize(file).toString)

  /** '''The one rule for which label a dataset's outputs are filed under.''' The label of its
    * non-synthetic input, which does not depend on input order. A synthetic-only dataset, or several
    * non-synthetic inputs with differing labels, has no right answer, so the run stops. A
    * non-synthetic entry with no label falls back to the dataset's manifest snapshot ID.
    *
    * `allowMixed` (`--allow-mixed-snapshot-labels`, off by default) changes one case only: when
    * every non-synthetic input has a label and the labels differ, the label is the distinct labels
    * sorted and joined with `+` (`PipelineDriver.joined`), which does not depend on input order. The
    * synthetic-only and no-snapshot cases, and a mix with a missing label, stop the run as before.
    */
  def snapshotLabel(
      datasetId: String,
      entries: Seq[ManifestInput],
      upstream: Option[String],
      allowMixed: Boolean = false
  ): Either[String, String] =
    val real = entries.filterNot(_.synthetic).map(_.snapshotLabel.orElse(upstream))
    real.distinct match
      case Seq(Some(label)) => Right(label)
      case labels if allowMixed && labels.size > 1 && labels.forall(_.isDefined) =>
        Right(PipelineDriver.joined(labels.flatten))
      case Seq() =>
        Left(
          s"dataset $datasetId has only synthetic inputs (${entries.map(_.path).sorted.mkString(", ")}), " +
            "so no input names its snapshot"
        )
      case Seq(None) => Left(s"dataset $datasetId has no snapshot in the manifest")
      case labels =>
        Left(
          s"dataset $datasetId has non-synthetic inputs with differing snapshot labels: " +
            labels.map(_.getOrElse("none")).sorted.mkString(", ")
        )

  private def checkOne(
      conf: Configuration,
      datasetId: String,
      uri: String,
      root: java.nio.file.Path,
      manifest: ManifestInfo
  ): Either[String, CheckedInput] =
    val scheme = new Path(uri).toUri.getScheme
    if scheme != "file" then
      Left(
        s"$uri: only file: inputs can be checked, because the manifest has no per-file entry for " +
          s"a $scheme URI. expected: a manifest entry; actual: none"
      )
    else
      val path = new Path(uri)
      val entry = relativePath(root, uri).flatMap(manifest.inputFor(datasetId, _))
      if !path.getFileSystem(conf).isFile(path) then
        Left(
          s"$uri: not a file. expected: ${entry.fold("no manifest entry")(_.sha256)}; actual: none"
        )
      else
        val (actual, bytes) = hash(conf, path)
        entry match
          case None =>
            Left(
              s"$uri: dataset $datasetId has no manifest entry for this path. " +
                s"expected: an entry; actual: $actual"
            )
          case Some(e) if e.sha256 != actual =>
            Left(
              s"$uri: checksum differs from the manifest. expected: ${e.sha256}; actual: $actual"
            )
          case Some(_) => Right(CheckedInput(uri, actual, bytes, entry))

  /** Throws before any job starts, naming every file that fails. */
  def verify(
      conf: Configuration,
      config: PipelineConfig,
      manifest: ManifestInfo
  ): Map[String, DatasetInputs] =
    val checked =
      if config.verifyInputs then verified(conf, config, manifest)
      else unverified(conf, config, manifest)
    checked match
      case Right(result) => result
      case Left(problems) =>
        throw IllegalArgumentException(
          s"input verification failed, so no job ran:\n  ${problems.mkString("\n  ")}"
        )

  private def verified(
      conf: Configuration,
      config: PipelineConfig,
      manifest: ManifestInfo
  ): Either[Seq[String], Map[String, DatasetInputs]] =
    rootOf(config.manifestUri).left.map(Seq(_)).flatMap { root =>
      val perDataset = config.inputs.toSeq.sortBy(_._1).map { (id, uris) =>
        val results = uris.distinct.sorted.map(checkOne(conf, id, _, root, manifest))
        val problems = results.collect { case Left(m) => m }
        if problems.nonEmpty then Left(problems)
        else
          val inputs = results.collect { case Right(i) => i }
          snapshotLabel(
            id,
            inputs.flatMap(_.entry),
            manifest.snapshots.get(id),
            config.allowMixedSnapshotLabels
          ).left
            .map(Seq(_))
            .map(label => id -> DatasetInputs(id, label, inputs))
      }
      val problems = perDataset.collect { case Left(ms) => ms }.flatten
      Either.cond(problems.isEmpty, perDataset.collect { case Right(d) => d }.toMap, problems)
    }

  /** The explicit route for generated inputs. Files are still hashed and recorded, and nothing is
    * compared. The flag is in `configHash` and the sidecar, so this cannot pass for a checked run.
    */
  private def unverified(
      conf: Configuration,
      config: PipelineConfig,
      manifest: ManifestInfo
  ): Either[Seq[String], Map[String, DatasetInputs]] =
    val perDataset = config.inputs.toSeq.sortBy(_._1).map { (id, uris) =>
      manifest.snapshots
        .get(id)
        .toRight(s"$id is not in the manifest")
        .map { snapshot =>
          val inputs = uris.distinct.sorted.map { uri =>
            val path = new Path(uri)
            val fs = path.getFileSystem(conf)
            val (sum, bytes) =
              if fs.exists(path) && fs.isFile(path) then hash(conf, path) else ("not-a-file", 0L)
            CheckedInput(uri, sum, bytes, None)
          }
          id -> DatasetInputs(id, snapshot, inputs)
        }
    }
    val problems = perDataset.collect { case Left(m) => m }
    Either.cond(problems.isEmpty, perDataset.collect { case Right(d) => d }.toMap, problems)
