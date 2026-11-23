package scholarchain.storage.provenance

import scholarchain.core.ids.{RunId, StableIds}
import scholarchain.core.model.*
import scholarchain.core.wire.{SchemaVersions, Wire}
import scholarchain.storage.StorageError
import scholarchain.storage.dynamodb.{ArtifactRegistryStore, RunLedgerStore}
import scholarchain.storage.ports.ObjectStore
import scholarchain.storage.s3.{RunManifest, RunManifestEntry, S3Area, S3Layout}

import java.nio.charset.StandardCharsets.UTF_8
import java.time.Instant

/** What one load run consumed and produced. Everything CLAUDE.md requires of provenance. */
final case class LoadFacts(
    stage: String,
    datasetId: String,
    manifestChecksum: String,
    gitCommit: String,
    config: Map[String, String],
    inputUris: Seq[String],
    outputUris: Seq[String],
    inputRecordCount: Long,
    outputRecordCount: Long,
    rejectedRecordCount: Long,
    rejectedRecordUris: Seq[String],
    counters: Map[String, Long]
):
  def configHash: String = StableIds.runConfigHash(config)

  /** The run ID, the same formula as `Provenance.create`. */
  def runId: Either[StorageError, RunId] =
    StableIds
      .runId(stage, gitCommit, datasetId, None, Some(manifestChecksum), configHash, inputUris)
      .left
      .map(e => StorageError.fromCore("Provenance", List(e)))

  def provenance: Either[StorageError, Provenance] =
    Provenance
      .create(
        datasetId,
        None,
        Some(manifestChecksum),
        configHash,
        stage,
        gitCommit,
        inputUris,
        outputUris,
        inputRecordCount,
        outputRecordCount,
        rejectedRecordCount,
        rejectedRecordUris,
        counters.toSeq.sortBy(_._1).map((k, v) => ProvenanceCounter("scholarchain.storage", k, v))
      )
      .left
      .map(StorageError.fromCore("Provenance", _))

/** One artifact the run wrote: its registry name, URI, format, record count, and hash. */
final case class ArtifactOutput(
    name: String,
    uri: String,
    format: String,
    window: Option[TimeWindow],
    recordCount: Long,
    sha256: String,
    bytes: Option[Long]
):
  require(
    scholarchain.core.ids.StableHash.isSha256Ref(sha256),
    s"$name: sha256 must be sha256:<64 hex>"
  )

object ArtifactOutput:
  /** An S3 object output: its bytes and their SHA-256. */
  def objectOutput(
      name: String,
      uri: String,
      format: String,
      records: Long,
      content: Array[Byte]
  ): ArtifactOutput =
    ArtifactOutput(
      name,
      uri,
      format,
      None,
      records,
      scholarchain.storage.Sha256.ofBytes(content),
      Some(content.length.toLong)
    )

  /** A table output (DynamoDB items): the item count and a digest of the written items, the SHA-256
    * of their sorted `contentSha256` values joined by newlines. No byte size.
    */
  def tableOutput(
      name: String,
      uri: String,
      items: Seq[scholarchain.storage.ports.Item]
  ): ArtifactOutput =
    val digest = scholarchain.storage.Sha256.ofText(
      items.flatMap(_.string(scholarchain.storage.ports.Item.ContentHashAttr)).sorted.mkString("\n")
    )
    ArtifactOutput(name, uri, "dynamodb", None, items.size.toLong, digest, None)

/** Records a load run through the ports:
  *   1. `begin`: a `started` RunLedger entry;
  *   2. `succeed`: the run-level `_provenance.json` and `_manifest.json` (immutable S3 objects under
  *      the reports prefix), one ArtifactRecord per output, then the `succeeded` ledger entry
  *      pointing at the provenance;
  *   3. `fail`: the `failed` ledger entry with a bounded reason.
  *
  * Every step of `succeed` is idempotent, so a run that failed part-way through it (for example
  * the manifest put, a registry put or the ledger `finish` failed) can be resumed under the same
  * run ID and reach `succeeded`, repeating no write with different content. This holds only if
  * the caller passes facts and artifacts that are a deterministic function of the run (its
  * inputs, config and outputs), never of the invocation that completes it:
  *   - the S3 objects are written with `putImmutable`: identical bytes are `Unchanged`, different
  *     bytes are a `Conflict` (provenance is never overwritten with different content);
  *   - ArtifactRecords are create-once by content hash, and `runStartedKey` (the `startedAt` of
  *     the registering invocation, which differs on a resume) is not part of that hash, so the
  *     same record registered again by a resumed invocation is accepted; a different record is a
  *     `Conflict`.
  */
final class LoadRecorder(
    objects: ObjectStore,
    layout: S3Layout,
    ledger: RunLedgerStore,
    registry: ArtifactRegistryStore,
    now: () => Instant
):
  private def stamp: String = now().toString

  /** The ledger entry of this run, if it already succeeded. A re-run checks this first and stops:
    * a succeeded run is complete and its outputs are immutable.
    */
  def succeeded(facts: LoadFacts): Either[StorageError, Option[RunLedgerEntry]] =
    facts.runId.flatMap(ledger.get).map(_.filter(_.status == RunStatus.Succeeded))

  def begin(facts: LoadFacts, startedAt: String = stamp): Either[StorageError, RunLedgerEntry] =
    for
      runId <- facts.runId
      entry = RunLedgerEntry(
        SchemaVersions.RunLedgerEntry.current,
        runId,
        facts.stage,
        RunStatus.Started,
        startedAt,
        None,
        None,
        None
      )
      _ <- ledger.begin(entry)
    yield entry

  def succeed(
      started: RunLedgerEntry,
      facts: LoadFacts,
      artifacts: Seq[ArtifactOutput]
  ): Either[StorageError, RunLedgerEntry] =
    for
      prov <- facts.provenance
      _ <- Either.cond(
        prov.runId == started.runId,
        (),
        StorageError.InvalidRecord("Provenance", List("run ID differs from the started entry"))
      )
      configKey <- layout
        .runPrefix(S3Area.Reports, facts.stage, prov.runId)
        .map(p => s"$p/${LoadRecorder.ConfigFile}")
      _ <- objects.putImmutable(
        configKey,
        LoadRecorder.configJson(prov.runId, facts).getBytes(UTF_8),
        "application/json"
      )
      provKey <- layout.provenanceKey(S3Area.Reports, facts.stage, prov.runId)
      provJson <- Wire.encodeValidated(prov).left.map(StorageError.fromCore("Provenance", _))
      _ <- objects.putImmutable(provKey, provJson.getBytes(UTF_8), "application/json")
      provUri = objects.uriOf(provKey)
      manifestKey <- layout.manifestKey(S3Area.Reports, facts.stage, prov.runId)
      manifest = RunManifest(
        RunManifest.CurrentVersion,
        prov.runId.value,
        facts.stage,
        facts.gitCommit,
        artifacts.map(a =>
          RunManifestEntry(a.uri, a.sha256, a.bytes, Some(a.recordCount), facts.inputUris)
        )
      )
      _ <- objects.putImmutable(manifestKey, manifest.toJson.getBytes(UTF_8), "application/json")
      _ <- artifacts.foldLeft[Either[StorageError, Unit]](Right(())) { (acc, a) =>
        acc.flatMap { _ =>
          val rec = ArtifactRecord(
            SchemaVersions.ArtifactRecord.current,
            a.name,
            prov.runId,
            facts.stage,
            a.uri,
            a.format,
            a.window,
            a.recordCount,
            Some(a.sha256),
            provUri
          )
          registry.register(rec, Instant.parse(started.startedAt)).map(_ => ())
        }
      }
      done = started.copy(
        status = RunStatus.Succeeded,
        finishedAt = Some(stamp),
        provenanceUri = Some(provUri)
      )
      _ <- ledger.finish(done)
    yield done

  def fail(started: RunLedgerEntry, reason: String): Either[StorageError, RunLedgerEntry] =
    val bounded = reason.replace('\n', ' ').take(RunLedgerEntry.MaxFailureReasonLength)
    val done = started.copy(
      status = RunStatus.Failed,
      finishedAt = Some(stamp),
      failureReason = Some(bounded)
    )
    ledger.finish(done).map(_ => done)

  /** Records `error` as the run's failure and returns it. If the ledger write itself fails, both
    * errors are returned together, so a failure to record a failure is never silent.
    */
  def failWith(started: RunLedgerEntry, error: StorageError): StorageError =
    fail(started, error.describe) match
      case Right(_) => error
      case Left(ledgerError) => StorageError.RecordingFailed(error, ledgerError)

object LoadRecorder:
  /** The literal run configuration, written next to `_provenance.json` on success. Core
    * `Provenance` carries only the config hash; this file holds the values that were hashed (for
    * example `embedding.renderer-version`), so a run can be audited without recomputing the hash.
    */
  val ConfigFile: String = "_config.json"

  def configJson(runId: RunId, facts: LoadFacts): String =
    ujson.write(
      ujson.Obj(
        "runId" -> runId.value,
        "stage" -> facts.stage,
        "configHash" -> facts.configHash,
        "config" -> ujson.Obj.from(facts.config.toSeq.sorted.map((k, v) => k -> ujson.Str(v)))
      ),
      indent = 2
    )
