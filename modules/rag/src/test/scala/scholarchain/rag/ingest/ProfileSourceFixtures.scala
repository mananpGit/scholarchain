package scholarchain.rag.ingest

import scholarchain.core.config.*
import scholarchain.core.model.{TimeWindow, VectorDocumentType}
import scholarchain.rag.RagFixtures.{inst, res, topic, ven, work}
import scholarchain.storage.Sha256
import scholarchain.storage.fakes.InMemoryObjectStore
import scholarchain.storage.ingest.*

import java.nio.file.{Files, Path}

/** A small, synthetic profile-source run in the shape storage's extraction writes it: one JSONL
  * shard per source type plus `source-manifest.json`, under the runtime bucket's
  * `semantic-context/profile-source/run-fixture/` prefix. IDs come from the core formulas; nothing
  * here is real data or a secret.
  */
object ProfileSourceFixtures:
  val Bucket: String = "example-runtime-bucket"
  val RunPrefix: String = "semantic-context/profile-source/run-fixture"
  val ManifestKey: String = s"$RunPrefix/source-manifest.json"
  val ManifestUri: String = s"s3://$Bucket/$ManifestKey"
  val Commit: String = "0123456789abcdef0123456789abcdef01234567"
  val Dataset: String = "dblp"
  val ExportRun: String = "export-run-1"

  val W: TimeWindow = TimeWindow(2016, 2020)
  val Base: TimeWindow = TimeWindow(1000, 2027)

  private def named(id: String, name: String) = NamedRef(id, Some(name))

  def researcher(
      key: String,
      name: Option[String],
      window: TimeWindow = W,
      publications: Option[Long] = Some(3),
      community: Option[String] = Some("com-7"),
      coauthors: Seq[(String, String, Long)] = Nil
  ): ResearcherFacts =
    ResearcherFacts(
      1,
      Dataset,
      ExportRun,
      res(key).value,
      window.startYear,
      window.endYear,
      name,
      None,
      publications,
      publications.map(_ => coauthors.size.toLong),
      None,
      None,
      None,
      publications.map(_ => 2.5),
      Some("comp-1"),
      Some(12),
      Some(1),
      community,
      community.map(_ => 3L),
      Seq(named(inst("i1").value, "University of Example")),
      Seq(named(topic("t1").value, "Graph Mining")),
      coauthors.map((k, n, c) => CoauthorRef(res(k).value, Some(n), c)),
      coreContractViolation = false
    )

  val alice: ResearcherFacts =
    researcher("alice", Some("Alice Smith"), coauthors = Seq(("bob", "Bob Jones", 2)))
  val bob: ResearcherFacts =
    researcher("bob", Some("Bob Jones"), coauthors = Seq(("alice", "Alice Smith", 2)))
  val carol: ResearcherFacts = researcher("carol", Some("Carol Lee"), community = None)
  val aliceBaseline: ResearcherFacts =
    researcher("alice", Some("Alice Smith"), window = Base, community = Some("com-9"))

  /** No name and no metrics: rendered, but not embedded (not meaningful). */
  val nameless: ResearcherFacts =
    researcher("nameless", None, publications = None, community = None)

  val community: CommunityFacts = CommunityFacts(
    1,
    Dataset,
    ExportRun,
    "com-7",
    W.startYear,
    W.endYear,
    communitySize = 3,
    componentId = Some("comp-1"),
    membersInSlice = 2,
    flaggedMembersInSlice = 0,
    topMembers = Seq(named(res("alice").value, "Alice Smith"), NamedRef(res("bob").value, None)),
    topics = Seq(named(topic("t1").value, "Graph Mining")),
    institutions = Nil
  )

  def paper(
      key: String,
      title: Option[String],
      citationCount: Option[Long] = None,
      year: Option[Int] = Some(2017)
  ): WorkFacts =
    WorkFacts(
      1,
      Dataset,
      ExportRun,
      work(key).value,
      Base.startYear,
      Base.endYear,
      title,
      year,
      Seq(named(ven("v1").value, "Example Conference")),
      Seq(named(topic("t1").value, "Graph Mining")),
      Seq(
        AuthorRef(res("bob").value, Some("Bob Jones"), Some(2)),
        AuthorRef(res("alice").value, Some("Alice Smith"), Some(1))
      ),
      Seq("10.1000/example"),
      Some(2),
      Some(2),
      citationCount
    )

  val w1: WorkFacts = paper("w1", Some("Spectral clustering of sparse graphs"))
  val w2: WorkFacts = paper("w2", None)
  val w3: WorkFacts = paper("w3", Some("Scalable subgraph matching"), year = None)

  val pathFound: CollaborationPathFacts = CollaborationPathFacts(
    1,
    Dataset,
    ExportRun,
    "pair-01",
    W.startYear,
    W.endYear,
    Some("benchmark"),
    named(res("alice").value, "Alice Smith"),
    named(res("carol").value, "Carol Lee"),
    Some(ProfileSourceFacts.PathFound),
    Some(2),
    Some("comp-1"),
    Some("comp-1"),
    Seq(
      PathHop(2, res("bob").value, res("carol").value, "e2", Some(1), Seq(work("w3").value)),
      PathHop(1, res("alice").value, res("bob").value, "e1", Some(2), Seq(work("w1").value))
    )
  )

  val pathNone: CollaborationPathFacts = pathFound.copy(
    pairId = "pair-02",
    status = Some("no-path: different components (comp-1 vs comp-2) in this mode and window"),
    length = None,
    targetComponentId = Some("comp-2"),
    hops = Nil
  )

  val topicT1: TopicInstitutionFacts = TopicInstitutionFacts(
    1,
    Dataset,
    ExportRun,
    TopicInstitutionFacts.Topic,
    topic("t1").value,
    Base.startYear,
    Base.endYear,
    Some("Graph Mining"),
    None,
    None,
    None,
    Some(3),
    2,
    Some(2017),
    Some(2019),
    Seq(named(res("alice").value, "Alice Smith")),
    Nil,
    "slice:neptune-subset"
  )

  val instI1: TopicInstitutionFacts = topicT1.copy(
    subjectKind = TopicInstitutionFacts.Institution,
    subjectId = inst("i1").value,
    name = Some("University of Example"),
    countryCode = Some("NZ"),
    relatedTopics = Seq(named(topic("t1").value, "Graph Mining"))
  )

  val all: Seq[ProfileSource] = Seq(
    alice,
    bob,
    carol,
    aliceBaseline,
    nameless,
    community,
    w1,
    w2,
    w3,
    pathFound,
    pathNone,
    topicT1,
    instI1
  )

  /** Meaningful units in [[all]]: 4 researchers, 1 community, 2 works, 2 paths, 2 summaries. */
  val ExpectedUnits: Int = 11

  /** Every object of the run, by key: one shard per type and the manifest. */
  def objects(records: Seq[ProfileSource] = all): Seq[(String, Array[Byte])] =
    val shards = ProfileSourceType.values.toSeq.flatMap { t =>
      val rs = records.filter(_.sourceType == t)
      Option.when(rs.nonEmpty) {
        val key = s"$RunPrefix/${t.wire}/part-00000.jsonl"
        val bytes = ProfileSourceCodec.renderShard(rs)
        (ProfileSourceShard(t, key, s"s3://$Bucket/$key", rs.size, Sha256.ofBytes(bytes)), bytes)
      }
    }
    val manifest = ProfileSourceManifest(
      ProfileSourceManifest.Version,
      "run:fixture",
      "profile-source",
      Commit,
      Dataset,
      ExportRun,
      "sha256:" + "b" * 64,
      Seq("s3://example-phase6-bucket/export"),
      ProfileSourceSlice(ProfileSourceSlice.Subset, "neptune-subset", Some(4), Some(3), None),
      Seq(Base, W),
      shards.map(_._1),
      shards.map((s, _) => s.sourceType.wire -> s.records).toMap,
      0,
      None
    )
    shards.map((s, b) => s.key -> b) :+ (ManifestKey -> manifest.render)

  def store(records: Seq[ProfileSource] = all): InMemoryObjectStore =
    val s = InMemoryObjectStore(Bucket)
    objects(records).foreach((k, b) => s.putImmutable(k, b, "application/octet-stream"))
    s

  /** Writes the run as a local mirror of the bucket (for the dry-run entry point). */
  def mirror(root: Path, records: Seq[ProfileSource] = all): Path =
    objects(records).foreach { (k, b) =>
      val f = root.resolve(k)
      Files.createDirectories(f.getParent)
      Files.write(f, b)
    }
    root

  /** Example table names (not real resources). */
  val DynamoTables: DynamoDbTables = DynamoDbTables(
    "example-run-ledger",
    "example-entity-link-cache",
    "example-query-session",
    "example-evidence-bundle",
    "example-artifact-registry",
    "example-researcher-metric-cache"
  )

  def config(dimension: Int = 8): RagRunConfig =
    RagRunConfig(
      S3Config(
        Bucket,
        S3Prefixes("raw", "curated", "graph", "semantic-context", "reports", "logs")
      ),
      S3VectorsConfig(
        "example-vectors",
        VectorDocumentType.values.map(t => t -> t.defaultIndexName).toMap,
        dimension,
        DistanceMetric.Cosine
      ),
      EmbeddingConfig(
        EmbeddingProvider.Voyage,
        "voyage-4-lite",
        dimension,
        "scholarchain/test-placeholder"
      )
    )
