package scholarchain.storage.ingest

import scholarchain.core.ids.StableHash
import scholarchain.core.model.{RunStatus, TimeWindow}
import scholarchain.core.wire.Wire
import scholarchain.storage.orThrow
import scholarchain.storage.testkit.IngestFixtures.*
import scholarchain.storage.testkit.{FixtureIds, IngestEnv}

import java.nio.charset.StandardCharsets.UTF_8

/** The S3 embedding work queue: bounded shards, manifest shape, content-addressed texts,
  * duplicates, rejections, idempotent re-enqueue, and provenance.
  */
class EmbeddingQueueSuite extends munit.FunSuite:

  test("shards hold at most maxDocumentsPerShard documents, sorted, with hashes in the manifest") {
    val env = IngestEnv()
    val r =
      env.enqueue(researchers(7) ++ Seq(workDoc("w1", "A work about graphs.")), maxPerShard = 3)
    val m = r.manifest
    assertEquals(m.documents, 8)
    assertEquals(m.shards.map(_.documents), Seq(3, 3, 2))
    assertEquals(m.shards.map(_.shardId), Seq("shard-00000", "shard-00001", "shard-00002"))
    assert(m.shards.forall(_.documents <= m.maxDocumentsPerShard))
    val docs = m.shards.flatMap(s => EmbeddingQueue.readShard(env.objects, s).orThrow._1)
    assertEquals(
      docs.map(d => (d.documentType.wire, d.vectorKey)),
      docs.map(d => (d.documentType.wire, d.vectorKey)).sorted
    )
    assertEquals(
      m.shards.map(_.documentTypes).reduce(_ ++ _).keySet,
      Set("paper-abstract", "researcher-profile")
    )
    // Every shard hash matches its object.
    m.shards.foreach(s =>
      assertEquals(
        scholarchain.storage.Sha256.ofBytes(env.objects.get(s.key).orThrow.get),
        s.sha256
      )
    )
    // The manifest parses back to itself.
    assertEquals(QueueManifest.parse(m.render).orThrow, m)
    assert(r.manifestUri.endsWith("/queue-manifest.json"))
    assert(r.manifestUri.contains("/semantic-context/embedding-queue/run-"))
  }

  test("texts are stored once, content-addressed under semantic-context/vector-text") {
    val env = IngestEnv()
    val text = "Shared text for two windows."
    val docs = Seq(
      researcherDoc("alice", text, TimeWindow(2016, 2020)),
      researcherDoc("alice", text, TimeWindow(2021, 2025))
    )
    val r = env.enqueue(docs)
    val queued = EmbeddingQueue.readShard(env.objects, r.manifest.shards.head).orThrow._1
    assertEquals(queued.size, 2, "different windows are different vector keys")
    val sha = StableHash.textSha256(text)
    val key =
      s"semantic-context/vector-text/researcher-profile/${sha.drop(7).take(2)}/${sha.drop(7)}.txt"
    assertEquals(queued.map(_.textUri).distinct, Seq(env.objects.uriOf(key)))
    assertEquals(queued.map(_.textSha256).distinct, Seq(sha))
    assertEquals(new String(env.objects.get(key).orThrow.get, UTF_8), text)
    assertEquals(env.objects.list("semantic-context/vector-text/", 100).orThrow.size, 1)
  }

  test(
    "duplicates: identical documents collapse; one key with different texts rejects every copy"
  ) {
    val env = IngestEnv()
    val docs = Seq(
      researcherDoc("alice", "Alice text."),
      researcherDoc("alice", "Alice text."),
      researcherDoc("bob", "Bob text, version 1."),
      researcherDoc("bob", "Bob text, version 2."),
      researcherDoc("carol", "Carol text.")
    )
    val r = env.enqueue(docs)
    assertEquals(r.manifest.documents, 2)
    assertEquals(r.manifest.duplicatesCollapsed, 1)
    // One rejection per conflicting copy, so every rendered document is accounted for once:
    // 5 rendered = 2 queued + 2 rejected + 1 collapsed.
    assertEquals(r.manifest.rejected, 2)
    assertEquals(
      r.rejected.flatMap(_.reasons).map(_.takeWhile(_ != ':')),
      Seq.fill(2)("duplicate-vector-key-different-text")
    )
    assertEquals(
      docs.size,
      r.manifest.documents + r.manifest.rejected + r.manifest.duplicatesCollapsed
    )
    val rejectedKey = env.objects.keyOf(r.manifest.rejectedUri.get).get
    assert(rejectedKey.startsWith("reports/embedding-render/run-"), rejectedKey)
  }

  test("upstream accounting: source records, upstream refusals and not-meaningful reconcile") {
    val env = IngestEnv()
    val docs = researchers(3) :+ researcherDoc("alice", "x" * 100001) // refused at enqueue
    val req = env
      .request()
      .copy(
        sourceRecordCount = Some(4L + 2 + 3),
        upstreamRejections = Seq(
          UpstreamRejection("res:upstream1", "researcher-facts", Seq("render-refused: no metrics")),
          UpstreamRejection("work:upstream2", "work-facts", Seq("render-refused: no title"))
        ),
        notMeaningful = Map("community-facts" -> 2L, "work-facts" -> 1L)
      )
    val r = env.queue.enqueue(req, docs).orThrow
    val prov = Wire
      .decode[scholarchain.core.model.Provenance](
        new String(
          env.objects.get(env.objects.keyOf(r.ledger.provenanceUri.get).get).orThrow.get,
          UTF_8
        )
      )
      .toOption
      .get
    // input = source records; output = enqueued documents; rejected = upstream + enqueue.
    assertEquals(prov.inputRecordCount, 9L)
    assertEquals(prov.outputRecordCount, 3L)
    assertEquals(prov.rejectedRecordCount, 3L)
    val c = prov.counters.map(x => x.name -> x.value).toMap
    assertEquals(c("source-records.rejected-upstream"), 2L)
    assertEquals(c("source-records.not-meaningful"), 3L)
    assertEquals(c("source-records.not-meaningful.community-facts"), 2L)
    assertEquals(c("documents.rejected-at-enqueue"), 1L)
    assertEquals(
      prov.inputRecordCount,
      prov.outputRecordCount + prov.rejectedRecordCount + c("source-records.not-meaningful") +
        c("documents.duplicates-collapsed")
    )
    // The rejected-records file carries both kinds, each with the stage that refused it.
    val lines = new String(
      env.objects.get(env.objects.keyOf(r.manifest.rejectedUri.get).get).orThrow.get,
      UTF_8
    ).linesIterator.map(ujson.read(_)).toSeq
    assertEquals(lines.map(_("stage").str).sorted, Seq("enqueue", "render", "render"))
    assert(lines.exists(l => l("source").str == "work-facts" && l("key").str == "work:upstream2"))
  }

  test("upstream accounting that does not reconcile, or names an unknown type, is refused") {
    val env = IngestEnv()
    val before = env.objects.size
    val off = env.request().copy(sourceRecordCount = Some(10L))
    val r1 = env.queue.enqueue(off, researchers(3))
    assert(r1.left.exists(_.toString.contains("does not reconcile")), r1.toString)
    val badType = env
      .request()
      .copy(upstreamRejections = Seq(UpstreamRejection("res:x", "venue-facts", Seq("r"))))
    assert(env.queue.enqueue(badType, researchers(3)).isLeft)
    val noReason = env
      .request()
      .copy(upstreamRejections = Seq(UpstreamRejection("res:x", "researcher-facts", Nil)))
    assert(env.queue.enqueue(noReason, researchers(3)).isLeft)
    assert(
      env.queue
        .enqueue(env.request().copy(notMeaningful = Map("work-facts" -> -1L)), researchers(3))
        .isLeft
    )
    assertEquals(env.objects.size, before, "nothing is written before the accounting is checked")
  }

  test("invalid documents are rejected with reasons, never dropped") {
    val env = IngestEnv()
    val good = researcherDoc("alice", "Alice text.")
    val blank = researcherDoc("bob", "   ")
    val badFacets =
      good.copy(facets = good.facets.copy(researcherId = None), text = "No researcher.")
    val tooLong = researcherDoc("dave", "x" * 100001)
    val badTopic = researcherDoc("erin", "Erin text.").copy(
      facets = researcherDoc("erin", "e").facets.copy(topicIds = Seq("not-a-topic"))
    )
    val r = env.enqueue(Seq(good, blank, badFacets, tooLong, badTopic))
    assertEquals(r.manifest.documents, 1)
    assertEquals(r.manifest.rejected, 4)
    val reasons = r.rejected.flatMap(_.reasons).mkString("\n")
    assert(reasons.contains("text-blank"), reasons)
    assert(reasons.contains("text-too-long"), reasons)
    assert(reasons.contains("researcherId"), reasons)
    assert(reasons.contains("topicIds"), reasons)
  }

  test("re-enqueue of the same request writes nothing and returns the stored manifest") {
    val env = IngestEnv()
    val first = env.enqueue(researchers(4))
    val objectsAfterFirst = env.objects.size
    val again = env.enqueue(researchers(4))
    assert(again.alreadyEnqueued)
    assertEquals(again.manifest, first.manifest)
    assertEquals(env.objects.size, objectsAfterFirst)
    assertEquals(again.ledger.status, RunStatus.Succeeded)
  }

  test("provenance: ledger succeeded, provenance cites input, counts and the manifest") {
    val env = IngestEnv()
    val r = env.enqueue(researchers(5) ++ Seq(researcherDoc("bad", " ")))
    assertEquals(r.ledger.status, RunStatus.Succeeded)
    val provKey = env.objects.keyOf(r.ledger.provenanceUri.get).get
    val prov = Wire
      .decode[scholarchain.core.model.Provenance](
        new String(env.objects.get(provKey).orThrow.get, UTF_8)
      )
      .toOption
      .get
    assertEquals(prov.runId.value, r.manifest.queueRunId)
    assertEquals(prov.inputRecordCount, 6L)
    assertEquals(prov.outputRecordCount, 5L)
    assertEquals(prov.rejectedRecordCount, 1L)
    assertEquals(prov.outputUris, Seq(r.manifestUri))
    assertEquals(prov.rejectedRecordUris, r.manifest.rejectedUri.toSeq)
    val counters = prov.counters.map(c => c.name -> c.value).toMap
    assertEquals(counters("shards"), 2L)
    assertEquals(counters("documents.queued.researcher-profile"), 5L)
  }

  test(
    "the literal run configuration, including the renderer version, sits next to the provenance"
  ) {
    val env = IngestEnv()
    val r = env.enqueue(researchers(2))
    val provKey = env.objects.keyOf(r.ledger.provenanceUri.get).get
    val cfgKey = provKey.stripSuffix("_provenance.json") + "_config.json"
    val cfg = ujson.read(env.objects.get(cfgKey).orThrow.get)
    assertEquals(cfg("config")("embedding.renderer-version").str, "renderer-v1")
    assertEquals(cfg("runId").str, r.manifest.queueRunId)
    val prov = Wire
      .decode[scholarchain.core.model.Provenance](
        new String(env.objects.get(provKey).orThrow.get, UTF_8)
      )
      .toOption
      .get
    assertEquals(cfg("configHash").str, prov.configHash)
  }

  test("a queued document rebuilds valid core metadata for any model and run") {
    val env = IngestEnv()
    val r = env.enqueue(Seq(researcherDoc("alice", "Alice text.")))
    val d = EmbeddingQueue.readShard(env.objects, r.manifest.shards.head).orThrow._1.head
    val runId = scholarchain.core.ids.RunId.parse(r.manifest.queueRunId).toOption.get
    val m = d.metadata("voyage-4-lite", runId).toOption.get
    assertEquals(m.researcherId, Some(FixtureIds.res("alice")))
    assertEquals(m.vectorKey("researcher-profile-v1").toOption.get.value, d.vectorKey)
    assertEquals(QueuedDocument.decode(d.toJson), Right(d))
  }
