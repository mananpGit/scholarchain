package scholarchain.rag.smoke

import munit.FunSuite
import scholarchain.core.ids.StableRef
import scholarchain.core.model.{TimeWindow, VectorDocumentType}
import scholarchain.rag.RagFixtures.res
import scholarchain.rag.embedding.{Embedder, EmbeddingError, Embeddings, InputType}
import scholarchain.rag.ingest.ProfileSourceFixtures.*
import scholarchain.rag.ingest.{
  DryRunBackends,
  LiveBackends,
  ProfileSourceFixtures,
  SemanticIngest,
  SemanticIngestRequest
}
import scholarchain.storage.StorageError
import scholarchain.storage.fakes.DeterministicTextEmbedder
import scholarchain.storage.vectors.VectorCount
import scholarchain.storage.ingest.{IngestOptions, ProfileSourceType}
import scholarchain.storage.retry.{JitterSource, MonotonicClock, RetryPolicy, Sleeper}

import scala.collection.mutable

/** The live smoke runner over in-memory stores filled by a dry-run ingestion. */
class SemanticSmokeSuite extends FunSuite:
  given Sleeper = _ => ()
  given JitterSource = JitterSource.fixed(0.0)

  private val Model = scholarchain.rag.RagFixtures.modelVersion(8)
  private val Dim = 8

  /** Query embedder that returns exactly the deterministic document vector of the same text. */
  private final class SameSpaceEmbedder extends Embedder:
    val provider = "voyage"
    val modelId = "voyage-4-lite"
    val dimension: Int = Dim
    val inputTypes: mutable.ArrayBuffer[InputType] = mutable.ArrayBuffer.empty
    def embed(texts: Seq[String], inputType: InputType): Either[EmbeddingError, Embeddings] =
      inputTypes += inputType
      Right(Embeddings(texts.map(DeterministicTextEmbedder.vector(Model, _, Dim)), 1, 0, None))

  private lazy val env =
    val objects = ProfileSourceFixtures.store()
    val backends = DryRunBackends.inMemory(objects, ProfileSourceFixtures.config(Dim))
    val req = SemanticIngestRequest(
      ManifestUri,
      ProfileSourceType.values.toSeq,
      shardSize = 50,
      gitCommit = Commit,
      options = IngestOptions(attemptBackoff = RetryPolicy.NoRetry),
      minimumUnits = ExpectedUnits
    )
    val embedder = DeterministicTextEmbedder(modelVersion = Model, dimension = Dim)
    SemanticIngest.run(req, backends, embedder).fold(f => fail(f.message), identity)
    backends

  private def q(
      id: String,
      kind: SmokeKind,
      index: VectorDocumentType,
      anchor: Anchor,
      resolve: Option[Resolve] = None,
      anchorIndex: VectorDocumentType = VectorDocumentType.ResearcherProfile,
      window: TimeWindow = W
  ) =
    LiveSmokeQuery(id, kind, anchorIndex, index, window, anchor, resolve, 3, true, "docs/x")

  private def exact(s: String) = Anchor.Exact(StableRef.parse(s).toOption.get)

  private val clock: MonotonicClock = new MonotonicClock:
    private var t = 0L
    def nanos(): Long = { t += 2000000L; t }

  private def run(spec: LiveSmokeSpec, resolutions: Map[String, String] = Map.empty) =
    val embedder = SameSpaceEmbedder()
    val r = SemanticSmoke.run(
      spec,
      resolutions,
      env.objects,
      env.vectors,
      env.vectorsConfig,
      embedder,
      latencySamples = 5,
      env.countVectors,
      clock
    )
    (r, embedder)

  test("self-retrieval finds the anchor at rank 1 through textUri, sha check and query embedding") {
    val spec = LiveSmokeSpec(
      LiveSmokeSpec.Format,
      10,
      Seq(
        q(
          "S1",
          SmokeKind.SelfRetrieval,
          VectorDocumentType.ResearcherProfile,
          exact(res("alice").value)
        )
      )
    )
    val (r, embedder) = run(spec)
    val s1 = r.results.head
    assertEquals(s1.status, SmokeStatus.Passed, s1.reason)
    assertEquals(s1.rank, Some(1))
    assertEquals(s1.expected, Seq(res("alice").value))
    assert(embedder.inputTypes.forall(_ == InputType.Query))
    assert(s1.confirmInSubset)
  }

  test("anchored neighbours resolve the anchor's community and topic from its metadata") {
    val spec = LiveSmokeSpec(
      LiveSmokeSpec.Format,
      10,
      Seq(
        q(
          "N1",
          SmokeKind.AnchoredNeighbour,
          VectorDocumentType.CollaborationCommunity,
          exact(res("alice").value),
          Some(Resolve.CommunityOfAnchor)
        ),
        q(
          "N2",
          SmokeKind.AnchoredNeighbour,
          VectorDocumentType.TopicInstitutionSummary,
          exact(res("alice").value),
          Some(Resolve.TopicOfAnchor),
          window = Base
        ),
        q(
          "N3",
          SmokeKind.AnchoredNeighbour,
          VectorDocumentType.CollaborationCommunity,
          exact(res("carol").value),
          Some(Resolve.CommunityOfAnchor)
        )
      )
    )
    val (r, _) = run(spec)
    val byId = r.results.map(x => x.id -> x).toMap
    assertEquals(byId("N1").status, SmokeStatus.Passed, byId("N1").reason)
    assertEquals(byId("N1").expected, Seq("com-7"))
    assertEquals(byId("N2").status, SmokeStatus.Passed, byId("N2").reason)
    // Carol has no community: skipped with the reason, never passed.
    assertEquals(byId("N3").status, SmokeStatus.Skipped)
    assert(byId("N3").reason.contains("community-of-anchor"), byId("N3").reason)
  }

  test("an unresolved prefix is skipped; a resolved one runs; a missing anchor fails") {
    val alice = res("alice").value
    val prefix = alice.take(12)
    val spec = LiveSmokeSpec(
      LiveSmokeSpec.Format,
      10,
      Seq(
        q(
          "P1",
          SmokeKind.SelfRetrieval,
          VectorDocumentType.ResearcherProfile,
          Anchor.Prefix(prefix)
        ),
        q(
          "M1",
          SmokeKind.SelfRetrieval,
          VectorDocumentType.ResearcherProfile,
          exact(res("zed").value)
        )
      )
    )
    val (skipped, _) = run(spec)
    assertEquals(skipped.results.head.status, SmokeStatus.Skipped)
    assert(skipped.results.head.reason.contains("--resolve"), skipped.results.head.reason)
    assertEquals(skipped.results(1).status, SmokeStatus.Failed)
    assert(skipped.results(1).reason.contains("not found"), skipped.results(1).reason)
    val (resolved, _) = run(spec, Map(prefix -> alice))
    assertEquals(resolved.results.head.status, SmokeStatus.Passed, resolved.results.head.reason)
    assertEquals(resolved.failed, 1)
  }

  test(
    "latency is sampled per queried index with p50, p95 and max; counts are reported unavailable"
  ) {
    val spec = LiveSmokeSpec(
      LiveSmokeSpec.Format,
      10,
      Seq(
        q(
          "S1",
          SmokeKind.SelfRetrieval,
          VectorDocumentType.ResearcherProfile,
          exact(res("alice").value)
        ),
        q(
          "N1",
          SmokeKind.AnchoredNeighbour,
          VectorDocumentType.CollaborationCommunity,
          exact(res("alice").value),
          Some(Resolve.CommunityOfAnchor)
        )
      )
    )
    val (r, _) = run(spec)
    assertEquals(
      r.latency.map(_.index).sorted,
      Seq("collaboration-community-v1", "researcher-profile-v1")
    )
    r.latency.foreach { l =>
      assertEquals(l.queries, 5)
      assertEquals(l.succeeded, 5)
      assert(l.p50Millis.isDefined && l.p95Millis.isDefined && l.maxMillis.isDefined)
    }
    val json = r.toJson(Model)
    assertEquals(json("passed").num.toInt, 2)
    assertEquals(json("embeddingModelVersion").str, Model)
  }

  test("index counts cover all five indexes and match what was ingested") {
    val (r, _) = run(LiveSmokeSpec(LiveSmokeSpec.Format, 10, Nil))
    assertEquals(
      r.indexCounts.map(c => c.index -> c.counted).toMap,
      Map(
        "researcher-profile-v1" -> Some(4L),
        "collaboration-community-v1" -> Some(1L),
        "paper-abstract-v1" -> Some(2L),
        "collaboration-path-v1" -> Some(2L),
        "topic-institution-summary-v1" -> Some(2L)
      )
    )
    assert(r.indexCounts.forall(c => c.complete && c.error.isEmpty))
    assertEquals(r.toJson(Model)("indexCountsComplete").bool, true)
  }

  test("an incomplete count is reported as a lower bound, a failed count as an error") {
    val counts = SemanticSmoke.countIndexes(
      env.vectorsConfig,
      {
        case "researcher-profile-v1" =>
          Right(VectorCount("researcher-profile-v1", 100000, 100, false))
        case "paper-abstract-v1" => Left(StorageError.Unsupported("count failed"))
        case i => Right(VectorCount(i, 3, 1, true))
      }
    )
    val byIndex = counts.map(c => c.index -> c).toMap
    val partial = byIndex("researcher-profile-v1")
    assertEquals(partial.complete, false)
    assertEquals(partial.toJson("lowerBoundOnly").bool, true)
    assertEquals(partial.toJson("counted").num, 100000.0)
    val failed = byIndex("paper-abstract-v1")
    assertEquals(failed.counted, None)
    assert(failed.error.exists(_.contains("count failed")))
    assertEquals(failed.toJson("lowerBoundOnly").bool, false)
    val report = SmokeReport(Nil, Nil, Nil, counts)
    assertEquals(report.toJson(Model)("indexCountsComplete").bool, false)
  }

  private val smokeEnv = Map(
    "VOYAGE_API_KEY" -> "test-only-fake-key-0004",
    "SCHOLARCHAIN_S3_BUCKET" -> Bucket,
    "SCHOLARCHAIN_S3_VECTORS_BUCKET" -> "example-vectors"
  )

  test("SemanticSmokeMain runs over opened backends, reports index counts, and closes them") {
    assert(LiveSmokeSpec.load().isRight)
    val a =
      SemanticSmokeMain.parseArgs(Seq("--resolve", "res:bd69d46a=res:bd69d46a00")).toOption.get
    assertEquals(a.resolutions, Map("res:bd69d46a" -> "res:bd69d46a00"))
    val mismatched = Seq("res:bd69d46a", "res" + ":00").mkString("=")
    assert(SemanticSmokeMain.parseArgs(Seq("--resolve", mismatched)).isLeft)
    var closed = 0
    val out = mutable.ArrayBuffer.empty[String]
    val err = mutable.ArrayBuffer.empty[String]
    val code = SemanticSmokeMain.execute(
      a,
      smokeEnv,
      out += _,
      err += _,
      (_, _) => Right(env.copy(release = () => closed += 1)),
      (_, _) => SameSpaceEmbedder()
    )
    // The shipped anchors are real Phase 6 researchers, absent from this fixture: they fail.
    assertEquals(code, 1, err.mkString)
    assertEquals(closed, 1)
    val json = ujson.read(out.mkString)
    assertEquals(json("indexCounts").arr.size, 5)
    assertEquals(
      json("indexCounts").arr.map(c => c("counted").num.toInt).sum,
      ExpectedUnits
    )
    assertEquals(json("indexCountsComplete").bool, true)
    assert(json("failed").num.toInt >= 1)
  }

  test("SemanticSmokeMain refuses an existing --report-out before opening anything (exit 2)") {
    val existing = java.nio.file.Files.createTempFile("rag-smoke-", ".json")
    java.nio.file.Files.writeString(existing, "earlier evidence")
    val a = SemanticSmokeMain.parseArgs(Seq("--report-out", existing.toString)).toOption.get
    var opened = 0
    val err = mutable.ArrayBuffer.empty[String]
    val code = SemanticSmokeMain.execute(
      a,
      smokeEnv,
      _ => (),
      err += _,
      (_, _) => { opened += 1; Right(env) },
      (_, _) => SameSpaceEmbedder()
    )
    assertEquals(code, 2)
    assertEquals(opened, 0)
    assert(err.mkString.contains("already exists"), err.mkString)
    assertEquals(java.nio.file.Files.readString(existing), "earlier evidence")
  }

  test("SemanticSmokeMain refuses AWS_PROFILE with the credentials message and needs the key") {
    val a = SemanticSmokeMain.parseArgs(Nil).toOption.get
    val err = mutable.ArrayBuffer.empty[String]
    val code = SemanticSmokeMain.execute(
      a,
      smokeEnv + ("AWS_PROFILE" -> "loader-profile-name"),
      _ => (),
      err += _,
      (c, e) => LiveBackends.open(c, e, stsPresent = _ => false)
    )
    assertEquals(code, 6)
    assert(err.mkString.contains("export-credentials"), err.mkString)
    assert(!err.mkString.contains("test-only-fake-key-0004"))
    assertEquals(SemanticSmokeMain.execute(a, smokeEnv - "VOYAGE_API_KEY", _ => (), err += _), 2)
  }
