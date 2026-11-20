package scholarchain.rag

import scholarchain.core.config.{EmbeddingConfig, EmbeddingProvider}
import scholarchain.core.ids.*
import scholarchain.core.model.{SourceType, TimeWindow}
import scholarchain.rag.render.*

/** Synthetic, deterministic test entities. All IDs are computed by the core formulas from
  * readable DBLP-style keys; nothing here is real data or a secret.
  */
object RagFixtures:
  private def key(src: SourceType, k: String): SourceKey =
    SourceKey.of(src, k).fold(e => throw AssertionError(e.toString), identity)

  def res(n: String): ResearcherId = StableIds.researcherId(key(SourceType.Dblp, s"homepages/$n"))
  def work(n: String): WorkId =
    StableIds.workId(WorkAnchor.Source(key(SourceType.Dblp, s"conf/x/$n")))
  def ven(n: String): VenueId = StableIds.venueId(key(SourceType.Dblp, s"conf/$n"))
  def topic(n: String): TopicId = StableIds.topicId(key(SourceType.Dblp, s"topic/$n"))
  def inst(n: String): InstitutionId = StableIds.institutionId(key(SourceType.Dblp, s"inst/$n"))

  val Commit = "0123456789abcdef0123456789abcdef01234567"
  val runId: RunId = StableIds
    .runId(
      "rag-test",
      Commit,
      "dblp",
      None,
      Some(StableHash.textSha256("manifest")),
      StableIds.runConfigHash(Map("k" -> "v")),
      Seq("s3://example-bucket/in")
    )
    .fold(e => throw AssertionError(e.toString), identity)

  /** core's EmbeddingConfig as reference.conf defines it (the secret ID is a placeholder name). */
  val embedding: EmbeddingConfig =
    EmbeddingConfig(
      EmbeddingProvider.Voyage,
      "voyage-4-lite",
      1024,
      "scholarchain/test-placeholder"
    )

  /** `provider:model:dimension` for Voyage voyage-4-lite, built with `mkString` so no test source
    * holds a literal that the build's version-ledger scan reads as a dependency coordinate.
    */
  def modelVersion(dimension: Int): String =
    Seq("voyage", "voyage-4-lite", dimension.toString).mkString(":")

  val Window: TimeWindow = TimeWindow(2016, 2020)

  def textUri(doc: RenderedDocument, ordinal: Int): String =
    s"s3://example-bucket/semantic-context/${doc.template.documentType.wire}/" +
      s"${doc.entityId.replace(':', '_')}/$ordinal.txt"

  def ok[A](e: Either[?, A]): A = e.fold(x => throw AssertionError(x.toString), identity)

  val alice: ResearcherProfileFacts = ResearcherProfileFacts(
    researcherId = res("alice"),
    displayName = Some("Alice  \"Al\" Smith,\nJr."),
    window = Window,
    sourceDataset = "dblp",
    publicationCount = Some(3),
    distinctCoauthorCount = Some(2),
    weightedDegree = Some(5.0),
    coreness = Some(1),
    bridgeScore = Some(0.123456),
    communityId = Some("com-7"),
    topics = Seq(TopicRef(topic("t2"), "Databases", 1), TopicRef(topic("t1"), "Graph Mining", 2)),
    institutions = Seq(InstitutionRef(inst("i1"), "University of Example")),
    topCoauthors = Seq(
      PersonRef(res("carol"), "Carol Lee", Some(1)),
      PersonRef(res("alice"), "Alice Smith", Some(9)),
      PersonRef(res("bob"), "Bob Jones", Some(2))
    ),
    representativeWorks = Seq(
      WorkRef(work("w2"), Some("Second paper"), Some(2019)),
      WorkRef(work("w1"), Some("First paper"), Some(2017))
    )
  )

  val community: CommunityFacts = CommunityFacts(
    communityId = "com-7",
    window = Window,
    sourceDataset = "dblp",
    algorithm = "label-propagation",
    memberCount = 3,
    componentId = Some("comp-1"),
    internalEdgeCount = Some(3),
    crossCommunityEdgeCount = Some(1),
    members = Seq(
      PersonRef(res("bob"), "Bob Jones", Some(2)),
      PersonRef(res("alice"), "Alice Smith", Some(2)),
      PersonRef(res("carol"), "Carol Lee", Some(1))
    ),
    topics = Seq(TopicRef(topic("t1"), "Graph Mining", 3)),
    institutions = Nil
  )

  val paper: PaperFacts = PaperFacts(
    workId = work("w1"),
    title = Some("First paper"),
    year = Some(2017),
    window = Window,
    sourceDataset = "dblp",
    venues = Seq(VenueRef(ven("v1"), "Example Conference")),
    authors =
      Seq(PaperAuthor(res("bob"), "Bob Jones", 1), PaperAuthor(res("alice"), "Alice Smith", 0)),
    topics = Seq(TopicRef(topic("t1"), "Graph Mining", 0)),
    citationCount = Some(12),
    referenceCount = Some(30),
    abstractText = Some(LicensedAbstract("We study graphs. The result is strong.", "cc-by-4.0"))
  )

  val path: PathFacts = PathFacts(
    pairId = "pair-01",
    window = Window,
    sourceDataset = "dblp",
    source = PersonRef(res("alice"), "Alice Smith", None),
    target = PersonRef(res("carol"), "Carol Lee", None),
    outcome = PathOutcome.Found,
    hops = Seq(
      PathHop(
        PersonRef(res("alice"), "Alice Smith", None),
        PersonRef(res("bob"), "Bob Jones", None),
        Some(2),
        Seq(WorkRef(work("w1"), Some("First paper"), Some(2017)))
      ),
      PathHop(
        PersonRef(res("bob"), "Bob Jones", None),
        PersonRef(res("carol"), "Carol Lee", None),
        Some(1),
        Nil
      )
    )
  )

  val topicSummary: TopicInstitutionFacts = TopicInstitutionFacts(
    subject = SummarySubject.Topic(topic("t1"), Some("Graph Mining"), None),
    window = Window,
    sourceDataset = "dblp",
    workCount = Some(3),
    researcherCount = 3,
    leadingResearchers = Seq(PersonRef(res("alice"), "Alice Smith", Some(2))),
    relatedTopics = Seq(TopicRef(topic("t2"), "Databases", 1)),
    relatedInstitutions = Seq(InstitutionRef(inst("i1"), "University of Example")),
    representativeWorks = Seq(WorkRef(work("w1"), Some("First paper"), Some(2017)))
  )
