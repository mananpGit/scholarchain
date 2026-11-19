package scholarchain.storage.vectors

import scholarchain.core.config.{DistanceMetric as CfgMetric, S3VectorsConfig}
import scholarchain.core.ids.{StableHash, TopicId, VectorKey}
import scholarchain.core.model.{VectorDocumentType, VectorMetadata}
import scholarchain.storage.fakes.{InMemoryObjectStore, InMemoryVectorStore}
import scholarchain.storage.ports.*
import scholarchain.storage.retry.{JitterSource, MonotonicClock, RateLimiter, RetryPolicy, Sleeper}
import scholarchain.storage.testkit.FixtureIds
import scholarchain.storage.testkit.Records.*
import scholarchain.storage.{StorageError, orThrow}

/** S3 Vectors: metadata layout and limits, missing and malformed metadata, duplicate keys,
  * unchanged-skip, rejected vectors, retries, filters, and the index specs.
  */
class VectorSuite extends munit.FunSuite:
  given Sleeper = _ => ()
  given JitterSource = JitterSource.fixed(0.0)

  private val Index = "researcher-profile-v1"
  private val Dim = 1024

  private def setup(): (InMemoryVectorStore, InMemoryObjectStore) =
    val v = InMemoryVectorStore()
    v.declare(
      IndexDescription(
        Index,
        Dim,
        "cosine",
        VectorMetadataCodec.NonFilterableKeys.toSet,
        Some("float32"),
        Some("ENHANCED")
      )
    )
    (v, InMemoryObjectStore(TextBucket))

  private def writer(
      v: VectorStore,
      o: InMemoryObjectStore,
      onChange: OnTextChange = OnTextChange.Reject,
      batch: Int = 100,
      metric: CfgMetric = CfgMetric.Cosine
  ) =
    VectorBatchWriter(
      v,
      o,
      "semantic-context",
      indexSpec(Index, Dim, metric),
      RetryPolicy.Default,
      RateLimiter(1e6, MonotonicClock.system, summon[Sleeper]),
      batch,
      onChange
    )

  /** Stores a profile text in the fake bucket and returns a document for it. */
  private def doc(
      o: InMemoryObjectStore,
      name: String,
      text: String,
      model: String = "voyage-4-lite",
      seed: Int = 1
  ): VectorDocument =
    val key =
      s"semantic-context/$Index/run-x/$name-${StableHash.textSha256(text).drop(7).take(12)}.txt"
    val (uri, sha) = VectorBatchWriter.storeText(o, key, text).orThrow
    VectorDocument(vectorMetadata(FixtureIds.res(name), sha, uri, model = model), fakeVector(seed))

  test("metadata layout: 8 filterable keys, 7 non-filterable keys, no text stored") {
    val (_, o) = setup()
    val m = doc(o, "alice", "Alice works on graph mining." * 50).metadata
    val enc = VectorMetadataCodec.encode(m)
    assertEquals(
      enc.obj.keySet.toSet,
      (VectorMetadataCodec.FilterableKeys ++ VectorMetadataCodec.NonFilterableKeys).toSet
    )
    assert(VectorMetadataCodec.NonFilterableKeys.size <= VectorMetadataCodec.MaxNonFilterableKeys)
    assert(enc.obj.size <= VectorMetadataCodec.MaxKeys)
    assert(!ujson.write(enc).contains("graph mining"), "the text itself is never in metadata")
    assertEquals(VectorMetadataCodec.decode(enc), Right(m))
  }

  test("missing and malformed metadata are reported, never defaulted") {
    val (_, o) = setup()
    val enc = VectorMetadataCodec.encode(doc(o, "alice", "t").metadata)
    def without(k: String) = { val c = ujson.copy(enc).obj; c.remove(k); c }
    def withValue(k: String, x: ujson.Value) = { val c = ujson.copy(enc).obj; c(k) = x; c }
    // Every required scalar key, filterable or not, is still reported as missing by name.
    VectorMetadataCodec.FilterableKeys
      .filterNot(Set("researcherId", "communityId"))
      .filterNot(VectorMetadataCodec.ListKeys.toSet)
      .foreach { k =>
        assert(
          VectorMetadataCodec
            .decode(without(k))
            .left
            .exists(_.exists(_.startsWith(s"$k: missing"))),
          k
        )
      }
    VectorMetadataCodec.NonFilterableKeys.foreach(k =>
      assert(
        VectorMetadataCodec.decode(without(k)).left.exists(_.exists(_.startsWith(s"$k: missing"))),
        k
      )
    )
    // Human-approved contract change: a list key with no values is omitted (S3 Vectors refuses
    // empty arrays), so a missing list key decodes to the empty list, and only that list changes.
    assertEquals(VectorMetadataCodec.ListKeys, Seq("topicIds", "institutionIds"))
    val m = VectorMetadataCodec.decode(enc).toOption.get
    assertEquals(VectorMetadataCodec.decode(without("topicIds")), Right(m.copy(topicIds = Nil)))
    assertEquals(
      VectorMetadataCodec.decode(without("institutionIds")),
      Right(m.copy(institutionIds = Nil))
    )
    // A list key that is present must hold a non-empty list of strings: a non-list, null, an
    // object, a non-string item, and an explicit empty list are malformed (never read as Nil).
    for
      k <- VectorMetadataCodec.ListKeys
      x <- Seq(
        ujson.Str(FixtureIds.topic("t1").value),
        ujson.Null,
        ujson.Obj(),
        ujson.Arr(ujson.Num(1)),
        ujson.Arr(ujson.Str(FixtureIds.topic("t1").value), ujson.Null),
        ujson.Arr()
      )
    do
      val reasons = VectorMetadataCodec.decode(withValue(k, x)).left.getOrElse(Nil)
      assert(reasons.exists(_.startsWith(s"$k: ")), s"$k = $x: $reasons")
    assert(
      VectorMetadataCodec
        .decode(withValue("topicIds", ujson.Arr()))
        .left
        .exists(_.contains("topicIds: empty list (a list key with no values is omitted)"))
    )
    val bad = ujson.copy(enc).obj
    bad("windowStart") = "2016"
    bad("topicIds") = ujson.Arr("topic:zzz")
    bad("documentType") = "nope"
    val reasons = VectorMetadataCodec.decode(bad).left.getOrElse(Nil)
    assert(
      reasons.exists(_.startsWith("windowStart")) && reasons.exists(
        _.startsWith("topicIds")
      ) && reasons.exists(_.startsWith("documentType")),
      reasons.toString
    )
    val sha = ujson.copy(enc).obj
    sha("textSha256") = "md5:abc"
    assert(VectorMetadataCodec.decode(sha).isLeft, "core contract runs after decode")
    assert(VectorMetadataCodec.decode(ujson.Arr()).isLeft)
  }

  test(
    "filterable budget: lists capped and truncated by the stated rule, never silently; reject if still over"
  ) {
    val (_, o) = setup()
    val base = doc(o, "alice", "t").metadata
    val topics = (0 until 20).map(i => FixtureIds.topic(s"t$i"))
    val long =
      base.copy(topicIds = topics, sourceDataset = "d" * 256, communityId = Some("c" * 256))
    val fitted = VectorMetadataCodec.fit(long).toOption.get
    assert(VectorMetadataCodec.filterableBytes(fitted.metadata) <= 2048)
    assert(fitted.droppedTopicIds >= 4, "at least the cap of 16")
    assertEquals(
      fitted.metadata.topicIds,
      topics.sortBy(_.value).take(fitted.metadata.topicIds.size),
      "keeps the lowest IDs"
    )
    assert(
      VectorMetadataCodec.fit(base, limit = 100).isLeft,
      "still over budget with empty lists: reject"
    )
  }

  test("writer: writes, then an identical reload skips every vector (idempotent)") {
    val (v, o) = setup()
    val docs =
      Seq("alice", "bob", "carol").zipWithIndex.map((n, i) => doc(o, n, s"$n profile", seed = i))
    val r1 = writer(v, o).write(docs).orThrow
    assertEquals((r1.written, r1.skippedUnchanged, r1.rejected), (3, 0, Nil))
    val r2 = writer(v, o).write(docs).orThrow
    assertEquals((r2.written, r2.skippedUnchanged, r2.putCalls), (0, 3, 0))
    assertEquals(v.count(Index), 3)
  }

  test(
    "duplicate vector keys: identical copies collapse, different texts under one key are rejected"
  ) {
    val (v, o) = setup()
    val a = doc(o, "alice", "one")
    val r = writer(v, o).write(Seq(a, a)).orThrow
    assertEquals((r.written, r.duplicatesCollapsed), (1, 1))
    val (v2, o2) = setup()
    val r2 = writer(v2, o2).write(Seq(doc(o2, "alice", "one"), doc(o2, "alice", "two"))).orThrow
    assertEquals(r2.written, 0)
    assertEquals(
      r2.rejected.map(_.reasons.head).distinct,
      Seq("duplicate vector key in batch with different text")
    )
    assertEquals(r2.rejected.size, 2)
  }

  test("an existing key with different text is rejected by default, replaced only on request") {
    val (v, o) = setup()
    writer(v, o).write(Seq(doc(o, "alice", "old text"))).orThrow
    val changed = doc(o, "alice", "new text")
    val r = writer(v, o).write(Seq(changed)).orThrow
    assertEquals(
      r.rejected.map(_.reasons.head),
      Seq("existing vector key holds different text (textSha256 differs)")
    )
    val r2 = writer(v, o, OnTextChange.Replace).write(Seq(changed)).orThrow
    assertEquals((r2.written, r2.replaced.size), (1, 1))
    val key = changed.metadata.vectorKey(Index).orThrowCore
    assertEquals(
      v.get(Index, Seq(key)).orThrow.head.metadata.map(_.textSha256),
      Right(changed.metadata.textSha256)
    )
  }

  test("same text, new embedding model version: re-embedded and reported") {
    val (v, o) = setup()
    writer(v, o).write(Seq(doc(o, "alice", "same"))).orThrow
    val r = writer(v, o).write(Seq(doc(o, "alice", "same", model = "voyage-4-lite-2"))).orThrow
    assertEquals((r.written, r.replaced.size), (1, 1))
  }

  test(
    "rejected vectors: invalid metadata, wrong dimension, non-finite values, text not in S3 or changed"
  ) {
    val (v, o) = setup()
    val good = doc(o, "alice", "a")
    val notInS3 = good.copy(metadata =
      good.metadata.copy(
        textUri = s"s3://$TextBucket/semantic-context/$Index/missing.txt",
        entityId = FixtureIds.res("bob").value,
        researcherId = Some(FixtureIds.res("bob"))
      )
    )
    val wrongHash = doc(o, "carol", "c").pipe(d =>
      d.copy(metadata = d.metadata.copy(textSha256 = StableHash.textSha256("other")))
    )
    val outside = doc(o, "dave", "d").pipe(d =>
      d.copy(metadata = d.metadata.copy(textUri = s"s3://elsewhere/x.txt"))
    )
    val badMeta = doc(o, "erin", "e").pipe(d =>
      d.copy(metadata = d.metadata.copy(documentType = VectorDocumentType.PaperAbstract))
    )
    val dim = doc(o, "frank", "f").copy(embedding = Array.fill(3)(0.1f))
    val nan = doc(o, "gina", "g").pipe(d => d.copy(embedding = d.embedding.updated(0, Float.NaN)))
    val r = writer(v, o).write(Seq(good, notInS3, wrongHash, outside, badMeta, dim, nan)).orThrow
    assertEquals(r.written, 1)
    assertEquals(r.rejected.size, 6)
    val reasons = r.rejected.flatMap(_.reasons)
    Seq(
      "text object does not exist",
      "differs from textSha256",
      "not in the runtime bucket",
      "paper-abstract",
      "dimension 3",
      "non-finite"
    )
      .foreach(s => assert(reasons.exists(_.contains(s)), s"$s in $reasons"))
    assert(r.rejected.forall(x => ujson.write(x.toJson).contains("reasons")))
  }

  test("batches of at most batchSize, and throttled puts are retried by the shared policy") {
    val (v, o) = setup()
    val docs = (0 until 250).map(i => doc(o, s"r$i", s"text $i", seed = i))
    v.throttleNextPuts = 2
    val r = writer(v, o).write(docs).orThrow
    assertEquals(r.written, 250)
    assertEquals(r.putCalls, 3)
    assertEquals(v.putCalls, 5, "3 batches + 2 throttled attempts")
    assertEquals(v.count(Index), 250)
  }

  test(
    "query: filters on researcher, window, source, topic list, institution, community and document type"
  ) {
    val (v, o) = setup()
    val a = doc(o, "alice", "a", seed = 1)
    val b = doc(o, "bob", "b", seed = 2).pipe(d =>
      d.copy(metadata = d.metadata.copy(topicIds = Nil, communityId = Some("com-9")))
    )
    writer(v, o).write(Seq(a, b)).orThrow
    import MetadataFilter.*
    def keys(f: MetadataFilter) = v.query(Index, a.embedding, 10, Some(f)).orThrow.map(_.key)
    val ka = a.metadata.vectorKey(Index).orThrowCore.value
    assertEquals(keys(Eq("researcherId", FixtureIds.res("alice").value)), Seq(ka))
    assertEquals(
      keys(Eq("topicIds", FixtureIds.topic("t1").value)),
      Seq(ka),
      "$eq on a list matches any element"
    )
    assertEquals(
      keys(
        And(
          Seq(
            Gte("windowStart", 2016),
            Lte("windowEnd", 2020),
            Eq("sourceDataset", "dblp"),
            Eq("communityId", "com-7"),
            In("institutionIds", Seq(FixtureIds.inst("i1").value)),
            Eq("documentType", "researcher-profile")
          )
        )
      ),
      Seq(ka)
    )
    assert(
      v.query(Index, a.embedding, 10, Some(Eq("textUri", "x")))
        .left
        .exists(_.isInstanceOf[StorageError.Unsupported]),
      "non-filterable key"
    )
    assert(
      v.query(Index, a.embedding, 10, Some(In("researcherId", (0 to 100).map(_.toString)))).isLeft,
      "over 100 constraints"
    )
    val hits = v.query(Index, a.embedding, 1, None).orThrow
    assertEquals(hits.map(_.key), Seq(ka))
    assert(hits.head.metadata.isRight)
  }

  test("malformed stored metadata is surfaced on read and repaired (reported) on write") {
    val (v, o) = setup()
    val a = doc(o, "alice", "a")
    val key = a.metadata.vectorKey(Index).orThrowCore
    v.putRaw(Index, key.value, a.embedding, ujson.Obj("documentType" -> "researcher-profile"))
    assert(v.get(Index, Seq(key)).orThrow.head.metadata.isLeft)
    val r = writer(v, o).write(Seq(a)).orThrow
    assertEquals((r.written, r.replaced), (1, Seq(key.value)))
  }

  test("index specs: five indexes, 1024 dimensions, cosine, ENHANCED, fixed non-filterable keys") {
    val cfg = S3VectorsConfig(
      "example-vectors",
      VectorDocumentType.values.map(t => t -> t.defaultIndexName).toMap,
      1024,
      CfgMetric.Cosine
    )
    val specs = VectorIndexCatalog.specs(cfg)
    assertEquals(
      specs.map(_.name).toSet,
      Set(
        "researcher-profile-v1",
        "collaboration-community-v1",
        "paper-abstract-v1",
        "collaboration-path-v1",
        "topic-institution-summary-v1"
      )
    )
    assert(
      specs.forall(s =>
        s.dimension == 1024 && s.distanceMetric == CfgMetric.Cosine && s.indexMode == "ENHANCED" && s.dataType == "float32"
      )
    )
    assertEquals(
      specs.head.toTerraformHandoff("metadataConfiguration")("nonFilterableMetadataKeys").arr.size,
      7
    )
    val (v, _) = setup()
    assertEquals(VectorIndexCatalog.verify(v, specs.find(_.name == Index).get), Right(Nil))
    assert(
      VectorIndexCatalog
        .verify(v, specs.find(_.name == "paper-abstract-v1").get)
        .orThrow
        .head
        .contains("does not exist")
    )
    assert(
      VectorIndexCatalog
        .diff(
          specs.head,
          IndexDescription(
            specs.head.name,
            512,
            "euclidean",
            Set("x"),
            Some("float32"),
            Some("ENHANCED")
          )
        )
        .size == 3
    )
    val classic = VectorIndexCatalog.diff(
      specs.head,
      IndexDescription(
        specs.head.name,
        1024,
        "cosine",
        VectorMetadataCodec.NonFilterableKeys.toSet,
        Some("FLOAT16"),
        Some("CLASSIC")
      )
    )
    assertEquals(classic.size, 2)
    assert(classic.exists(_.contains("index mode CLASSIC, expected ENHANCED")), classic.toString)
    assert(classic.exists(_.contains("data type FLOAT16")), classic.toString)
    val unknown = VectorIndexCatalog.diff(
      specs.head,
      IndexDescription(
        specs.head.name,
        1024,
        "cosine",
        VectorMetadataCodec.NonFilterableKeys.toSet,
        None,
        None
      )
    )
    assert(
      unknown.exists(_.contains("index mode not reported")),
      "an unknown mode is reported, not assumed"
    )
  }

  test("metadata change with the same text and model is rewritten (not skipped) and reported") {
    val (v, o) = setup()
    val a = doc(o, "alice", "profile")
    writer(v, o).write(Seq(a)).orThrow
    val moved = a.copy(metadata = a.metadata.copy(communityId = Some("com-8"), topicIds = Nil))
    val r = writer(v, o).write(Seq(moved)).orThrow
    assertEquals((r.written, r.skippedUnchanged, r.metadataUpdated.size), (1, 0, 1))
    val key = a.metadata.vectorKey(Index).orThrowCore
    assertEquals(
      v.get(Index, Seq(key)).orThrow.head.metadata.map(_.communityId),
      Right(Some("com-8"))
    )
    val newRun = moved.copy(metadata = moved.metadata.copy(runId = run(7)))
    assertEquals(
      writer(v, o).write(Seq(newRun)).orThrow.metadataUpdated.size,
      1,
      "a new runId is a change too"
    )
    assertEquals(writer(v, o).write(Seq(newRun)).orThrow.skippedUnchanged, 1)
  }

  test(
    "a batch refused with a non-retryable error is bisected: good vectors land, the bad one is rejected"
  ) {
    val (v, o) = setup()
    val docs = (0 until 8).map(i => doc(o, s"b$i", s"text $i", seed = i))
    val bad = docs(5).metadata.vectorKey(Index).orThrowCore.value
    v.rejectKeys = Set(bad)
    val r = writer(v, o, batch = 8).write(docs)
    assertEquals(r.failure, None)
    assertEquals(r.written, 7)
    assertEquals(r.rejected.map(_.key), Seq(Some(bad)))
    assert(r.rejected.head.reasons.head.startsWith("refused by the store"))
    assertEquals(v.count(Index), 7)
  }

  test(
    "retries exhausted on a later batch: the report keeps written batches, rejections and the failure"
  ) {
    val (v, o) = setup()
    val docs = (0 until 30).map(i => doc(o, s"c$i", s"text $i", seed = i)) :+
      doc(o, "alice", "x").pipe(d => d.copy(embedding = Array(1f)))
    v.failPutsFrom = 2 // the first PutVectors call succeeds, every later one is throttled
    val r = writer(v, o, batch = 10).write(docs)
    assert(r.failure.exists(_.isInstanceOf[StorageError.RetriesExhausted]), r.failure.toString)
    assertEquals(r.written, 10)
    assertEquals(r.writtenKeys.size, 10)
    assertEquals(r.notAttempted.size, 20)
    assertEquals(r.rejected.size, 1, "the earlier rejection is not lost")
    assert(!r.complete)
  }

  test("filters: empty $in or $and is refused at any nesting depth") {
    import MetadataFilter.*
    val (v, _) = setup()
    Seq(
      In("topicIds", Nil),
      And(Nil),
      And(Seq(Eq("sourceDataset", "dblp"), And(Seq(In("institutionIds", Nil)))))
    ).foreach(f => assert(MetadataFilters.validate(f).isLeft, f.toString))
    assert(v.query(Index, fakeVector(1), 1, Some(And(Seq(And(Seq(In("topicIds", Nil))))))).isLeft)
  }

  test(
    "a systemic refusal (access denied) stops at once: no bisection, nothing rejected, all not attempted"
  ) {
    val (v, o) = setup()
    val docs = (0 until 40).map(i => doc(o, s"s$i", s"text $i", seed = i))
    v.failAllPutsWith = Some(
      StorageError.ServiceFailure("s3vectors:PutVectors", "AccessDeniedException: denied (403)")
    )
    val r = writer(v, o, batch = 10).write(docs)
    assertEquals(v.putCalls, 1, "one call, then stop")
    assertEquals(r.rejected, Nil, "no vector is blamed for a systemic error")
    assertEquals(r.notAttempted.size, 40)
    assert(r.failure.exists(_.toString.contains("AccessDenied")))
  }

  test("a missing index (NotFound) stops at once") {
    val v = InMemoryVectorStore() // no index declared
    val o = InMemoryObjectStore(TextBucket)
    val docs = (0 until 12).map(i => doc(o, s"n$i", s"text $i", seed = i))
    val r = writer(v, o, batch = 4).write(docs)
    assert(r.failure.exists(_.isInstanceOf[StorageError.NotFound]), r.failure.toString)
    assertEquals((r.rejected, r.notAttempted.size), (Nil, 12))
  }

  test("if both halves of a split are refused entirely, bisection stops as systemic") {
    val (v, o) = setup()
    val docs = (0 until 16).map(i => doc(o, s"h$i", s"text $i", seed = i))
    v.rejectKeys = docs.map(_.metadata.vectorKey(Index).orThrowCore.value).toSet
    val r = writer(v, o, batch = 16).write(docs)
    assert(r.failure.exists(_.toString.contains("stopping as systemic")), r.failure.toString)
    assert(v.putCalls < 16, s"bounded, not one call per vector: ${v.putCalls}")
    assertEquals(r.written, 0)
  }

  test("two bad neighbours in a split are rejected one by one and the write continues") {
    val (v, o) = setup()
    val docs = (0 until 8).map(i => doc(o, s"p$i", s"text $i", seed = i))
    def key(i: Int) = docs(i).metadata.vectorKey(Index).orThrowCore.value
    // {0,1}: a bad pair before anything was accepted; {4,5}: a bad pair after [0..3] partly landed.
    v.rejectKeys = Set(0, 1, 4, 5).map(key)
    val r = writer(v, o, batch = 8).write(docs).orThrow
    assertEquals(r.written, 4)
    assertEquals(r.rejected.flatMap(_.key).toSet, Set(0, 1, 4, 5).map(key))
    assertEquals(r.notAttempted, Nil)
    assert(r.rejected.forall(_.reasons.exists(_.contains("refused by the store"))))
  }

  test("text object answered with 403 is rejected as 'missing or forbidden', not 'unreadable'") {
    val (v, o) = setup()
    val good = doc(o, "alice", "a")
    val hidden = doc(o, "bob", "b")
    o.forbidHead(o.keyOf(hidden.metadata.textUri).get)
    val r = writer(v, o).write(Seq(good, hidden)).orThrow
    assertEquals(r.written, 1)
    val reasons = r.rejected.flatMap(_.reasons)
    assert(reasons.exists(_.contains("missing or forbidden")), reasons.toString)
    assert(!reasons.exists(_.contains("unreadable")), reasons.toString)
  }

  test("a small write (below MinSystemicSplit) refused wholesale by the store is a failure") {
    val (v, o) = setup()
    val docs = (0 until 3).map(i => doc(o, s"w$i", s"text $i", seed = i))
    v.rejectKeys = docs.map(_.metadata.vectorKey(Index).orThrowCore.value).toSet
    val r = writer(v, o).write(docs)
    assertEquals((r.written, r.rejected.size, r.notAttempted), (0, 3, Nil))
    assert(r.failure.exists(_.toString.contains("refused all 3 vectors")), r.failure.toString)
    assert(r.failure.exists(_.toString.contains("ValidationException")), r.failure.toString)
    assertEquals(v.count(Index), 0)
  }

  test("one refused vector alone, or a refusal with others landing, stays a rejection") {
    val (v, o) = setup()
    val one = doc(o, "x0", "text x0")
    v.rejectKeys = Set(one.metadata.vectorKey(Index).orThrowCore.value)
    val r1 = writer(v, o).write(Seq(one))
    assertEquals((r1.failure, r1.written, r1.rejected.size), (None, 0, 1))
    val docs = (1 to 3).map(i => doc(o, s"x$i", s"text x$i", seed = i))
    v.rejectKeys = docs.take(2).map(_.metadata.vectorKey(Index).orThrowCore.value).toSet
    val r3 = writer(v, o).write(docs)
    assertEquals((r3.failure, r3.written, r3.rejected.size), (None, 1, 2))
  }

  test("wholesaleRefusal: only when at least 2 were sent, none accepted, and all refused") {
    val e = Some(StorageError.ServiceFailure("p", "ValidationException: x"))
    assert(VectorBatchWriter.wholesaleRefusal(Index, 3, 0, 3, e).isDefined)
    assert(VectorBatchWriter.wholesaleRefusal(Index, 2, 0, 2, e).isDefined)
    assert(VectorBatchWriter.wholesaleRefusal(Index, 1, 0, 1, e).isEmpty)
    assert(VectorBatchWriter.wholesaleRefusal(Index, 3, 1, 2, e).isEmpty)
    assert(VectorBatchWriter.wholesaleRefusal(Index, 0, 0, 0, None).isEmpty)
  }

  /** A document with no topics, no institutions, and no community, like the integration suite's. */
  private def bare(o: InMemoryObjectStore, name: String, seed: Int = 1): VectorDocument =
    doc(o, name, s"$name bare", seed = seed).pipe(d =>
      d.copy(metadata = d.metadata.copy(topicIds = Nil, institutionIds = Nil, communityId = None))
    )

  test("codec: an empty list is omitted, never sent as []; no null is ever encoded") {
    val (_, o) = setup()
    val enc = VectorMetadataCodec.encode(bare(o, "alice").metadata)
    assert(!enc.obj.contains("topicIds"), enc.toString)
    assert(!enc.obj.contains("institutionIds"), enc.toString)
    assert(!enc.obj.contains("communityId"), enc.toString)
    assert(
      !enc.obj.values.exists {
        case ujson.Arr(xs) => xs.isEmpty
        case ujson.Null => true
        case _ => false
      },
      enc.toString
    )
    assertEquals(VectorMetadataCodec.preSendViolations("k", enc), Nil)
    assertEquals(
      VectorMetadataCodec.omitEmptyLists(
        ujson.Obj("a" -> ujson.Arr(), "b" -> ujson.Arr(1), "c" -> 1)
      ),
      ujson.Obj("b" -> ujson.Arr(1), "c" -> 1),
      "any list-valued key, filterable or not"
    )
  }

  test("fake: a vector with no topics or institutions is accepted and read back with Nil lists") {
    // Fails without the codec fix: the fake refuses `[]` as S3 Vectors does.
    val (v, o) = setup()
    val d = bare(o, "alice")
    val key = d.metadata.vectorKey(Index).orThrowCore
    assertEquals(v.put(Index, Seq(VectorRecord(key, d.embedding, d.metadata))), Right(()))
    assertEquals(v.get(Index, Seq(key)).orThrow.map(_.metadata), Seq(Right(d.metadata)))
  }

  test("writer + fake: no-topic documents land, and a replay skips every one as unchanged") {
    // The integration suite's replay assertion (skippedUnchanged == 3), against the fake.
    val (v, o) = setup()
    val docs = (1 to 3).map(i => bare(o, s"r$i", seed = i))
    val first = writer(v, o).write(docs)
    assertEquals((first.failure, first.written, first.rejected), (None, 3, Nil))
    val again = writer(v, o).write(docs)
    assertEquals((again.failure, again.skippedUnchanged, again.written), (None, 3, 0))
  }

  test("fake refuses an empty array in metadata exactly as S3 Vectors does (message and path)") {
    val (v, o) = setup()
    val enc = VectorMetadataCodec.encode(doc(o, "alice", "a").metadata)
    enc("topicIds") = ujson.Arr()
    val vs = S3VectorsRules.vectorViolations(
      1,
      "k1",
      fakeVector(1),
      Some(enc),
      "cosine",
      VectorMetadataCodec.NonFilterableKeys.toSet,
      Some("ENHANCED")
    )
    assertEquals(
      vs,
      List(
        S3VectorsRules.Violation(
          "vectors[1].metadata",
          "Invalid record for key k1: Empty arrays are not allowed in metadata"
        )
      )
    )
    val text = InMemoryVectorStore.validationFailure(vs)
    assert(
      text.startsWith(
        "ValidationException: Invalid record for key k1: Empty arrays are not allowed in metadata"
      ),
      text
    )
    assert(text.contains("fieldList (1): vectors[1].metadata: Invalid record for key k1"), text)
    assert(VectorBatchWriter.isVectorSpecific(StorageError.ServiceFailure("p", text)))
    // A stored explicit [] (which the service cannot hold) is malformed on read, and the writer
    // rewrites it in the canonical form (the list key omitted), reported in `replaced`.
    val a = bare(o, "bob")
    val key = a.metadata.vectorKey(Index).orThrowCore
    val raw = VectorMetadataCodec.encode(a.metadata)
    raw("topicIds") = ujson.Arr()
    v.putRaw(Index, key.value, a.embedding, raw)
    assert(v.get(Index, Seq(key)).orThrow.head.metadata.isLeft)
    val r = writer(v, o).write(Seq(a)).orThrow
    assertEquals((r.written, r.replaced), (1, Seq(key.value)))
    assertEquals(v.get(Index, Seq(key)).orThrow.head.metadata, Right(a.metadata))
  }

  test("fake enforces the documented record rules; the writer refuses the same vectors first") {
    val nf = VectorMetadataCodec.NonFilterableKeys.toSet
    def rules(
        md: ujson.Obj,
        data: Array[Float] = fakeVector(1),
        key: String = "k",
        metric: String = "cosine",
        mode: Option[String] = Some("ENHANCED")
    ) = S3VectorsRules.vectorViolations(0, key, data, Some(md), metric, nf, mode).map(_.message)
    val small = ujson.Obj("documentType" -> "researcher-profile")
    assertEquals(rules(small), Nil)
    // 50 keys per vector.
    val keys51 = ujson.Obj.from((1 to 51).map(i => s"k$i" -> ujson.Num(i)))
    assert(rules(keys51).exists(_.contains("51 metadata keys (limit 50)")))
    assertEquals(rules(ujson.Obj.from((1 to 50).map(i => s"k$i" -> ujson.Num(i)))), Nil)
    // 2 KB filterable; non-filterable keys do not count toward it.
    assert(rules(ujson.Obj("sourceDataset" -> "x" * 2100)).exists(_.contains("filterable")))
    assertEquals(rules(ujson.Obj("textUri" -> "x" * 2100)), Nil)
    // Total metadata: 40 KB on CLASSIC (and unknown mode), 100 KB on ENHANCED.
    val big = ujson.Obj("textUri" -> "x" * (50 * 1024))
    assertEquals(rules(big), Nil)
    assert(rules(big, mode = Some("CLASSIC")).exists(_.contains("limit 40960")))
    assert(rules(big, mode = None).exists(_.contains("limit 40960")))
    assert(
      rules(ujson.Obj("textUri" -> "x" * (101 * 1024))).exists(_.contains("limit 102400"))
    )
    // Vector data: finite values only; no zero vector on a cosine index.
    assert(rules(small, data = fakeVector(1).updated(3, Float.NaN)).exists(_.contains("finite")))
    assert(
      rules(small, data = fakeVector(1).updated(3, Float.PositiveInfinity))
        .exists(_.contains("finite"))
    )
    val zero = Array.fill(Dim)(0f)
    assert(rules(small, data = zero).exists(_.contains("zero vectors")))
    assertEquals(rules(small, data = zero, metric = "euclidean"), Nil)
    // Key length 1 to 1,024.
    assert(rules(small, key = "k" * 1025).exists(_.contains("1 to 1024")))
    assertEquals(rules(small, key = "k" * 1024), Nil)
    // Through the fake's put: zero and NaN vectors are refused as a whole request.
    val (v, o) = setup()
    val d = doc(o, "alice", "a")
    val key = d.metadata.vectorKey(Index).orThrowCore
    Seq(zero, d.embedding.updated(0, Float.NaN)).foreach { bad =>
      v.put(Index, Seq(VectorRecord(key, bad, d.metadata))) match
        case Left(StorageError.ServiceFailure(_, m)) =>
          assert(m.startsWith("ValidationException: Invalid record for key"), m)
          assert(m.contains("vectors[0].data"), m)
        case other => fail(s"expected a ValidationException, got $other")
    }
    assertEquals(v.count(Index), 0)
    // The writer rejects the zero vector before sending (the fake is never asked).
    val r = writer(v, o).write(Seq(d.copy(embedding = zero)))
    assert(r.rejected.flatMap(_.reasons).exists(_.contains("zero vector")), r.toString)
    assertEquals(v.putCalls, 2, "only the two direct puts above")
    // Index configuration: at most 10 non-filterable keys, names of 1 to 63 characters.
    def declare(keys: Set[String]) =
      InMemoryVectorStore().declare(
        IndexDescription("x-index", 4, "cosine", keys, Some("float32"), Some("ENHANCED"))
      )
    intercept[IllegalArgumentException](declare((1 to 11).map(i => s"k$i").toSet))
    intercept[IllegalArgumentException](declare(Set("k" * 64)))
    declare((1 to 10).map(i => s"k$i").toSet)
  }

  test("writer: the zero-vector rule comes from the index spec's metric, not a default") {
    val zeroData = Array.fill(Dim)(0f)
    // Euclidean index (fake declared euclidean, writer spec euclidean): the zero vector lands.
    val ev = InMemoryVectorStore()
    ev.declare(
      IndexDescription(
        Index,
        Dim,
        CfgMetric.Euclidean.wire,
        VectorMetadataCodec.NonFilterableKeys.toSet,
        Some("float32"),
        Some("ENHANCED")
      )
    )
    val eo = InMemoryObjectStore(TextBucket)
    val ed = doc(eo, "alice", "a")
    val e = writer(ev, eo, metric = CfgMetric.Euclidean).write(Seq(ed.copy(embedding = zeroData)))
    assertEquals((e.failure, e.written, e.rejected.size), (None, 1, 0), e.toString)
    assertEquals(ev.count(Index), 1)
    // Cosine index: rejected by the writer before any put.
    val (cv, co) = setup()
    val cd = doc(co, "alice", "a")
    val c = writer(cv, co, metric = CfgMetric.Cosine).write(Seq(cd.copy(embedding = zeroData)))
    assertEquals((c.written, c.rejected.size, cv.putCalls), (0, 1, 0), c.toString)
    assert(c.rejected.head.reasons.exists(_.contains("zero vector")), c.toString)
  }

  test("writer pre-send check: service rules plus conservative rules for undocumented shapes") {
    def reasons(md: ujson.Obj) = VectorMetadataCodec.preSendViolations("k", md)
    val ok = ujson.Obj("a" -> "x", "n" -> 1, "b" -> true, "l" -> ujson.Arr("p", "q"))
    assertEquals(reasons(ok), Nil)
    Seq(
      ujson.Obj("l" -> ujson.Arr()) -> "Empty arrays are not allowed in metadata",
      ujson.Obj("a" -> ujson.Null) -> "a: value is null",
      ujson.Obj("a" -> ujson.Obj("x" -> 1)) -> "a: value is a nested object",
      ujson.Obj("a" -> "") -> "a: value is an empty string",
      ujson.Obj("l" -> ujson.Arr("p", "")) -> "l: list holds an empty string",
      ujson.Obj("l" -> ujson.Arr("p", ujson.Null)) -> "l: list holds null",
      ujson.Obj("l" -> ujson.Arr(ujson.Arr("p"))) -> "l: list holds a nested list",
      ujson.Obj("l" -> ujson.Arr(ujson.Obj())) -> "l: list holds a nested object",
      ujson.Obj("l" -> ujson.Arr("p", 1)) -> "l: list mixes item types",
      ujson.Obj("n" -> ujson.Num(Double.NaN)) -> "n: value is a non-finite number",
      ujson.Obj("k" * 64 -> "x") -> "key name must be 1 to 63 characters",
      ujson.Obj.from((1 to 51).map(i => s"k$i" -> ujson.Num(i))) -> "51 metadata keys",
      ujson.Obj("sourceDataset" -> "x" * 2100) -> "filterable metadata is",
      // The writer does not know the index mode, so it applies the stricter CLASSIC 40 KB.
      ujson.Obj("textUri" -> "x" * (41 * 1024)) -> "(limit 40960)"
    ).foreach((md, want) =>
      assert(reasons(md).exists(_.contains(want)), s"$want in ${reasons(md)}")
    )
  }

  test("filters: a missing list key matches no $eq/$in and matches $exists false") {
    import MetadataFilter.*
    val (v, o) = setup()
    val a = doc(o, "alice", "a", seed = 1) // topics t1, institutions i1
    val b = bare(o, "bob", seed = 2) // no topics, no institutions
    writer(v, o).write(Seq(a, b)).orThrow
    def keys(f: MetadataFilter) =
      v.query(Index, a.embedding, 10, Some(f)).orThrow.map(_.key).toSet
    val ka = a.metadata.vectorKey(Index).orThrowCore.value
    val kb = b.metadata.vectorKey(Index).orThrowCore.value
    assertEquals(keys(Eq("topicIds", FixtureIds.topic("t1").value)), Set(ka))
    assertEquals(keys(In("institutionIds", Seq(FixtureIds.inst("i1").value, "x"))), Set(ka))
    assertEquals(keys(Exists("topicIds", false)), Set(kb))
    assertEquals(keys(Exists("institutionIds", true)), Set(ka))
    assertEquals(keys(Exists("communityId", false)), Set(kb))
    assertEquals(
      keys(And(Seq(Eq("sourceDataset", "dblp"), Exists("topicIds", false)))),
      Set(kb)
    )
    assertEquals(
      MetadataFilters.toJson(Exists("topicIds", false)),
      ujson.Obj("topicIds" -> ujson.Obj("$exists" -> false))
    )
    assertEquals(Exists("topicIds", true).constraintCount, 1)
    assert(MetadataFilters.validate(Exists("textUri", true)).isLeft, "non-filterable key")
  }

  extension [A](a: A) private def pipe[B](f: A => B): B = f(a)

  /** A write that must have completed: fails the test if the report carries a failure. */
  private def orThrowReport(r: VectorWriteReport): VectorWriteReport =
    assert(r.failure.isEmpty, s"write failed: ${r.failure}")
    r

  extension (r: VectorWriteReport) private def orThrow: VectorWriteReport = orThrowReport(r)
  extension [A](e: Either[StorageError, A]) private def orThrow: A = scholarchain.storage.orThrow(e)
  extension [A](e: Either[scholarchain.core.CoreError, A])
    private def orThrowCore: A = e.fold(x => throw AssertionError(x.toString), identity)
