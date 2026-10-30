package scholarchain.core

import scholarchain.core.ids.*
import scholarchain.core.model.*
import scholarchain.core.wire.Wire

class PairCanonicalizationSuite extends munit.FunSuite:
  import Fixtures.*

  // Golden ordering of the fixture researchers: r2 < r1.
  test("fixture researchers have a known order") {
    assert(r2.value < r1.value)
  }

  test("of() canonicalises either argument order to the same pair (low < high)") {
    val p1 = ResearcherPair.of(r1, r2).orFail
    val p2 = ResearcherPair.of(r2, r1).orFail
    assertEquals(p1, p2)
    assertEquals(p1.low, r2)
    assertEquals(p1.high, r1)
  }

  test("of() rejects a self-pair") {
    assertEquals(ResearcherPair.of(r1, r1), Left(CoreError.SelfPair(r1.value)))
  }

  test("canonical() accepts only low < high") {
    assertEquals(ResearcherPair.canonical(r2, r1).map(_.low), Right(r2))
    assertEquals(
      ResearcherPair.canonical(r1, r2),
      Left(CoreError.NonCanonicalPair(r1.value, r2.value))
    )
    assertEquals(ResearcherPair.canonical(r1, r1), Left(CoreError.SelfPair(r1.value)))
  }

  private def edge(a: ResearcherId, b: ResearcherId) =
    CoauthorEdge.create(a, b, window, CoauthorPolicy, 1.0, supportingWorks, 5, provenance)

  test("the coauthor edge smart constructor canonicalises and gives one edge ID per pair") {
    val a = edge(r1, r2).orFail
    val b = edge(r2, r1).orFail
    assertEquals(a, b)
    assertEquals(a.pair.low, r2)
  }

  test("the coauthor edge smart constructor rejects self-pairs") {
    assertEquals(edge(r1, r1), Left(List(CoreError.SelfPair(r1.value))))
  }

  private def swapPair(json: String): String =
    val v = ujson.read(json)
    val low = v("pair")("low").str
    v("pair")("low") = v("pair")("high").str
    v("pair")("high") = low
    v.render()

  private def selfPair(json: String): String =
    val v = ujson.read(json)
    v("pair")("high") = v("pair")("low").str
    v.render()

  test("decode rejects a coauthor edge whose pair is not in canonical order") {
    val json = swapPair(Wire.encode(coauthorEdge))
    assertEquals(
      Wire.decode[CoauthorEdge](json),
      Left(List(CoreError.NonCanonicalPair(r1.value, r2.value)))
    )
  }

  test("decode rejects a coauthor pair candidate in non-canonical order or with a self-pair") {
    val json = Wire.encode(pairCandidate)
    assertEquals(
      Wire.decode[CoauthorPairCandidate](swapPair(json)),
      Left(List(CoreError.NonCanonicalPair(r1.value, r2.value)))
    )
    assertEquals(
      Wire.decode[CoauthorPairCandidate](selfPair(json)),
      Left(List(CoreError.SelfPair(r2.value)))
    )
  }

  test("plain upickle reads also reject a non-canonical pair") {
    // Control: the unswapped payload reads fine, so the failure below is caused by the swap.
    assertEquals(
      upickle.default.read[CoauthorPairCandidate](Wire.encode(pairCandidate)),
      pairCandidate
    )
    val json = swapPair(Wire.encode(pairCandidate))
    val thrown = intercept[Exception](upickle.default.read[CoauthorPairCandidate](json))
    // upickle may wrap the reader's exception, so search the cause chain for it.
    val core = Iterator
      .iterate[Throwable](thrown)(_.getCause)
      .takeWhile(_ != null)
      .take(32)
      .collectFirst { case e: CoreErrorException => e }
      .getOrElse(fail(s"expected a CoreErrorException in the cause chain, got $thrown"))
    assertEquals(core.error, CoreError.NonCanonicalPair(r1.value, r2.value))
    val message = core.getMessage
    assert(message.contains("NonCanonicalPair"), message)
    assert(message.contains(r1.value) && message.contains(r2.value), message)
  }

  test("an undirected graph edge must store endpoints in canonical order") {
    val ok = coauthorGraphEdge
    assertEquals((ok.fromId, ok.toId), (r2.asRef, r1.asRef))
    assertEquals(Wire.validate(ok), Right(ok))
    val swapped = ok.copy(fromId = r1.asRef, toId = r2.asRef)
    assertEquals(
      Wire.validate(swapped),
      Left(List(CoreError.NonCanonicalPair(r1.value, r2.value)))
    )
  }

  test("a directed graph edge may have from > to") {
    assert(w1.value > citedWork.value)
    val e = GraphEdge(
      scholarchain.core.wire.SchemaVersions.GraphEdge.current,
      StableIds.edgeId(EdgeType.Cites, w1.asRef, citedWork.asRef).orFail,
      w1.asRef,
      EdgeType.Cites,
      citedWork.asRef,
      None,
      None,
      None,
      Map.empty,
      provenance
    )
    assertEquals(Wire.validate(e), Right(e))
  }
