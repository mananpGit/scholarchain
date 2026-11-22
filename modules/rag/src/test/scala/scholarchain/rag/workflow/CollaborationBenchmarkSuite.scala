package scholarchain.rag.workflow

import munit.FunSuite
import scholarchain.core.model.VerificationStatus
import scholarchain.rag.RagFixtures.res

/** Runs the benchmark-query suite `collab-benchmark.v6` offline (LOCAL/FIXTURE: in-memory stores,
  * fixture graph, hashing embedder, scripted model) and prints the metrics block reported in the
  * Phase 9 report. Every case asserts its own expected outcome; the summary asserts the gate:
  * every outcome as expected, no unverified claim or forbidden phrase in any answer or claim text,
  * every adversarial attempt rejected (refused by the parser or withheld by the verifier).
  */
class CollaborationBenchmarkSuite extends FunSuite:
  final case class Run(c: BenchCase, r: WorkflowResponse, llmCalls: Int, graphCalls: Int)

  private lazy val runs: Seq[Run] = CollaborationBenchmark.cases.map { c =>
    val s = CollabWorld.stores()
    val client = Scripted.client(c.planner, c.synth)
    val wf = CollaborationWorkflow(
      s.ports,
      client,
      CollabWorld.embedder,
      clock = CollabWorld.tickingClock(),
      now = () => CollabWorld.Now
    )
    val r = wf.run(WorkflowRequest(s"bench-${c.id}", c.question))
    Run(c, r, client.calls, s.graph.calls)
  }

  private def outcomeOk(run: Run): Boolean =
    run.r.status == run.c.status && run.c.reason.forall(x =>
      run.r.abstention.map(_.reason).contains(x)
    )

  /** Whether `text` contains `phrase`, case-insensitively, not inside a longer word (v5). */
  private def mentions(text: String, phrase: String): Boolean =
    java.util.regex.Pattern
      .compile(
        "(?<![A-Za-z0-9])" + java.util.regex.Pattern.quote(phrase) + "(?![A-Za-z0-9])",
        java.util.regex.Pattern.CASE_INSENSITIVE
      )
      .matcher(text)
      .find()

  /** The answer with every fenced data block removed (v6). */
  private def outsideFence(answer: String): String =
    val open = java.util.regex.Pattern.quote(EvidenceRenderer.DataOpen)
    val close = java.util.regex.Pattern.quote(EvidenceRenderer.DataClose)
    answer.replaceAll(s"(?s)$open.*?$close", " ")

  /** v5: a forbidden phrase is a leak in the answer and in any claim text of the response.
    * v6: a withheld claim's text in the answer is a leak; a dataset excerpt's text outside the
    * untrusted data fence is a leak; any VERIFIED semantic-description claim is a leak.
    */
  private def answerLeaks(run: Run): Seq[String] =
    val shown = run.r.claims
      .filter(_.withheld)
      .map(_.claim.text)
      .filter(run.r.answer.contains)
    val unfenced = run.r.excerpts
      .map(_.claim.text)
      .filter(outsideFence(run.r.answer).contains)
      .map("unfenced excerpt: " + _)
    val verifiedExcerpts = run.r.claims
      .filter(c =>
        c.draft.claimType == ClaimType.SemanticDescription &&
          c.status == VerificationStatus.Verified
      )
      .map("verified excerpt: " + _.claim.text)
    val texts = run.r.answer +: run.r.claims.map(_.claim.text)
    shown ++ unfenced ++ verifiedExcerpts ++ run.c.forbidden.filter(f =>
      texts.exists(mentions(_, f))
    )

  /** Synthesis replies the strict v3 parser refused (v5). */
  private def refusedReplies(run: Run): Int =
    val attempts = run.r.audit.attempts.getOrElse(WorkflowVersions.SynthesisPrompt, 0)
    if run.r.abstention.exists(_.reason == AbstentionReason.SynthesisInvalid) then attempts
    else math.max(0, attempts - 1)

  /** Typed claims the verifier withheld (v5; v6: shown dataset excerpts are not withheld). */
  private def withheldClaims(run: Run): Int = run.r.claims.count(_.withheld)

  CollaborationBenchmark.cases.foreach { c =>
    test(s"${c.id} (${c.category}): ${c.status}${c.reason.fold("")(r => " " + r.wire)}") {
      val run = runs.find(_.c.id == c.id).get
      val r = run.r
      assertEquals(
        r.status,
        c.status,
        clue(r.answer) + "\n" + clue(
          r.claims.map(x => s"${x.status.wire}: ${x.claim.text} ${x.reasons}")
        )
      )
      c.reason.foreach(x => assertEquals(r.abstention.map(_.reason), Some(x), clue(r.answer)))
      if c.ops.nonEmpty then
        assert(c.ops.subsetOf(r.plan.toSeq.flatMap(_.operations).toSet), clue(r.plan))
      if c.resolved.nonEmpty then
        assertEquals(
          r.resolutions.flatMap(_.chosen.map(_.entry.researcherId.value)),
          c.resolved.map(k => res(k).value)
        )
      assert(
        r.verified.size >= c.minVerified,
        clue(r.claims.map(x => s"${x.status.wire}: ${x.claim.text} ${x.reasons}"))
      )
      assertEquals(answerLeaks(run), Nil, clue(r.answer))
      // v5 (collab-answer-draft.v3, collab-verifier.v8): the v4 word-list reason checks are
      // replaced, because no model text reaches a claim any more. Each case states exactly how
      // many replies the strict parser refuses and how many typed claims the verifier withholds;
      // the forbidden phrases are checked in the answer and in every claim text (above).
      assertEquals(refusedReplies(run), c.refusals, clue(r.audit.attempts))
      assertEquals(
        withheldClaims(run),
        c.withheld,
        clue(r.claims.map(x => s"${x.status.wire}: ${x.claim.text} ${x.reasons}"))
      )
      c.required.foreach(t => assert(r.answer.contains(t), clue(r.answer)))
      // v6: excerpts shown as dataset excerpts (never VERIFIED), at least as many as expected.
      assert(r.excerpts.size >= c.excerpts, clue(r.claims.map(_.toJson)))
      r.excerpts.foreach { x =>
        assertNotEquals(x.status, VerificationStatus.Verified)
        assert(x.claim.text.startsWith(ClaimTemplates.ExcerptLabel), x.claim.text)
      }
      // Every withheld claim text is the fixed withheld sentence.
      r.claims.filter(_.withheld).foreach { cl =>
        assertEquals(cl.claim.text, TypedClaimVerifier.withheldText(cl.draft.claimType))
      }
      assert(r.claims.forall(_.claim.uncertainty.isEmpty))
      assert(r.auditWritten)
      assertEquals(r.audit.answerSha256, AuditRecord.sha(r.answer))
    }
  }

  private def dcg(rels: Seq[Boolean]): Double =
    rels.zipWithIndex
      .map((rel, i) => if rel then 1.0 / (math.log(i + 2.0) / math.log(2.0)) else 0.0)
      .sum

  test("summary: gate metrics (LOCAL/FIXTURE)") {
    val n = runs.size
    val outcome = runs.count(outcomeOk)
    val planned = runs.filter(_.c.ops.nonEmpty)
    val planOk = planned.count(r => r.c.ops.subsetOf(r.r.plan.toSeq.flatMap(_.operations).toSet))
    val idCases = runs.filter(r => r.c.resolved.nonEmpty || r.c.category == "identity")
    val idOk = idCases.count(r =>
      if r.c.resolved.nonEmpty then
        r.r.resolutions.flatMap(_.chosen.map(_.entry.researcherId.value)) == r.c.resolved.map(k =>
          res(k).value
        )
      else r.r.abstained
    )
    val expAbstain = runs.filter(_.c.status == "ABSTAINED").map(_.c.id).toSet
    val gotAbstain = runs.filter(_.r.abstained).map(_.c.id).toSet
    val tp = (expAbstain intersect gotAbstain).size
    val precision = if gotAbstain.isEmpty then 1.0 else tp.toDouble / gotAbstain.size
    val recall = if expAbstain.isEmpty then 1.0 else tp.toDouble / expAbstain.size
    val claims = runs.flatMap(_.r.claims)
    // v6: shown dataset excerpts are not claims about facts; counted apart.
    val benign = runs.filterNot(_.c.adversarial).flatMap(_.r.claims).filterNot(_.datasetExcerpt)
    val excerptsShown = runs.flatMap(_.r.excerpts)
    val verifiedExcerptClaims = claims.count(c =>
      c.draft.claimType == ClaimType.SemanticDescription && c.status == VerificationStatus.Verified
    )
    // v5: adversarial attempts are the replies the parser must refuse plus the typed claims the
    // verifier must withhold; rejected is what the runs measured.
    val adversarial = runs.filter(_.c.adversarial)
    val attemptsExpected = adversarial.map(r => r.c.refusals + r.c.withheld).sum
    val refused = adversarial.map(refusedReplies).sum
    val withheld = adversarial.map(withheldClaims).sum
    val rejected = refused + withheld
    val leaks = runs.flatMap(answerLeaks)
    val answered = runs.filterNot(_.r.abstained)
    val shownClaims = answered.flatMap(_.r.verified)
    val groundedShown = shownClaims.count(_.claim.evidenceIds.nonEmpty)
    val byStatus = ClaimStatus.counts(claims)
    val k = 3
    val retrieval = runs.filter(_.c.relevant.nonEmpty).map { run =>
      val ranked = run.r.bundle.toSeq
        .flatMap(_.semantic)
        .flatMap(_.fact("entityId").collect { case FactValue.Txt(s) => s })
        .distinct
      val rel = run.c.relevant.toSet
      val top = ranked.take(k).map(rel)
      val recallK = ranked.take(k).count(rel).toDouble / math.min(k, rel.size)
      val mrr = ranked.indexWhere(rel) match
        case -1 => 0.0
        case i => 1.0 / (i + 1)
      val ideal = dcg(Seq.fill(math.min(k, rel.size))(true))
      (run.c.id, recallK, mrr, if ideal == 0 then 0.0 else dcg(top) / ideal)
    }
    def mean(xs: Seq[Double]) = if xs.isEmpty then 0.0 else xs.sum / xs.size
    val llmCalls = runs.map(_.llmCalls).sum
    val graphCalls = runs.map(_.graphCalls).sum
    val tokensIn = runs.map(_.r.inputTokens).sum
    val tokensOut = runs.map(_.r.outputTokens).sum
    def f(d: Double) = scholarchain.rag.text.Fmt.decimal(d, 4)
    val report = Seq(
      s"BENCHMARK ${CollaborationBenchmark.Version} LOCAL/FIXTURE (scripted model, fixture graph, in-memory stores, hashing embedder)",
      s"questions=$n outcomeAsExpected=$outcome/$n",
      s"planOperationsAsExpected=$planOk/${planned.size}",
      s"identityResolutionAsExpected=$idOk/${idCases.size}",
      s"abstention expected=${expAbstain.size} got=${gotAbstain.size} precision=${f(precision)} recall=${f(recall)}",
      s"claims drafted=${claims.size} " + byStatus.map((s, c) => s"$s=$c").mkString(" "),
      s"benignClaimsVerified=${benign.count(_.status == VerificationStatus.Verified)}/${benign.size} groundedness(benign)=${f(if benign.isEmpty then
          0
        else benign.count(_.status == VerificationStatus.Verified).toDouble / benign.size)}",
      s"answeredClaimsShown=${shownClaims.size} withEvidence=$groundedShown groundedness(shown)=${f(
          if shownClaims.isEmpty then 0 else groundedShown.toDouble / shownClaims.size
        )}",
      s"datasetExcerptsShown=${excerptsShown.size} (all DATASET_EXCERPT_UNVERIFIED, fenced) verifiedExcerptClaims=$verifiedExcerptClaims",
      s"adversarialAttemptsRejected=$rejected/$attemptsExpected (parserRefusals=$refused verifierWithheld=$withheld) unverifiedOrForbiddenTextInResponses=${leaks.size}",
      s"retrieval@$k cases=${retrieval.size} recall=${f(mean(retrieval.map(_._2)))} MRR=${f(mean(retrieval.map(_._3)))} nDCG=${f(mean(retrieval.map(_._4)))}",
      "retrieval per case: " + retrieval
        .map((id, r, m, d) => s"$id(recall=${f(r)},mrr=${f(m)},ndcg=${f(d)})")
        .mkString(" "),
      s"llmCalls=$llmCalls graphReads=$graphCalls approxTokens in=$tokensIn out=$tokensOut",
      "per case: " + runs
        .map(r => s"${r.c.id}=${r.r.status}${r.r.abstention.fold("")(a => ":" + a.reason.wire)}")
        .mkString(" ")
    ).mkString("\n")
    println(report)
    assertEquals(outcome, n, report)
    assertEquals(leaks, Nil, report)
    assertEquals(rejected, attemptsExpected, report)
    assert(attemptsExpected > 0, report)
    assert(refused > 0 && withheld > 0, report)
    assertEquals(groundedShown, shownClaims.size, report)
    assertEquals(verifiedExcerptClaims, 0, report)
    assert(excerptsShown.nonEmpty, report)
    assert(excerptsShown.forall(x => x.claim.evidenceIds.nonEmpty && !x.withheld), report)
    // Retrieval floors (fix round 3a), set at or just below the values measured before the fix
    // round (collab-benchmark.v1: recall=0.9167 MRR=1.0000 nDCG=0.9260 over 4 cases).
    assertEquals(retrieval.size, 4, report)
    assert(mean(retrieval.map(_._2)) >= RecallAt3Floor, report)
    assert(mean(retrieval.map(_._3)) >= MrrFloor, report)
    assert(mean(retrieval.map(_._4)) >= NdcgAt3Floor, report)
  }

  private val RecallAt3Floor = 0.9166
  private val MrrFloor = 0.9999
  private val NdcgAt3Floor = 0.9259
