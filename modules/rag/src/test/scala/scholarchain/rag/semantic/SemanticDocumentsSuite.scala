package scholarchain.rag.semantic

import munit.FunSuite
import scholarchain.core.config.EmbeddingProvider
import scholarchain.core.ids.StableIds
import scholarchain.core.model.VectorDocumentType
import scholarchain.rag.RagFixtures.*
import scholarchain.rag.chunk.{Chunker, ChunkingPolicy}
import scholarchain.rag.embedding.EmbeddingModelVersion
import scholarchain.rag.render.*

class SemanticDocumentsSuite extends FunSuite:

  private def colon(parts: String*): String = parts.mkString(":")

  private val docs: Seq[RenderedDocument] = Seq(
    ok(Templates.researcherProfile(alice)),
    ok(Templates.communityProfile(community)),
    ok(Templates.paperSummary(paper)),
    ok(Templates.collaborationPath(path)),
    ok(Templates.topicInstitutionSummary(topicSummary))
  )

  test("model version is provider:model:dimension only") {
    val prepared = ok(SemanticDocuments.prepare(docs.head, ChunkingPolicy.Default, embedding))
    assertEquals(prepared.head.modelVersion.value, colon("voyage", "voyage-4-lite", "1024"))
    assertEquals(
      ok(EmbeddingModelVersion.parse(prepared.head.modelVersion.value)),
      prepared.head.modelVersion
    )
  }

  test("every document type shares one model version, so one embedder serves every index") {
    val versions =
      docs
        .flatMap(d => ok(SemanticDocuments.prepare(d, ChunkingPolicy.Default, embedding)))
        .map(_.modelVersion.value)
    assertEquals(versions.distinct, Seq(modelVersion(1024)))
  }

  test("changing provider, model or dimension changes the stored string") {
    val base = ok(EmbeddingModelVersion.of("voyage", "voyage-4-lite", 1024))
    val variants = Seq(
      EmbeddingModelVersion.of("other", "voyage-4-lite", 1024),
      EmbeddingModelVersion.of("voyage", "voyage-4", 1024),
      EmbeddingModelVersion.of("voyage", "voyage-4-lite", 512)
    ).map(v => ok(v).value)
    assertEquals((base.value +: variants).distinct.size, 4)
  }

  test("template and chunker versions travel with the chunk, outside the model version") {
    val other = ok(ChunkingPolicy.of(256, 32))
    val profile = ok(SemanticDocuments.prepare(docs.head, ChunkingPolicy.Default, embedding)).head
    assertEquals(profile.chunkerVersion, ChunkingPolicy.SingleChunkVersion)
    assertEquals(profile.templateVersion, "researcher-profile.t3")
    val on = AbstractTextPolicy(enabled = true, clearedLicenses = Set("cc-by-4.0"))
    val abs = ok(Templates.paperSummary(paper, on))
    val a = ok(SemanticDocuments.prepare(abs, ChunkingPolicy.Default, embedding)).head
    val b = ok(SemanticDocuments.prepare(abs, other, embedding)).head
    assertEquals(a.modelVersion, b.modelVersion)
    assertEquals(a.chunkerVersion, "chunk.s1-max512-ovl64")
    assertEquals(b.chunkerVersion, "chunk.s1-max256-ovl32")
  }

  test("a template layout change changes the text hash, which forces a re-embed") {
    val a = ok(Templates.researcherProfile(alice))
    val b = ok(Templates.researcherProfile(alice.copy(publicationCount = None)))
    assertNotEquals(a.textSha256, b.textSha256)
  }

  test("version parts may not contain separators or spaces") {
    assert(EmbeddingModelVersion.of("voyage", "voyage:4", 1024).isLeft)
    assert(EmbeddingModelVersion.of("voyage", "voyage 4", 1024).isLeft)
    assert(EmbeddingModelVersion.of("voyage", "m", 0).isLeft)
    assert(EmbeddingModelVersion.parse("a:b").isLeft)
    // The Part A five-part form is no longer accepted.
    val fivePart = Seq(modelVersion(1024), "researcher-profile.t1", "c").mkString(":")
    assert(EmbeddingModelVersion.parse(fivePart).isLeft)
  }

  test("dimension and model come from rag.embedding config") {
    val cfg = embedding.copy(modelId = "voyage-4", dimension = 2048)
    val p = ok(SemanticDocuments.prepare(docs.head, ChunkingPolicy.Default, cfg)).head
    assertEquals(p.modelVersion.provider, EmbeddingProvider.Voyage.wire)
    assertEquals(p.modelVersion.modelId, "voyage-4")
    assertEquals(p.modelVersion.dimension, 2048)
  }

  test("every template yields VectorMetadata that passes the core contract") {
    docs.foreach { d =>
      val prepared = ok(SemanticDocuments.prepare(d, ChunkingPolicy.Default, embedding))
      prepared.foreach { p =>
        val m = ok(p.metadata(runId, textUri(d, p.chunk.ordinal)))
        assertEquals(m.documentType, d.documentType)
        assertEquals(m.entityId, d.entityId)
        assertEquals(m.chunkOrdinal, p.chunk.ordinal)
        assertEquals(m.textSha256, p.chunk.textSha256)
        assertEquals(m.embeddingModelVersion, p.modelVersion.value)
        assertEquals(m.window, d.window)
        val key = ok(p.vectorKey(d.documentType.defaultIndexName))
        assertEquals(
          key,
          ok(
            StableIds.vectorKey(
              d.documentType.defaultIndexName,
              d.documentType,
              d.entityId,
              d.window,
              p.chunk.ordinal
            )
          )
        )
        assertEquals(ok(m.vectorKey(d.documentType.defaultIndexName)), key)
      }
    }
  }

  test("community metadata carries communityId; researcher metadata carries researcherId") {
    val c = ok(SemanticDocuments.prepare(docs(1), ChunkingPolicy.Default, embedding)).head
    assertEquals(ok(c.metadata(runId, textUri(docs(1), 0))).communityId, Some("com-7"))
    val r = ok(SemanticDocuments.prepare(docs.head, ChunkingPolicy.Default, embedding)).head
    assertEquals(ok(r.metadata(runId, textUri(docs.head, 0))).researcherId, Some(res("alice")))
    assertEquals(docs.map(_.documentType).toSet, VectorDocumentType.all.toSet)
  }

  test("multi-chunk documents get distinct keys per ordinal and per-chunk hashes") {
    val long =
      (1 to 40).map(i => s"Sentence $i about graphs and networks in practice.").mkString(" ")
    val on = AbstractTextPolicy(enabled = true, clearedLicenses = Set("cc-by-4.0"))
    val abs = ok(
      Templates.paperSummary(
        paper.copy(abstractText = Some(LicensedAbstract(long, "cc-by-4.0"))),
        on
      )
    )
    val chunked = ok(Chunker.chunk(abs, ok(ChunkingPolicy.of(128, 16))))
    val prepared = ok(SemanticDocuments.prepareChunked(chunked, embedding))
    val keys = prepared.map(p => ok(p.vectorKey("paper-abstract-v1")).value)
    assertEquals(keys.distinct.size, prepared.size)
    assertEquals(prepared.map(_.chunk.textSha256).distinct.size, prepared.size)
    prepared.foreach(p => ok(p.metadata(runId, textUri(abs, p.chunk.ordinal))))
  }
