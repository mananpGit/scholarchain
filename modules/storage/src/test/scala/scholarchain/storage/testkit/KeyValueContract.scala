package scholarchain.storage.testkit

import scholarchain.core.model.{RunStatus, TimeWindow}
import scholarchain.storage.dynamodb.*
import scholarchain.storage.ports.*
import scholarchain.storage.{StorageError, orThrow}
import Records.*

import java.time.Instant

/** The DynamoDB conditional-write contract, run against every [[KeyValueTable]] implementation:
  * the in-memory fake (Test) and DynamoDB Local (DockerTest). Each test gets fresh tables.
  */
abstract class KeyValueContract extends munit.FunSuite:
  /** A fresh, empty table for the spec. */
  def table(spec: TableSpec): KeyValueTable

  private def stores(lease: Long = RunLedgerStore.DefaultLeaseMillis): Stores =
    Stores.from(table, ledgerLeaseMillis = lease)

  private def isConflict[A](r: Either[StorageError, A]): Boolean = r match
    case Left(_: StorageError.Conflict) => true
    case _ => false

  private val T0 = Instant.parse("2026-11-17T10:00:00Z")

  test("CreateOnce: created, identical replay unchanged, different content refused") {
    val t = table(TableSchemas.ArtifactRegistry)
    val a = ItemCodecs.artifact(artifact(), T0).orThrow
    assertEquals(t.put(a, WriteCondition.CreateOnce), Right(WriteOutcome.Created))
    assertEquals(t.put(a, WriteCondition.CreateOnce), Right(WriteOutcome.Unchanged))
    val b = ItemCodecs.artifact(artifact(count = 99), T0).orThrow
    assert(isConflict(t.put(b, WriteCondition.CreateOnce)))
    assertEquals(
      ItemCodecs.artifact(t.get(ItemKey(artifact().artifactName, Some(runId.value))).orThrow.get),
      Right(artifact())
    )
  }

  test(
    "numbers are stored in DynamoDB's canonical form; a replay with other number text is Unchanged"
  ) {
    val t = table(TableSchemas.ArtifactRegistry)
    val base = ItemCodecs.artifact(artifact(name = "raw/numbers"), T0).orThrow.attrs
    val raw = Seq("1.0", "007", "1.50", "1E+2", "-0.0", "0.00000010", "-1.250")
    val canonical = Seq("1", "7", "1.5", "100", "0", "0.0000001", "-1.25")
    val item = Item.withHash(
      base - Item.ContentHashAttr ++ raw.zipWithIndex.map((v, i) => s"n$i" -> AttrValue.N(v)) +
        ("nested" -> AttrValue.M(Map("x" -> AttrValue.L(Seq(AttrValue.N("2.0"))))))
    )
    assertEquals(t.put(item, WriteCondition.CreateOnce), Right(WriteOutcome.Created))
    assertEquals(t.put(item, WriteCondition.CreateOnce), Right(WriteOutcome.Unchanged))
    val same = Item(item.attrs ++ canonical.zipWithIndex.map((v, i) => s"n$i" -> AttrValue.N(v)))
    assertEquals(t.put(same, WriteCondition.CreateOnce), Right(WriteOutcome.Unchanged))
    val stored = t.get(ItemKey("raw/numbers", Some(runId.value))).orThrow.get
    assertEquals(
      canonical.indices.map(i => stored.attrs(s"n$i")),
      canonical.map(AttrValue.N(_)),
      "top-level numbers read back as DynamoDB stores them"
    )
    assertEquals(stored.normalised, item.normalised)
  }

  private def withNumber(name: String, n: String): Item =
    val base = ItemCodecs.artifact(artifact(name = name), T0).orThrow.attrs - Item.ContentHashAttr
    Item.withHash(base + ("x" -> AttrValue.N(n)))

  test("number limits: the boundary values are stored, values just outside are InvalidRecord") {
    val t = table(TableSchemas.ArtifactRegistry)
    val max = "9.9999999999999999999999999999999999999E+125"
    val accepted = Seq(
      "1E-130",
      "-1E-130",
      max,
      "-" + max,
      "0",
      "12345678901234567890123456789012345678"
    )
    accepted.zipWithIndex.foreach { (n, i) =>
      val item = withNumber(s"limits/ok-$i", n)
      assertEquals(t.put(item, WriteCondition.CreateOnce), Right(WriteOutcome.Created), n)
      assertEquals(t.put(item, WriteCondition.CreateOnce), Right(WriteOutcome.Unchanged), n)
      val stored = t.get(ItemKey(s"limits/ok-$i", Some(runId.value))).orThrow.get
      assertEquals(stored.normalised, item.normalised, n)
    }
    val refused = Seq(
      "1E-131",
      "-1E-131",
      "1E+126",
      "-1E+126",
      "123456789012345678901234567890123456789"
    )
    refused.zipWithIndex.foreach { (n, i) =>
      val item = withNumber(s"limits/bad-$i", n)
      def invalid[A](r: Either[StorageError, A]) =
        r.left.exists(_.isInstanceOf[StorageError.InvalidRecord])
      assert(invalid(t.put(item, WriteCondition.CreateOnce)), s"put $n")
      assert(invalid(t.batchPut(Seq(item))), s"batch $n")
      assertEquals(t.get(ItemKey(s"limits/bad-$i", Some(runId.value))), Right(None), n)
    }
  }

  test("CreateOnce: numerically different values are a Conflict, never folded into one") {
    val t = table(TableSchemas.ArtifactRegistry)
    Seq("1.5" -> "1.50001", "1" -> "1.0000000000000000000000000000000000001").zipWithIndex
      .foreach { case ((a, b), i) =>
        val name = s"distinct/$i"
        assertEquals(
          t.put(withNumber(name, a), WriteCondition.CreateOnce),
          Right(WriteOutcome.Created)
        )
        assert(isConflict(t.put(withNumber(name, b), WriteCondition.CreateOnce)), s"$a vs $b")
        assertEquals(
          t.get(ItemKey(name, Some(runId.value))).orThrow.get.attrs("x"),
          AttrValue.N(a),
          "the first value stays"
        )
      }
  }

  test(
    "Versioned: newer version updates, same version same content unchanged, older or different refused"
  ) {
    val s = stores()
    assertEquals(s.researcherMetrics.put(metric(version = 1)), Right(WriteOutcome.Created))
    assertEquals(s.researcherMetrics.put(metric(version = 1)), Right(WriteOutcome.Unchanged))
    assert(isConflict(s.researcherMetrics.put(metric(version = 1, publications = 4))))
    assertEquals(
      s.researcherMetrics.put(metric(version = 2, publications = 4)),
      Right(WriteOutcome.Updated)
    )
    assert(isConflict(s.researcherMetrics.put(metric(version = 1))))
    assertEquals(
      s.researcherMetrics
        .get(metric().researcherId, TimeWindow(2016, 2020))
        .orThrow
        .map(_.publicationCount),
      Some(4L)
    )
  }

  test("Versioned: a higher version with identical content is Updated and stores the new version") {
    val s = stores()
    s.researcherMetrics.put(metric(version = 1)).orThrow
    assertEquals(s.researcherMetrics.put(metric(version = 2)), Right(WriteOutcome.Updated))
    assertEquals(
      s.researcherMetrics
        .get(metric().researcherId, TimeWindow(2016, 2020))
        .orThrow
        .map(_.dataVersion),
      Some(2L)
    )
    assertEquals(s.researcherMetrics.put(metric(version = 2)), Right(WriteOutcome.Unchanged))
  }

  test(
    "an accepted write with a changed non-content attribute (expiresAt) rewrites the item: Updated"
  ) {
    val t = table(TableSchemas.QuerySession)
    assertEquals(QuerySessionStore(t, 3600).appendTurn(turn(1)), Right(WriteOutcome.Created))
    assertEquals(QuerySessionStore(t, 7200).appendTurn(turn(1)), Right(WriteOutcome.Updated))
    val item = t.get(ItemKey("session-0001", Some(ItemCodecs.turnKey(1)))).orThrow.get
    assertEquals(item.long("expiresAt"), Some(T0.getEpochSecond + 7200))
  }

  test("RunLedger: begin, replay, finish, no restart of a succeeded run, restart of a failed run") {
    val s = stores()
    val started = ledgerStarted()
    assertEquals(s.runLedger.begin(started), Right(WriteOutcome.Created))
    assertEquals(s.runLedger.begin(started), Right(WriteOutcome.Unchanged))
    assert(
      isConflict(s.runLedger.begin(ledgerStarted(at = "2026-11-17T11:00:00Z"))),
      "a concurrent start is refused"
    )
    val failed = started.copy(
      status = RunStatus.Failed,
      finishedAt = Some("2026-11-17T10:05:00Z"),
      failureReason = Some("boom")
    )
    assertEquals(s.runLedger.finish(failed), Right(WriteOutcome.Updated))
    assertEquals(s.runLedger.finish(failed), Right(WriteOutcome.Unchanged))
    assertEquals(
      s.runLedger.begin(ledgerStarted(at = "2026-11-17T12:00:00Z")),
      Right(WriteOutcome.Updated),
      "a failed run restarts"
    )
    val ok = ledgerStarted(at = "2026-11-17T12:00:00Z").copy(
      status = RunStatus.Succeeded,
      finishedAt = Some("2026-11-17T12:05:00Z"),
      provenanceUri = Some("s3://bucket/reports/_provenance.json")
    )
    assertEquals(s.runLedger.finish(ok), Right(WriteOutcome.Updated))
    assert(
      isConflict(s.runLedger.begin(ledgerStarted(at = "2026-11-17T23:00:00Z"))),
      "a succeeded run never restarts, even after the lease"
    )
    assert(isConflict(s.runLedger.finish(failed)), "succeeded is terminal")
    assertEquals(s.runLedger.get(runId).orThrow.map(_.status), Some(RunStatus.Succeeded))
    assertEquals(s.runLedger.byStage("storage-test", 10).orThrow.map(_.runId), Seq(runId))
  }

  test("RunLedger: a started entry left by a dead run is taken over after the lease, not before") {
    val s = stores(lease = 60L * 60 * 1000) // 1 hour
    assertEquals(
      s.runLedger.begin(ledgerStarted(at = "2026-11-17T10:00:00Z")),
      Right(WriteOutcome.Created)
    )
    // The run is killed: no finish. A rerun inside the lease is a live-run conflict.
    s.runLedger.begin(ledgerStarted(at = "2026-11-17T10:30:00Z")) match
      case Left(StorageError.Conflict(_, _, reason)) => assert(reason.contains("lease"), reason)
      case other => fail(s"expected a lease conflict, got $other")
    // After the lease it takes over, and the new start is recorded.
    assertEquals(
      s.runLedger.begin(ledgerStarted(at = "2026-11-17T11:00:01Z")),
      Right(WriteOutcome.Updated)
    )
    assertEquals(s.runLedger.get(runId).orThrow.map(_.startedAt), Some("2026-11-17T11:00:01Z"))
    // A second takeover racing just after the first is refused (the new start holds the lease).
    assert(isConflict(s.runLedger.begin(ledgerStarted(at = "2026-11-17T11:30:00Z"))))
    // The taken-over run finishes normally.
    val done = ledgerStarted(at = "2026-11-17T11:00:01Z").copy(
      status = RunStatus.Succeeded,
      finishedAt = Some("2026-11-17T11:10:00Z"),
      provenanceUri = Some("s3://bucket/reports/_provenance.json")
    )
    assertEquals(s.runLedger.finish(done), Right(WriteOutcome.Updated))
  }

  test("RunLedger: a run that lost its lease cannot finish; the new owner's entry is untouched") {
    val s = stores(lease = 60L * 60 * 1000) // 1 hour
    val slow = ledgerStarted(at = "2026-11-17T10:00:00Z")
    s.runLedger.begin(slow).orThrow
    val owner = ledgerStarted(at = "2026-11-17T11:00:01Z") // takes over after the lease
    assertEquals(s.runLedger.begin(owner), Right(WriteOutcome.Updated))
    // The slow original run finishes late, after the takeover.
    val slowDone = slow.copy(
      status = RunStatus.Succeeded,
      finishedAt = Some("2026-11-17T12:00:00Z"),
      provenanceUri = Some("s3://bucket/reports/old/_provenance.json")
    )
    s.runLedger.finish(slowDone) match
      case Left(StorageError.LeaseLost(_, reason)) =>
        assert(reason.contains("another run took over"), reason)
      case other => fail(s"expected LeaseLost, got $other")
    assertEquals(
      s.runLedger.get(runId).orThrow,
      Some(owner),
      "the new owner's entry is left as it is"
    )
    val ownerDone = owner.copy(
      status = RunStatus.Failed,
      finishedAt = Some("2026-11-17T11:30:00Z"),
      failureReason = Some("x")
    )
    assertEquals(
      s.runLedger.finish(ownerDone),
      Right(WriteOutcome.Updated),
      "the owner still finishes"
    )
  }

  test("RunLedger: finish without begin is refused") {
    val s = stores()
    val done = ledgerStarted().copy(
      status = RunStatus.Failed,
      finishedAt = Some("2026-11-17T10:05:00Z"),
      failureReason = Some("x")
    )
    assert(isConflict(s.runLedger.finish(done)))
  }

  test("RunLedger: recent runs of a stage, newest first, bounded by the limit") {
    val s = stores()
    Seq(2, 1, 3).foreach { n =>
      s.runLedger.begin(ledgerStarted(run(n), at = s"2026-11-1${n}T09:00:00Z")).orThrow
    }
    // Sub-second precision sorts correctly too (ISO text alone would not).
    s.runLedger.begin(ledgerStarted(run(4), at = "2026-11-13T09:00:00.500Z")).orThrow
    assertEquals(s.runLedger.byStage("storage-test", 2).orThrow.map(_.runId), Seq(run(4), run(3)))
    assertEquals(
      s.runLedger.byStage("storage-test", 10).orThrow.map(_.runId),
      Seq(run(4), run(3), run(2), run(1))
    )
  }

  test(
    "EvidenceBundle and SUPPORTED_BY: create-once bundle, claim support only for evidence in the bundle"
  ) {
    val s = stores()
    val b = bundle()
    assertEquals(s.evidence.putBundle(b), Right(WriteOutcome.Created))
    assertEquals(s.evidence.putBundle(b), Right(WriteOutcome.Unchanged))
    assertEquals(s.evidence.getBundle(b.bundleId), Right(Some(b)))
    val c = claim("Alice coauthored with Bob.", Seq(e1))
    assertEquals(s.evidence.putClaimSupport(b.bundleId, c), Right(WriteOutcome.Created))
    assertEquals(s.evidence.claims(b.bundleId, 10), Right(Seq(c)))
    val outside = evidence("Unrelated fact.", Seq(FixtureIds.res("gina").asRef))
    assert(s.evidence.putClaimSupport(b.bundleId, claim("Alice knows Gina.", Seq(outside))).isLeft)
    val other = bundle("Another question?")
    assert(
      s.evidence
        .putClaimSupport(other.bundleId, c)
        .left
        .exists(_.isInstanceOf[StorageError.NotFound])
    )
  }

  test(
    "EvidenceBundle over 400 KB: refused without overflow; with overflow stored in S3 and read back"
  ) {
    val big = bundle(
      "A large question?",
      (0 until 120).map(i =>
        evidence(s"Fact $i: " + ("x" * 3500), Seq(FixtureIds.res(s"r$i").asRef))
      )
    )
    assert(stores().evidence.putBundle(big).left.exists(_.isInstanceOf[StorageError.TooLarge]))
    val objects = scholarchain.storage.fakes.InMemoryObjectStore("example-runtime-bucket")
    val t = table(TableSchemas.EvidenceBundle)
    val s = EvidenceBundleStore(t, Some(BundleOverflow(objects, "curated/evidence-bundles")))
    assertEquals(s.putBundle(big), Right(WriteOutcome.Created))
    assertEquals(s.putBundle(big), Right(WriteOutcome.Unchanged))
    val item = t.get(ItemKey(big.bundleId.value, Some(ItemCodecs.BundleRecordKey))).orThrow.get
    assert(item.string(ItemCodecs.Payload).isEmpty && item.string(ItemCodecs.PayloadUri).isDefined)
    assert(item.sizeBound < 64 * 1024)
    assertEquals(s.getBundle(big.bundleId), Right(Some(big)))
    val c = claim("Fact 1 holds.", Seq(big.items(1)))
    assertEquals(s.putClaimSupport(big.bundleId, c), Right(WriteOutcome.Created))
  }

  test("QuerySession: turns in order, create-once, TTL attribute set") {
    val t = table(TableSchemas.QuerySession)
    val s = QuerySessionStore(t, 3600)
    assertEquals(s.appendTurn(turn(1)), Right(WriteOutcome.Created))
    assertEquals(s.appendTurn(turn(0)), Right(WriteOutcome.Created))
    assertEquals(s.appendTurn(turn(1)), Right(WriteOutcome.Unchanged))
    assert(isConflict(s.appendTurn(turn(1, "A different question?"))))
    assertEquals(s.turns("session-0001", 10).orThrow.map(_.turn), Seq(0, 1))
    val item = t.get(ItemKey("session-0001", Some(ItemCodecs.turnKey(0)))).orThrow.get
    assertEquals(
      item.long("expiresAt"),
      Some(java.time.Instant.parse("2026-11-17T10:00:00Z").getEpochSecond + 3600)
    )
  }

  test(
    "EntityLinkCache: versioned single write, batch write, lookup by mention and by researcher"
  ) {
    val s = stores()
    assertEquals(s.entityLinks.put(link()), Right(WriteOutcome.Created))
    assert(isConflict(s.entityLinks.put(link(resolution = "other"))))
    val r = s.entityLinks.putAll(Seq(link(version = 2))).orThrow
    assertEquals(r.written, 1)
    assertEquals(s.entityLinks.get(link().mentionId), Right(Some(link(version = 2))))
    assertEquals(
      s.entityLinks.byResearcher(link().researcherId, 10).orThrow.map(_.mentionId),
      Seq(link().mentionId)
    )
  }

  test(
    "batch writes: duplicate keys are refused by the table; putAll collapses identical copies and refuses different ones"
  ) {
    val t = table(TableSchemas.EntityLinkCache)
    val item = ItemCodecs.entityLink(link()).orThrow
    t.batchPut(Seq(item, item)) match
      case Left(StorageError.ServiceFailure(_, msg)) => assert(msg.contains("duplicates"), msg)
      case other => fail(s"expected a duplicate-key refusal, got $other")
    val s = EntityLinkCacheStore(t)
    assertEquals(s.putAll(Seq(link(), link())).map(_.written), Right(1))
    assert(isConflict(s.putAll(Seq(link(), link(resolution = "other")))))
  }

  test("ArtifactRegistry: versions of a name newest first, and artifacts of a run") {
    val s = stores()
    s.artifacts.register(artifact("a/one", run(1)), T0.plusSeconds(10)).orThrow
    s.artifacts.register(artifact("a/one", run(3)), T0.plusSeconds(30)).orThrow
    s.artifacts.register(artifact("a/one", run(2)), T0.plusSeconds(20)).orThrow
    s.artifacts.register(artifact("a/two", run(1)), T0.plusSeconds(10)).orThrow
    assertEquals(s.artifacts.latest("a/one", 10).orThrow.size, 3)
    assertEquals(s.artifacts.latest("a/one", 2).orThrow.map(_.runId), Seq(run(3), run(2)))
    assertEquals(
      s.artifacts.byRun(run(1), 10).orThrow.map(_.artifactName).sorted,
      Seq("a/one", "a/two")
    )
  }

  test("sparse index: an item without the index sort key is not in the index") {
    val t = table(TableSchemas.ArtifactRegistry)
    val withKey = ItemCodecs.artifact(artifact("a/one", run(1)), T0).orThrow
    val without = Item.withHash(
      ItemCodecs.artifact(artifact("a/one", run(2)), T0).orThrow.attrs - "runStartedKey"
    )
    t.put(withKey, WriteCondition.CreateOnce).orThrow
    t.put(without, WriteCondition.CreateOnce).orThrow
    assertEquals(
      t.queryIndex(TableSchemas.ArtifactsByName, "a/one", 10).orThrow.flatMap(_.string("runId")),
      Seq(run(1).value)
    )
    assertEquals(t.query("a/one", None, 10).orThrow.size, 2)
  }

  test("sort keys are ordered by UTF-8 bytes, as DynamoDB orders strings") {
    val t = table(TableSchemas.EvidenceBundle)
    val bmp = "CLAIM#￿" // UTF-8 EF BF BF
    val astral = "CLAIM#😀" // UTF-8 F0 9F 98 80 (UTF-16 order would put it first)
    Seq(astral, bmp).foreach { k =>
      t.put(
        Item.withHash(Map("bundleId" -> AttrValue.S("p"), "recordKey" -> AttrValue.S(k))),
        WriteCondition.CreateOnce
      ).orThrow
    }
    assertEquals(
      t.query("p", Some("CLAIM#"), 10).orThrow.flatMap(_.string("recordKey")),
      Seq(bmp, astral)
    )
    assertEquals(
      t.query("p", Some("CLAIM#"), 10, SortOrder.Descending).orThrow.flatMap(_.string("recordKey")),
      Seq(astral, bmp)
    )
  }

  test("batch writes split into calls of at most 25 items") {
    val s = stores()
    val links = (0 until 60).map { i =>
      val m = FixtureIds.mnt(s"bulk$i")
      link().copy(
        mentionId = m,
        edgeId = scholarchain.core.ids.StableIds
          .edgeId(scholarchain.core.model.EdgeType.ResolvesTo, m.asRef, link().researcherId.asRef)
          .orThrowCore
      )
    }
    val r = s.entityLinks.putAll(links).orThrow
    assertEquals(r.written, 60)
    assertEquals(r.calls, 3)
    assertEquals(s.entityLinks.byResearcher(link().researcherId, 100).orThrow.size, 60)
  }

  test("items over 400 KB are refused before any call") {
    val t = table(TableSchemas.QuerySession)
    val big = turn(2).copy(answerText = Some("x" * (410 * 1024)))
    QuerySessionStore(t, 60).appendTurn(big) match
      case Left(StorageError.TooLarge(_, _, bytes, limit)) => assert(bytes > limit)
      case other => fail(s"expected TooLarge, got $other")
  }

extension [A](e: Either[scholarchain.core.CoreError, A])
  def orThrowCore: A = e.fold(x => throw AssertionError(x.toString), identity)
