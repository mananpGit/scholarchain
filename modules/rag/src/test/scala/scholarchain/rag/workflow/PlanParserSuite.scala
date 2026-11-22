package scholarchain.rag.workflow

import munit.FunSuite
import scholarchain.rag.workflow.Scripted.plan

class PlanParserSuite extends FunSuite:
  private val Q = "What is the shortest path between Ada Graphwell and Dee Ledger in 2016-2020?"

  private def errs(question: String, raw: String): List[String] =
    PlanParser.parse(question, raw).left.getOrElse(fail("expected refusal"))

  test("a valid plan is accepted with typed operations, names and windows") {
    val p = PlanParser
      .parse(Q, plan(Seq("shortest-path"), Seq("Ada Graphwell", "Dee Ledger"), Seq(2016 -> 2020)))
      .toOption
      .get
    assertEquals(p.operations, Seq(PlanOperation.ShortestPath))
    assertEquals(p.researcherNames, Seq("Ada Graphwell", "Dee Ledger"))
    assertEquals(p.effectiveWindows.map(w => (w.startYear, w.endYear)), Seq(2016 -> 2020))
    assertEquals(p.limit, PlanParser.DefaultLimit)
  }

  test("a key outside the schema (for example cypher or reasoning) is refused") {
    val o = ujson.read(plan(Seq("shortest-path"), Seq("Ada Graphwell", "Dee Ledger")))
    o("cypher") = "MATCH (n) DETACH DELETE n"
    o("reasoning") = "step by step"
    val e = errs(Q, ujson.write(o))
    assert(e.exists(_.contains("2 key(s) outside the schema")), e)
    // The refused key names are model-authored text and are never echoed (review round 1).
    assert(!e.exists(m => m.contains("cypher") || m.contains("reasoning")), e)
  }

  test("an operation outside the allowlist is refused") {
    assert(
      errs(Q, plan(Seq("run-cypher"), Seq("Ada Graphwell"))).exists(_.contains("not allowlisted"))
    )
  }

  test("a researcher name that is not in the question is refused") {
    assert(
      errs(Q, plan(Seq("shortest-path"), Seq("Ada Graphwell", "Mallory Evil")))
        .exists(_.contains("does not occur"))
    )
  }

  test("a window whose years are not in the question is refused") {
    val e =
      errs(Q, plan(Seq("shortest-path"), Seq("Ada Graphwell", "Dee Ledger"), Seq(1990 -> 2000)))
    assert(e.exists(_.contains("years must occur in the question")), e)
  }

  test("operation arity is enforced") {
    assert(
      errs(Q, plan(Seq("shortest-path"), Seq("Ada Graphwell"))).exists(_.contains("exactly two"))
    )
    assert(errs(Q, plan(Seq("researcher-ranking"))).exists(_.contains("needs a rankingMetric")))
    assert(
      errs(Q, plan(Seq("temporal-comparison"), Seq("Ada Graphwell")))
        .exists(_.contains("two windows"))
    )
  }

  test("limit bounds, ranking metric allowlist, schema version") {
    assert(
      errs(
        Q,
        plan(Seq("researcher-ranking"), metric = Some("distinct-coauthor-count"), limit = Some(500))
      ).exists(_.contains("limit"))
    )
    assert(
      errs(Q, plan(Seq("researcher-ranking"), metric = Some("charisma")))
        .exists(_.contains("not allowlisted"))
    )
    val o = ujson.read(plan(Seq("metric-lookup"), Seq("Ada Graphwell")))
    o("schemaVersion") = "collab-query-plan.v0"
    assert(errs(Q, ujson.write(o)).exists(_.contains("schemaVersion")))
  }

  test("non-JSON output and a JSON array are refused; a Markdown fence is tolerated") {
    assert(errs(Q, "Sure, here is the plan").exists(_.contains("not valid JSON")))
    assert(errs(Q, "[1,2]").exists(_.contains("one JSON object")))
    val fenced = "```json\n" + plan(Seq("metric-lookup"), Seq("Ada Graphwell")) + "\n```"
    assert(PlanParser.parse(Q, fenced).isRight)
  }

  test("possessive names count as occurring in the question") {
    val q = "Who are Ben Spectral's direct coauthors?"
    assert(PlanParser.parse(q, plan(Seq("direct-coauthors"), Seq("Ben Spectral"))).isRight)
  }

  test("bridge-ranking defaults its metric to the participation coefficient") {
    val q = "Who are the top bridge researchers?"
    assertEquals(
      PlanParser.parse(q, plan(Seq("bridge-ranking"))).toOption.get.rankingMetric,
      Some(RankingMetric.BridgeParticipation)
    )
  }

class StructuredOutputSuite extends FunSuite:
  private val budget = TokenBudget()
  private val req = LlmRequest("collab-planner.v1", "sys", "user prompt", 100)
  private def parse(s: String): Either[List[String], Int] =
    s.toIntOption.toRight(List("not an integer"))

  test("malformed output is retried at most maxAttempts times, with validator feedback only") {
    val seen = collection.mutable.ArrayBuffer.empty[String]
    val c = ScriptedLlmClient("m", r => { seen += r.user; Right("SECRET-MODEL-TEXT") })
    val out =
      StructuredOutput.call(c, req, parse, StructuredRetryPolicy(3), TokenMeter(budget), budget)
    assertEquals(out.left.map(_.attempts), Left(3))
    assertEquals(c.calls, 3)
    assert(seen.drop(1).forall(_.contains("not an integer")))
    assert(
      !seen.exists(_.contains("SECRET-MODEL-TEXT")),
      "the model's own text never flows into the next prompt"
    )
  }

  test("a valid retry is used; token usage is metered across attempts") {
    val c = ScriptedLlmClient.sequence("m", Map(req.promptLabel -> Seq("x", "42")))
    val meter = TokenMeter(budget)
    val out = StructuredOutput.call(c, req, parse, StructuredRetryPolicy(3), meter, budget)
    assertEquals(out.map(_._1), Right(42))
    assertEquals(meter.attemptsByPrompt, Map(req.promptLabel -> 2))
    assert(meter.total > 0)
  }

  test("output truncated at the token cap is malformed") {
    val c = new LlmClient:
      def modelId = "m"
      def complete(r: LlmRequest) = Right(LlmReply("42", "m", Some(1), Some(1), Some("max_tokens")))
    val out =
      StructuredOutput.call(c, req, parse, StructuredRetryPolicy(1), TokenMeter(budget), budget)
    assert(out.left.exists(_.reasons.exists(_.contains("truncated"))))
  }

  test("a provider failure is not retried by the structured policy") {
    val c = ScriptedLlmClient("m", _ => Left(LlmError.Rejected(400, "bad")))
    val out =
      StructuredOutput.call(c, req, parse, StructuredRetryPolicy(3), TokenMeter(budget), budget)
    assertEquals(c.calls, 1)
    assert(out.isLeft)
  }

  test("the token budget stops a call before it is sent") {
    val tiny = TokenBudget(maxTotalTokens = 50)
    val c = ScriptedLlmClient("m", _ => Right("42"))
    val out = StructuredOutput.call(c, req, parse, StructuredRetryPolicy(3), TokenMeter(tiny), tiny)
    assertEquals(c.calls, 0)
    assert(out.left.exists(_.reasons.contains("token budget exhausted")))
  }

  test("a prompt over the context budget is not sent") {
    val small = TokenBudget(maxPromptChars = 5)
    val c = ScriptedLlmClient("m", _ => Right("42"))
    val out =
      StructuredOutput.call(c, req, parse, StructuredRetryPolicy(3), TokenMeter(small), small)
    assertEquals(c.calls, 0)
    assert(out.left.exists(_.reasons.exists(_.contains("context budget"))))
  }
