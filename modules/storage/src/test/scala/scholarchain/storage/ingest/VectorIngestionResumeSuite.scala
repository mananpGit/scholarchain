package scholarchain.storage.ingest

import scholarchain.core.model.{Provenance, RunStatus}
import scholarchain.core.wire.Wire
import scholarchain.storage.dynamodb.{Stores, TableSchemas}
import scholarchain.storage.fakes.{DeterministicTextEmbedder, InMemoryKvTable, InMemoryObjectStore}
import scholarchain.storage.ports.*
import scholarchain.storage.provenance.LoadRecorder
import scholarchain.storage.retry.RetryPolicy
import scholarchain.storage.testkit.IngestEnv
import scholarchain.storage.testkit.IngestFixtures.*
import scholarchain.storage.{StorageError, orThrow}

import java.nio.charset.StandardCharsets.UTF_8

/** CR-01: a run that fails after part of its success recording (provenance written, then the
  * manifest, the registry or the ledger write fails) reaches `succeeded` when resumed, and the
  * run-level provenance does not depend on the invocation that completes the run.
  */
class VectorIngestionResumeSuite extends munit.FunSuite:
  import VectorIngestionResumeSuite.*

  private val Opts = IngestOptions(attemptBackoff = RetryPolicy.NoRetry)

  /** A driver whose recorder writes through `FlakyObjects` and flaky ledger and registry tables. */
  private final class Rig:
    val env = IngestEnv()
    val objects = FlakyObjects(env.objects)
    val ledger = FlakyTable(InMemoryKvTable(TableSchemas.RunLedger))
    val registry = FlakyTable(InMemoryKvTable(TableSchemas.ArtifactRegistry))
    val stores: Stores = Stores.from { spec =>
      if spec.logicalName == TableSchemas.RunLedger.logicalName then ledger
      else if spec.logicalName == TableSchemas.ArtifactRegistry.logicalName then registry
      else InMemoryKvTable(spec)
    }
    val recorder = LoadRecorder(
      objects,
      env.layout,
      stores.runLedger,
      stores.artifacts,
      () => { env.now = env.now.plusSeconds(1); env.now }
    )
    def driver(): VectorIngestionDriver =
      VectorIngestionDriver(
        env.objects,
        env.vectors,
        DeterministicTextEmbedder(modelVersion = "fake-embedding-v1", dimension = 8),
        env.layout,
        env.vectorsConfig,
        recorder,
        Opts,
        env.clock,
        () => env.now
      )(using env.given_Sleeper, env.given_JitterSource)
    def bytesAt(uri: String): Array[Byte] =
      env.objects.get(env.objects.keyOf(uri).get).orThrow.get
    def provenance(uri: String): Provenance =
      Wire.decode[Provenance](new String(bytesAt(uri), UTF_8)).toOption.get
    def keysUnder(fragment: String): Seq[String] =
      env.objects.list("reports/storage-vector-ingest/", 1000).orThrow.filter(_.contains(fragment))

  private def assertResumes(rig: Rig, firstFailureMustContain: String): Unit =
    val q = rig.env.enqueue(researchers(4), maxPerShard = 2)
    val r1 = rig.driver().run(q.manifestUri, rig.env.Commit)
    assert(r1.left.exists(_.describe.contains(firstFailureMustContain)), r1.toString)
    // Every shard finished and the provenance was written before the failure.
    val provKeys = rig.keysUnder("_provenance.json")
    assertEquals(provKeys.size, 1, provKeys.toString)
    val provBefore = rig.env.objects.get(provKeys.head).orThrow.get.toSeq
    val runId = runIdOf(rig, q.manifestUri)
    assertEquals(rig.stores.runLedger.get(runId).orThrow.map(_.status), Some(RunStatus.Failed))

    // Resume: a second invocation completes the success recording.
    val r2 = rig.driver().run(q.manifestUri, rig.env.Commit).orThrow
    assert(r2.complete, r2.failure.toString)
    assertEquals(r2.ingestRunId, runId)
    assertEquals(r2.shardsAttempted, 0, "done shards are not touched")
    assertEquals(r2.ledger.status, RunStatus.Succeeded)
    assertEquals(rig.stores.runLedger.get(runId).orThrow.map(_.status), Some(RunStatus.Succeeded))
    // The provenance is the one written by the first invocation, byte for byte.
    val provUri = r2.ledger.provenanceUri.get
    assertEquals(rig.env.objects.keyOf(provUri), Some(provKeys.head))
    assertEquals(rig.bytesAt(provUri).toSeq, provBefore)
    // It names the run-level status, not a per-invocation snapshot.
    val prov = rig.provenance(provUri)
    val statusUris = prov.outputUris.filter(_.startsWith("s3://"))
    assertEquals(statusUris.map(_.split('/').last), Seq(VectorIngestionDriver.RunStatusFile))
    assert(!prov.outputUris.exists(_.contains("invocation-")), prov.outputUris.toString)
    assertEquals(prov.outputRecordCount, 4L)
    // Two invocation snapshots exist, both outside the immutable provenance.
    assertEquals(
      rig.keysUnder("/invocations/").map(_.split('/').last),
      Seq("invocation-0001.json", "invocation-0002.json")
    )
    // The registry record points at the run status and the provenance.
    val rec = rig.stores.artifacts.get("embedding-ingest/status", runId).orThrow.get
    assertEquals(rec.uri, statusUris.head)
    assertEquals(rec.provenanceUri, provUri)
    val status = ujson.read(rig.bytesAt(statusUris.head))
    assertEquals(status("kind").str, VectorIngestionDriver.RunStatusKind)
    assertEquals(status("shards").arr.map(_("status").str).toSeq, Seq("done", "done"))
    assertEquals(status("runCounts")("written").num, 4.0)
    assert(!status.obj.contains("invocationId"))
    // A further invocation sees the run as finished.
    assert(rig.driver().run(q.manifestUri, rig.env.Commit).orThrow.alreadySucceeded)

  test(
    "the ledger `succeeded` write fails after provenance, manifest and registry: resume succeeds"
  ) {
    val rig = Rig()
    rig.ledger.failSucceededWrites = 1
    assertResumes(rig, "simulated ledger failure")
  }

  test("the run manifest put fails after the provenance was written: resume succeeds") {
    val rig = Rig()
    rig.objects.failPutsEndingWith = Some("/_manifest.json")
    assertResumes(rig, "simulated PutObject failure")
  }

  test("the registry put fails after provenance and manifest: resume succeeds") {
    val rig = Rig()
    rig.registry.failPuts = 1
    assertResumes(rig, "simulated registry failure")
  }

  test("run-status.json is identical whichever invocation completes the run") {
    // Two independent environments, one completing in one invocation, one in two.
    val a = Rig()
    val qa = a.env.enqueue(researchers(4), maxPerShard = 2)
    val ra = a.driver().run(qa.manifestUri, a.env.Commit).orThrow
    val b = Rig()
    b.ledger.failSucceededWrites = 1
    val qb = b.env.enqueue(researchers(4), maxPerShard = 2)
    assert(b.driver().run(qb.manifestUri, b.env.Commit).isLeft)
    val rb = b.driver().run(qb.manifestUri, b.env.Commit).orThrow
    assertEquals(ra.ingestRunId, rb.ingestRunId)
    def statusBytes(r: Rig, uri: String) =
      r.bytesAt(r.provenance(uri).outputUris.filter(_.startsWith("s3://")).head).toSeq
    assertEquals(
      statusBytes(a, ra.ledger.provenanceUri.get),
      statusBytes(b, rb.ledger.provenanceUri.get)
    )
    assertEquals(
      a.bytesAt(ra.ledger.provenanceUri.get).toSeq,
      b.bytesAt(rb.ledger.provenanceUri.get).toSeq
    )
  }

  private def runIdOf(rig: Rig, manifestUri: String) =
    val (m, bytes) = EmbeddingQueue.readManifest(rig.env.objects, manifestUri).orThrow
    rig.driver().facts(m, manifestUri, bytes, rig.env.Commit).runId.orThrow

  test("different provenance content under the run's key is still a conflict, never overwritten") {
    val rig = Rig()
    val q = rig.env.enqueue(researchers(2))
    val runId = runIdOf(rig, q.manifestUri)
    val provKey = rig.env.layout
      .provenanceKey(scholarchain.storage.s3.S3Area.Reports, VectorIngestionDriver.Stage, runId)
      .orThrow
    val other = """{"not":"this run's provenance"}""".getBytes(UTF_8)
    rig.env.objects.putImmutable(provKey, other, "application/json").orThrow
    val r = rig.driver().run(q.manifestUri, rig.env.Commit)
    assert(r.left.exists(_.isInstanceOf[StorageError.Conflict]), r.toString)
    assertEquals(rig.env.objects.get(provKey).orThrow.get.toSeq, other.toSeq)
    assertEquals(rig.stores.runLedger.get(runId).orThrow.map(_.status), Some(RunStatus.Failed))
  }

  test("a registry record with different content for the run is still a conflict") {
    val rig = Rig()
    val q = rig.env.enqueue(researchers(2))
    val runId = runIdOf(rig, q.manifestUri)
    val foreign = scholarchain.core.model.ArtifactRecord(
      scholarchain.core.wire.SchemaVersions.ArtifactRecord.current,
      "embedding-ingest/status",
      runId,
      VectorIngestionDriver.Stage,
      "s3://example-runtime-bucket/reports/elsewhere.json",
      "json",
      None,
      1L,
      Some("sha256:" + "b" * 64),
      "s3://example-runtime-bucket/reports/elsewhere-provenance.json"
    )
    rig.stores.artifacts.register(foreign, rig.env.now).orThrow
    val r = rig.driver().run(q.manifestUri, rig.env.Commit)
    assert(r.left.exists(_.isInstanceOf[StorageError.Conflict]), r.toString)
    assertEquals(rig.stores.artifacts.get("embedding-ingest/status", runId).orThrow, Some(foreign))
    assertEquals(rig.stores.runLedger.get(runId).orThrow.map(_.status), Some(RunStatus.Failed))
  }

object VectorIngestionResumeSuite:
  /** Delegates to an in-memory store; fails the next put whose key ends with a given suffix. */
  final class FlakyObjects(u: InMemoryObjectStore) extends ObjectStore:
    var failPutsEndingWith: Option[String] = None
    def bucket: String = u.bucket
    def head(key: String): Either[StorageError, Option[ObjectInfo]] = u.head(key)
    def get(key: String): Either[StorageError, Option[Array[Byte]]] = u.get(key)
    override def getAtMost(key: String, maxBytes: Long): Either[StorageError, Option[Array[Byte]]] =
      u.getAtMost(key, maxBytes)
    def putImmutable(
        key: String,
        bytes: Array[Byte],
        contentType: String
    ): Either[StorageError, PutOutcome] =
      failPutsEndingWith match
        case Some(s) if key.endsWith(s) =>
          failPutsEndingWith = None
          Left(StorageError.ServiceFailure("s3:PutObject", "simulated PutObject failure"))
        case _ => u.putImmutable(key, bytes, contentType)
    def list(prefix: String, maxKeys: Int): Either[StorageError, Seq[String]] =
      u.list(prefix, maxKeys)

  /** Delegates to a table; fails a bounded number of puts (all, or only `succeeded` ledger ones). */
  final class FlakyTable(u: KeyValueTable) extends KeyValueTable:
    var failPuts = 0
    var failSucceededWrites = 0
    def spec: TableSpec = u.spec
    def put(item: Item, condition: WriteCondition): Either[StorageError, WriteOutcome] =
      if failPuts > 0 then
        failPuts -= 1
        Left(StorageError.ServiceFailure("dynamodb:PutItem", "simulated registry failure"))
      else if failSucceededWrites > 0 && item.string("status").contains(RunStatus.Succeeded.wire)
      then
        failSucceededWrites -= 1
        Left(StorageError.ServiceFailure("dynamodb:PutItem", "simulated ledger failure"))
      else u.put(item, condition)
    def get(key: ItemKey): Either[StorageError, Option[Item]] = u.get(key)
    def query(
        partition: String,
        sortPrefix: Option[String],
        limit: Int,
        order: SortOrder
    ): Either[StorageError, Seq[Item]] = u.query(partition, sortPrefix, limit, order)
    def queryIndex(
        index: String,
        partition: String,
        limit: Int,
        order: SortOrder
    ): Either[StorageError, Seq[Item]] = u.queryIndex(index, partition, limit, order)
    def batchPut(items: Seq[Item]): Either[StorageError, BatchWriteResult] = u.batchPut(items)
