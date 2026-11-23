package scholarchain.storage.it

import scholarchain.core.config.{DynamoDbTables, NeptuneConfig, S3Config, S3VectorsConfig}
import scholarchain.core.ids.{ResearcherId, StableIds}
import scholarchain.core.model.*
import scholarchain.core.wire.SchemaVersions
import scholarchain.storage.aws.AwsClients
import scholarchain.storage.dynamodb.{DynamoKvTable, Stores, TableSchemas}
import scholarchain.storage.neptune.{GraphQueries, NeptuneGraphReader}
import scholarchain.storage.ports.*
import scholarchain.storage.retry.*
import scholarchain.storage.s3.S3ObjectStore
import scholarchain.storage.vectors.{
  S3VectorStore,
  VectorBatchWriter,
  VectorDocument,
  VectorIndexCatalog,
  VectorIndexSpec,
  VectorWriteReport
}
import scholarchain.storage.orThrow
import software.amazon.awssdk.services.dynamodb.model.{AttributeValue, DeleteItemRequest}
import software.amazon.awssdk.services.s3vectors.model.{DeleteVectorsRequest, GetVectorsRequest}

import scala.collection.mutable
import scala.jdk.CollectionConverters.*
import scala.util.control.NonFatal

/** Bounded AWS integration suite. Run only by a human:
  *
  * {{{
  * SCHOLARCHAIN_STORAGE_IT=1 AWS_PROFILE=<profile> SCHOLARCHAIN_CONFIG_FILE=<dev config> sbt storage/It/test
  * }}}
  *
  * Needs (from the config file or the declared environment variables): `scholarchain.aws.region`,
  * `storage.s3.bucket`, `storage.dynamodb.tables.*`, `storage.s3-vectors.bucket`; optionally
  * `SCHOLARCHAIN_STORAGE_IT_NEPTUNE=1` and `storage.neptune.endpoint` (through the bastion tunnel)
  * for one read-only graph query. Writes at most 10 items per store, all tagged with [[runTag]].
  *
  * Cleanup, within what the integration role is granted (STORAGE-DESIGN.md §14):
  *   - S3: never deleted (the role has no `s3:DeleteObject`). Every object goes under
  *     `logs/storage-it/<runTag>/` and expires through the bucket's 1-day lifecycle rule for
  *     `logs/storage-it/`.
  *   - DynamoDB: exact items deleted with `DeleteItem` on RunLedger and ArtifactRegistry, the only
  *     tables the suite writes.
  *   - S3 Vectors: exact keys deleted with `DeleteVectors`, then checked with `GetVectors`; any key
  *     still present fails the suite with the leftover keys and the run tag.
  * `afterAll` runs every cleanup step even if one fails, always closes the clients it opened, always
  * checks the item bounds, and then reports any cleanup failure. It never creates or deletes a
  * table, index, or bucket.
  *
  * Vector target (the S3 Vectors test writes 3 test vectors with model version
  * `fake-deterministic`, which must never be served as semantic context):
  *   - `SCHOLARCHAIN_STORAGE_IT_VECTOR_INDEX=<name>` (or `-Dscholarchain.it.vectorIndex=<name>`):
  *     a dedicated test index, created by Terraform with the ResearcherProfile spec. Preferred. It
  *     must not be one of the configured runtime indexes.
  *   - otherwise `SCHOLARCHAIN_STORAGE_IT_ALLOW_LIVE_INDEX_WRITES=1` (or
  *     `-Dscholarchain.it.allowLiveIndexWrites=true`): explicit opt-in to write into the live
  *     runtime ResearcherProfile index.
  *   - neither: the S3 Vectors test is skipped with a message; the other tests still run.
  * The `-D` forms reach the forked It JVM only if the build forwards them; the environment
  * variables are inherited by the fork. The run tag and every vector key are printed before the
  * write, so a human can verify or remove them by hand.
  */
class BoundedAwsIntegrationSuite extends munit.FunSuite with AwsIntegrationGuard:
  given Sleeper = Sleeper.real
  given JitterSource = JitterSource.random()

  // Clients actually built by this run (closed in afterAll whatever happens).
  private val opened = mutable.ArrayBuffer.empty[AutoCloseable]
  private def track[C <: AutoCloseable](c: C): C = { opened += c; c }

  private lazy val settings = AwsClients.Settings.runtime(aws.region)
  private lazy val s3Client = track(AwsClients.s3(settings))
  private lazy val ddbClient = track(AwsClients.dynamoDb(settings))
  private lazy val vecClient = track(AwsClients.s3Vectors(settings))

  /** The only S3 prefix this suite writes: expired by lifecycle, never deleted by code. */
  private lazy val itPrefix = s"${s3Cfg.prefixes.logs}/storage-it/$runTag"

  private lazy val s3Cfg =
    S3Config.from(config).fold(e => throw IllegalStateException(e.toString), identity)
  private lazy val tables =
    DynamoDbTables.from(config).fold(e => throw IllegalStateException(e.toString), identity)
  private lazy val vecCfg =
    S3VectorsConfig.from(config).fold(e => throw IllegalStateException(e.toString), identity)

  private lazy val objects = S3ObjectStore(s3Client, s3Cfg.bucket, RetryPolicy.Default)
  private lazy val stores = Stores.from(spec =>
    DynamoKvTable(ddbClient, TableSchemas.tableName(tables, spec), spec, RetryPolicy.Default)
  )

  // Exactly what this run created, for cleanup.
  private val createdKeys = mutable.ArrayBuffer.empty[String]
  private val createdItems = mutable.ArrayBuffer.empty[(String, Map[String, String])]
  private val createdVectors = mutable.ArrayBuffer.empty[(String, String)]

  private val Commit = "0000000000000000000000000000000000000000"

  test("S3: immutable, hash-idempotent writes under the run tag") {
    assumeEnabled()
    val keys = (1 to 3).map(i => s"$itPrefix/object-$i.txt")
    keys.foreach { k =>
      createdKeys += k
      assertEquals(
        objects.putImmutable(k, k.getBytes("UTF-8"), "text/plain").orThrow,
        PutOutcome.Created
      )
      assertEquals(
        objects.putImmutable(k, k.getBytes("UTF-8"), "text/plain").orThrow,
        PutOutcome.Unchanged
      )
    }
    assert(objects.putImmutable(keys.head, "different".getBytes("UTF-8"), "text/plain").isLeft)
    assertEquals(objects.list(s"$itPrefix/object-", 10).orThrow.size, 3)
  }

  test("DynamoDB: run ledger lifecycle and an artifact, with conditional writes") {
    assumeEnabled()
    val runId = StableIds
      .runId(
        "storage-it",
        Commit,
        runTag,
        None,
        Some("sha256:" + "0" * 64),
        StableIds.runConfigHash(Map("tag" -> runTag)),
        Seq(s"s3://${s3Cfg.bucket}/$runTag")
      )
      .orThrowCore
    val started = RunLedgerEntry(
      SchemaVersions.RunLedgerEntry.current,
      runId,
      "storage-it",
      RunStatus.Started,
      java.time.Instant.now().toString.take(19) + "Z",
      None,
      None,
      None
    )
    createdItems += TableSchemas.tableName(tables, TableSchemas.RunLedger) -> Map(
      "runId" -> runId.value
    )
    assertEquals(stores.runLedger.begin(started).orThrow, WriteOutcome.Created)
    assertEquals(stores.runLedger.begin(started).orThrow, WriteOutcome.Unchanged)
    val failed = started.copy(
      status = RunStatus.Failed,
      finishedAt = Some(started.startedAt),
      failureReason = Some("integration test")
    )
    assertEquals(stores.runLedger.finish(failed).orThrow, WriteOutcome.Updated)
    val art = ArtifactRecord(
      SchemaVersions.ArtifactRecord.current,
      s"storage-it/$runTag",
      runId,
      "storage-it",
      s"s3://${s3Cfg.bucket}/x",
      "txt",
      None,
      1,
      None,
      s"s3://${s3Cfg.bucket}/p"
    )
    createdItems += TableSchemas.tableName(tables, TableSchemas.ArtifactRegistry) -> Map(
      "artifactName" -> art.artifactName,
      "runId" -> runId.value
    )
    val startedAt = java.time.Instant.parse(started.startedAt)
    assertEquals(stores.artifacts.register(art, startedAt).orThrow, WriteOutcome.Created)
    assert(stores.artifacts.register(art.copy(recordCount = 2), startedAt).isLeft)
    assertEquals(stores.artifacts.latest(art.artifactName, 1).orThrow.map(_.runId), Seq(runId))
  }

  test(
    "S3 Vectors: index matches its spec; 3 vectors written, skipped on replay, queried by filter"
  ) {
    assumeEnabled()
    val spec = vectorTarget match
      case VectorTarget.Skip(why) =>
        assume(false, why)
        throw IllegalStateException("unreachable")
      case VectorTarget.Refuse(why) => fail(why)
      case VectorTarget.Dedicated(s) =>
        println(s"storage-it: vectors go to the dedicated test index ${s.name}")
        s
      case VectorTarget.Live(s) =>
        println(
          s"storage-it: WARNING: explicit opt-in, vectors go to the LIVE runtime index ${s.name}"
        )
        s
    val store = S3VectorStore(vecClient, vecCfg.bucket, RetryPolicy.Default)
    assertEquals(VectorIndexCatalog.verify(store, spec).orThrow, Nil)
    val docs = (1 to 3).map { i =>
      // Test texts live under the expiring test prefix, not semantic-context.
      val key = s"$itPrefix/profile-$i.txt"
      createdKeys += key
      val (uri, sha) = VectorBatchWriter.storeText(objects, key, s"$runTag profile $i").orThrow
      val r = StableIds.researcherId(
        scholarchain.core.ids.SourceKey.of(SourceType.Dblp, s"homepages/$runTag-$i").orThrowCore
      )
      val md = VectorMetadata(
        SchemaVersions.VectorMetadata.current,
        VectorDocumentType.ResearcherProfile,
        r.value,
        0,
        Some(r),
        2016,
        2020,
        "storage-it",
        Nil,
        Nil,
        None,
        "fake-deterministic",
        sha,
        StableIds
          .runId(
            "storage-it",
            Commit,
            runTag,
            None,
            Some("sha256:" + "0" * 64),
            StableIds.runConfigHash(Map()),
            Seq("s3://x/y")
          )
          .orThrowCore,
        uri
      )
      createdVectors += spec.name -> md.vectorKey(spec.name).orThrowCore.value
      val rnd = java.util.Random(i.toLong)
      VectorDocument(md, Array.fill(spec.dimension)(rnd.nextFloat() - 0.5f))
    }
    // Printed before the write, so a killed JVM still leaves the keys in the log.
    println(
      s"storage-it: runTag=$runTag index=${spec.name} vector keys to write: " +
        createdVectors.map(_._2).mkString(", ")
    )
    val writer = VectorBatchWriter(
      store,
      objects,
      itPrefix, // the writer's text-prefix check, pointed at the test prefix
      spec, // index name, dimension, and distance metric, all from the configured spec
      RetryPolicy.Default,
      RateLimiter(2.0, MonotonicClock.system, Sleeper.real)
    )
    // Diagnostic only: when every document is rejected before sending, `failure` stays None and
    // the reasons are only in `rejected`, so the clue prints them (the compared values are fixed).
    def diagnose(label: String, r: VectorWriteReport): String =
      s"$label: failure=${r.failure.map(_.describe)}, written=${r.written}, " +
        s"skipped=${r.skippedUnchanged}, putCalls=${r.putCalls}, " +
        s"rejected=${r.rejected.map(_.toJson.render()).mkString("[", ", ", "]")}, " +
        s"notAttempted=${r.notAttempted}"
    val first = writer.write(docs)
    assertEquals((first.failure, first.written), (None, 3), diagnose("first write", first))
    val again = writer.write(docs)
    assertEquals(
      (again.failure, again.skippedUnchanged),
      (None, 3),
      diagnose("replay", again)
    )
    val hits = store
      .query(
        spec.name,
        docs.head.embedding,
        3,
        Some(MetadataFilter.Eq("sourceDataset", "storage-it"))
      )
      .orThrow
    assert(hits.exists(_.key == createdVectors.head._2))
  }

  test("Neptune: one parameterised read query through the tunnel (only if enabled)") {
    assumeEnabled()
    assume(
      sys.env.get("SCHOLARCHAIN_STORAGE_IT_NEPTUNE").contains("1"),
      "SCHOLARCHAIN_STORAGE_IT_NEPTUNE is not 1 (cluster runs in bursts)"
    )
    val neptune =
      NeptuneConfig.from(config).fold(e => throw IllegalStateException(e.toString), identity)
    val client = AwsClients.neptuneData(settings, neptune)
    try
      val reader = NeptuneGraphReader.runtime(client, neptune, RetryPolicy.Default).orThrow
      val probe = ResearcherId.parse("res:" + "0" * 32).fold(e => throw AssertionError(e), identity)
      assert(reader.read(GraphQueries.researcher(probe).orThrow).isRight)
    finally client.close()
  }

  override def afterAll(): Unit =
    val failures = mutable.ArrayBuffer.empty[String]
    def step(name: String)(f: => Unit): Unit =
      try f
      catch case NonFatal(e) => failures += s"$name: ${e.getClass.getSimpleName}: ${e.getMessage}"
    try
      // Deletes exactly the vectors and DynamoDB items this run created, nothing else. Every step
      // runs even if an earlier one fails.
      createdVectors.groupBy(_._1).foreach { (index, ks) =>
        val keys = ks.map(_._2).toSeq
        step(s"s3vectors $index") {
          println(s"cleanup: s3vectors $index ${keys.size} keys (runTag $runTag)")
          vecClient.deleteVectors(
            DeleteVectorsRequest
              .builder()
              .vectorBucketName(vecCfg.bucket)
              .indexName(index)
              .keys(keys.asJava)
              .build()
          )
        }
        // Runs even if the delete threw: the check is what proves the index is clean.
        step(s"s3vectors $index cleanup check") {
          val left = remainingVectors(index, keys)
          if left.nonEmpty then
            val msg =
              s"DeleteVectors left ${left.size} test vector(s) in index $index (runTag $runTag): " +
                s"${left.mkString(", ")}; remove these exact keys by hand"
            println(s"cleanup: FAILED: $msg")
            throw IllegalStateException(msg)
          else println(s"cleanup: s3vectors $index verified, no test vector left")
        }
      }
      createdItems.foreach { (table, key) =>
        step(s"dynamodb $table $key") {
          println(s"cleanup: dynamodb $table $key")
          ddbClient.deleteItem(
            DeleteItemRequest
              .builder()
              .tableName(table)
              .key(key.map((k, v) => k -> AttributeValue.builder().s(v).build()).asJava)
              .build()
          )
        }
      }
      // S3 objects are never deleted by code; they expire through the lifecycle rule.
      if createdKeys.nonEmpty then
        println(s"no S3 delete: ${createdKeys.size} objects under $itPrefix/ expire by lifecycle")
    finally
      opened.foreach(c => step("close")(c.close()))
      assert(
        createdKeys.size <= MaxItemsPerStore && createdItems.size <= MaxItemsPerStore &&
          createdVectors.size <= MaxItemsPerStore,
        s"bounds exceeded: s3 ${createdKeys.size}, dynamodb ${createdItems.size}, vectors ${createdVectors.size}"
      )
      assert(
        createdKeys.isEmpty || createdKeys.forall(_.startsWith(itPrefix + "/")),
        "every S3 object must be under the expiring test prefix"
      )
      assert(failures.isEmpty, s"cleanup failures: ${failures.mkString("; ")}")

  /** The keys among `keys` still stored in `index` (GetVectors, no data, no metadata). Checked up
    * to three times, one second apart, before leftovers are reported.
    */
  private def remainingVectors(index: String, keys: Seq[String]): Seq[String] =
    def read(): Seq[String] =
      vecClient
        .getVectors(
          GetVectorsRequest
            .builder()
            .vectorBucketName(vecCfg.bucket)
            .indexName(index)
            .keys(keys.asJava)
            .returnData(false)
            .returnMetadata(false)
            .build()
        )
        .vectors()
        .asScala
        .map(_.key())
        .filter(keys.contains)
        .toSeq
        .sorted
    var left = read()
    var checks = 1
    while left.nonEmpty && checks < 3 do
      Thread.sleep(1000L)
      left = read()
      checks += 1
    left

  private enum VectorTarget:
    case Dedicated(spec: VectorIndexSpec)
    case Live(spec: VectorIndexSpec)
    case Skip(reason: String)
    case Refuse(reason: String)

  /** Where the S3 Vectors test may write (see the class comment). */
  private lazy val vectorTarget: VectorTarget =
    val specs = VectorIndexCatalog.specs(vecCfg)
    val live = specs.find(_.documentType == VectorDocumentType.ResearcherProfile).get
    val dedicated = sys.env
      .get(VectorIndexEnv)
      .orElse(sys.props.get(VectorIndexProperty))
      .map(_.trim)
      .filter(_.nonEmpty)
    val allowLive = sys.env.get(AllowLiveEnv).contains("1") ||
      sys.props.get(AllowLiveProperty).contains("true")
    dedicated match
      case Some(name) if specs.exists(_.name == name) =>
        VectorTarget.Refuse(
          s"$VectorIndexEnv names $name, a configured runtime index; give a dedicated test index"
        )
      case Some(name) => VectorTarget.Dedicated(live.copy(name = name))
      case None if allowLive => VectorTarget.Live(live)
      case None =>
        VectorTarget.Skip(
          s"S3 Vectors test skipped: no dedicated test index ($VectorIndexEnv) and no opt-in to " +
            s"write the live index ${live.name} ($AllowLiveEnv=1 or -D$AllowLiveProperty=true)"
        )

  private val VectorIndexEnv = "SCHOLARCHAIN_STORAGE_IT_VECTOR_INDEX"
  private val VectorIndexProperty = "scholarchain.it.vectorIndex"
  private val AllowLiveEnv = "SCHOLARCHAIN_STORAGE_IT_ALLOW_LIVE_INDEX_WRITES"
  private val AllowLiveProperty = "scholarchain.it.allowLiveIndexWrites"

  extension [A](e: Either[scholarchain.core.CoreError, A])
    private def orThrowCore: A = e.fold(x => throw AssertionError(x.toString), identity)
