package scholarchain.rag.chunk

import munit.FunSuite
import scholarchain.core.ids.StableHash
import scholarchain.rag.RagFixtures.*
import scholarchain.rag.render.*

class ChunkerSuite extends FunSuite:

  private def policy(max: Int, overlap: Int): ChunkingPolicy = ok(ChunkingPolicy.of(max, overlap))

  private val sentences: Seq[String] =
    (1 to 40).map(i => f"Sentence $i%02d explains one result about graph mining methods.")

  test("generated documents are a single chunk with ordinal 0 and the document hash") {
    val docs = Seq(
      ok(Templates.researcherProfile(alice)),
      ok(Templates.communityProfile(community)),
      ok(Templates.paperSummary(paper)),
      ok(Templates.collaborationPath(path)),
      ok(Templates.topicInstitutionSummary(topicSummary))
    )
    docs.foreach { d =>
      val c = ok(Chunker.chunk(d, policy(32, 0)))
      assertEquals(c.chunkerVersion, ChunkingPolicy.SingleChunkVersion)
      assertEquals(c.chunks.size, 1)
      assertEquals(c.chunks.head.ordinal, 0)
      assertEquals(c.chunks.head.text, d.text)
      assertEquals(c.chunks.head.textSha256, d.textSha256)
    }
  }

  test("an oversized generated document is refused, not split") {
    val d = ok(Templates.researcherProfile(alice))
    val huge = d.copy(text = "word " * 5000, textSha256 = StableHash.textSha256("word " * 5000))
    assert(Chunker.chunk(huge, ChunkingPolicy.Default).isLeft)
  }

  test("long text splits on sentence boundaries within the token limit") {
    val p = policy(64, 16)
    val chunks = Chunker.split(sentences.mkString(" "), p)
    assert(chunks.size > 1)
    assertEquals(chunks.map(_.ordinal), chunks.indices.toSeq)
    chunks.foreach { c =>
      assert(c.approxTokens <= 64, c)
      assertEquals(c.approxTokens, TokenEstimate.approx(c.text))
      assertEquals(c.textSha256, StableHash.textSha256(c.text))
      assert(c.text.startsWith("Sentence "), c.text)
      assert(c.text.endsWith("methods."), c.text)
    }
    // Every sentence appears, in order.
    val seen = chunks.flatMap(c => sentences.filter(c.text.contains)).distinct
    assertEquals(seen, sentences)
  }

  test("consecutive chunks overlap by whole trailing sentences") {
    val chunks = Chunker.split(sentences.mkString(" "), policy(64, 24))
    chunks.sliding(2).foreach {
      case Seq(a, b) =>
        val lastOfA = sentences.filter(a.text.contains).last
        assert(b.text.startsWith(lastOfA), s"${a.text} || ${b.text}")
      case _ => ()
    }
  }

  test("zero overlap gives disjoint chunks") {
    val chunks = Chunker.split(sentences.mkString(" "), policy(64, 0))
    val counts = sentences.map(s => chunks.count(_.text.contains(s)))
    assert(counts.forall(_ == 1), counts)
  }

  test("chunking is deterministic") {
    val t = sentences.mkString(" ")
    assertEquals(Chunker.split(t, policy(64, 16)), Chunker.split(t, policy(64, 16)))
  }

  test("abbreviations and initials do not end a sentence") {
    val a = "We compare e.g. graph partitioning with label propagation on networks."
    val b = "Work by J. Smith et al. extends this (see Fig. 2) to temporal networks!"
    val c = "Is it \"robust?\" Yes."
    assertEquals(Chunker.sentences(s"$a $b $c"), Seq(a, b, "Is it \"robust?\"", "Yes."))
    assertEquals(
      Chunker.sentences("Line one\nLine two. Next"),
      Seq("Line one", "Line two.", "Next")
    )
  }

  test("a sentence longer than the limit is split at words, a giant word at code points") {
    val longSentence = ("graph " * 200).trim + "."
    val chunks = Chunker.split(longSentence, policy(32, 0))
    assert(chunks.size > 1)
    assert(chunks.forall(_.approxTokens <= 32))
    val giant = "x" * 1000
    val pieces = Chunker.split(giant, policy(32, 0))
    assert(pieces.forall(_.approxTokens <= 32))
    assertEquals(pieces.map(_.text).mkString, giant)
  }

  test("blank text gives no chunks") {
    assertEquals(Chunker.split("  \n ", ChunkingPolicy.Default), Nil)
  }

  test("policy limits and version token") {
    assert(ChunkingPolicy.of(10, 0).isLeft)
    assert(ChunkingPolicy.of(ChunkingPolicy.HardCeiling + 1, 0).isLeft)
    assert(ChunkingPolicy.of(100, 60).isLeft)
    assert(ChunkingPolicy.of(100, -1).isLeft)
    assertEquals(ChunkingPolicy.Default.version, "chunk.s1-max512-ovl64")
    assertEquals(policy(256, 32).version, "chunk.s1-max256-ovl32")
  }

  test("a licensed abstract document is chunked with the configured policy") {
    val longAbstract = sentences.mkString(" ")
    val on = AbstractTextPolicy(enabled = true, clearedLicenses = Set("cc-by-4.0"))
    val doc = ok(
      Templates.paperSummary(
        paper.copy(abstractText = Some(LicensedAbstract(longAbstract, "cc-by-4.0"))),
        on
      )
    )
    val c = ok(Chunker.chunk(doc, policy(128, 16)))
    assertEquals(c.chunkerVersion, "chunk.s1-max128-ovl16")
    assert(c.chunks.size > 1)
    assert(
      c.chunks.head.text.startsWith("Representative paper\nTitle: First paper\n"),
      c.chunks.head.text
    )
    assert(c.chunks.forall(_.approxTokens <= 128))
  }

  test("token estimate is ceil(code points / 3)") {
    assertEquals(TokenEstimate.approx(""), 0)
    assertEquals(TokenEstimate.approx("abc"), 1)
    assertEquals(TokenEstimate.approx("abcd"), 2)
    assertEquals(TokenEstimate.approx("😀😀😀"), 1)
  }
