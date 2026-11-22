package scholarchain.storage.collab

import scholarchain.core.ids.{InstitutionId, ResearcherId}
import scholarchain.core.model.TimeWindow
import scholarchain.storage.dynamodb.*
import scholarchain.storage.fakes.*
import scholarchain.storage.ports.*
import scholarchain.storage.ports.collab.*
import scholarchain.storage.retry.{JitterSource, RetryPolicy, Sleeper}
import scholarchain.storage.testkit.{FixtureIds, StubDynamoDb}
import scholarchain.storage.testkit.Records.{metric, runId}
import scholarchain.storage.{StorageError, orThrow}

/** Fixtures shared by the collaboration contract and adapter suites. */
object CollabFixtures:
  val W: TimeWindow = TimeWindow(2016, 2020)
  val W2: TimeWindow = TimeWindow(2011, 2015)

  def entry(n: String, displayName: String): DirectoryEntry =
    DirectoryEntry(
      FixtureIds.res(n),
      displayName,
      if n == "alice" then Some("0000-0002-1825-0097") else None,
      "dblp",
      s"homepages/$n",
      Seq(FixtureIds.inst("i1")),
      Seq("Example University"),
      3,
      2,
      runId
    )

  val alice: DirectoryEntry = entry("alice", "Alice Smith")
  val bob: DirectoryEntry = entry("bob", "Bob Smith")
  // Folds to the same normalised name as Alice (accent, case and spacing).
  val alice2: DirectoryEntry = entry("alice2", "  ÁLICE   smith ")
  val dave: DirectoryEntry = entry("dave", "Dave van der Berg")
  val eve: DirectoryEntry = entry("eve", "Eve O'Neil")
  val people: Seq[DirectoryEntry] = Seq(alice, bob, alice2, dave, eve)

  def byId(es: Seq[DirectoryEntry]): Seq[DirectoryEntry] =
    es.sortBy(_.researcherId.value)(using KeyValueTable.Utf8Order)

  def community(
      id: String = "com-7",
      window: TimeWindow = W,
      neighbours: Seq[NeighbourCommunity] = Seq(
        NeighbourCommunity("com-3", 2),
        NeighbourCommunity("com-9", 5),
        NeighbourCommunity("com-1", 2)
      )
  ): CommunityRecord =
    CommunityRecord(
      id,
      window,
      "label-propagation",
      12,
      Some("comp-7"),
      Some(20),
      Some(9),
      neighbours,
      runId
    )

  def m(
      n: String,
      window: TimeWindow,
      pubs: Long,
      distinct: Long,
      weighted: Double,
      coreness: Option[Int]
  ): ResearcherMetricItem =
    metric().copy(
      researcherId = FixtureIds.res(n),
      window = window,
      publicationCount = pubs,
      distinctCoauthorCount = distinct,
      weightedDegree = weighted,
      coreness = coreness,
      maximumTeamWorksUri = Some(FixtureIds.mturi(n, window.startYear, window.endYear))
    )

  val ma: ResearcherMetricItem = m("alice", W, 5, 3, 2.5, Some(2))
  val mb: ResearcherMetricItem = m("bob", W, 5, 7, 2.5, None)
  val mc: ResearcherMetricItem = m("carol", W, 9, 1, 0.5, Some(4))
  val md: ResearcherMetricItem = m("dave", W2, 100, 100, 100.0, Some(9))
  val metrics: Seq[ResearcherMetricItem] = Seq(ma, mb, mc, md)

  def tie(xs: ResearcherMetricItem*): Seq[ResearcherMetricItem] =
    xs.sortBy(_.researcherId.value)(using KeyValueTable.Utf8Order)

  def auditItem(requestId: String = "req-0001", outcome: String = "answered"): Item =
    Item.withHash(
      Map(
        "requestId" -> AttrValue.S(requestId),
        "createdAt" -> AttrValue.S("2026-11-21T10:00:00Z"),
        "auditDay" -> AttrValue.S("2026-11-21"),
        "expiresAt" -> AttrValue.num(1795255200L),
        "outcome" -> AttrValue.S(outcome),
        "evidenceIds" -> AttrValue.strings(Seq("evd:1", "evd:2")),
        "latencyMillis" -> AttrValue.num(812L)
      )
    )

/** The behaviour every implementation of the four collaboration ports must have. */
abstract class CollaborationContract extends munit.FunSuite:
  import CollabFixtures.*

  def directory(entries: Seq[DirectoryEntry]): ResearcherDirectory
  def communities(records: Seq[CommunityRecord]): CommunityReader
  def ranking(items: Seq[ResearcherMetricItem]): MetricRanking
  def audit(): QueryAuditStore

  private def unsupported[A](r: Either[StorageError, A]) = r match
    case Left(_: StorageError.Unsupported) => true
    case _ => false

  // ---- directory -------------------------------------------------------------------------

  test("directory exact: input normalised with core personName; results in researcher ID order") {
    val d = directory(people)
    val expected = byId(Seq(alice, alice2))
    assertEquals(d.exact("alice smith", 10), Right(expected))
    assertEquals(d.exact("ALICE  Smith", 10), Right(expected))
    assertEquals(d.exact("Álice Smith", 10), Right(expected))
    assertEquals(d.exact("Eve ONeil", 10), Right(Seq(eve)))
    assertEquals(d.exact("eve o'neil", 10), Right(Seq(eve)))
  }

  test("directory exact: unknown, letterless, null or oversized names match nothing") {
    val d = directory(people)
    assertEquals(d.exact("carol jones", 10), Right(Nil))
    assertEquals(d.exact("??? 42", 10), Right(Nil))
    assertEquals(d.exact(null, 10), Right(Nil))
    assertEquals(d.exact("a" * 2000, 10), Right(Nil))
  }

  test("directory bySurname: last normalised token; multi-token surnames match nothing") {
    val d = directory(people)
    assertEquals(d.bySurname("Smith", 10), Right(byId(Seq(alice, bob, alice2))))
    assertEquals(d.bySurname("BERG", 10), Right(Seq(dave)))
    assertEquals(d.bySurname("van der Berg", 10), Right(Nil))
    assertEquals(d.bySurname("oneil", 10), Right(Seq(eve)))
    assertEquals(d.bySurname("", 10), Right(Nil))
  }

  test("directory limit: [1, 50] only, and the bound keeps the lowest researcher IDs") {
    val many = (0 until 60).map(i => entry(s"smith$i", s"Person$i Smith"))
    val d = directory(many)
    assert(unsupported(d.exact("alice smith", 0)))
    assert(unsupported(d.exact("alice smith", 51)))
    assert(unsupported(d.bySurname("smith", 51)))
    assertEquals(d.bySurname("smith", 50), Right(byId(many).take(50)))
    assertEquals(d.bySurname("smith", 3), Right(byId(many).take(3)))
    assertEquals(
      d.exact("person7 smith", 50).map(_.map(_.researcherId)),
      Right(Seq(FixtureIds.res("smith7")))
    )
  }

  test("directory entries round-trip every field") {
    val d = directory(people)
    val got = d.exact("alice smith", 10).orThrow.find(_.researcherId == alice.researcherId)
    assertEquals(got, Some(alice))
    assertEquals(got.map(_.normalizedName), Some("alice smith"))
  }

  // ---- communities -----------------------------------------------------------------------

  test("community: found by ID and window, neighbours by cross edge count then ID") {
    val c = communities(Seq(community(), community(window = W2, neighbours = Nil)))
    val got = c.community("com-7", W).orThrow
    assertEquals(got, Some(community().canonical))
    assertEquals(
      got.toSeq.flatMap(_.neighbours.map(_.communityId)),
      Seq("com-9", "com-1", "com-3")
    )
    assertEquals(c.community("com-7", W2).orThrow.map(_.neighbours), Some(Nil))
  }

  test("community: other window or unknown ID is None; invalid ID is None; bad window refused") {
    val c = communities(Seq(community()))
    assertEquals(c.community("com-7", TimeWindow(2021, 2025)), Right(None))
    assertEquals(c.community("com-8", W), Right(None))
    assertEquals(c.community("", W), Right(None))
    assertEquals(c.community(" com-7", W), Right(None))
    assertEquals(c.community(null, W), Right(None))
    assert(
      c.community("com-7", TimeWindow(2020, 2016))
        .left
        .exists(_.isInstanceOf[StorageError.InvalidRecord])
    )
  }

  // ---- ranking ---------------------------------------------------------------------------

  test("ranking: value descending, ties by researcher ID, only the requested window") {
    val r = ranking(metrics)
    assertEquals(r.top("publicationCount", W, 10), Right(Seq(mc) ++ tie(ma, mb)))
    assertEquals(r.top("distinctCoauthorCount", W, 10), Right(Seq(mb, ma, mc)))
    assertEquals(r.top("weightedDegree", W, 10), Right(tie(ma, mb) :+ mc))
    assertEquals(r.top("publicationCount", W2, 10), Right(Seq(md)))
    assertEquals(r.top("publicationCount", W, 1), Right(Seq(mc)))
  }

  test("ranking: a researcher without the field's value (coreness absent) is not ranked") {
    assertEquals(ranking(metrics).top("coreness", W, 10), Right(Seq(mc, ma)))
  }

  test("ranking: every allowlisted field is accepted; a window with no data is empty") {
    val r = ranking(metrics)
    MetricRanking.Fields.keys.foreach { f =>
      assert(r.top(f, W, 50).isRight, f)
      assertEquals(r.top(f, TimeWindow(2021, 2025), 5), Right(Nil), f)
    }
  }

  test("ranking: a field outside the allowlist is refused and never echoed") {
    val r = ranking(metrics)
    for f <- Seq(
        "publicationCount DESC; DROP",
        "dataVersion",
        "researcherId",
        "",
        null,
        "PublicationCount"
      )
    do
      val out = r.top(f, W, 5)
      assert(unsupported(out), s"$f -> $out")
      if f != null && f.nonEmpty then
        assert(!out.left.toOption.get.toString.contains(f), out.toString)
  }

  test("ranking: limit in [1, 50]; an invalid window is refused") {
    val r = ranking(metrics)
    assert(unsupported(r.top("publicationCount", W, 0)))
    assert(unsupported(r.top("publicationCount", W, 51)))
    assert(
      r.top("publicationCount", TimeWindow(2020, 2016), 5)
        .left
        .exists(_.isInstanceOf[StorageError.InvalidRecord])
    )
  }

  // ---- audit -----------------------------------------------------------------------------

  test("audit: create-once; identical replay unchanged; different content a conflict") {
    val a = audit()
    assertEquals(a.put(auditItem()), Right(WriteOutcome.Created))
    assertEquals(a.put(auditItem()), Right(WriteOutcome.Unchanged))
    assert(
      a.put(auditItem(outcome = "abstained")).left.exists(_.isInstanceOf[StorageError.Conflict])
    )
    assertEquals(a.put(auditItem("req-0002")), Right(WriteOutcome.Created))
  }

  test("audit: the content hash is recomputed, so a stale caller hash cannot bypass create-once") {
    val a = audit()
    val forged = auditItem() + (Item.ContentHashAttr -> AttrValue.S("0" * 64))
    assertEquals(a.put(forged), Right(WriteOutcome.Created))
    assertEquals(a.put(auditItem()), Right(WriteOutcome.Unchanged))
  }

  test("audit: required attributes, numbers and the 400 KB bound are checked before writing") {
    val a = audit()
    val base = auditItem()
    def invalid(i: Item) = a.put(i).left.exists(_.isInstanceOf[StorageError.InvalidRecord])
    assert(invalid(Item(base.attrs - "requestId")))
    assert(invalid(Item(base.attrs - "expiresAt")))
    assert(invalid(base + ("expiresAt" -> AttrValue.S("tomorrow"))))
    assert(invalid(base + ("expiresAt" -> AttrValue.N("1.5"))))
    assert(invalid(base + ("auditDay" -> AttrValue.S("21/11/2026"))))
    assert(invalid(Item(base.attrs - "createdAt")))
    assert(invalid(base + ("latencyMillis" -> AttrValue.N("1E+999"))))
    val big = base + ("planJson" -> AttrValue.S("x" * (410 * 1024)))
    assert(a.put(big).left.exists(_.isInstanceOf[StorageError.TooLarge]), a.put(big).toString)
    assertEquals(a.put(base), Right(WriteOutcome.Created))
  }

/** The contract on the in-memory fakes. */
class FakeCollaborationContractSuite extends CollaborationContract:
  def directory(entries: Seq[DirectoryEntry]): ResearcherDirectory = InMemoryResearcherDirectory(
    entries
  )
  def communities(records: Seq[CommunityRecord]): CommunityReader = InMemoryCommunityReader(records)
  def ranking(items: Seq[ResearcherMetricItem]): MetricRanking = InMemoryMetricRanking(items)
  def audit(): QueryAuditStore = InMemoryQueryAuditStore()

/** The contract on the KeyValueTable adapters; populated through their own write paths. */
abstract class KvCollaborationContract extends CollaborationContract:
  def tableFor(spec: TableSpec): KeyValueTable

  def directory(entries: Seq[DirectoryEntry]): ResearcherDirectory =
    val d = KvResearcherDirectory(tableFor(TableSchemas.ResearcherDirectory))
    entries.foreach(e => d.put(e, 1).orThrow)
    d

  def communities(records: Seq[CommunityRecord]): CommunityReader =
    val c = KvCommunityReader(tableFor(TableSchemas.CollaborationAggregates))
    records.foreach(r => c.put(r, 1).orThrow)
    c

  def ranking(items: Seq[ResearcherMetricItem]): MetricRanking =
    val metricStore = ResearcherMetricCacheStore(tableFor(TableSchemas.ResearcherMetricCache))
    items.foreach(i => metricStore.put(i).orThrow)
    val r = KvMetricRanking(tableFor(TableSchemas.CollaborationAggregates), metricStore)
    for f <- MetricRanking.Fields.keys; w <- items.map(_.window).distinct do
      r.put(MetricRankingRecord.build(f, w, items, runId).orThrow, 1).orThrow
    r

  def audit(): QueryAuditStore = KvQueryAuditStore(tableFor(TableSchemas.QueryAudit))

/** The adapters over the in-memory KeyValueTable. Each call shares one table per spec, so a
  * ranking and its metric cache live together, as in DynamoDB.
  */
class KvInMemoryCollaborationContractSuite extends KvCollaborationContract:
  private val tables = collection.mutable.Map.empty[TableSpec, KeyValueTable]
  override def beforeEach(context: BeforeEach): Unit = tables.clear()
  def tableFor(spec: TableSpec): KeyValueTable = tables.getOrElseUpdate(spec, InMemoryKvTable(spec))

/** The adapters over the real DynamoDB adapter (`DynamoKvTable`) and a stub SDK client: request
  * building, condition rendering and response decoding all run; nothing is sent.
  */
class KvDynamoStubCollaborationContractSuite extends KvCollaborationContract:
  given Sleeper = _ => ()
  given JitterSource = JitterSource.fixed(0.0)
  private val specs = TableSchemas.proposed :+ TableSchemas.ResearcherMetricCache
  private def name(spec: TableSpec) = s"test-${spec.logicalName}"
  private var stub = StubDynamoDb(specs.map(s => name(s) -> s).toMap)
  override def beforeEach(context: BeforeEach): Unit =
    stub = StubDynamoDb(specs.map(s => name(s) -> s).toMap)
  def tableFor(spec: TableSpec): KeyValueTable =
    DynamoKvTable(stub, name(spec), spec, RetryPolicy.NoRetry)
