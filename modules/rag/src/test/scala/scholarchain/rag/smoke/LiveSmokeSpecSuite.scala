package scholarchain.rag.smoke

import com.typesafe.config.ConfigFactory
import munit.FunSuite
import scholarchain.core.model.VectorDocumentType

class LiveSmokeSpecSuite extends FunSuite:

  test("the committed live smoke spec loads and validates") {
    val spec = LiveSmokeSpec.load().fold(e => fail(e.mkString("\n")), identity)
    assertEquals(spec.format, LiveSmokeSpec.Format)
    assert(spec.queries.size >= 8, spec.queries.size)
    assertEquals(spec.queries.map(_.id).distinct.size, spec.queries.size)
    assert(spec.queries.forall(_.evidence.startsWith("docs/agent-runs/")))
    assert(spec.queries.forall(_.confirmInSubset))
  }

  test("the spec covers researcher, community and topic neighbours") {
    val spec = LiveSmokeSpec.load().toOption.get
    val targets = spec.queries.map(_.index).toSet
    assert(targets.contains(VectorDocumentType.ResearcherProfile))
    assert(targets.contains(VectorDocumentType.CollaborationCommunity))
    assert(targets.contains(VectorDocumentType.TopicInstitutionSummary))
    assert(
      spec.queries.exists(
        _.anchor == Anchor.Exact(
          scholarchain.core.ids.StableRef.parse("res:fa538e035c343c75ca6998db03dd2589").toOption.get
        )
      )
    )
  }

  private def parse(body: String) = LiveSmokeSpec.from(ConfigFactory.parseString(body))

  test("invalid entries are refused with reasons") {
    val bad = parse(
      """live-smoke { format = "live-smoke.v1", top-k = 10, queries = [
        |  { id = "A", kind = "self-retrieval", index = "nope", window = "2020-2010",
        |    anchor-prefix = "res:xyz", max-rank = 11, evidence = "elsewhere" }
        |  { id = "B", kind = "anchored-neighbour", index = "collaboration-community",
        |    anchor-index = "researcher-profile", window = "1000-2027",
        |    anchor = "res:fa538e035c343c75ca6998db03dd2589", max-rank = 5, evidence = "docs/x" }
        |] }""".stripMargin
    )
    val errors = bad.left.toOption.get
    assert(errors.exists(_.startsWith("A: index")), errors)
    assert(errors.exists(_.startsWith("A: window")), errors)
    assert(errors.exists(_.startsWith("A: anchor-prefix")), errors)
    assert(errors.exists(_.startsWith("A: max-rank")), errors)
    assert(errors.exists(_.startsWith("A: evidence")), errors)
    assert(errors.exists(_.startsWith("B: anchored-neighbour needs resolve")), errors)
  }

  test("a malformed full anchor ID is refused") {
    val bad = parse(
      """live-smoke { format = "live-smoke.v1", top-k = 10, queries = [
        |  { id = "C", kind = "self-retrieval", index = "researcher-profile", window = "1000-2027",
        |    anchor = "res:not-hex", max-rank = 1, evidence = "docs/x" }
        |] }""".stripMargin
    )
    assert(bad.isLeft)
  }
