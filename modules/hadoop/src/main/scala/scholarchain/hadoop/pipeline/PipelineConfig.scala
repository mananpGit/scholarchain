package scholarchain.hadoop.pipeline

/** The driver's arguments. Everything that can change an output is here and feeds `configHash`, so
  * two runs with different parameters never share an output path. Core declares no configuration
  * key for these: they are job parameters of this module.
  */
final case class PipelineConfig(
    outputRoot: String,
    manifestUri: String,
    gitCommit: String,
    gitDirty: Boolean,
    inputs: Map[String, Seq[String]],
    reducers: Int,
    maxBlockSize: Int,
    maxExactGroupSize: Int,
    oversizeTeamThreshold: Int,
    teamExpansionLimit: Int,
    yearMin: Int,
    yearMax: Int,
    dblpEncoding: String,
    allowTruncatedGzip: Boolean,
    mapOutputCodec: String,
    verifyInputs: Boolean = true,
    allowMixedSnapshotLabels: Boolean = false
):
  /** The values hashed into `configHash` by every job, keyed by parameter name.
    *
    * `allowMixedSnapshotLabels` is added only when it is set. It is left out when unset, so a
    * default run's parameters, configHash, and run IDs are byte-identical to those of a run before
    * the option existed. When set it changes the label outputs are filed under, so it is hashed.
    */
  def parameters: Map[String, String] = Map(
    "git.dirty" -> gitDirty.toString,
    "mapreduce.job.reduces" -> reducers.toString,
    "mapreduce.map.output.compress.codec" -> mapOutputCodec,
    "scholarchain.blocking.max-block-size" -> maxBlockSize.toString,
    "scholarchain.exact.max-group-size" -> maxExactGroupSize.toString,
    "scholarchain.team.oversize-threshold" -> oversizeTeamThreshold.toString,
    "scholarchain.team.expansion-limit" -> teamExpansionLimit.toString,
    "scholarchain.year.min" -> yearMin.toString,
    "scholarchain.year.max" -> yearMax.toString,
    "scholarchain.dblp.encoding" -> dblpEncoding,
    "scholarchain.dblp.allow-truncated-gzip" -> allowTruncatedGzip.toString,
    "scholarchain.inputs.verification" -> (if verifyInputs then "manifest" else "unverified")
  ) ++ (if allowMixedSnapshotLabels then
          Map(
            PipelineConfig.MixedSnapshotLabelsParameter -> PipelineConfig.MixedSnapshotLabelsValue
          )
        else Map.empty)

object PipelineConfig:
  val Selected: Seq[String] = Seq("dblp", "openalex", "crossref", "opencitations", "ror")

  /** Opt-in. See `InputVerification.snapshotLabel`. */
  val AllowMixedSnapshotLabelsFlag = "--allow-mixed-snapshot-labels"

  /** In `parameters` only when the flag is set. */
  val MixedSnapshotLabelsParameter = "scholarchain.inputs.snapshot-labels"
  val MixedSnapshotLabelsValue = "mixed-sorted-joined"

  val Usage: String =
    """Usage: PipelineDriver
      |  --output-root <uri>     absolute URI of the curated output root (s3 or file)
      |  --manifest <uri>        absolute URI of datasets/dataset-manifest.yaml
      |  --git-commit <40 hex>   full HEAD commit of the code that runs
      |  --git-dirty true|false  whether the tree differs from that commit
      |  --input <id>=<uri>[,<uri>...]   repeat per dataset: dblp openalex crossref opencitations ror
      |  [--reducers 4] [--max-block-size 1000] [--max-exact-group-size 5000]
      |  [--oversize-team-threshold 100] [--team-expansion-limit 5000]
      |  [--year-min 1000] [--year-max 2027] [--dblp-encoding ISO-8859-1]
      |  [--allow-truncated-gzip] [--map-output-codec org.apache.hadoop.io.compress.DefaultCodec]
      |  [--unverified-inputs]   for generated inputs only: skip the manifest checksum check. The run
      |                          records this, and it changes configHash and every run ID
      |  [--allow-mixed-snapshot-labels]  a dataset whose non-synthetic inputs carry differing
      |                          snapshot labels is filed under those labels sorted and joined
      |                          with '+', instead of stopping the run. Off by default. When set
      |                          it changes configHash and every run ID""".stripMargin

  private val ValueArguments: Set[String] = Set(
    "--output-root",
    "--manifest",
    "--git-commit",
    "--git-dirty",
    "--reducers",
    "--max-block-size",
    "--max-exact-group-size",
    "--oversize-team-threshold",
    "--team-expansion-limit",
    "--year-min",
    "--year-max",
    "--dblp-encoding",
    "--map-output-codec"
  )

  /** Hadoop's `new Path(String)` takes a URI's text literally: it would quote `%` rather than decode
    * it, so `%20` names a file whose name really holds `%20`, and core's URI rule refuses a raw space.
    * So a path with a space or a control character has no working spelling, and it is refused here,
    * before any job starts, rather than failing inside one.
    */
  private def usableUri(name: String, uri: String): Either[String, String] =
    uri.find(c => c.isWhitespace || Character.isISOControl(c)) match
      case Some(_) =>
        Left(s"$name '$uri' holds a space or control character, which cannot be a Hadoop input")
      case None => Right(uri)

  def parse(args: Seq[String]): Either[String, PipelineConfig] =
    def loop(
        rest: List[String],
        single: Map[String, String],
        inputs: Map[String, Seq[String]],
        flags: Set[String]
    ): Either[String, (Map[String, String], Map[String, Seq[String]], Set[String])] =
      rest match
        case Nil => Right((single, inputs, flags))
        case (flag @ ("--allow-truncated-gzip" | "--unverified-inputs" |
            "--allow-mixed-snapshot-labels")) :: tail =>
          if flags(flag) then Left(s"repeated argument $flag")
          else loop(tail, single, inputs, flags + flag)
        case "--input" :: spec :: tail =>
          spec.split("=", 2) match
            case Array(id, _) if inputs.contains(id) => Left(s"repeated --input for dataset $id")
            case Array(id, uris) if Selected.contains(id) && uris.nonEmpty =>
              loop(tail, single, inputs.updated(id, uris.split(',').toSeq), flags)
            case _ => Left(s"bad --input '$spec'; expected <selected dataset>=<uri>[,<uri>...]")
        case name :: _ :: _ if single.contains(name) => Left(s"repeated argument $name")
        case name :: value :: tail if ValueArguments(name) =>
          loop(tail, single.updated(name, value), inputs, flags)
        case other :: _ => Left(s"unknown argument '$other'")

    def required(single: Map[String, String], name: String): Either[String, String] =
      single.get(name).toRight(s"missing $name")

    def int(single: Map[String, String], name: String, default: Int): Either[String, Int] =
      single.get(name) match
        case None => Right(default)
        case Some(v) =>
          v.toIntOption.filter(_ > 0).toRight(s"$name must be a positive integer, was $v")

    for
      parsed <- loop(args.toList, Map.empty, Map.empty, Set.empty)
      single = parsed._1
      inputs = parsed._2
      flags = parsed._3
      root <- required(single, "--output-root").flatMap(usableUri("--output-root", _))
      manifest <- required(single, "--manifest").flatMap(usableUri("--manifest", _))
      _ <- inputs.values.flatten.toSeq.sorted
        .map(usableUri("--input", _))
        .collectFirst { case Left(m) => m }
        .toLeft(())
      commit <- required(single, "--git-commit")
      dirtyText <- required(single, "--git-dirty")
      dirty <- dirtyText.toBooleanOption.toRight(s"--git-dirty must be true or false")
      _ <- Either.cond(inputs.nonEmpty, (), "at least one --input is required")
      reducers <- int(single, "--reducers", 4)
      maxBlock <- int(single, "--max-block-size", 1000)
      maxExact <- int(single, "--max-exact-group-size", 5000)
      oversize <- int(single, "--oversize-team-threshold", 100)
      limit <- int(single, "--team-expansion-limit", 5000)
      yearMin <- int(single, "--year-min", 1000)
      yearMax <- int(single, "--year-max", 2027)
    yield PipelineConfig(
      root.stripSuffix("/"),
      manifest,
      commit,
      dirty,
      inputs,
      reducers,
      maxBlock,
      maxExact,
      oversize,
      limit,
      yearMin,
      yearMax,
      single.getOrElse("--dblp-encoding", "ISO-8859-1"),
      flags("--allow-truncated-gzip"),
      single.getOrElse("--map-output-codec", "org.apache.hadoop.io.compress.DefaultCodec"),
      !flags("--unverified-inputs"),
      flags(AllowMixedSnapshotLabelsFlag)
    )

/** One file the manifest lists under a dataset, with a checksum. `path` is repo-relative. */
final case class ManifestInput(
    datasetId: String,
    path: String,
    sha256: String,
    snapshotLabel: Option[String],
    parentSnapshot: Option[String],
    synthetic: Boolean
)

/** The facts the driver reads from the dataset manifest. The manifest's format is a small YAML
  * subset (`datasets/scripts/minyaml.py`), and only these fields are read, by line, because core
  * and this module carry no YAML library.
  */
final case class ManifestInfo(
    version: String,
    checksum: String,
    snapshots: Map[String, String],
    inputs: Seq[ManifestInput] = Nil
):
  private lazy val byPath: Map[(String, String), ManifestInput] =
    inputs.map(i => (i.datasetId, i.path) -> i).toMap

  /** Matches on the dataset and path, never on list position. */
  def inputFor(datasetId: String, path: String): Option[ManifestInput] =
    byPath.get((datasetId, path))

object ManifestInfo:
  private val Version = """^manifest_version:\s*"?([^"]+?)"?\s*$""".r
  private val Dataset = """^\s*- id:\s*(\S+)\s*$""".r
  private val SnapshotId = """^\s+id:\s*(\S+)\s*$""".r
  private val PathEntry = """^(\s*)- path:\s*"?([^"\s]+)"?\s*$""".r
  // Anchored on the whole key, so `input_sha256` and `inventory_sha256` never match.
  private val Sha256 = """^\s+sha256:\s*"?(sha256:[0-9a-f]{64})"?\s*$""".r
  private val Label = """^\s+snapshot_label:\s*"?([^"\s]+)"?\s*$""".r
  private val Parent = """^\s+parent_snapshot:\s*"?([^"\s]+)"?\s*$""".r
  private val Synthetic = """^\s+synthetic:\s*(true|false)\s*$""".r

  private final class Entry(val dataset: String, val path: String, val indent: Int):
    var sha256 = Option.empty[String]
    var label = Option.empty[String]
    var parent = Option.empty[String]
    var synthetic = Option.empty[Boolean]

    /** An entry with no flat `sha256` (a raw directory has `inventory_sha256`) lists no one file. */
    def result: Option[ManifestInput] =
      sha256.map(
        ManifestInput(
          dataset,
          path,
          _,
          label.filter(_ != "null"),
          parent.filter(_ != "null"),
          synthetic.contains(true)
        )
      )

  def parse(text: String, checksum: String): Either[String, ManifestInfo] =
    var version = Option.empty[String]
    var current = Option.empty[String]
    var inSnapshot = false
    var entry = Option.empty[Entry]
    val inputs = Vector.newBuilder[ManifestInput]
    val snapshots = Map.newBuilder[String, String]

    def closeEntry(): Unit =
      entry.flatMap(_.result).foreach(inputs += _)
      entry = None

    // An entry ends at a line no deeper than its own dash, which includes a `- path:` at the same
    // depth, so a later section's `sha256:` can never be taken for an entry that has none. A more
    // deeply nested `- path:` does not end it: that line replaces the open entry, so the outer entry
    // is lost, not closed. Today's manifest has no nested `- path:`.
    def closedBy(line: String, e: Entry): Boolean =
      val stripped = line.strip()
      stripped.nonEmpty && !stripped.startsWith("#") && line.indexOf(stripped) <= e.indent

    val lines = text.linesIterator.takeWhile(!_.startsWith("excluded_datasets:"))
    lines.foreach { line =>
      if entry.exists(closedBy(line, _)) then closeEntry()
      line match
        case Version(v) => version = Some(v)
        case Dataset(id) =>
          current = Some(id)
          inSnapshot = false
        case l if l.strip() == "snapshot:" => inSnapshot = true
        case SnapshotId(id) if inSnapshot =>
          current.foreach(c => snapshots += c -> id)
          inSnapshot = false
        case PathEntry(dash, path) =>
          entry = current.map(new Entry(_, path, dash.length))
        case Sha256(v) => entry.filter(_.sha256.isEmpty).foreach(_.sha256 = Some(v))
        case Label(v) => entry.filter(_.label.isEmpty).foreach(_.label = Some(v))
        case Parent(v) => entry.filter(_.parent.isEmpty).foreach(_.parent = Some(v))
        case Synthetic(v) =>
          entry.filter(_.synthetic.isEmpty).foreach(_.synthetic = Some(v == "true"))
        case _ => ()
    }
    closeEntry()
    version
      .toRight("manifest has no manifest_version")
      .map(ManifestInfo(_, checksum, snapshots.result(), inputs.result()))
