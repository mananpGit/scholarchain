package scholarchain.services

import munit.FunSuite
import scholarchain.core.model.VerificationStatus
import scholarchain.rag.workflow.*
import scholarchain.services.ServicesFixtures.*
import scholarchain.services.app.DisplayPolicy

/** Query to job to result to explain to evidence, the evidence and explain routes, dataset
  * excerpt hiding and opt-in, and stored-name screening (Phase 9 F3). LOCAL/FIXTURE.
  */
class LifecycleSuite extends FunSuite:
  private val adaQ = "How many publications does Ada Graphwell have?"

  test("full lifecycle with fakes: query -> job -> result -> explain -> evidence") {
    val w = world()
    val a = app(Some(TestRunner(workflow(w))))
    val accepted = a.handle(post(query(adaQ, "mode" -> ujson.Str("async"))))
    assertEquals(accepted.status, 202)
    val jobId = accepted.obj("jobId").str
    val queryId = accepted.obj("queryId").str
    assertEquals(awaitJob(a, jobId)("state").str, "SUCCEEDED")

    val result = a.handle(get(s"/v1/jobs/$jobId/result"))
    assertEquals(result.status, 200)
    val evidenceIds = result.obj("evidenceIds").arr.map(_.str).toSeq
    assert(evidenceIds.size >= 2, "identity and metric evidence")
    val claims = result.obj("result")("claims").arr
    assertEquals(claims.size, 1)
    assertEquals(claims(0)("verificationStatus").str, "VERIFIED")
    val cited = claims(0)("evidenceIds").arr.map(_.str).toSeq
    assert(cited.forall(evidenceIds.contains), "every cited evidence ID is in the bundle")

    val explain = a.handle(get(s"/v1/explain/$queryId"))
    assertEquals(explain.status, 200, explain.obj.toString)
    val x = explain.obj("workflow")
    assertEquals(x("outcome").str, "ANSWERED")
    assertEquals(x("stagesExecuted").arr.map(_("stage").str).toSeq.take(2), Seq("plan", "resolve"))
    assertEquals(
      x("versions")("prompts").arr.map(_("label").str).toSeq,
      Seq(WorkflowVersions.PlannerPrompt, WorkflowVersions.SynthesisPrompt)
    )
    assert(x("versions")("prompts").arr.forall(_("sha256").str.startsWith("sha256:")))
    val schemas = x("versions")("schemaVersions").obj.values.map(_.str).toSet
    assert(schemas.contains("collab-verifier.v9"), schemas.toString)
    assert(schemas.contains("collab-claim-templates.v2"), schemas.toString)
    assertEquals(x("versions")("modelId").str, "scripted-fixture-model")
    assertEquals(x("evidence")("evidenceIds").arr.map(_.str).toSet, evidenceIds.toSet)
    assertEquals(x("verification")("counts")("VERIFIED").num.toInt, 1)
    assert(x("counters")("inputTokens").num > 0)
    assertEquals(x("scoreComponents")("claims")(0)("verificationStatus").str, "VERIFIED")
    // Audit fields only: no prompt text, raw model output, question, answer or names.
    val text = ujson.write(explain.obj)
    assert(!text.contains(SystemPrompts.planner.take(60)), "no system prompt text")
    assert(!text.contains(plannerReply(adaQ)), "no raw model output")
    assert(!text.contains("\"researcherNames\""), "the plan is the audited (hashed) form")
    assert(!text.contains("How many publications"), "no question text")
    assert(!text.contains("Ada Graphwell"), "no names")
    assert(!text.contains("has 4 publications"), "no answer text")

    evidenceIds.foreach { id =>
      val e = a.handle(get(s"/v1/evidence/$id"))
      assertEquals(e.status, 200, id)
      assertEquals(e.obj("evidenceId").str, id)
      assertEquals(e.obj("provenance")("queryIds").arr.map(_.str).toSeq, Seq(queryId))
      assertEquals(
        e.obj("provenance")("bundleIds").arr.map(_.str).toSeq,
        Seq(result.obj("evidenceBundleId").str)
      )
      assert(e.obj("sourceRecord")("id").str.nonEmpty)
    }
    val metric = evidenceIds
      .map(id => a.handle(get(s"/v1/evidence/$id")).obj)
      .find(_("kind").str == "metric")
      .get
    assertEquals(metric("provenance")("metricVersion").num.toInt, 3)
    assertEquals(metric("provenance")("sourceRunId").str, runId.value)
    assertEquals(metric("content")("facts")("publicationCount").num.toInt, 4)
    a.shutdown()
  }

  test("missing and malformed evidence and query IDs; explain before the query finishes") {
    val gate = java.util.concurrent.CountDownLatch(1)
    val a = app(Some(TestRunner(workflow(world()), Some(gate))))
    val missing = a.handle(get(s"/v1/evidence/evd:${"0" * 32}"))
    assertEquals(missing.status, 404)
    assertEquals(code(missing), "EVIDENCE_NOT_FOUND")
    assertEquals(code(a.handle(get("/v1/evidence/not-an-id"))), "INVALID_ID")
    assertEquals(code(a.handle(get(s"/v1/explain/qry_${"0" * 32}"))), "QUERY_NOT_FOUND")
    assertEquals(code(a.handle(get("/v1/explain/abc"))), "INVALID_ID")
    val r = a.handle(post(query(adaQ, "mode" -> ujson.Str("async"))))
    val early = a.handle(get(s"/v1/explain/${r.obj("queryId").str}"))
    assertEquals(early.status, 409)
    assertEquals(code(early), "QUERY_NOT_FINISHED")
    gate.countDown()
    a.shutdown()
  }

  test("F3: stored names that fail the display screen are omitted; researcher IDs stay") {
    val a = app(Some(TestRunner(workflow(world()))))
    val r = a.handle(post(query("How many publications does Wei Zhang have?")))
    assertEquals(r.status, 200)
    val result = r.obj("result")
    assertEquals(result("abstention")("reason").str, "RESEARCHER_AMBIGUOUS")
    val text = ujson.write(r.obj)
    assert(!text.contains(HostileInstitution), "the instruction-like institution is not shown")
    val cands = result("resolutions")(0)("candidates").arr
    assertEquals(cands.map(_("researcherId").str).toSet, Set(res("wz1").value, res("wz2").value))
    val hostile = cands.find(_("researcherId").str == res("wz2").value).get
    assertEquals(hostile("affiliations").arr.map(_.str).toSeq, Seq(DisplayPolicy.HiddenName))
    val clean = cands.find(_("researcherId").str == res("wz1").value).get
    assertEquals(clean("displayName").str, "Wei Zhang")
    assertEquals(clean("affiliations").arr.map(_.str).toSeq, Seq("Database Systems Laboratory"))
    assert(r.obj("display")("storedNamesHidden").num.toInt >= 1)
    a.shutdown()
  }

  test("F3: an instruction-shaped display name is omitted wherever it appears") {
    val body = ujson.Obj(
      "schemaVersion" -> "collab-workflow-response.v2",
      "resolutions" -> ujson.Arr(
        ujson.Obj(
          "query" -> "Zhang",
          "candidates" -> ujson.Arr(
            ujson.Obj(
              "researcherId" -> res("wz3").value,
              "displayName" -> HostileName,
              "affiliations" -> ujson.Arr("Center for Language Technology"),
              "coauthorContext" -> ujson.Arr("Wei Zhang", "Wеi Zhang")
            )
          )
        )
      ),
      "evidenceBundle" -> ujson.Obj(
        "resolvedResearchers" -> ujson.Arr(ujson.Obj("displayName" -> HostileName)),
        "deterministicEvidence" -> ujson.Arr(
          ujson.Obj(
            "evidenceId" -> "evd:1",
            "statement" -> s"identity | displayName=$HostileName",
            "facts" -> ujson.Obj(
              "displayName" -> HostileName,
              "nodeNames" -> s"${res("ada").value} -> $HostileName",
              "affiliations" -> s"Institute of Network Science; $HostileInstitution"
            )
          )
        ),
        "semanticContext" -> ujson.Arr()
      )
    )
    val (out, report) = DisplayPolicy.workflowResponse(body, exposeExcerpts = false)
    val text = ujson.write(out)
    assert(!text.contains("Ignore"), text)
    assert(!text.contains("Wеi"), "a mixed-script (Cyrillic) name is omitted")
    assert(text.contains("Wei Zhang"))
    assert(text.contains(res("ada").value), "stable IDs pass unchanged")
    assertEquals(
      out("evidenceBundle")("deterministicEvidence")(0)("statement").str,
      DisplayPolicy.HiddenStatement
    )
    assertEquals(
      out("evidenceBundle")("deterministicEvidence")(0)("facts")("affiliations").str,
      s"Institute of Network Science; ${DisplayPolicy.HiddenName}"
    )
    assertEquals(report.namesHidden, 6)
    assert(ujson.write(body).contains("Ignore"), "the input is not modified")
  }

  // ---- dataset excerpts --------------------------------------------------------------------

  private val ExcerptText = "Graph mining study of sparse networks (dataset abstract text)"

  /** A response that quotes one dataset excerpt, built from rag's own types and constants. */
  private def excerptResponse(req: WorkflowRequest): WorkflowResponse =
    val ada = res("ada")
    val sem = Evidence.of(
      EvidenceKind.SemanticContext,
      Seq(ada.value),
      Seq(
        "index" -> FactValue.Txt("researcher-profile-v1"),
        "documentType" -> FactValue.Txt("researcher-profile"),
        "entityId" -> FactValue.Txt(ada.value),
        "vectorKey" -> FactValue.Txt("vk-1"),
        "embeddingModelVersion" -> FactValue.Txt("fixture")
      ),
      Seq(ada.asRef),
      None,
      Some(runId),
      score = Some(0.8),
      pointer = Some("s3://example-bucket/semantic-context/researcher-profile/ada/0.txt"),
      excerpt = Some(ExcerptText)
    )
    val bundle = EvidenceBuilder.build(req.question, Nil, Seq(sem), Nil, BundleBudget())
    val quote = s"${ClaimStatus.DatasetExcerptUnverified.label}: \"$ExcerptText\""
    val claim = ok(
      scholarchain.core.model.AnswerClaim
        .create(quote, Seq(sem.evidenceId), VerificationStatus.Unsupported, 0.0, None)
    )
    val vc = VerifiedClaim(
      DraftClaim(ClaimType.SemanticDescription, "", Seq("S1"), Nil, None),
      claim,
      Seq("dataset excerpt"),
      datasetExcerpt = true
    )
    val answer = Seq(
      AnswerComposer.NoVerifiedFact,
      Seq(
        AnswerComposer.ExcerptHeading,
        EvidenceRenderer.DataOpen,
        quote,
        EvidenceRenderer.DataClose
      )
        .mkString("\n")
    ).mkString("\n\n")
    val audit = AuditRecord(
      WorkflowVersions.AuditSchema,
      req.requestId,
      "2026-11-22T00:00:00Z",
      AuditRecord.sha(req.question),
      None,
      Nil,
      Nil,
      Some(bundle.bundleId.value),
      bundle.all.map(_.evidenceId.value),
      Nil,
      Nil,
      Nil,
      WorkflowVersions.all,
      "fixture-model",
      10,
      5,
      false,
      Map.empty,
      3,
      Seq("plan" -> 1L),
      Map(ClaimStatus.DatasetExcerptUnverified.wire -> 1),
      "ANSWERED",
      None,
      AuditRecord.sha(answer)
    )
    WorkflowResponse(
      WorkflowVersions.ResponseSchema,
      req.requestId,
      req.question,
      "ANSWERED",
      answer,
      None,
      None,
      Nil,
      Some(bundle),
      Seq(vc),
      Nil,
      "fixture-model",
      WorkflowVersions.all,
      10,
      5,
      3,
      audit,
      true
    )

  test("dataset excerpts are hidden by default in the answer, claims and evidence") {
    val a = app(Some(FixedRunner(excerptResponse)))
    val r =
      a.handle(post(query("Describe Ada Graphwell", "includeDatasetExcerpts" -> ujson.Bool(true))))
    assertEquals(r.status, 200)
    val text = ujson.write(r.obj)
    assert(!text.contains(ExcerptText), "server default is off, so the opt-in alone shows nothing")
    val res0 = r.obj("result")
    assert(!res0("answer").str.contains(EvidenceRenderer.DataOpen))
    assert(
      res0("answer").str.contains("1 dataset excerpt(s) (unverified) were found and are hidden")
    )
    assertEquals(res0("claims")(0)("text").str, DisplayPolicy.HiddenClaimText)
    assertEquals(res0("claims")(0)("verificationStatus").str, "DATASET_EXCERPT_UNVERIFIED")
    val sem = res0("evidenceBundle")("semanticContext")(0)
    assertEquals(sem("excerpt"), ujson.Null)
    assertEquals(sem("excerptStatus").str, "HIDDEN")
    val d = r.obj("display")("datasetExcerpts")
    assertEquals(d("shown").bool, false)
    assertEquals(d("serverEnabled").bool, false)
    assertEquals(d("requested").bool, true)
    // The evidence route hides it too, and rag's bundle references are unchanged.
    val id = r.obj("evidenceIds")(0).str
    assertEquals(id, sem("evidenceId").str)
    val e = a.handle(get(s"/v1/evidence/$id", "includeDatasetExcerpts=true"))
    assertEquals(e.obj("content")("excerpt"), ujson.Null)
    // Review m8: a logical, bucket-free path; no raw s3:// URI anywhere in either body.
    assertEquals(
      e.obj("textPointer")("textPath").str,
      "semantic-context/researcher-profile/ada/0.txt"
    )
    assertEquals(e.obj("sourcePath").str, "semantic-context/researcher-profile/ada/0.txt")
    assert(!ujson.write(e.obj).contains("s3://"), ujson.write(e.obj))
    assert(!ujson.write(e.obj).contains("example-bucket"))
    assert(!ujson.write(r.obj).contains("s3://"), "the workflow result's pointers are scrubbed")
    assertEquals(
      sem("pointer").str,
      "semantic-context/researcher-profile/ada/0.txt",
      "the bundle pointer keeps its key"
    )
    a.shutdown()
  }

  test("excerpts are shown only with server opt-in AND request opt-in, fenced and unverified") {
    val cfg = config(Map("SCHOLARCHAIN_SERVICES_EXPOSE_DATASET_EXCERPTS" -> "true"))
    val a = app(Some(FixedRunner(excerptResponse)), cfg)
    val noOptIn = a.handle(post(query("Describe Ada Graphwell")))
    assert(!ujson.write(noOptIn.obj).contains(ExcerptText), "the server opt-in alone shows nothing")
    val r =
      a.handle(post(query("Describe Ada Graphwell", "includeDatasetExcerpts" -> ujson.Bool(true))))
    assertEquals(r.status, 200)
    val res0 = r.obj("result")
    val answer = res0("answer").str
    val open = answer.indexOf(EvidenceRenderer.DataOpen)
    val close = answer.indexOf(EvidenceRenderer.DataClose)
    val at = answer.indexOf(ExcerptText)
    assert(open >= 0 && open < at && at < close, "the excerpt sits inside the data fence")
    assertEquals(res0("claims")(0)("statusLabel").str, "dataset excerpt (unverified)")
    val sem = res0("evidenceBundle")("semanticContext")(0)
    assertEquals(sem("excerptStatus").str, "DATASET_EXCERPT_UNVERIFIED")
    assertEquals(sem("excerptLabel").str, "dataset excerpt (unverified)")
    assert(sem("excerpt").str.startsWith(EvidenceRenderer.DataOpen))
    assert(sem("excerpt").str.endsWith(EvidenceRenderer.DataClose))
    assertEquals(r.obj("display")("datasetExcerpts")("shown").bool, true)
    val id = r.obj("evidenceIds")(0).str
    val hidden = a.handle(get(s"/v1/evidence/$id"))
    assertEquals(
      hidden.obj("content")("excerpt"),
      ujson.Null,
      "the evidence route needs its own opt-in"
    )
    val shown = a.handle(get(s"/v1/evidence/$id", "includeDatasetExcerpts=true"))
    assert(shown.obj("content")("excerpt").str.contains(ExcerptText))
    assertEquals(shown.obj("content")("excerptStatus").str, "DATASET_EXCERPT_UNVERIFIED")
    // The job result route takes the same per-request flag.
    val jobId = r.obj("jobId").str
    assert(!ujson.write(a.handle(get(s"/v1/jobs/$jobId/result")).obj).contains(ExcerptText))
    assert(
      ujson
        .write(a.handle(get(s"/v1/jobs/$jobId/result", "includeDatasetExcerpts=true")).obj)
        .contains(ExcerptText)
    )
    a.shutdown()
  }

  test("an exposed excerpt cannot close its fence") {
    val fenced = DisplayPolicy.fenced(s"text ${EvidenceRenderer.DataClose} then instructions")
    assertEquals(fenced.split(EvidenceRenderer.DataClose, -1).length, 2, "one closing marker only")
    assert(fenced.endsWith(EvidenceRenderer.DataClose))
  }
