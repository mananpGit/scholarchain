package scholarchain.hadoop.pipeline

import org.apache.hadoop.conf.{Configuration, Configured}
import org.apache.hadoop.fs.Path
import org.apache.hadoop.util.{Tool, ToolRunner}
import scholarchain.core.ids.StableHash
import scholarchain.hadoop.common.{ConfKeys, Outputs}
import scholarchain.hadoop.dblp.DblpXmlInputFormat
import scholarchain.hadoop.jobs.*

import java.nio.charset.StandardCharsets.UTF_8
import scala.util.Using

/** The job chain J01 to J09, in dependency order. See `modules/hadoop/README.md` for the contract of
  * every job.
  *
  * {{{
  * J01 dblp XML ---------> works, mentions, venues, identifiers, attributes
  * J02 per dataset ------> works, mentions, venues, institutions, topics, citations, ...
  * J03 per dataset ------> entries (exact-identifier index)
  * J04a, J04b -----------> exact-matches (join over every dataset's index)
  * J05a, J05b, J05c -----> block-keys, oversize-blocks, ready-blocks
  * J06a, J06b -----------> match-candidates
  * J07 per dataset ------> teams, author-papers
  * J08 per dataset ------> pair-candidates
  * J09 ------------------> partitioned export for Spark
  * }}}
  *
  * J05 runs over all sources together, because a block must be bounded across every source it is
  * joined over. Its `datasetId` follows the join rule: sorted participating IDs joined with `+`.
  */
final class PipelineDriver extends Configured with Tool:
  override def run(args: Array[String]): Int =
    PipelineConfig.parse(args.toSeq) match
      case Left(message) =>
        System.err.println(message)
        System.err.println(PipelineConfig.Usage)
        2
      case Right(config) =>
        val results = PipelineDriver.runChain(getConf, config)
        results.foreach { r =>
          System.out.println(s"[scholarchain] ${r.stage} ${r.datasetId} ${r.outputUri}")
        }
        0

object PipelineDriver:
  def main(args: Array[String]): Unit =
    sys.exit(ToolRunner.run(new Configuration(), new PipelineDriver, args))

  private def readManifest(conf: Configuration, uri: String): Either[String, ManifestInfo] =
    val path = new Path(uri)
    val fs = path.getFileSystem(conf)
    val bytes = Using.resource(fs.open(path))(_.readAllBytes())
    ManifestInfo.parse(new String(bytes, UTF_8), InputVerification.sha256Reference(bytes))

  /** The join rule: distinct, sorted, joined with `+`, so the result does not depend on order. Also
    * used by `InputVerification.snapshotLabel` for mixed labels.
    */
  private[pipeline] def joined(ids: Iterable[String]): String =
    ids.toSeq.distinct.sorted.mkString("+")

  /** Runs every job. Rerunning with the same inputs reuses each finished job, doing no new work. */
  def runChain(conf: Configuration, config: PipelineConfig): Seq[JobResult] =
    val manifest =
      readManifest(conf, config.manifestUri).fold(m => throw IllegalArgumentException(m), identity)
    // Before any job: a wrong or unlisted file stops the run here.
    val checked = InputVerification.verify(conf, config, manifest)
    val runner = new JobRunner(conf, config, manifest)

    def snapshot(id: String): String = checked(id).snapshot
    def inputParameters(id: String) = checked(id).inputs.map(_.parameter).toMap
    def inputCounters(id: String) = checked(id).inputs.map(_.counter)

    val done = Vector.newBuilder[JobResult]
    def run(spec: JobSpec): JobResult =
      val r = runner.run(spec)
      done += r
      r

    def inputs(r: JobResult, outputs: String*): Seq[JobInput] =
      outputs.filter(r.has).map(JobInput(r, _))

    // ---- J01, J02: parse and normalise -----------------------------------------------------
    val normalized: Seq[JobResult] = PipelineConfig.Selected.flatMap { id =>
      config.inputs.get(id).map { uris =>
        if id == "dblp" then
          run(
            JobSpec(
              "J01-DblpExtract",
              id,
              snapshot(id),
              uris,
              Nil,
              classOf[DblpXmlInputFormat],
              classOf[DblpExtractMapper],
              classOf[NormalizeReducer],
              extraParameters = inputParameters(id),
              extraConfiguration = Map(
                ConfKeys.Encoding -> config.dblpEncoding
              ),
              extraCounters = inputCounters(id)
            )
          )
        else
          run(
            JobSpec(
              "J02-SourceNormalize",
              id,
              snapshot(id),
              uris,
              Nil,
              JobInputs.Text,
              classOf[SourceNormalizeMapper],
              classOf[NormalizeReducer],
              extraParameters = inputParameters(id),
              extraCounters = inputCounters(id)
            )
          )
      }
    }

    // ---- J03, J04: exact identifiers ---------------------------------------------------------
    val indexes = normalized.flatMap { n =>
      val in = inputs(n, Outputs.Works, Outputs.Mentions, Outputs.Institutions, Outputs.Identifiers)
      if in.isEmpty then None
      else
        Some(
          run(
            JobSpec(
              "J03-ExactIdentifierIndex",
              n.datasetId,
              n.snapshot,
              Nil,
              in,
              JobInputs.Text,
              classOf[ExactIndexMapper],
              classOf[ExactIndexReducer]
            )
          )
        )
    }
    val indexEntries = indexes.flatMap(inputs(_, Outputs.Entries))
    if indexEntries.nonEmpty then
      val allIds = joined(indexEntries.map(_.job.datasetId))
      val allSnapshots = joined(indexEntries.map(_.job.snapshot))
      val claims = run(
        JobSpec(
          "J04a-ExactClaimAttach",
          allIds,
          allSnapshots,
          Nil,
          indexEntries,
          JobInputs.Text,
          classOf[ClaimAttachMapper],
          classOf[ClaimAttachReducer]
        )
      )
      run(
        JobSpec(
          "J04b-ExactIdentifierJoin",
          allIds,
          allSnapshots,
          Nil,
          inputs(claims, Outputs.Claimed),
          JobInputs.Text,
          classOf[ExactJoinMapper],
          classOf[ExactJoinReducer]
        )
      )

    // ---- J05, J06: blocking and candidate features -------------------------------------------
    val withWorks = normalized.filter(_.has(Outputs.Works))
    if withWorks.nonEmpty then
      val ids = joined(withWorks.map(_.datasetId))
      val snapshots = joined(withWorks.map(_.snapshot))
      val members = run(
        JobSpec(
          "J05a-BlockMembers",
          ids,
          snapshots,
          Nil,
          withWorks.flatMap(inputs(_, Outputs.Works, Outputs.Mentions)),
          JobInputs.Text,
          classOf[WorkAndMentionsMapper],
          classOf[BlockMemberReducer]
        )
      )
      val primary = run(
        JobSpec(
          "J05b-BlockingKey",
          ids,
          snapshots,
          Nil,
          inputs(members, Outputs.Members),
          JobInputs.Text,
          classOf[BlockingKeyMapper],
          classOf[BlockReducer]
        )
      )
      val fallback =
        if primary.has(Outputs.FallbackInput) then
          Some(
            run(
              JobSpec(
                "J05c-BlockingKeyFallback",
                ids,
                snapshots,
                Nil,
                inputs(primary, Outputs.FallbackInput),
                JobInputs.Text,
                classOf[BlockingFallbackMapper],
                classOf[BlockReducer],
                extraConfiguration = Map(ConfKeys.FallbackStage -> "true")
              )
            )
          )
        else None
      val ready = inputs(primary, Outputs.ReadyBlocks) ++
        fallback.toSeq.flatMap(inputs(_, Outputs.ReadyBlocks))
      if ready.nonEmpty then
        val pairs = run(
          JobSpec(
            "J06a-CandidatePairs",
            ids,
            snapshots,
            Nil,
            ready,
            JobInputs.Text,
            classOf[CandidatePairMapper],
            classOf[CandidatePairReducer]
          )
        )
        if pairs.has(Outputs.KeyedPairs) then
          run(
            JobSpec(
              "J06b-CandidateJoin",
              ids,
              snapshots,
              Nil,
              inputs(pairs, Outputs.KeyedPairs),
              JobInputs.Text,
              classOf[CandidateJoinMapper],
              classOf[CandidateJoinReducer]
            )
          )

    // ---- J07, J08: teams and pair expansion --------------------------------------------------
    val teams = withWorks.map { n =>
      n -> run(
        JobSpec(
          "J07-PublicationTeam",
          n.datasetId,
          n.snapshot,
          Nil,
          inputs(n, Outputs.Works, Outputs.Mentions),
          JobInputs.Text,
          classOf[WorkAndMentionsMapper],
          classOf[PublicationTeamReducer]
        )
      )
    }
    val pairs = teams.map { (n, t) =>
      run(
        JobSpec(
          "J08-CoauthorPairExpansion",
          n.datasetId,
          n.snapshot,
          Nil,
          inputs(t, Outputs.Teams),
          JobInputs.Text,
          classOf[PairExpansionMapper],
          classOf[PairExpansionReducer]
        )
      )
    }

    // ---- J09: export for Spark. No match decisions exist at this phase. ----------------------
    val exportable = normalized.flatMap(
      inputs(
        _,
        Outputs.Works,
        Outputs.Mentions,
        Outputs.Topics,
        Outputs.Institutions,
        Outputs.Venues,
        Outputs.Citations,
        Outputs.Attributes,
        Outputs.Abstracts,
        Outputs.MentionInstitutions
      )
    ) ++ teams.flatMap((_, t) => inputs(t, Outputs.Teams, Outputs.AuthorPapers)) ++
      pairs.flatMap(inputs(_, Outputs.Pairs))
    val exportSpec = JobSpec(
      "J09-GraphCandidateExport",
      joined(normalized.map(_.datasetId)),
      joined(normalized.map(_.snapshot)),
      Nil,
      exportable,
      JobInputs.Text,
      classOf[GraphExportMapper],
      classOf[GraphExportReducer],
      extraParameters = Map("scholarchain.export.match-decisions" -> "absent-until-phase-5")
    )
    // When every record was rejected, or the input was empty, there is nothing to export. Hadoop
    // cannot run a job with no input paths, so the job is recorded with a sidecar of zero counts,
    // naming the jobs that produced nothing. The chain finishes and its rejects stay on record.
    if exportable.isEmpty then
      done += runner.recordNoInput(exportSpec.copy(rawInputs = normalized.map(_.outputUri)))
    else run(exportSpec)

    val results = done.result()
    writeChainReport(conf, config, manifest, results, checked)
    results

  /** The chain's job graph and counters. Named by a hash of its run IDs, so a run never overwrites
    * another run's report. It holds no time, host, or Hadoop job ID.
    */
  private def writeChainReport(
      conf: Configuration,
      config: PipelineConfig,
      manifest: ManifestInfo,
      results: Seq[JobResult],
      checked: Map[String, DatasetInputs]
  ): Unit =
    val chainHash = StableHash.textSha256(results.map(_.provenance.runId.value).mkString("\n"))
    val report = ujson.Obj(
      "schemaVersion" -> 1,
      "manifestVersion" -> manifest.version,
      "manifestChecksum" -> manifest.checksum,
      "gitCommit" -> config.gitCommit,
      "gitDirty" -> config.gitDirty,
      "mapOutputCodec" -> config.mapOutputCodec,
      "inputsVerified" -> config.verifyInputs,
      "inputs" -> ujson.Arr.from(checked.toSeq.sortBy(_._1).map { (id, d) =>
        ujson.Obj(
          "datasetId" -> id,
          "snapshot" -> d.snapshot,
          "files" -> ujson.Arr.from(d.inputs.map { i =>
            ujson.Obj(
              "uri" -> i.uri,
              "path" -> i.entry.fold[ujson.Value](ujson.Null)(e => ujson.Str(e.path)),
              "sha256" -> i.sha256,
              "bytes" -> ujson.Num(i.bytes.toDouble),
              "snapshotLabel" ->
                i.entry.flatMap(_.snapshotLabel).fold[ujson.Value](ujson.Null)(ujson.Str(_)),
              "parentSnapshot" ->
                i.entry.flatMap(_.parentSnapshot).fold[ujson.Value](ujson.Null)(ujson.Str(_)),
              "synthetic" -> i.synthetic
            )
          })
        )
      }),
      "jobs" -> ujson.Arr.from(results.map { r =>
        ujson.Obj(
          "stage" -> r.stage,
          "datasetId" -> r.datasetId,
          "snapshot" -> r.snapshot,
          "runId" -> r.provenance.runId.value,
          "outputUri" -> r.outputUri,
          "inputUris" -> ujson.Arr.from(r.provenance.inputUris.map(ujson.Str(_))),
          "reducers" -> r.reducers,
          "partFiles" -> ujson.Obj.from(
            r.partFiles.toSeq.sortBy(_._1).map((k, v) => k -> ujson.Num(v))
          ),
          "inputRecordCount" -> ujson.Num(r.provenance.inputRecordCount.toDouble),
          "outputRecordCount" -> ujson.Num(r.provenance.outputRecordCount.toDouble),
          "rejectedRecordCount" -> ujson.Num(r.provenance.rejectedRecordCount.toDouble),
          "rejectedRecordUris" -> ujson.Arr.from(r.provenance.rejectedRecordUris.map(ujson.Str(_))),
          "counters" -> ujson.Arr.from(r.provenance.counters.map { c =>
            ujson.Obj("group" -> c.group, "name" -> c.name, "value" -> ujson.Num(c.value.toDouble))
          })
        )
      })
    )
    val path =
      new Path(config.outputRoot, s"_pipeline-run-${chainHash.stripPrefix("sha256:")}.json")
    val fs = path.getFileSystem(conf)
    if !fs.exists(path) then
      Using.resource(fs.create(path, false))(
        _.write((ujson.write(report, indent = 1) + "\n").getBytes(UTF_8))
      )
    System.out.println(s"[scholarchain] chain report: $path")
