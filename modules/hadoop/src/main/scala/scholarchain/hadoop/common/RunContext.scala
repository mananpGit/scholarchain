package scholarchain.hadoop.common

import org.apache.hadoop.conf.Configuration
import scholarchain.core.model.Provenance

/** Configuration keys that every task reads. All are set by the driver at submit time. */
object ConfKeys:
  val Stage = "scholarchain.job.stage"
  val DatasetId = "scholarchain.job.dataset-id"
  val ManifestVersion = "scholarchain.job.manifest-version"
  val ManifestChecksum = "scholarchain.job.manifest-checksum"
  val ConfigHash = "scholarchain.job.config-hash"
  val GitCommit = "scholarchain.job.git-commit"
  val InputUris = "scholarchain.job.input-uris"
  val OutputUri = "scholarchain.job.output-uri"

  val MaxRecordBytes = "scholarchain.dblp.max-record-bytes"
  val Encoding = "scholarchain.dblp.encoding"
  val AllowTruncatedGzip = "scholarchain.dblp.allow-truncated-gzip"
  val MaxPrologBytes = "scholarchain.dblp.max-prolog-bytes"
  val MaxLineBytes = "scholarchain.input.max-line-bytes"
  val YearMin = "scholarchain.year.min"
  val YearMax = "scholarchain.year.max"
  val MaxBlockSize = "scholarchain.blocking.max-block-size"
  val FallbackStage = "scholarchain.blocking.fallback-stage"
  val MaxExactGroupSize = "scholarchain.exact.max-group-size"
  val OversizeTeamThreshold = "scholarchain.team.oversize-threshold"
  val TeamExpansionLimit = "scholarchain.team.expansion-limit"

/** What one task knows about its run, built from the job configuration in `setup`.
  *
  * The embedded-provenance rule (see README.md): a record's [[Provenance]] describes that record's
  * own transformation. `inputRecordCount` is the source records consumed for it (1 for a map-side
  * parse, the group size where a reducer combines records), `outputRecordCount` is 1, and
  * `rejectedRecordCount` is 0. `outputUris` is the run's deterministic output directory. Run totals
  * come from Hadoop counters and go in the sidecar the driver writes after the job.
  */
final case class RunContext(base: Provenance, outputUri: String):
  def stage: String = base.stage
  def datasetId: String = base.datasetId
  def runId: String = base.runId.value
  def provenance(inputCount: Long = 1L): Provenance = base.copy(inputRecordCount = inputCount)

object RunContext:
  private def required(conf: Configuration, key: String): String =
    Option(conf.get(key)).filter(_.nonEmpty).getOrElse {
      throw IllegalStateException(s"job configuration is missing $key")
    }

  /** The input URIs are stored one per line. A URI cannot hold a line break. */
  def fromConf(conf: Configuration): RunContext =
    val output = required(conf, ConfKeys.OutputUri)
    val prov = Provenance.create(
      required(conf, ConfKeys.DatasetId),
      Option(conf.get(ConfKeys.ManifestVersion)),
      Option(conf.get(ConfKeys.ManifestChecksum)),
      required(conf, ConfKeys.ConfigHash),
      required(conf, ConfKeys.Stage),
      required(conf, ConfKeys.GitCommit),
      required(conf, ConfKeys.InputUris).split('\n').toSeq,
      Seq(output),
      1L,
      1L,
      0L,
      Nil,
      Nil
    )
    prov match
      case Right(p) => RunContext(p, output)
      case Left(errors) =>
        throw IllegalStateException(s"invalid job provenance: ${errors.mkString("; ")}")
