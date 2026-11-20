package scholarchain.storage.ingest

import scholarchain.core.ids.{RunId, VectorKey}
import scholarchain.core.model.{Provenance, RunStatus, VectorDocumentType}
import scholarchain.core.wire.Wire
import scholarchain.storage.fakes.{DeterministicTextEmbedder, InMemoryVectorStore}
import scholarchain.storage.retry.RetryPolicy
import scholarchain.storage.testkit.IngestFixtures.*
import scholarchain.storage.testkit.{CannedS3VectorsHttp, FixtureIds, IngestEnv}
import scholarchain.storage.vectors.{S3VectorStore, VectorMetadataCodec}
import scholarchain.storage.{Sha256, StorageError, orThrow}

import java.nio.charset.StandardCharsets.UTF_8

/** The ingestion driver: skip-unchanged before embedding, re-embedding on a model change, bounded
  * embedding batches, retries and dead letters, resume after failures, bounded invocations, the
  * run ledger and provenance, metadata coverage, and the real SDK adapter (canned HTTP).
  */
class VectorIngestionDriverSuite extends munit.FunSuite:
  private val NoBackoff = IngestOptions(attemptBackoff = RetryPolicy.NoRetry)

  private def embedder(model: String = "fake-embedding-v1", batch: Int = 2) =
    DeterministicTextEmbedder(modelVersion = model, dimension = 8, maxBatchSize = batch)

  private def mixed = researchers(5) ++ Seq(workDoc("w1", "Work one."), workDoc("w2", "Work two."))

  private def provenanceOf(env: IngestEnv, uri: String): Provenance =
    val key = env.objects.keyOf(uri).get
    Wire.decode[Provenance](new String(env.objects.get(key).orThrow.get, UTF_8)).toOption.get

  test(
    "ingests every document in bounded batches, per index, with a succeeded ledger and provenance"
  ) {
    val env = IngestEnv()
    val q = env.enqueue(mixed, maxPerShard = 3)
    val emb = embedder(batch = 2)
    val r = env.driver(emb).run(q.manifestUri, env.Commit).orThrow
    assert(r.complete, r.failure.toString)
    assertEquals(r.documents, 7)
    assertEquals(r.embedded, 7)
    assertEquals(r.written, 7)
    assertEquals(r.writtenPerIndex, Map("researcher-profile-v1" -> 5, "paper-abstract-v1" -> 2))
    assertEquals(r.skippedUnchanged, 0)
    assertEquals(r.rejected, 0)
    assert(emb.batchSizes.forall(_ <= 2), emb.batchSizes.toString)
    assertEquals(r.embedCalls, emb.calls)
    assertEquals(env.vectors.count("researcher-profile-v1"), 5)
    assertEquals(env.vectors.count("paper-abstract-v1"), 2)
    assert(r.documentsPerSecond > 0.0 && r.vectorsPerSecond > 0.0)
    assertEquals(r.shards.map(_.status), Seq.fill(3)(ShardStatus.Done))
    assertEquals(r.ledger.status, RunStatus.Succeeded)
    val prov = provenanceOf(env, r.ledger.provenanceUri.get)
    assertEquals(prov.runId, r.ingestRunId)
    assertEquals(prov.inputUris, Seq(q.manifestUri))
    assertEquals(prov.inputRecordCount, 7L)
    assertEquals(prov.outputRecordCount, 7L)
    val c = prov.counters.map(x => x.name -> x.value).toMap
    assertEquals(c("written"), 7L)
    assertEquals(c("written.researcher-profile-v1"), 5L)
    assertEquals(c("shard-retries"), 0L)
    assertEquals(c("shard-failed-attempts"), 0L)
    assertEquals(c("embedded"), 7L)
    assert(prov.outputUris.contains("s3vectors://example-vectors/paper-abstract-v1"))
    // The invocation snapshot lists every shard with its status.
    val snap = ujson.read(env.objects.get(env.objects.keyOf(r.snapshotUri.get).get).orThrow.get)
    assertEquals(snap("shards").arr.map(_("status").str).toSeq, Seq("done", "done", "done"))
    assertEquals(snap("kind").str, VectorIngestionDriver.SnapshotKind)
  }

  test(
    "metadata check: every stored vector carries key, IDs, window, facets, type, dataset, model, hash, run"
  ) {
    val env = IngestEnv()
    val q = env.enqueue(Seq(researcherDoc("alice", "Alice profile.")))
    val emb = embedder()
    val r = env.driver(emb).run(q.manifestUri, env.Commit).orThrow
    val d = EmbeddingQueue.readShard(env.objects, q.manifest.shards.head).orThrow._1.head
    val stored = env.vectors
      .get("researcher-profile-v1", Seq(VectorKey.parse(d.vectorKey).toOption.get))
      .orThrow
    assertEquals(stored.map(_.key), Seq(d.vectorKey))
    val m = stored.head.metadata.toOption.get
    assertEquals(m.vectorKey("researcher-profile-v1").toOption.get.value, d.vectorKey)
    assertEquals(m.researcherId, Some(FixtureIds.res("alice")))
    assertEquals(m.communityId, Some("com-7"))
    assertEquals((m.windowStart, m.windowEnd), (2016, 2020))
    assertEquals(m.topicIds, Seq(FixtureIds.topic("t1")))
    assertEquals(m.institutionIds, Seq(FixtureIds.inst("i1")))
    assertEquals(m.documentType, VectorDocumentType.ResearcherProfile)
    assertEquals(m.sourceDataset, "dblp")
    assertEquals(m.embeddingModelVersion, emb.modelVersion)
    assertEquals(m.textSha256, d.textSha256)
    assertEquals(m.textUri, d.textUri)
    assertEquals(m.runId, r.ingestRunId)
    // The codec covers all of these, filterable or not.
    val enc = VectorMetadataCodec.encode(m).obj.keySet
    Seq(
      "documentType",
      "researcherId",
      "windowStart",
      "windowEnd",
      "topicIds",
      "institutionIds",
      "communityId",
      "sourceDataset",
      "embeddingModelVersion",
      "textSha256",
      "runId",
      "textUri"
    )
      .foreach(k => assert(enc.contains(k), k))
  }

  test("re-running a succeeded run does nothing") {
    val env = IngestEnv()
    val q = env.enqueue(mixed)
    env.driver(embedder()).run(q.manifestUri, env.Commit).orThrow
    val emb2 = embedder()
    val again = env.driver(emb2).run(q.manifestUri, env.Commit).orThrow
    assert(again.alreadySucceeded)
    assertEquals(emb2.calls, 0)
    assertEquals(again.ledger.status, RunStatus.Succeeded)
  }

  test("skip-unchanged: a new run over unchanged documents makes no embedding call") {
    val env = IngestEnv()
    val q = env.enqueue(mixed, maxPerShard = 3)
    val first = env.driver(embedder()).run(q.manifestUri, env.Commit).orThrow
    val emb2 = embedder()
    val second = env
      .driver(emb2, NoBackoff.copy(retryGeneration = 1))
      .run(q.manifestUri, env.Commit)
      .orThrow
    assertNotEquals(second.ingestRunId, first.ingestRunId)
    assertEquals(emb2.calls, 0)
    assertEquals(emb2.textsEmbedded.size, 0)
    assertEquals(second.skippedUnchanged, 7)
    assertEquals(second.written, 0)
    assert(second.complete)
    // The stored vectors keep the run that embedded them.
    val key = EmbeddingQueue.readShard(env.objects, q.manifest.shards.head).orThrow._1.head
    val m = env.vectors
      .get(key.indexName, Seq(VectorKey.parse(key.vectorKey).toOption.get))
      .orThrow
      .head
      .metadata
      .toOption
      .get
    assertEquals(m.runId, first.ingestRunId)
  }

  test("a model-version change re-embeds every document") {
    val env = IngestEnv()
    val q = env.enqueue(mixed)
    env.driver(embedder("fake-embedding-v1")).run(q.manifestUri, env.Commit).orThrow
    val v2 = embedder("fake-embedding-v2")
    val r = env.driver(v2).run(q.manifestUri, env.Commit).orThrow
    assertEquals(v2.textsEmbedded.size, 7)
    assertEquals(r.skippedUnchanged, 0)
    assertEquals(r.written, 7)
    assertEquals(r.replaced, 7)
    assert(r.complete)
  }

  test("a transient embedding failure uses one retry of the shard's budget, then succeeds") {
    val env = IngestEnv()
    val q = env.enqueue(researchers(3))
    val emb = embedder()
    emb.transientFailures = 1
    val r = env.driver(emb).run(q.manifestUri, env.Commit).orThrow
    assert(r.complete, r.failure.toString)
    assertEquals(r.retries, 1)
    assertEquals(r.failedAttempts, 1)
    assertEquals(r.shards.head.attemptsUsed, 2)
    assertEquals(r.shards.head.failedAttempts, 1)
    val c = provenanceOf(env, r.ledger.provenanceUri.get).counters.map(x => x.name -> x.value).toMap
    assertEquals(c("shard-retries"), 1L)
    assertEquals(c("shard-failed-attempts"), 1L)
  }

  test(
    "retry exhaustion dead-letters the shard, stops the invocation and fails the run with counts"
  ) {
    val env = IngestEnv()
    val q = env.enqueue(researchers(7), maxPerShard = 3)
    val down = embedder()
    down.failFromCall = 1
    val opts = NoBackoff.copy(maxAttemptsPerShard = 2)
    val r = env.driver(down, opts).run(q.manifestUri, env.Commit).orThrow
    assertEquals(
      r.shards.map(_.status),
      Seq(ShardStatus.DeadLettered, ShardStatus.Pending, ShardStatus.Pending)
    )
    assertEquals(r.shards.head.failedAttempts, 2)
    assertEquals(r.deadLetteredShards, 1)
    assertEquals(r.retries, 1)
    assertEquals(r.deadLetters.map(_.kind).distinct, Seq(DeadLetter.ShardExhausted))
    assertEquals(r.deadLetters.size, 3)
    assertEquals(r.ledger.status, RunStatus.Failed)
    val reason = r.ledger.failureReason.get
    assert(reason.contains("dead-lettered 1"), reason)
    assert(reason.contains("failedAttempts 2"), reason)
    val dl = env.objects.keyOf(r.deadLetterUris.head).get
    assert(
      dl.startsWith("reports/storage-vector-ingest/run-") && dl.endsWith(
        "shard-00000.exhausted.jsonl"
      ),
      dl
    )
    assertEquals(new String(env.objects.get(dl).orThrow.get, UTF_8).linesIterator.size, 3)
    // Same run, healthy embedder: the dead-lettered shard stays dead, the others finish.
    val healthy = embedder()
    val r2 = env.driver(healthy, opts).run(q.manifestUri, env.Commit).orThrow
    assertEquals(
      r2.shards.map(_.status),
      Seq(ShardStatus.DeadLettered, ShardStatus.Done, ShardStatus.Done)
    )
    assertEquals(r2.ledger.status, RunStatus.Failed)
    // A new retry generation gets a fresh budget; finished documents are skipped, not embedded.
    val again = embedder()
    val r3 =
      env.driver(again, opts.copy(retryGeneration = 1)).run(q.manifestUri, env.Commit).orThrow
    assert(r3.complete, r3.failure.toString)
    assertEquals(again.textsEmbedded.size, 3)
    assertEquals(r3.skippedUnchanged, 4)
    assertEquals(env.vectors.count("researcher-profile-v1"), 7)
  }

  test("resume after a partial failure: batches already written are not embedded again") {
    val env = IngestEnv()
    val q = env.enqueue(researchers(6), maxPerShard = 6)
    val emb = embedder(batch = 2)
    emb.fatalFromCall = 2 // the first batch lands, then the provider refuses the key
    val r1 = env.driver(emb).run(q.manifestUri, env.Commit).orThrow
    assert(
      r1.failure.exists(_.contains("fatal") || r1.failure.get.contains("embedding")),
      r1.failure.toString
    )
    assertEquals(r1.written, 2)
    assertEquals(r1.failedAttempts, 0, "an aborted attempt does not use the retry budget")
    assertEquals(r1.ledger.status, RunStatus.Failed)
    assertEquals(env.vectors.count("researcher-profile-v1"), 2)
    val emb2 = embedder(batch = 2)
    val r2 = env.driver(emb2).run(q.manifestUri, env.Commit).orThrow
    assert(r2.complete, r2.failure.toString)
    assertEquals(r2.ingestRunId, r1.ingestRunId)
    assertEquals(emb2.textsEmbedded.size, 4)
    assertEquals(r2.skippedUnchanged, 2)
    assertEquals(r2.written, 4)
    assertEquals(r2.shards.head.attemptsUsed, 2)
    assertEquals(r2.shards.head.failedAttempts, 0)
    assertEquals(env.vectors.count("researcher-profile-v1"), 6)
    assertEquals(
      env.stores.runLedger.get(r2.ingestRunId).orThrow.map(_.status),
      Some(RunStatus.Succeeded)
    )
  }

  test("an interrupted attempt (claimed, no outcome) counts as a failed attempt") {
    val env = IngestEnv()
    val q = env.enqueue(researchers(2))
    val emb = embedder()
    val d = env.driver(emb)
    val (m, bytes) = EmbeddingQueue.readManifest(env.objects, q.manifestUri).orThrow
    val runId = d.facts(m, q.manifestUri, bytes, env.Commit).runId.orThrow
    val qid = RunId.parse(m.queueRunId).toOption.get
    val claim = env.layout
      .embeddingQueueKey(
        qid,
        s"attempts/${env.layout.runSegment(runId)}/shard-00000/attempt-01.claim.json"
      )
      .orThrow
    env.objects
      .putImmutable(claim, """{"crashed":true}""".getBytes(UTF_8), "application/json")
      .orThrow
    val r = d.run(q.manifestUri, env.Commit).orThrow
    assert(r.complete, r.failure.toString)
    assertEquals(r.shards.head.attemptsUsed, 2)
    assertEquals(r.shards.head.failedAttempts, 1)
    assert(r.shards.head.lastFailure.exists(_.startsWith("interrupted")))
  }

  test("refused inputs are dead-lettered one by one; the rest of the batch is written") {
    val env = IngestEnv()
    val q = env.enqueue(researchers(4), maxPerShard = 4)
    val emb = embedder(batch = 4)
    emb.refuse = _.contains("researcher r2:")
    val r = env.driver(emb).run(q.manifestUri, env.Commit).orThrow
    assert(r.complete, r.failure.toString)
    assertEquals(r.written, 3)
    assertEquals(r.rejected, 1)
    assertEquals(r.deadLetters.map(_.kind), Seq(DeadLetter.Rejected))
    assert(r.deadLetters.head.reasons.head.startsWith("embedding-refused"))
    val prov = provenanceOf(env, r.ledger.provenanceUri.get)
    assertEquals(prov.rejectedRecordCount, 1L)
    assertEquals(prov.rejectedRecordUris, r.deadLetterUris)
  }

  test("a wrong vector count from the embedder fails the attempt, and the retry succeeds") {
    val env = IngestEnv()
    val q = env.enqueue(researchers(2))
    val emb = embedder()
    emb.wrongCount = true
    val r = env.driver(emb).run(q.manifestUri, env.Commit).orThrow
    assert(r.complete, r.failure.toString)
    assertEquals(r.shards.head.failedAttempts, 1)
    assert(r.shards.head.lastFailure.exists(_.contains("returned 1 vectors for 2 texts")))
  }

  test("maxShardsPerInvocation bounds an invocation; the next one resumes and finishes") {
    val env = IngestEnv()
    val q = env.enqueue(researchers(7), maxPerShard = 3)
    val e1 = embedder()
    val r1 = env
      .driver(e1, NoBackoff.copy(maxShardsPerInvocation = 1))
      .run(q.manifestUri, env.Commit)
      .orThrow
    assertEquals(r1.shardsAttempted, 1)
    assertEquals(
      r1.shards.map(_.status),
      Seq(ShardStatus.Done, ShardStatus.Pending, ShardStatus.Pending)
    )
    assertEquals(e1.textsEmbedded.size, 3)
    assertEquals(r1.ledger.status, RunStatus.Failed)
    assert(r1.ledger.failureReason.get.contains("pending 2"))
    val e2 = embedder()
    val r2 = env.driver(e2).run(q.manifestUri, env.Commit).orThrow
    assert(r2.complete)
    assertEquals(e2.textsEmbedded.size, 4)
    val snaps = env.objects
      .list(
        s"reports/storage-vector-ingest/${env.layout.runSegment(r2.ingestRunId)}/invocations/",
        10
      )
      .orThrow
    assertEquals(snaps.map(_.split('/').last), Seq("invocation-0001.json", "invocation-0002.json"))
  }

  test("an embedder whose dimension differs from the indexes is refused before any write") {
    val env = IngestEnv()
    val q = env.enqueue(researchers(1))
    val before = env.objects.size
    val r = env.driver(DeterministicTextEmbedder(dimension = 16)).run(q.manifestUri, env.Commit)
    assert(r.left.exists(_.isInstanceOf[StorageError.InvalidRecord]), r.toString)
    assertEquals(env.objects.size, before)
  }

  test("a missing index is fatal: the invocation stops without using the retry budget") {
    val env = IngestEnv()
    val q = env.enqueue(researchers(2))
    val r =
      env.driver(embedder(), store = InMemoryVectorStore()).run(q.manifestUri, env.Commit).orThrow
    assert(r.failure.isDefined)
    assertEquals(r.failedAttempts, 0)
    assertEquals(r.shards.head.status, ShardStatus.Pending)
    assertEquals(r.ledger.status, RunStatus.Failed)
  }

  test("duplicates inside a shard collapse; conflicting copies are dead-lettered") {
    val env = IngestEnv()
    val q = env.enqueue(Seq(researcherDoc("alice", "Alice."), researcherDoc("bob", "Bob.")))
    val docs = EmbeddingQueue.readShard(env.objects, q.manifest.shards.head).orThrow._1
    val alice = docs.find(_.entityId == FixtureIds.res("alice").value).get
    val bob = docs.find(_.entityId == FixtureIds.res("bob").value).get
    // A second text for bob's key, stored where the queue would store it.
    val other = env.enqueue(Seq(researcherDoc("bob", "Bob, other text.")), label = "other")
    val bob2 = EmbeddingQueue.readShard(env.objects, other.manifest.shards.head).orThrow._1.head
    val bytes = QueuedDocument.renderShard(Seq(alice, alice, bob, bob2))
    val qid = RunId.parse(q.manifest.queueRunId).toOption.get
    val shardKey = env.layout.embeddingQueueKey(qid, "shards/handmade-00000.jsonl").orThrow
    env.objects.putImmutable(shardKey, bytes, "application/x-ndjson").orThrow
    val m = q.manifest.copy(
      documents = 4,
      shards = Seq(
        QueueShard(
          "shard-00000",
          shardKey,
          4,
          Sha256.ofBytes(bytes),
          Map("researcher-profile" -> 4)
        )
      )
    )
    val mKey = env.layout.embeddingQueueKey(qid, "handmade-manifest.json").orThrow
    env.objects.putImmutable(mKey, m.render, "application/json").orThrow
    val r = env.driver(embedder()).run(env.objects.uriOf(mKey), env.Commit).orThrow
    assert(r.complete, r.failure.toString)
    assertEquals(r.duplicatesCollapsed, 1)
    assertEquals(r.written, 1)
    assertEquals(r.rejected, 2)
    assert(r.deadLetters.forall(_.reasons.contains("duplicate-vector-key-different-text")))
  }

  test(
    "through the real SDK client (canned HTTP): written once, then skipped with no embedding call"
  ) {
    val env = IngestEnv()
    val http = CannedS3VectorsHttp()
    val store = S3VectorStore(http.client(), "example-vectors", RetryPolicy.NoRetry)(using
      env.given_Sleeper,
      env.given_JitterSource
    )
    val q = env.enqueue(researchers(3))
    val r1 = env.driver(embedder(), store = store).run(q.manifestUri, env.Commit).orThrow
    assert(r1.complete, r1.failure.toString)
    assertEquals(r1.written, 3)
    assertEquals(r1.replaced, 0)
    assertEquals(http.stored.size, 3)
    val e2 = embedder()
    val r2 = env
      .driver(e2, NoBackoff.copy(retryGeneration = 1), store = store)
      .run(q.manifestUri, env.Commit)
      .orThrow
    assertEquals(e2.calls, 0)
    assertEquals(r2.skippedUnchanged, 3)
    assert(r2.complete)
  }

  test("changed text under the same key (default options) is re-embedded, replaced, and recorded") {
    val env = IngestEnv()
    val q1 = env.enqueue(Seq(researcherDoc("alice", "Alice profile, first text.")))
    env.driver(embedder()).run(q1.manifestUri, env.Commit).orThrow
    // A new render of the same document (same type, entity, window, chunk), different text.
    val newText = "Alice profile, second text."
    val q2 = env.enqueue(Seq(researcherDoc("alice", newText)), label = "second-render")
    val d1 = EmbeddingQueue.readShard(env.objects, q1.manifest.shards.head).orThrow._1.head
    val d2 = EmbeddingQueue.readShard(env.objects, q2.manifest.shards.head).orThrow._1.head
    assertEquals(d2.vectorKey, d1.vectorKey)
    assertNotEquals(d2.textSha256, d1.textSha256)
    val emb = embedder()
    val r = env.driver(emb).run(q2.manifestUri, env.Commit).orThrow // default IngestOptions
    assert(r.complete, r.failure.toString)
    assertEquals(emb.textsEmbedded.toSeq, Seq(newText))
    assertEquals(r.embedded, 1)
    assertEquals(r.replaced, 1)
    assertEquals(r.perIndex.map(c => c.index -> c.replaced), Seq("researcher-profile-v1" -> 1))
    assertEquals(r.written, 1)
    val stored = env.vectors
      .get("researcher-profile-v1", Seq(VectorKey.parse(d2.vectorKey).toOption.get))
      .orThrow
      .head
      .metadata
      .toOption
      .get
    assertEquals(stored.textSha256, d2.textSha256)
    assertEquals(stored.textUri, d2.textUri)
    assertEquals(stored.runId, r.ingestRunId)
    // Durable: the invocation snapshot and the provenance counters both carry the replacement.
    val snap = ujson.read(env.objects.get(env.objects.keyOf(r.snapshotUri.get).get).orThrow.get)
    assertEquals(snap("invocationCounts")("replaced").num, 1.0)
    assertEquals(snap("invocationCounts")("perIndex")("researcher-profile-v1")("replaced").num, 1.0)
    val c = provenanceOf(env, r.ledger.provenanceUri.get).counters.map(x => x.name -> x.value).toMap
    assertEquals(c("replaced"), 1L)
  }

  /** Writes aborted attempts 1..n (claim + aborted marker) for shard-00000 of the queue's run. */
  private def abortedAttempts(env: IngestEnv, d: VectorIngestionDriver, uri: String, n: Int): Unit =
    val (m, bytes) = EmbeddingQueue.readManifest(env.objects, uri).orThrow
    val runId = d.facts(m, uri, bytes, env.Commit).runId.orThrow
    val qid = RunId.parse(m.queueRunId).toOption.get
    (1 to n).foreach { i =>
      Seq("claim", "aborted").foreach { kind =>
        val name = VectorIngestionDriver.attemptFile(i, kind)
        val k = env.layout
          .embeddingQueueKey(qid, s"attempts/${env.layout.runSegment(runId)}/shard-00000/$name")
          .orThrow
        env.objects
          .putImmutable(
            k,
            s"""{"reason":"simulated fatal $i"}""".getBytes(UTF_8),
            "application/json"
          )
          .orThrow
      }
    }

  test("attempt numbers past 99 are read back: attempt 100 completes and the shard is done") {
    val env = IngestEnv()
    val q = env.enqueue(researchers(2))
    val d = env.driver(embedder(), NoBackoff.copy(maxAbortedAttemptsPerShard = 200))
    abortedAttempts(env, d, q.manifestUri, 99)
    assertEquals(VectorIngestionDriver.attemptFile(100, "done"), "attempt-100.done.json")
    assertEquals(VectorIngestionDriver.attemptOf("attempt-100.done.json"), Some(100))
    assertEquals(VectorIngestionDriver.attemptOf("attempt-07.claim.json"), Some(7))
    val r = d.run(q.manifestUri, env.Commit).orThrow
    assert(r.complete, r.failure.toString)
    assertEquals(r.shards.head.status, ShardStatus.Done)
    assertEquals(r.shards.head.attemptsUsed, 100)
    // A later invocation sees the run as finished instead of claiming attempt 100 again.
    val again = env.driver(embedder(), NoBackoff.copy(maxAbortedAttemptsPerShard = 200))
    assert(again.run(q.manifestUri, env.Commit).orThrow.alreadySucceeded)
  }

  test("aborted attempts are bounded: the invocation ends with a clear reason, claiming nothing") {
    val env = IngestEnv()
    val q = env.enqueue(researchers(2))
    val emb = embedder()
    val d = env.driver(emb, NoBackoff.copy(maxAbortedAttemptsPerShard = 3))
    abortedAttempts(env, d, q.manifestUri, 3)
    val r = d.run(q.manifestUri, env.Commit).orThrow
    assert(r.failure.exists(_.contains("3 aborted attempts (limit 3)")), r.failure.toString)
    assertEquals(r.shards.head.status, ShardStatus.Pending)
    assertEquals(r.ledger.status, RunStatus.Failed)
    assertEquals(emb.calls, 0)
    val claims = env.objects
      .list("semantic-context/embedding-queue/", 1000)
      .orThrow
      .filter(_.endsWith("attempt-04.claim.json"))
    assertEquals(claims, Nil)
  }
