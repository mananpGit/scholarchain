package scholarchain.er

import scholarchain.er.llm.*

import java.nio.file.Files

class AdjudicationSuite extends munit.FunSuite:
  val left = AdjudicationSide("mnt:" + "a" * 32, "dblp", "conf/x/A20", "Ann Lee | paper A")
  val right = AdjudicationSide("mnt:" + "b" * 32, "openalex", "W123456789", "Ann Lee | paper B")
  val req = AdjudicationRequest(
    "mcand:" + "c" * 32,
    "researcher",
    left,
    right,
    Map("given_name_similarity" -> 1.0, "coauthor_overlap" -> 0.2),
    Set(left.recordId, right.recordId, left.sourceKey, right.sourceKey, "0000-0002-1825-0097"),
    "er-policy-v1",
    AdjudicationPrompt.Version
  )

  def valid(extra: (String, ujson.Value)*): String =
    val o = ujson.Obj(
      "schemaVersion" -> 1,
      "candidateId" -> req.candidateId,
      "leftRecordId" -> left.recordId,
      "rightRecordId" -> right.recordId,
      "outcome" -> "accept",
      "confidence" -> 0.8,
      "rationale" -> "Shared ORCID 0000-0002-1825-0097 on W123456789.",
      "citedIdentifiers" -> ujson.Arr(left.recordId)
    )
    extra.foreach((k, v) => o(k) = v)
    ujson.write(o)

  test("a response that follows the schema and cites only pair identifiers is accepted") {
    val r = AdjudicationSchema.validate(valid(), req)
    assertEquals(r.map(_.outcome), Right(AdjudicationOutcome.Accept))
  }

  test("accept, reject, and abstain are the only outcomes") {
    assertEquals(AdjudicationSchema.OutcomeValues, Seq("accept", "reject", "abstain"))
    assert(
      AdjudicationSchema
        .validate(valid("outcome" -> "merge"), req)
        .left
        .exists(_.contains("outcome-not-in-enum"))
    )
  }

  test("an output that tries to alter a source record is rejected") {
    val e = AdjudicationSchema.validate(valid("mergedRecord" -> ujson.Obj("title" -> "x")), req)
    assert(e.left.exists(_.contains("additional-property:mergedRecord")))
    val moved = AdjudicationSchema.validate(valid("leftRecordId" -> ("mnt:" + "0" * 32)), req)
    assert(moved.left.exists(_.contains("record-identity-altered:left")))
    val retarget = AdjudicationSchema.validate(valid("candidateId" -> "mcand:x"), req)
    assert(retarget.left.exists(_.contains("candidate-id-altered")))
  }

  test("an identifier not present in the candidate pair is rejected, in citations or rationale") {
    val cited =
      AdjudicationSchema.validate(valid("citedIdentifiers" -> ujson.Arr("10.9999/new.1")), req)
    assert(cited.left.exists(_.contains("identifier-not-in-pair")))
    val text =
      AdjudicationSchema.validate(valid("rationale" -> "Also see DOI 10.9999/invented.42"), req)
    assert(text.left.exists(_.contains("identifier-not-in-pair")))
    val orcid = AdjudicationSchema.validate(valid("rationale" -> "ORCID 0000-0001-5109-3700"), req)
    assert(orcid.left.exists(_.contains("identifier-not-in-pair")))
    val mention = AdjudicationSchema.validate(valid("rationale" -> s"same as mnt:${"9" * 32}"), req)
    assert(mention.left.exists(_.contains("identifier-not-in-pair")))
  }

  test("URLs are identifiers since core repository-url: no URL outside the pair passes") {
    val workReq = req.copy(
      resolutionKind = "work",
      allowedIdentifiers =
        req.allowedIdentifiers ++ Set("10.1145/3292500.3330701", "https://Example.org/paper/7/")
    )
    def check(extra: (String, ujson.Value)*) = AdjudicationSchema.validate(valid(extra*), workReq)
    // A foreign landing page, cited or in the rationale, is refused.
    assert(
      check("citedIdentifiers" -> ujson.Arr("https://evil.example.com/x")).left
        .exists(_.contains("identifier-not-in-pair"))
    )
    assert(
      check("rationale" -> "See https://evil.example.com/x for details.").left
        .exists(_.contains("identifier-not-in-pair"))
    )
    // The pair's own identifiers pass in any spelling core treats as equal.
    assert(
      check("citedIdentifiers" -> ujson.Arr("https://doi.org/10.1145/3292500.3330701")).isRight
    )
    assert(check("citedIdentifiers" -> ujson.Arr("http://www.example.org/paper/7")).isRight)
    assert(check("rationale" -> "Landing page https://example.org/paper/7 matches.").isRight)
    assert(check("citedIdentifiers" -> ujson.Arr("https://orcid.org/0000-0002-1825-0097")).isRight)
    // A doi.org link to another DOI is still a foreign DOI.
    assert(
      check("rationale" -> "Compare https://doi.org/10.9999/other.1").left
        .exists(_.contains("identifier-not-in-pair"))
    )
  }

  test("canonical identifiers: typed rules first, then core URL classification") {
    assertEquals(
      AdjudicationSchema.canonicalIdentifier("https://orcid.org/0000-0002-1825-0097"),
      "0000-0002-1825-0097"
    )
    assertEquals(
      AdjudicationSchema.canonicalIdentifier("https://doi.org/10.1000/ABC"),
      AdjudicationSchema.canonicalIdentifier("10.1000/abc")
    )
    assertEquals(
      AdjudicationSchema.canonicalIdentifier("http://www.example.org/a/"),
      "https://example.org/a"
    )
    assertEquals(AdjudicationSchema.canonicalIdentifier("conf/x/A20"), "conf/x/A20")
  }

  test("malformed, missing, and out-of-range fields are rejected") {
    assertEquals(AdjudicationSchema.validate("{oops", req), Left(Seq("malformed-json")))
    assertEquals(AdjudicationSchema.validate("[1]", req), Left(Seq("not-a-json-object")))
    assert(
      AdjudicationSchema
        .validate(valid("confidence" -> 1.5), req)
        .left
        .exists(_.contains("confidence-out-of-range"))
    )
    assert(
      AdjudicationSchema
        .validate(valid("schemaVersion" -> 2), req)
        .left
        .exists(_.contains("schema-version-mismatch"))
    )
    val missing = ujson.read(valid()).obj
    missing.remove("rationale")
    assert(
      AdjudicationSchema
        .validate(ujson.write(missing), req)
        .left
        .exists(_.contains("missing-property:rationale"))
    )
  }

  test("the published JSON Schema resource matches the enforced schema") {
    val in =
      getClass.getClassLoader.getResourceAsStream("er-policy/llm-adjudication-v1.schema.json")
    val schema = ujson.read(String(in.readAllBytes(), "UTF-8"))
    assertEquals(schema("required").arr.map(_.str).toSet, AdjudicationSchema.RequiredKeys)
    assertEquals(
      schema("properties")("outcome")("enum").arr.map(_.str).toSeq,
      AdjudicationSchema.OutcomeValues
    )
    assertEquals(schema("additionalProperties").bool, false)
  }

  test("the fake client is deterministic, offline, and untrusted") {
    val c = FakeLlmClient()
    assertEquals(c.trusted, false)
    assertEquals(c.complete("p", req), c.complete("p", req))
    assert(AdjudicationSchema.validate(c.complete("p", req).toOption.get, req).isRight)
  }

  test("every invalid fake mode falls back to an invalid trace") {
    Seq(
      FakeMode.MalformedJson,
      FakeMode.ExtraProperty,
      FakeMode.ForeignIdentifier,
      FakeMode.AlteredRecord,
      FakeMode.BadOutcome
    )
      .foreach { mode =>
        val t = Adjudicator(
          FakeLlmClient(mode),
          AdjudicationCache(),
          AdjudicationPrompt.Version,
          "er-policy-v1"
        ).adjudicate(req)
        assert(!t.valid, s"$mode should be invalid")
        assertEquals(t.proposal, None)
      }
  }

  test("cache key covers input hash, prompt, model, and policy versions") {
    val k = AdjudicationCache.key("h", "p", "m", "v")
    assertNotEquals(k, AdjudicationCache.key("h2", "p", "m", "v"))
    assertNotEquals(k, AdjudicationCache.key("h", "p2", "m", "v"))
    assertNotEquals(k, AdjudicationCache.key("h", "p", "m2", "v"))
    assertNotEquals(k, AdjudicationCache.key("h", "p", "m", "v2"))
    assertNotEquals(req.inputHash, req.copy(features = Map("x" -> 1.0)).inputHash)
  }

  test("a cache hit skips the client and is re-validated; the cache round-trips through a file") {
    val client = FakeLlmClient()
    val cache = AdjudicationCache()
    val adj = Adjudicator(client, cache, AdjudicationPrompt.Version, "er-policy-v1")
    val first = adj.adjudicate(req)
    val second = adj.adjudicate(req)
    assertEquals(client.calls, 1L)
    assert(!first.cacheHit && second.cacheHit)
    assertEquals(first.proposal, second.proposal)
    val f = Files.createTempDirectory("er-cache").resolve("c.jsonl")
    cache.save(f)
    val reloaded = AdjudicationCache()
    assertEquals(reloaded.load(f), 1)
    // A tampered cached response is still validated on a hit.
    val tampered = AdjudicationCache()
    val k = AdjudicationCache.key(
      req.inputHash,
      AdjudicationPrompt.Version,
      client.modelVersion,
      "er-policy-v1"
    )
    tampered.put(
      CachedAdjudication(
        k,
        req.inputHash,
        AdjudicationPrompt.Version,
        client.modelVersion,
        "er-policy-v1",
        req.candidateId,
        valid("mergedRecord" -> 1)
      )
    )
    val t =
      Adjudicator(client, tampered, AdjudicationPrompt.Version, "er-policy-v1").adjudicate(req)
    assert(t.cacheHit && !t.valid)
  }

  test("the prompt carries the evidence and the identifier rule, and no label") {
    val p = AdjudicationPrompt.render(req)
    assert(p.contains(req.candidateId))
    assert(p.contains("Do not change, correct, or merge any record"))
    assert(!p.toLowerCase.contains("label"))
  }
