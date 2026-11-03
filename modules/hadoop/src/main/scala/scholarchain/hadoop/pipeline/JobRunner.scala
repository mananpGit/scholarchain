package scholarchain.hadoop.pipeline

import org.apache.hadoop.conf.Configuration
import org.apache.hadoop.fs.{FileSystem, Path}
import org.apache.hadoop.io.{NullWritable, Text}
import org.apache.hadoop.mapreduce.lib.input.FileInputFormat
import org.apache.hadoop.mapreduce.lib.output.{
  FileOutputFormat,
  LazyOutputFormat,
  MultipleOutputs,
  TextOutputFormat
}
import org.apache.hadoop.mapreduce.{InputFormat, Job, Mapper, Reducer, TaskCounter}
import scholarchain.core.ids.{IdKind, StableIds}
import scholarchain.core.model.{Provenance, ProvenanceCounter}
import scholarchain.core.wire.Wire
import scholarchain.hadoop.common.{
  BoundedLineInputFormat,
  ConfKeys,
  Counters,
  GroupOnlyComparator,
  Outputs,
  StableGroupPartitioner,
  TaskFailures
}
import scholarchain.hadoop.dblp.DblpXmlInputFormat
import scholarchain.hadoop.jobs.{EnrichmentMapper, EnrichmentReducer}

import java.nio.charset.StandardCharsets.UTF_8
import scala.jdk.CollectionConverters.*
import scala.util.Using

/** One Hadoop job of the chain. */
final case class JobSpec(
    stage: String,
    datasetId: String,
    snapshot: String,
    rawInputs: Seq[String],
    upstream: Seq[JobInput],
    inputFormat: Class[? <: InputFormat[?, ?]],
    mapper: Class[? <: Mapper[?, ?, Text, Text]],
    reducer: Class[? <: Reducer[Text, Text, NullWritable, Text]],
    extraParameters: Map[String, String] = Map.empty,
    extraConfiguration: Map[String, String] = Map.empty,
    extraCounters: Seq[ProvenanceCounter] = Nil
)

/** A named output of an earlier job. */
final case class JobInput(job: JobResult, output: String):
  def uri: String = s"${job.outputUri}/$output"

/** What the chain knows about a finished job, from its sidecar. */
final case class JobResult(
    stage: String,
    datasetId: String,
    snapshot: String,
    outputUri: String,
    provenance: Provenance,
    outputs: Seq[String],
    partFiles: Map[String, Int],
    reused: Boolean,
    reducers: Int,
    mapOutputBytes: Long = 0L,
    mapOutputMaterializedBytes: Long = 0L
):
  def has(output: String): Boolean = outputs.contains(output)

object JobRunner:
  val JobSidecar = "_provenance.json"
  val ParameterFile = "_job-parameters.json"
  val SuccessMarker = "_SUCCESS"

  /** Framework counters that depend only on the records, so are comparable between runs. Spill and
    * byte counts are left out, because they depend on memory and timing.
    */
  val StableTaskCounters: Seq[TaskCounter] = Seq(
    TaskCounter.MAP_INPUT_RECORDS,
    TaskCounter.MAP_OUTPUT_RECORDS,
    TaskCounter.REDUCE_INPUT_GROUPS,
    TaskCounter.REDUCE_INPUT_RECORDS
  )

  /** `<root>/<stage>/dataset=<id>/snapshot=<snapshot>/run=<run hex>`. Colons are not used, because
    * Hadoop `Path` refuses them in a path segment.
    */
  def outputUri(
      root: String,
      stage: String,
      datasetId: String,
      snapshot: String,
      runHex: String
  ): String =
    s"$root/$stage/dataset=$datasetId/snapshot=$snapshot/run=$runHex"

  def runHex(runId: String): String = runId.stripPrefix(IdKind.Run.prefix + ":")

  /** Size facts of one output directory, kept in the sidecar: its part-file count and total bytes.
    * Comparing them is cheap, and catches a part file lost or cut. Counting lines would read the
    * whole output before every job.
    */
  private val FileGroup = "scholarchain.files"

/** Submits jobs and enforces the provenance rule between them. Idempotency:
  *   - the output path is a function of the run ID, which hashes the stage, commit, manifest,
  *     parameters, and inputs. It is never a function of the clock.
  *   - on a clean tree, a path with a valid sidecar, whose outputs and rejects match the part files
  *     on disk, is that job already done, and it is reused without running. A mismatch stops the run.
  *   - on a dirty tree, a path with a sidecar stops the run. The commit in the run ID does not name
  *     the code on a dirty tree, so that output may have come from different code.
  *   - a path with no sidecar is an interrupted run. The driver stops, because deleting output is a
  *     human decision.
  *   - an upstream output is a valid input only if its sidecar is present and valid, names that
  *     output and that run, and matches the part files on disk.
  */
final class JobRunner(baseConf: Configuration, config: PipelineConfig, manifest: ManifestInfo):
  import JobRunner.*

  private def readProvenance(fs: FileSystem, sidecar: Path, what: String): Provenance =
    val text =
      try Using.resource(fs.open(sidecar))(in => new String(in.readAllBytes(), UTF_8))
      catch
        case e: java.io.IOException =>
          throw IllegalStateException(s"$what: invalid sidecar: cannot be read: $e")
    Wire.decode[Provenance](text) match
      case Right(p) => p
      case Left(errors) =>
        throw IllegalStateException(s"$what: invalid sidecar: ${errors.mkString("; ")}")

  private def filesOf(fs: FileSystem, dir: Path): (Long, Long) =
    val parts = partFiles(fs, dir)
    (parts.size.toLong, parts.map(fs.getFileStatus(_).getLen).sum)

  private def fileCounters(fs: FileSystem, outPath: Path, name: String): Seq[ProvenanceCounter] =
    val (count, bytes) = filesOf(fs, new Path(outPath, name))
    Seq(
      ProvenanceCounter(FileGroup, s"$name.part-files", count),
      ProvenanceCounter(FileGroup, s"$name.bytes", bytes)
    )

  private def requireSidecars(input: JobInput): Unit =
    val path = new Path(input.uri)
    val fs = path.getFileSystem(baseConf)
    val sidecar = new Path(path, JobSidecar)
    if !fs.exists(sidecar) then
      throw IllegalStateException(s"${input.uri} has no $JobSidecar, so it is not a valid input")
    val p = readProvenance(fs, sidecar, input.uri)
    if !p.outputUris.contains(input.uri) then
      throw IllegalStateException(s"${input.uri}: its sidecar names ${p.outputUris}")
    if !input.uri.contains(s"/run=${runHex(p.runId.value)}/") then
      throw IllegalStateException(s"${input.uri}: its sidecar is of run ${p.runId.value}")
    verifyFiles(fs, path, input.output, p)

  /** One output directory against what the job's sidecar stated when it finished. */
  private def verifyFiles(fs: FileSystem, dir: Path, name: String, p: Provenance): Unit =
    val (count, bytes) = filesOf(fs, dir)
    def recorded(suffix: String) =
      p.counters.find(c => c.group == FileGroup && c.name == s"$name.$suffix").map(_.value)
    if !recorded("part-files").contains(count) || !recorded("bytes").contains(bytes) then
      throw IllegalStateException(
        s"$dir: holds $count part files and $bytes bytes, which its sidecar does not state. " +
          "Inspect it and remove the job's output by hand."
      )

  /** Every setting read by a task that can change output. The rest are set from `config` below. */
  private def taskParameters: Map[String, String] = Map(
    ConfKeys.MaxRecordBytes ->
      baseConf.getInt(ConfKeys.MaxRecordBytes, DblpXmlInputFormat.DefaultMaxRecordBytes).toString,
    ConfKeys.MaxPrologBytes ->
      baseConf.getInt(ConfKeys.MaxPrologBytes, DblpXmlInputFormat.DefaultMaxPrologBytes).toString,
    ConfKeys.MaxLineBytes ->
      baseConf.getInt(ConfKeys.MaxLineBytes, BoundedLineInputFormat.DefaultMaxLineBytes).toString
  )

  private final case class Identity(
      inputUris: Seq[String],
      parameters: Map[String, String],
      configHash: String,
      runId: String,
      output: String
  )

  private def identify(spec: JobSpec): Identity =
    val inputUris = (spec.rawInputs ++ spec.upstream.map(_.uri)).distinct.sorted
    require(inputUris.nonEmpty, s"${spec.stage} has no inputs")
    val parameters = config.parameters ++ taskParameters ++ spec.extraParameters
    val configHash = StableIds.runConfigHash(parameters)
    val runId = StableIds
      .runId(
        spec.stage,
        config.gitCommit,
        spec.datasetId,
        Some(manifest.version),
        Some(manifest.checksum),
        configHash,
        inputUris
      )
      .fold(e => throw IllegalStateException(s"run ID: $e"), identity)
    val output =
      outputUri(config.outputRoot, spec.stage, spec.datasetId, spec.snapshot, runHex(runId.value))
    Identity(inputUris, parameters, configHash, runId.value, output)

  /** Existing output at this job's path, reused if the rules allow, and `None` if the path is free. */
  private def existing(spec: JobSpec, id: Identity, fs: FileSystem): Option[JobResult] =
    val outPath = new Path(id.output)
    if fs.exists(new Path(outPath, JobSidecar)) then
      if config.gitDirty then
        throw IllegalStateException(
          s"${id.output} already has output for this run ID, and the tree is dirty, so the commit " +
            "does not say which code wrote it. Reuse is refused. Commit, or use another output root."
        )
      Some(load(spec, id, fs))
    else if fs.exists(outPath) then
      throw IllegalStateException(
        s"${id.output} exists without $JobSidecar: an interrupted run. Inspect it and remove it by hand."
      )
    else None

  def run(spec: JobSpec): JobResult =
    spec.upstream.foreach(requireSidecars)
    val id = identify(spec)
    val fs = new Path(id.output).getFileSystem(baseConf)
    existing(spec, id, fs).getOrElse(submit(spec, id, fs))

  /** Records a job that has no input, for a stage that must still appear in the chain. */
  def recordNoInput(spec: JobSpec): JobResult =
    val id = identify(spec)
    val outPath = new Path(id.output)
    val fs = outPath.getFileSystem(baseConf)
    existing(spec, id, fs).getOrElse {
      fs.mkdirs(outPath)
      val required = Counters.Required.map(ProvenanceCounter(Counters.Group, _, 0L))
      val framework = StableTaskCounters.map(t => ProvenanceCounter("hadoop.task", t.name, 0L))
      val all = (required ++ framework ++ parameterCounters).sortBy(c => (c.group, c.name))
      val sidecar = writeSidecars(spec, id, outPath, fs, all)
      logLine(s"${spec.stage} ${spec.datasetId}: nothing to do; recorded at ${id.output}")
      resultOf(spec, id.output, fs, sidecar, reused = false)
    }

  private def parameterCounters: Seq[ProvenanceCounter] = Seq(
    ProvenanceCounter("scholarchain.parameters", "git-dirty", if config.gitDirty then 1L else 0L),
    ProvenanceCounter(
      "scholarchain.parameters",
      "inputs-verified",
      if config.verifyInputs then 1L else 0L
    ),
    ProvenanceCounter("scholarchain.parameters", "reducers", config.reducers.toLong)
  )

  private def countersOf(
      counters: org.apache.hadoop.mapreduce.Counters,
      groups: Seq[String]
  ): Seq[ProvenanceCounter] =
    groups.flatMap { group =>
      Option(counters.getGroup(group)).toSeq.flatMap(_.iterator.asScala.map { c =>
        ProvenanceCounter(group, c.getName, c.getValue)
      })
    }

  private def failed(what: String, output: String, job: Job): Nothing =
    val causes = TaskFailures.read(baseConf, output)
    val cause = if causes.isEmpty then job.getStatus.getFailureInfo else causes.mkString(" | ")
    throw IllegalStateException(s"$what failed; output at $output is partial. Cause: $cause")

  private def submit(spec: JobSpec, id: Identity, fs: FileSystem): JobResult =
    val output = id.output
    val outPath = new Path(output)
    val configHash = id.configHash
    val inputUris = id.inputUris
    val conf = new Configuration(baseConf)
    taskParameters.foreach((k, v) => conf.set(k, v))
    conf.set(ConfKeys.Stage, spec.stage)
    conf.set(ConfKeys.DatasetId, spec.datasetId)
    conf.set(ConfKeys.ManifestVersion, manifest.version)
    conf.set(ConfKeys.ManifestChecksum, manifest.checksum)
    conf.set(ConfKeys.ConfigHash, configHash)
    conf.set(ConfKeys.GitCommit, config.gitCommit)
    conf.set(ConfKeys.InputUris, inputUris.mkString("\n"))
    conf.set(ConfKeys.OutputUri, output)
    conf.set(ConfKeys.Encoding, config.dblpEncoding)
    conf.setBoolean(ConfKeys.AllowTruncatedGzip, config.allowTruncatedGzip)
    conf.setInt(ConfKeys.YearMin, config.yearMin)
    conf.setInt(ConfKeys.YearMax, config.yearMax)
    conf.setInt(ConfKeys.MaxBlockSize, config.maxBlockSize)
    conf.setInt(ConfKeys.MaxExactGroupSize, config.maxExactGroupSize)
    conf.setInt(ConfKeys.OversizeTeamThreshold, config.oversizeTeamThreshold)
    conf.setInt(ConfKeys.TeamExpansionLimit, config.teamExpansionLimit)
    conf.setBoolean("mapreduce.map.output.compress", true)
    conf.set("mapreduce.map.output.compress.codec", config.mapOutputCodec)
    conf.setBoolean("mapreduce.map.speculative", false)
    conf.setBoolean("mapreduce.reduce.speculative", false)
    conf.setBoolean("mapreduce.output.fileoutputformat.compress", false)
    spec.extraConfiguration.foreach((k, v) => conf.set(k, v))

    val job = newJob(conf, s"${spec.stage} ${spec.datasetId}", spec, inputUris, outPath)
    if !job.waitForCompletion(false) then failed(s"${spec.stage} ${spec.datasetId}", output, job)

    val counters = job.getCounters
    val mine = countersOf(
      counters,
      Seq(Counters.Group, Counters.RejectedByReason, Counters.OutputRecords, Counters.Detail)
    ).filterNot(c => c.group == Counters.OutputRecords && c.name == Outputs.EnrichmentPending)
    val pending = countersOf(counters, Seq(Counters.OutputRecords))
      .exists(c => c.name == Outputs.EnrichmentPending && c.value > 0)
    val consolidated =
      if pending then consolidate(conf, spec, output, outPath, fs) else Nil

    val framework = StableTaskCounters.map { t =>
      ProvenanceCounter("hadoop.task", t.name, counters.findCounter(t).getValue)
    }
    val metrics = readMetrics(outPath, fs)
    val merged = (mine ++ consolidated)
      .groupMapReduce(c => (c.group, c.name))(_.value)(_ + _)
      .toSeq
      .map { case ((group, name), value) => ProvenanceCounter(group, name, value) }
    val all = (merged ++ framework ++ metrics ++ parameterCounters ++ spec.extraCounters)
      .sortBy(c => (c.group, c.name))
    val sidecar = writeSidecars(spec, id, outPath, fs, all)

    val raw = counters.findCounter(TaskCounter.MAP_OUTPUT_BYTES).getValue
    val materialized = counters.findCounter(TaskCounter.MAP_OUTPUT_MATERIALIZED_BYTES).getValue
    logLine(
      s"${spec.stage} ${spec.datasetId}: done at $output; map output $raw bytes, " +
        s"materialized $materialized bytes"
    )
    resultOf(spec, output, fs, sidecar, reused = false)
      .copy(mapOutputBytes = raw, mapOutputMaterializedBytes = materialized)

  private def newJob(
      conf: Configuration,
      name: String,
      spec: JobSpec,
      inputUris: Seq[String],
      outPath: Path
  ): Job =
    val job = Job.getInstance(conf, name)
    job.setJarByClass(classOf[JobRunner])
    job.setInputFormatClass(spec.inputFormat.asInstanceOf[Class[InputFormat[?, ?]]])
    job.setMapperClass(spec.mapper.asInstanceOf[Class[Mapper[?, ?, ?, ?]]])
    job.setReducerClass(spec.reducer.asInstanceOf[Class[Reducer[?, ?, ?, ?]]])
    job.setMapOutputKeyClass(classOf[Text])
    job.setMapOutputValueClass(classOf[Text])
    job.setOutputKeyClass(classOf[NullWritable])
    job.setOutputValueClass(classOf[Text])
    job.setPartitionerClass(classOf[StableGroupPartitioner])
    job.setGroupingComparatorClass(classOf[GroupOnlyComparator])
    job.setNumReduceTasks(config.reducers)
    LazyOutputFormat.setOutputFormatClass(job, classOf[TextOutputFormat[NullWritable, Text]])
    MultipleOutputs.addNamedOutput(
      job,
      Outputs.Named,
      classOf[TextOutputFormat[NullWritable, Text]],
      classOf[NullWritable],
      classOf[Text]
    )
    inputUris.foreach(u => FileInputFormat.addInputPath(job, new Path(u)))
    FileOutputFormat.setOutputPath(job, outPath)
    job

  /** J01's and J02's second phase: keeps one enrichment record per key, over the surviving records
    * only, and moves the results into the job's output. `enrichment-pending` and this phase's own
    * output are working files of an unfinished job, with no sidecar yet, so removing them here
    * destroys no output. Returns the counters to add to the job's.
    */
  private def consolidate(
      conf: Configuration,
      spec: JobSpec,
      output: String,
      outPath: Path,
      fs: FileSystem
  ): Seq[ProvenanceCounter] =
    val phaseOut = new Path(outPath, "_consolidate")
    val pendingDir = new Path(outPath, Outputs.EnrichmentPending)
    val job = newJob(
      new Configuration(conf),
      s"${spec.stage} ${spec.datasetId} consolidate",
      spec.copy(
        inputFormat = JobInputs.Text,
        mapper = classOf[EnrichmentMapper],
        reducer = classOf[EnrichmentReducer]
      ),
      Seq(pendingDir.toString),
      phaseOut
    )
    if !job.waitForCompletion(false) then
      failed(s"${spec.stage} ${spec.datasetId} consolidation", output, job)
    val moved = countersOf(job.getCounters, Seq(Counters.OutputRecords, Counters.Detail))
    moved.filter(_.group == Counters.OutputRecords).foreach { c =>
      if !fs.rename(new Path(phaseOut, c.name), new Path(outPath, c.name)) then
        throw IllegalStateException(s"could not move ${c.name} into $output")
    }
    removeWorkingDirectory(fs, phaseOut, output)
    removeWorkingDirectory(fs, pendingDir, output)
    moved

  /** Throws before the sidecar is written, so a job with leftovers can never look finished. What
    * counts is whether the directory is still there, not what `delete` returned: it also returns
    * false for a path that is already gone, which is no failure.
    */
  private def removeWorkingDirectory(fs: FileSystem, dir: Path, output: String): Unit =
    fs.delete(dir, true)
    if fs.exists(dir) then
      throw IllegalStateException(
        s"$dir could not be removed, so the job at $output is unfinished and has no sidecar. " +
          "Inspect it and remove the job's output by hand."
      )

  /** Writes every sidecar of a finished job. The job's own is last: its presence means it finished. */
  private def writeSidecars(
      spec: JobSpec,
      id: Identity,
      outPath: Path,
      fs: FileSystem,
      counters: Seq[ProvenanceCounter]
  ): Provenance =
    val output = id.output
    def counter(group: String, name: String): Long =
      counters.find(c => c.group == group && c.name == name).fold(0L)(_.value)
    val named = counters.collect {
      case c if c.group == Counters.OutputRecords && c.value > 0 && c.name != Outputs.Rejected => c
    }
    val rejectedLines = counter(Counters.OutputRecords, Outputs.Rejected)
    val fileFacts = named.flatMap(c => fileCounters(fs, outPath, c.name)) ++
      (if rejectedLines > 0 then fileCounters(fs, outPath, Outputs.RejectedDir) else Nil)
    val all = (counters ++ fileFacts).sortBy(c => (c.group, c.name))
    val outputUris = named.map(c => s"$output/${c.name}")

    def sidecarFor(uris: Seq[String], outputCount: Long): Provenance =
      Provenance
        .create(
          spec.datasetId,
          Some(manifest.version),
          Some(manifest.checksum),
          id.configHash,
          spec.stage,
          config.gitCommit,
          id.inputUris,
          if uris.isEmpty then Seq(output) else uris,
          counter(Counters.Group, Counters.Input),
          outputCount,
          counter(Counters.Group, Counters.Rejected),
          if rejectedLines > 0 then Seq(s"$output/${Outputs.RejectedDir}") else Nil,
          all
        )
        .fold(e => throw IllegalStateException(s"sidecar: ${e.mkString("; ")}"), identity)

    val jobSidecar = sidecarFor(outputUris, named.map(_.value).sum)
    named.foreach { c =>
      writeText(
        fs,
        new Path(outPath, s"${c.name}/$JobSidecar"),
        Wire.encode(sidecarFor(Seq(s"$output/${c.name}"), c.value))
      )
    }
    if rejectedLines > 0 then
      writeText(
        fs,
        new Path(outPath, s"${Outputs.RejectedDir}/$JobSidecar"),
        Wire.encode(jobSidecar)
      )
    val parameterJson =
      ujson.Obj.from(id.parameters.toSeq.sortBy(_._1).map((k, v) => k -> ujson.Str(v)))
    writeText(fs, new Path(outPath, ParameterFile), ujson.write(parameterJson))
    writeText(fs, new Path(outPath, JobSidecar), Wire.encode(jobSidecar))
    jobSidecar

  private def logLine(s: String): Unit = System.out.println(s"[scholarchain] $s")

  private def load(spec: JobSpec, id: Identity, fs: FileSystem): JobResult =
    val output = id.output
    val p = readProvenance(fs, new Path(new Path(output), JobSidecar), output)
    if p.runId.value != id.runId then
      throw IllegalStateException(s"$output: its sidecar is of run ${p.runId.value}")
    if !p.outputUris.forall(_.startsWith(output)) then
      throw IllegalStateException(s"$output: its sidecar names ${p.outputUris}")
    val outPath = new Path(output)
    p.outputUris
      .filter(_ != output)
      .foreach { u =>
        val name = u.stripPrefix(s"$output/")
        verifyFiles(fs, new Path(outPath, name), name, p)
      }
    if p.rejectedRecordUris.nonEmpty then
      verifyFiles(fs, new Path(outPath, Outputs.RejectedDir), Outputs.RejectedDir, p)
    logLine(s"${spec.stage} ${spec.datasetId}: reusing $output, whose sidecar and files agree")
    resultOf(spec, output, fs, p, reused = true)

  private def resultOf(
      spec: JobSpec,
      output: String,
      fs: FileSystem,
      provenance: Provenance,
      reused: Boolean
  ): JobResult =
    val outPath = new Path(output)
    val names = provenance.outputUris.map(_.stripPrefix(s"$output/")).filter(_ != output)
    val parts =
      (names ++ (if provenance.rejectedRecordUris.nonEmpty then Seq(Outputs.RejectedDir) else Nil))
        .map(n => n -> partFiles(fs, new Path(outPath, n)).size)
        .toMap
    JobResult(
      spec.stage,
      spec.datasetId,
      spec.snapshot,
      output,
      provenance,
      names,
      parts,
      reused,
      config.reducers
    )

  private def partFiles(fs: FileSystem, dir: Path): Seq[Path] =
    if !fs.exists(dir) then Nil
    else
      fs.listStatus(dir)
        .toSeq
        .map(_.getPath)
        .filter(_.getName.startsWith("part-"))
        .sortBy(_.getName)

  /** Each reducer writes its own maximum under `stats/`; the job's value is the largest of them. */
  private def readMetrics(outPath: Path, fs: FileSystem): Seq[ProvenanceCounter] =
    val values = partFiles(fs, new Path(outPath, Outputs.Stats)).flatMap { part =>
      val text = Using.resource(fs.open(part))(in => new String(in.readAllBytes(), UTF_8))
      text.linesIterator
        .filter(_.nonEmpty)
        .map { line =>
          val v = ujson.read(line)
          v("metric").str -> v("value").num.toLong
        }
        .toSeq
    }
    values
      .groupMapReduce(_._1)(_._2)(math.max)
      .toSeq
      .sortBy(_._1)
      .map((name, value) => ProvenanceCounter("scholarchain.max", name, value))

  private def writeText(fs: FileSystem, path: Path, text: String): Unit =
    Using.resource(fs.create(path, false))(_.write((text + "\n").getBytes(UTF_8)))

object JobInputs:
  /** The text input format used by every job after J01. */
  val Text: Class[? <: InputFormat[?, ?]] = classOf[BoundedLineInputFormat]
