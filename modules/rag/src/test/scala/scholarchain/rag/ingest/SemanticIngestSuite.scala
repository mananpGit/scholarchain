package scholarchain.rag.ingest

import munit.FunSuite
import scholarchain.core.model.VectorDocumentType
import scholarchain.rag.RagFixtures
import scholarchain.rag.ingest.ProfileSourceFixtures.*
import scholarchain.storage.fakes.{DeterministicTextEmbedder, InMemoryVectorStore}
import scholarchain.storage.ingest.{IngestOptions, ProfileSourceType}
import scholarchain.storage.retry.{JitterSource, RetryPolicy, Sleeper}

import java.nio.file.Files
import scala.collection.mutable

/** End-to-end offline runs: profile-source shards -> render -> storage's EmbeddingQueue ->
  * storage's VectorIngestionDriver, with a deterministic embedder and in-memory stores.
  */
class SemanticIngestSuite extends FunSuite:
  given Sleeper = _ => ()
  given JitterSource = JitterSource.fixed(0.0)

  private final class Env(
      dimension: Int = 8,
      records: Seq[scholarchain.storage.ingest.ProfileSource] = ProfileSourceFixtures.all
  ):
    val objects = ProfileSourceFixtures.store(records)
    val backends = DryRunBackends.inMemory(objects, ProfileSourceFixtures.config(dimension))
    val embedder = DeterministicTextEmbedder(
      modelVersion = RagFixtures.modelVersion(8),
      dimension = dimension,
      maxBatchSize = 4
    )
    def vectors: InMemoryVectorStore = backends.vectors.asInstanceOf[InMemoryVectorStore]

  private def request(
      generation: Int = 0,
      allowBelow: Boolean = false,
      minimum: Int = ExpectedUnits,
      types: Seq[ProfileSourceType] = ProfileSourceType.values.toSeq,
      maxShards: Int = Int.MaxValue
  ) =
    SemanticIngestRequest(
      ManifestUri,
      types,
      shardSize = 3,
      gitCommit = Commit,
      options = IngestOptions(
        retryGeneration = generation,
        maxShardsPerInvocation = maxShards,
        attemptBackoff = RetryPolicy.NoRetry
      ),
      allowBelowMinimum = allowBelow,
      minimumUnits = minimum
    )

  private def ok[A](e: Either[SemanticIngestFailure, A]): A =
    e.fold(f => fail(f.message), identity)

  test("dry run end to end: render, enqueue and ingest every meaningful unit") {
    val env = Env()
    val res = ok(SemanticIngest.run(request(), env.backends, env.embedder))
    val counts = res.render.counts.map(c => c.sourceType -> c).toMap
    assertEquals(counts(ProfileSourceType.ResearcherFacts).sourceRecords, 5)
    assertEquals(counts(ProfileSourceType.ResearcherFacts).notMeaningful, 1)
    assertEquals(counts(ProfileSourceType.ResearcherFacts).units, 4)
    assertEquals(counts(ProfileSourceType.CommunityFacts).units, 1)
    assertEquals(counts(ProfileSourceType.WorkFacts).units, 2)
    assertEquals(counts(ProfileSourceType.WorkFacts).notMeaningful, 1)
    assertEquals(counts(ProfileSourceType.CollaborationPathFacts).units, 2)
    assertEquals(counts(ProfileSourceType.TopicInstitutionFacts).units, 2)
    assertEquals(res.render.units, ExpectedUnits)
    assertEquals(res.render.refusals, Nil)
    assertEquals(res.enqueue.manifest.documents, ExpectedUnits)
    // 11 documents sorted by type and key, cut into shards of 3.
    assertEquals(res.enqueue.manifest.shards.size, 4)
    val ingest = res.ingest.get
    assert(ingest.complete, ingest.failure)
    assertEquals(ingest.written, ExpectedUnits)
    assertEquals(ingest.embedded, ExpectedUnits)
    assertEquals(ingest.rejected, 0)
    assertEquals(ingest.skippedUnchanged, 0)
    assert(ingest.documentsPerSecond > 0.0)
    VectorDocumentType.values.foreach { t =>
      assertEquals(
        env.vectors.count(t.defaultIndexName),
        res.render.counts.find(_.documentType == t).get.units,
        t.wire
      )
    }
    assertEquals(
      ingest.writtenPerIndex,
      res.render.counts.map(c => c.index -> c.units).toMap
    )
    // Every embedded text is a rendered document; the paper index holds generated summaries.
    assert(env.embedder.textsEmbedded.exists(_.startsWith("Representative paper\n")))
    assert(env.embedder.textsEmbedded.forall(t => !t.toLowerCase.contains("citation")))
  }

  test("the queue records the renderer version; vectors record only provider:model:dimension") {
    val env = Env()
    val res = ok(SemanticIngest.run(request(), env.backends, env.embedder))
    // The exact string the runbook quotes for --types all.
    assertEquals(
      res.rendererVersion,
      Seq(
        "rag-render.v2",
        "researcher-profile.t3",
        "collaboration-community.t3",
        "paper-summary.t3",
        "collaboration-path.t3",
        "topic-institution-summary.t3",
        "chunk.single1",
        "abstracts-disabled"
      ).mkString("+")
    )
    assert(res.rendererVersion.length <= 256)
    // The renderer version is part of the queue run's configuration, hence of its run ID and of
    // the config hash in its provenance (storage's provenance stores the hash, not the map).
    val queue = scholarchain.storage.ingest.EmbeddingQueue(
      env.objects,
      env.backends.layout,
      env.backends.vectorsConfig,
      env.backends.recorder
    )
    val facts = queue.facts(
      scholarchain.storage.ingest.EnqueueRequest(
        Dataset,
        Commit,
        Seq(ManifestUri),
        res.manifestSha256,
        res.rendererVersion,
        "all",
        3
      )
    )
    assertEquals(facts.config("embedding.renderer-version"), res.rendererVersion)
    assertEquals(facts.runId.toOption.get.value, res.enqueue.manifest.queueRunId)
    val prov = env.objects
      .list("reports/", 1000)
      .toOption
      .get
      .filter(_.endsWith("_provenance.json"))
    val texts = prov.map(k => new String(env.objects.get(k).toOption.flatten.get, "UTF-8"))
    assert(texts.exists(_.contains(facts.configHash)), texts.mkString("\n"))
    val stored = env.vectors
      .get(
        VectorDocumentType.ResearcherProfile.defaultIndexName,
        Seq(
          scholarchain.core.ids.StableIds
            .vectorKey(
              VectorDocumentType.ResearcherProfile.defaultIndexName,
              VectorDocumentType.ResearcherProfile,
              alice.researcherId,
              W,
              0
            )
            .toOption
            .get
        )
      )
      .toOption
      .get
    assertEquals(
      stored.head.metadata.toOption.get.embeddingModelVersion,
      RagFixtures.modelVersion(8)
    )
  }

  test("a second identical run is a no-op, and a new run generation skips every unchanged unit") {
    val env = Env()
    ok(SemanticIngest.run(request(), env.backends, env.embedder))
    val callsAfterFirst = env.embedder.calls
    val again = ok(SemanticIngest.run(request(), env.backends, env.embedder))
    assert(again.enqueue.alreadyEnqueued)
    assert(again.ingest.get.alreadySucceeded)
    assertEquals(env.embedder.calls, callsAfterFirst)
    val next = ok(SemanticIngest.run(request(generation = 1), env.backends, env.embedder))
    val r = next.ingest.get
    assert(r.complete, r.failure)
    assertEquals(r.skippedUnchanged, ExpectedUnits)
    assertEquals(r.written, 0)
    assertEquals(r.embedded, 0)
    assertEquals(r.embedCalls, 0)
    assertEquals(env.embedder.calls, callsAfterFirst)
  }

  test("a bounded invocation processes one shard and a later invocation resumes") {
    val env = Env()
    val first =
      ok(SemanticIngest.run(request(maxShards = 1), env.backends, env.embedder)).ingest.get
    assertEquals(first.shardsAttempted, 1)
    assert(!first.complete)
    assertEquals(first.written, 3)
    val rest = ok(SemanticIngest.run(request(), env.backends, env.embedder)).ingest.get
    assert(rest.complete, rest.failure)
    assertEquals(rest.written, ExpectedUnits - 3)
  }

  test("shortfall: fewer meaningful units than the minimum fails before anything is enqueued") {
    val env = Env()
    val r = SemanticIngest.run(
      request(minimum = SemanticIngest.MinimumMeaningfulUnits),
      env.backends,
      env.embedder
    )
    r match
      case Left(f @ SemanticIngestFailure.Shortfall(render, min)) =>
        assertEquals(min, 10000)
        assertEquals(render.units, ExpectedUnits)
        assert(f.message.startsWith("SHORTFALL: 11 meaningful units"), f.message)
        assert(f.message.contains("short by 9989"), f.message)
        assert(f.message.contains("researcher-profile-v1=4"), f.message)
      case other => fail(s"expected a shortfall, got $other")
    assertEquals(env.objects.list("semantic-context/embedding-queue/", 10).toOption.get, Nil)
    assertEquals(env.objects.list("semantic-context/vector-text/", 10).toOption.get, Nil)
    assertEquals(env.embedder.calls, 0)
  }

  test("the shortfall guard counts only the selected types and yields to the explicit override") {
    val env = Env()
    val worksOnly = request(minimum = 3, types = Seq(ProfileSourceType.WorkFacts))
    assert(SemanticIngest.run(worksOnly, env.backends, env.embedder).isLeft)
    val allowed = ok(
      SemanticIngest.run(worksOnly.copy(allowBelowMinimum = true), env.backends, env.embedder)
    )
    assertEquals(allowed.render.units, 2)
    assertEquals(allowed.ingest.get.written, 2)
    assertEquals(SemanticIngest.label(Seq(ProfileSourceType.WorkFacts)), "work-facts")
    assertEquals(SemanticIngest.label(ProfileSourceType.values.toSeq), "all")
  }

  // ---- the entry point (dry run over a local mirror; live mode is blocked) ------------------

  private def runMain(args: Seq[String], env: Map[String, String] = Map.empty) =
    val out = mutable.ArrayBuffer.empty[String]
    val err = mutable.ArrayBuffer.empty[String]
    val code = SemanticIngestMain.parseArgs(args) match
      case Left(e) =>
        err += e
        SemanticIngestMain.ExitUsage
      case Right(a) => SemanticIngestMain.execute(a, env, out += _, err += _)
    (code, out.mkString("\n"), err.mkString("\n"))

  private def dryArgs(root: java.nio.file.Path, extra: String*) =
    Seq(
      "--profile-source-manifest",
      ManifestUri,
      "--git-commit",
      Commit,
      "--local-root",
      root.toString
    ) ++ extra

  test("SemanticIngestMain dry run fails on the 10,000-unit shortfall by default (exit 3)") {
    val root = ProfileSourceFixtures.mirror(Files.createTempDirectory("rag-ingest-"))
    val (code, out, err) = runMain(dryArgs(root))
    assertEquals(code, SemanticIngestMain.ExitShortfall, err)
    assert(err.contains("SHORTFALL"), err)
    val json = ujson.read(out)
    assertEquals(json("units")("totalUnits").num.toInt, ExpectedUnits)
    assertEquals(json("units")("minimumUnits").num.toInt, 10000)
    assertEquals(json("embeddingModelVersion").str, RagFixtures.modelVersion(1024))
  }

  test("SemanticIngestMain dry run with the override prints the full report (exit 0)") {
    val root = ProfileSourceFixtures.mirror(Files.createTempDirectory("rag-ingest-"))
    val (code, out, err) =
      runMain(dryArgs(root, "--allow-below-minimum-units", "true", "--shard-size", "4"))
    assertEquals(code, SemanticIngestMain.ExitOk, err)
    val json = ujson.read(out)
    assertEquals(json("mode").str, "dry-run")
    assertEquals(json("embeddingModelVersion").str, RagFixtures.modelVersion(1024))
    assertEquals(json("queue")("documents").num.toInt, ExpectedUnits)
    assertEquals(json("queue")("shards").num.toInt, 3)
    val ingest = json("ingest")
    assertEquals(ingest("written").num.toInt, ExpectedUnits)
    assertEquals(ingest("rejected").num.toInt, 0)
    assertEquals(ingest("duplicatesCollapsed").num.toInt, 0)
    assertEquals(ingest("skippedUnchanged").num.toInt, 0)
    assert(ingest("throughput")("documentsPerSecond").num > 0.0)
    assertEquals(
      ingest("perIndex").arr.map(i => i("index").str -> i("written").num.toInt).toMap,
      Map(
        "researcher-profile-v1" -> 4,
        "collaboration-community-v1" -> 1,
        "paper-abstract-v1" -> 2,
        "collaboration-path-v1" -> 2,
        "topic-institution-summary-v1" -> 2
      )
    )
  }

  private val liveArgs = Seq(
    "--profile-source-manifest",
    ManifestUri,
    "--git-commit",
    Commit,
    "--dry-run",
    "false"
  )
  private val FakeVoyageKey = "test-only-fake-key-0002"
  private val liveEnv = Map(
    "VOYAGE_API_KEY" -> FakeVoyageKey,
    "SCHOLARCHAIN_S3_BUCKET" -> Bucket,
    "SCHOLARCHAIN_S3_VECTORS_BUCKET" -> "example-vectors"
  )

  private def runLive(
      env: Map[String, String],
      open: (RagRunConfig, Map[String, String]) => Either[LiveOpenError, Backends]
  ) =
    val out = mutable.ArrayBuffer.empty[String]
    val err = mutable.ArrayBuffer.empty[String]
    val a = SemanticIngestMain.parseArgs(liveArgs).toOption.get
    val code = SemanticIngestMain.execute(a, env, out += _, err += _, open)
    (code, out.mkString("\n"), err.mkString("\n"))

  test("live mode refuses AWS_PROFILE with a clear, key-free credentials message (exit 6)") {
    val env = liveEnv + ("AWS_PROFILE" -> "loader-profile-name")
    val (code, out, err) = runLive(env, (c, e) => LiveBackends.open(c, e, stsPresent = _ => false))
    assertEquals(code, SemanticIngestMain.ExitCredentials, err)
    assertEquals(code, 6)
    assert(err.contains("aws configure export-credentials --profile <profile> --format env"), err)
    assert(err.contains("unset AWS_PROFILE"), err)
    assert(err.contains("attached role"), err)
    assert(!err.contains(FakeVoyageKey) && !out.contains(FakeVoyageKey))
    assert(!err.contains("loader-profile-name"), err)
    // Web identity is refused the same way.
    val web = liveEnv + ("AWS_WEB_IDENTITY_TOKEN_FILE" -> "/nonexistent/token-file")
    assertEquals(runLive(web, (c, e) => LiveBackends.open(c, e, _ => false))._1, 6)
    // The key check still comes first.
    assertEquals(runLive(env - "VOYAGE_API_KEY", (c, e) => LiveBackends.open(c, e))._1, 2)
  }

  test("storage's own STS refusal maps to the same credentials message") {
    val cfg = ProfileSourceFixtures.config()
    val stsRefusal: LiveBackends.Factory = (_, _) =>
      Left(
        scholarchain.storage.StorageError.Unsupported(
          s"The AWS SDK '${scholarchain.storage.aws.CredentialModules.StsArtifact}' module is missing"
        )
      )
    val r = LiveBackends.open(cfg, Map.empty, _ => true, stsRefusal)
    assertEquals(r.left.toOption, Some(LiveOpenError.Credentials(LiveBackends.CredentialsMessage)))
  }

  test("the real factory: incomplete config is a configuration error; AWS_PROFILE is refused") {
    val incomplete = LiveBackends.open(ProfileSourceFixtures.config(), Map.empty)
    incomplete match
      case Left(e @ LiveOpenError.Configuration(m)) =>
        assert(m.contains("storage configuration"), m)
        assertEquals(LiveBackends.exitCode(e), 2)
      case other => fail(s"expected a configuration error, got $other")
    // rag's runtime class path has no STS, so storage's factory refuses a profile by itself too.
    val direct = scholarchain.storage.runtime.StoragePorts.fromParts(
      scholarchain.core.config.AwsConfig("000000000000", "us-east-1"),
      ProfileSourceFixtures.config().s3,
      DynamoTables,
      ProfileSourceFixtures.config().vectors,
      Map("AWS_PROFILE" -> "p")
    )
    assert(direct.isLeft, direct)
    val viaRag = LiveBackends.open(
      ProfileSourceFixtures.config(),
      Map("AWS_PROFILE" -> "p"),
      _ => true,
      (_, env) =>
        scholarchain.storage.runtime.StoragePorts.fromParts(
          scholarchain.core.config.AwsConfig("000000000000", "us-east-1"),
          ProfileSourceFixtures.config().s3,
          DynamoTables,
          ProfileSourceFixtures.config().vectors,
          env
        )
    )
    assert(viaRag.left.toOption.exists(_.isInstanceOf[LiveOpenError.Credentials]), viaRag)
  }

  test("ports from storage's factory are wired through and closed exactly through Backends") {
    val ports = scholarchain.storage.runtime.StoragePorts
      .fromParts(
        scholarchain.core.config.AwsConfig("000000000000", "us-east-1"),
        ProfileSourceFixtures.config().s3,
        DynamoTables,
        ProfileSourceFixtures.config().vectors,
        Map.empty
      )
      .fold(e => fail(e.describe), identity)
    val b = LiveBackends.fromPorts(ports)
    assertEquals(b.objects.bucket, Bucket)
    assertEquals(b.vectorsConfig, ports.vectorsConfig)
    assert(b.layout eq ports.layout)
    assert(b.recorder eq ports.recorder)
    assert(!ports.isClosed)
    val code = LiveBackends.withBackends(Right(b), _ => ())(_ => 0)
    assertEquals(code, 0)
    assert(ports.isClosed)
    b.close() // idempotent
    assert(b.countVectors("researcher-profile-v1").isLeft) // closed ports refuse to count
  }

  test("live mode opens the backends once and closes them on every path") {
    var opened = 0
    var closed = 0
    def open(c: RagRunConfig, e: Map[String, String]): Either[LiveOpenError, Backends] =
      opened += 1
      val b = DryRunBackends.inMemory(ProfileSourceFixtures.store(), ProfileSourceFixtures.config())
      Right(b.copy(release = () => closed += 1))
    // The 10,000-unit shortfall stops the live run before any embedding call (no network).
    val (code, _, err) = runLive(liveEnv, open)
    assertEquals(code, SemanticIngestMain.ExitShortfall, err)
    assertEquals((opened, closed), (1, 1))
    // A body that throws still closes.
    var closedOnThrow = 0
    val b = DryRunBackends.inMemory(ProfileSourceFixtures.store(), ProfileSourceFixtures.config())
    intercept[IllegalStateException](
      LiveBackends.withBackends(Right(b.copy(release = () => closedOnThrow += 1)), _ => ())(_ =>
        throw IllegalStateException("boom")
      )
    )
    assertEquals(closedOnThrow, 1)
    // Open failures are reported and mapped, and nothing is left to close.
    assertEquals(runLive(liveEnv, (_, _) => Left(LiveOpenError.Storage("storage ports: x")))._1, 1)
    assertEquals(
      runLive(liveEnv, (_, _) => Left(LiveOpenError.Configuration("storage configuration: x")))._1,
      2
    )
  }

  test(
    "chunking policy comes from core's rag.chunking config, with Default as the 512/64 fallback"
  ) {
    import scholarchain.core.config.ChunkingConfig
    import scholarchain.rag.chunk.ChunkingPolicy
    assertEquals(ChunkingPolicy.fromConfig(ChunkingConfig(512, 64)), Right(ChunkingPolicy.Default))
    assertEquals(
      ChunkingPolicy.fromConfig(ChunkingConfig(256, 32)).map(_.version),
      Right("chunk.s1-max256-ovl32")
    )
    // Valid for core, refused by rag's splitter rules: reported, never clamped.
    assert(
      ChunkingPolicy.fromConfig(ChunkingConfig(16, 0)).left.toOption.get.startsWith("rag.chunking:")
    )
    assert(ChunkingPolicy.fromConfig(ChunkingConfig(100, 60)).isLeft)
    val base = Map(
      "SCHOLARCHAIN_S3_BUCKET" -> Bucket,
      "SCHOLARCHAIN_S3_VECTORS_BUCKET" -> "example-vectors"
    )
    val defaults = RagRunConfig.secretDefault
    assertEquals(RagRunConfig.load(base, defaults).map(_.chunking), Right(ChunkingPolicy.Default))
    val tuned = base ++ Map(
      "SCHOLARCHAIN_RAG_CHUNKING_MAX_TOKENS" -> "256",
      "SCHOLARCHAIN_RAG_CHUNKING_OVERLAP_TOKENS" -> "32"
    )
    assertEquals(
      RagRunConfig.load(tuned, defaults).map(_.chunking.version),
      Right("chunk.s1-max256-ovl32")
    )
    val refused = base + ("SCHOLARCHAIN_RAG_CHUNKING_MAX_TOKENS" -> "16")
    assert(RagRunConfig.load(refused, defaults).left.toOption.get.contains("rag.chunking"))
    // Generated documents stay single-chunk whatever the policy, so the renderer version is stable.
    assertEquals(
      RendererVersion.of(ProfileSourceType.values.toSeq, ok2(ChunkingPolicy.of(256, 32))),
      RendererVersion.of(ProfileSourceType.values.toSeq, ChunkingPolicy.Default)
    )
  }

  private def ok2[A](e: Either[String, A]): A = e.fold(m => fail(m), identity)

  test("an existing --report-out file is refused before any work (exit 2) and left untouched") {
    val root = ProfileSourceFixtures.mirror(Files.createTempDirectory("rag-ingest-"))
    val existing = Files.createTempFile("rag-report-", ".json")
    Files.writeString(existing, "earlier evidence")
    val (code, out, err) =
      runMain(
        dryArgs(root, "--allow-below-minimum-units", "true", "--report-out", existing.toString)
      )
    assertEquals(code, SemanticIngestMain.ExitUsage, err)
    assert(err.contains("already exists"), err)
    assertEquals(out, "") // no render, enqueue or ingest happened
    assertEquals(Files.readString(existing), "earlier evidence")
    val missingDir = root.resolve("no-such-dir").resolve("report.json")
    val (code2, out2, err2) = runMain(dryArgs(root, "--report-out", missingDir.toString))
    assertEquals(code2, SemanticIngestMain.ExitUsage)
    assert(err2.contains("parent directory"), err2)
    assertEquals(out2, "")
  }

  test("a new --report-out file receives exactly the printed report") {
    val root = ProfileSourceFixtures.mirror(Files.createTempDirectory("rag-ingest-"))
    val target = Files.createTempDirectory("rag-reports-").resolve("ingest.json")
    val (code, out, err) =
      runMain(dryArgs(root, "--allow-below-minimum-units", "true", "--report-out", target.toString))
    assertEquals(code, SemanticIngestMain.ExitOk, err)
    assertEquals(Files.readString(target), out)
    // The shortfall report is evidence too, and is kept.
    val shortfall = target.resolveSibling("shortfall.json")
    val (code3, out3, _) = runMain(dryArgs(root, "--report-out", shortfall.toString))
    assertEquals(code3, SemanticIngestMain.ExitShortfall)
    assertEquals(Files.readString(shortfall), out3)
  }

  test("ReportOut.write fails loudly when the file appeared after the precheck") {
    val p = Files.createTempFile("rag-report-", ".json")
    val r = ReportOut.write(Some(p), "{}")
    assert(r.left.toOption.exists(_.contains("NOT written")), r)
  }

  test("a request-level 400 on a small batch stops the run instead of dead-lettering input") {
    import scholarchain.rag.embedding.{
      ApiKeyLookup,
      CannedTransport,
      RetrySettings,
      VoyageClient,
      VoyageClientConfig
    }
    val transport = CannedTransport((_, _) =>
      Right(CannedTransport.status(400, "{\"detail\":\"unsupported output_dimension\"}"))
    )
    val cfg = VoyageClientConfig("voyage-4-lite", 8, retry = RetrySettings(1, 1, 1))
    val client = VoyageClient(
      cfg,
      ApiKeyLookup.fromEnvironment(Map("VOYAGE_API_KEY" -> "test-only-fake-key-0005").get),
      transport,
      _ => (),
      identity
    )
    val embedder = VoyageTextEmbedder.forConfig(client, cfg)
    val objects = ProfileSourceFixtures.store()
    val backends = DryRunBackends.inMemory(objects, ProfileSourceFixtures.config(8))
    // Works only: 2 documents, one batch of 2 (below the old size-4 systemic threshold).
    val req = request(minimum = 2, types = Seq(ProfileSourceType.WorkFacts))
    val r = ok(SemanticIngest.run(req, backends, embedder)).ingest.get
    assert(!r.complete)
    assert(r.failure.exists(_.startsWith("stopped: embedding:")), r.failure)
    assert(r.failure.exists(_.contains("request-level refusal")), r.failure)
    assert(r.failure.exists(_.contains("pending 1")), r.failure)
    assertEquals(r.rejected, 0)
    assertEquals(r.deadLetters, Nil)
    assertEquals(r.ledger.status.wire, "failed")
  }

  // ---- MAJOR-1: render refusals and not-meaningful records are durable in provenance ---------

  private def text(env: Env, key: String): String =
    new String(env.objects.get(key).toOption.flatten.get, "UTF-8")

  private def queueProvenance(env: Env): ujson.Value =
    val keys =
      env.objects.list("reports/", 10000).toOption.get.filter(_.endsWith("_provenance.json"))
    keys.map(k => ujson.read(text(env, k))).find(_("stage").str == "embedding-render").get

  private def counter(prov: ujson.Value, name: String): Long =
    prov("counters").arr.find(_("name").str == name).map(_("value").num.toLong).getOrElse(-1L)

  private val badPath = pathFound.copy(pairId = "pair-bad", status = Some("maybe-later"))

  /** The fixture plus one unmappable path and one duplicate researcher record. */
  private def MixedEnv() = Env(records = all ++ Seq(badPath, alice))

  test("queue provenance records source records, render refusals and not-meaningful counts") {
    val env = MixedEnv()
    val res = ok(SemanticIngest.run(request(), env.backends, env.embedder))
    val sourceRecords = all.size + 2
    assertEquals(res.render.sourceRecords, sourceRecords.toLong)
    val prov = queueProvenance(env)
    assertEquals(prov("inputRecordCount").num.toLong, sourceRecords.toLong)
    assertEquals(counter(prov, "source-records.input"), sourceRecords.toLong)
    assertEquals(counter(prov, "source-records.rendered"), ExpectedUnits.toLong)
    assertEquals(counter(prov, "source-records.rejected-upstream"), 2L)
    assertEquals(counter(prov, "source-records.not-meaningful"), 2L)
    assertEquals(counter(prov, "source-records.not-meaningful.researcher-facts"), 1L)
    assertEquals(counter(prov, "source-records.not-meaningful.work-facts"), 1L)
    assertEquals(counter(prov, "source-records.not-meaningful.community-facts"), 0L)
    assertEquals(prov("rejectedRecordCount").num.toLong, 2L)
    val rejectedUri = res.enqueue.manifest.rejectedUri.get
    val lines = text(env, env.objects.keyOf(rejectedUri).get).linesIterator.map(ujson.read(_)).toSeq
    assertEquals(lines.size, 2)
    assert(lines.forall(_("stage").str == "render"), lines)
    val dup = lines.find(_("source").str == "researcher-facts").get
    assertEquals(dup("key").str, s"${alice.researcherId}/2016-2020")
    assert(dup("reasons").arr.exists(_.str.startsWith("duplicate source record")), dup)
    // No document text in the rejected records.
    assert(lines.forall(l => !ujson.write(l).contains("Researcher profile")))
  }

  test("a render-only refusal (unknown path status) is written durably with its window") {
    val env = Env(records = Seq(pathFound, badPath))
    val req = request(minimum = 1, types = Seq(ProfileSourceType.CollaborationPathFacts))
    val res = ok(SemanticIngest.run(req, env.backends, env.embedder))
    assertEquals(res.render.units, 1)
    val uri = res.enqueue.manifest.rejectedUri
    assert(uri.isDefined, "the refusal must be in a durable rejected-records file")
    val line = ujson.read(text(env, env.objects.keyOf(uri.get).get).linesIterator.next())
    assertEquals(line("source").str, "collaboration-path-facts")
    assertEquals(line("key").str, "pair-bad/2016-2020")
    assertEquals(line("stage").str, "render")
    assert(line("reasons").arr.exists(_.str.contains("unrecognised path status")), line)
    assertEquals(queueProvenance(env)("inputRecordCount").num.toLong, 2L)
  }

  test("every record read is accounted exactly once, so storage's reconciliation holds") {
    val env = MixedEnv()
    val res = ok(SemanticIngest.run(request(), env.backends, env.embedder))
    res.render.counts.foreach { c =>
      assertEquals(c.sourceRecords, c.renderedRecords + c.refused + c.notMeaningful, c.toString)
    }
    assertEquals(
      res.render.sourceRecords,
      scholarchain.storage.ingest.EmbeddingQueue.renderedRecords(res.render.documents).toLong +
        res.render.upstreamRejections.size + res.render.notMeaningfulByType.values.sum
    )
    assertEquals(res.render.notMeaningfulByType.keySet, ProfileSourceType.values.map(_.wire).toSet)
  }

  test("SemanticIngestMain argument checks") {
    assert(SemanticIngestMain.parseArgs(Seq("--git-commit", Commit)).isLeft)
    val noRoot = SemanticIngestMain.parseArgs(
      Seq("--profile-source-manifest", ManifestUri, "--git-commit", Commit)
    )
    assert(noRoot.left.toOption.get.contains("--local-root"), noRoot)
    assert(SemanticIngestMain.parseTypes("work-facts,bogus").isLeft)
    assertEquals(
      SemanticIngestMain.parseTypes("work-facts, researcher-facts"),
      Right(Seq(ProfileSourceType.WorkFacts, ProfileSourceType.ResearcherFacts))
    )
    assert(
      SemanticIngestMain
        .parseArgs(dryArgs(java.nio.file.Paths.get("x"), "--surprise", "1"))
        .isLeft
    )
    assert(
      SemanticIngestMain
        .parseArgs(dryArgs(java.nio.file.Paths.get("x"), "--shard-size", "5001"))
        .isLeft
    )
  }
