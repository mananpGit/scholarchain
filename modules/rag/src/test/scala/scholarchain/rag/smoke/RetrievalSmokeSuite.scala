package scholarchain.rag.smoke

import munit.FunSuite
import scholarchain.core.config.DistanceMetric
import scholarchain.core.model.{TimeWindow, VectorDocumentType}
import scholarchain.rag.RagFixtures.*
import scholarchain.rag.chunk.ChunkingPolicy
import scholarchain.rag.context.{ContextHit, SemanticContext}
import scholarchain.rag.render.*
import scholarchain.rag.semantic.SemanticDocuments
import scholarchain.storage.fakes.InMemoryVectorStore
import scholarchain.storage.ports.{IndexDescription, MetadataFilter, VectorRecord}
import scholarchain.storage.vectors.VectorMetadataCodec

/** Offline retrieval smoke test with known expected neighbours.
  *
  * A synthetic corpus of three research areas (graph mining, databases, machine translation), two
  * researchers each, one community and one topic summary per area, rendered by the real templates,
  * prepared by the real chunker and versioning, stored in storage's InMemoryVectorStore (cosine,
  * S3 Vectors rules), and embedded with the deterministic [[HashingEmbedder]]. The expectations
  * hold because each area's documents share content words and the areas share none.
  */
class RetrievalSmokeSuite extends FunSuite:
  private val W = TimeWindow(2016, 2020)
  private val embedder = HashingEmbedder(1024)
  private val TopK = 3

  private final case class Area(
      key: String,
      topicName: String,
      people: Seq[(String, String)],
      titles: Seq[String],
      institution: String
  )

  private val areas = Seq(
    Area(
      "graph",
      "Graph Mining",
      Seq("ada" -> "Ada Graphwell", "ben" -> "Ben Spectral"),
      Seq("Spectral clustering of sparse graphs", "Scalable subgraph matching in large networks"),
      "Institute of Network Science"
    ),
    Area(
      "db",
      "Query Optimization",
      Seq("cy" -> "Cy Querymann", "dee" -> "Dee Ledger"),
      Seq(
        "Cost based query optimization for relational databases",
        "Concurrency control for distributed transactions"
      ),
      "Database Systems Laboratory"
    ),
    Area(
      "mt",
      "Machine Translation",
      Seq("eve" -> "Eve Lingua", "fay" -> "Fay Parser"),
      Seq(
        "Neural machine translation with attention",
        "Multilingual translation of low resource languages"
      ),
      "Center for Language Technology"
    )
  )

  private def researcherDoc(a: Area, i: Int): RenderedDocument =
    val (id, name) = a.people(i)
    val (otherId, otherName) = a.people(1 - i)
    ok(
      Templates.researcherProfile(
        ResearcherProfileFacts(
          res(id),
          Some(name),
          W,
          "dblp",
          Some(10),
          Some(1),
          Some(4.0),
          Some(1),
          None,
          Some(s"com-${a.key}"),
          Seq(TopicRef(topic(a.key), a.topicName, 5)),
          Seq(InstitutionRef(inst(a.key), a.institution)),
          Seq(PersonRef(res(otherId), otherName, Some(4))),
          Seq(WorkRef(work(s"${a.key}-$i"), Some(a.titles(i)), Some(2018)))
        )
      )
    )

  private def communityDoc(a: Area): RenderedDocument =
    ok(
      Templates.communityProfile(
        CommunityFacts(
          s"com-${a.key}",
          W,
          "dblp",
          "label-propagation",
          2,
          Some(s"comp-${a.key}"),
          Some(1),
          Some(0),
          a.people.map((id, n) => PersonRef(res(id), n, Some(1))),
          Seq(TopicRef(topic(a.key), a.topicName, 5)),
          Seq(InstitutionRef(inst(a.key), a.institution))
        )
      )
    )

  private def topicDoc(a: Area): RenderedDocument =
    ok(
      Templates.topicInstitutionSummary(
        TopicInstitutionFacts(
          SummarySubject.Topic(topic(a.key), Some(a.topicName), None),
          W,
          "dblp",
          Some(5),
          2,
          a.people.map((id, n) => PersonRef(res(id), n, Some(3))),
          Nil,
          Seq(InstitutionRef(inst(a.key), a.institution)),
          a.titles.zipWithIndex.map((t, i) => WorkRef(work(s"${a.key}-$i"), Some(t), Some(2018)))
        )
      )
    )

  private val corpus: Seq[RenderedDocument] =
    areas.flatMap(a => Seq(researcherDoc(a, 0), researcherDoc(a, 1), communityDoc(a), topicDoc(a)))

  private def index(t: VectorDocumentType): String = t.defaultIndexName

  /** Loads the corpus through the same path ingestion will use. */
  private def loadedStore(): InMemoryVectorStore =
    val store = InMemoryVectorStore()
    VectorDocumentType.all.foreach { t =>
      store.declare(
        IndexDescription(
          index(t),
          1024,
          "cosine",
          VectorMetadataCodec.NonFilterableKeys.toSet,
          Some("float32"),
          Some("ENHANCED")
        )
      )
    }
    corpus.groupBy(_.documentType).toSeq.sortBy(_._1.wire).foreach { (t, docs) =>
      val prepared =
        docs.flatMap(d => ok(SemanticDocuments.prepare(d, ChunkingPolicy.Default, embedding)))
      val vectors = ok(embedder.embedDocuments(prepared.map(_.text))).vectors
      val records = prepared.zip(vectors).map { (p, v) =>
        VectorRecord(
          ok(p.vectorKey(index(t))),
          v,
          ok(p.metadata(runId, textUri(p.document, p.chunk.ordinal)))
        )
      }
      assertEquals(store.put(index(t), records), Right(()))
    }
    store

  private lazy val store = loadedStore()

  private def topEntities(t: VectorDocumentType, query: String, k: Int = TopK): Seq[String] =
    val q = ok(embedder.embedQuery(query))
    ok(store.query(index(t), q, k, None)).map(h => ok(h.metadata).entityId)

  test("every index holds the expected number of vectors") {
    assertEquals(store.count(index(VectorDocumentType.ResearcherProfile)), 6)
    assertEquals(store.count(index(VectorDocumentType.CollaborationCommunity)), 3)
    assertEquals(store.count(index(VectorDocumentType.TopicInstitutionSummary)), 3)
  }

  test("researcher neighbours: a topic query ranks that area's two researchers top-2") {
    val expectations = Seq(
      "spectral clustering and subgraph matching in graphs" -> Set(
        res("ada").value,
        res("ben").value
      ),
      "relational query optimization and distributed transactions" -> Set(
        res("cy").value,
        res("dee").value
      ),
      "neural machine translation for languages" -> Set(res("eve").value, res("fay").value)
    )
    expectations.foreach { (query, expected) =>
      val top = topEntities(VectorDocumentType.ResearcherProfile, query, 2)
      assertEquals(top.toSet, expected, s"query '$query' -> $top")
    }
  }

  test("researcher neighbours: a title query ranks its author first") {
    assertEquals(
      topEntities(VectorDocumentType.ResearcherProfile, "cost based query optimization").head,
      res("cy").value
    )
    assertEquals(
      topEntities(VectorDocumentType.ResearcherProfile, "multilingual low resource languages").head,
      res("fay").value
    )
  }

  test(
    "community neighbours: a researcher's own profile retrieves that researcher's community first"
  ) {
    val profile = researcherDoc(areas(1), 0) // Cy, community com-db
    assertEquals(
      topEntities(VectorDocumentType.CollaborationCommunity, profile.text).head,
      "com-db"
    )
    assertEquals(
      topEntities(VectorDocumentType.CollaborationCommunity, "Graph Mining networks").head,
      "com-graph"
    )
  }

  test("topic neighbours: a free-text query retrieves the matching topic summary first") {
    assertEquals(
      topEntities(VectorDocumentType.TopicInstitutionSummary, "translation with attention").head,
      topic("mt").value
    )
    assertEquals(
      topEntities(VectorDocumentType.TopicInstitutionSummary, "query optimization databases").head,
      topic("db").value
    )
  }

  test("self-retrieval: every stored document is its own nearest neighbour") {
    corpus.foreach { d =>
      assertEquals(topEntities(d.documentType, d.text, 1), Seq(d.entityId), d.templateVersion)
    }
  }

  test("metadata filters narrow retrieval to one researcher's vectors") {
    val q = ok(embedder.embedQuery("translation"))
    val hits = ok(
      store.query(
        index(VectorDocumentType.ResearcherProfile),
        q,
        5,
        Some(MetadataFilter.Eq("researcherId", res("ada").value))
      )
    )
    assertEquals(hits.map(h => ok(h.metadata).entityId), Seq(res("ada").value))
  }

  test("retrieved hits become a semantic context that cites the expected neighbour first") {
    val q = ok(embedder.embedQuery("spectral clustering of sparse graphs"))
    val hits = ok(store.query(index(VectorDocumentType.ResearcherProfile), q, TopK, None))
    val ctxHits = hits.map(h => ok(ContextHit.fromVectorHit(h, DistanceMetric.Cosine)))
    val ctx = SemanticContext.render(ctxHits)
    assertEquals(ctx.included.head.entityId, res("ada").value)
    assert(ctx.included.head.sourceRecordIds.contains(res("ada").value))
    assert(ctx.included.head.sourceRecordIds.contains(topic("graph").value))
    assert(ctx.included.forall(_.embeddingModelVersion == modelVersion(1024)))
    assert(ctx.text.linesIterator.toSeq(2).contains(s"entity=${res("ada").value}"))
  }
