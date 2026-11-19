package scholarchain.core

import scholarchain.core.ids.*
import scholarchain.core.model.*
import scholarchain.core.validation.AwsNames
import scholarchain.core.wire.{SchemaVersions, Wire}

/** Contract tests for the Phase 7 runtime-store contracts: the vector key, [[VectorMetadata]],
  * [[RunLedgerEntry]], and [[ArtifactRecord]]. Round trips and frozen goldens are in
  * `WireContractSuite`; this suite covers the rules and the decode failure modes.
  */
class StoreContractSuite extends munit.FunSuite:
  import Fixtures.*

  private def rejects[A](result: Either[List[CoreError], A])(
      pf: PartialFunction[CoreError, Boolean]
  )(using loc: munit.Location): Unit =
    result match
      case Right(a) => fail(s"expected rejection, got $a")
      case Left(errors) =>
        assert(errors.exists(e => pf.applyOrElse(e, _ => false)), s"unexpected errors: $errors")

  private def invalid(field: String): PartialFunction[CoreError, Boolean] = {
    case CoreError.InvalidField(f, _) => f == field
  }

  // ---- vector key ----------------------------------------------------------------------

  private def key(
      index: String = ResearcherProfileIndex,
      t: VectorDocumentType = VectorDocumentType.ResearcherProfile,
      entity: String = r1.value,
      window: TimeWindow = TimeWindow(2016, 2020),
      chunk: Int = 0
  ) = StableIds.vectorKey(index, t, entity, window, chunk)

  // Cross-checked outside the JVM with macOS `shasum -a 256`:
  //   printf '%s' '26:scholarchain/vector-key/v121:researcher-profile-v118:researcher-profile36:res:9d92d17d3c8081576f9c015f20973c6c4:20164:20201:0' | shasum -a 256
  //   -> 217f9f85b00387e7d1df73d9450456d8d36081e7032aa5e1e12b0e4770056aa2
  test("vector key golden value") {
    assertEquals(IdKind.Vector.tag, "scholarchain/vector-key/v1")
    assertEquals(r1.value, "res:9d92d17d3c8081576f9c015f20973c6c")
    assertEquals(key().orFail.value, "vec:217f9f85b00387e7d1df73d9450456d8")
    assertEquals(
      vectorMetadata.vectorKey(ResearcherProfileIndex),
      Right(key().orFail)
    )
  }

  test("the vector key is deterministic") {
    assertEquals(key(), key())
    assertEquals(key().map(_.value), key().map(_.value))
  }

  test("the vector key is unique across index, document type, entity, window, and chunk") {
    val variants = Seq(
      key(),
      key(index = "researcher-profile-v2"),
      key(index = "paper-abstract-v1"),
      key(t = VectorDocumentType.PaperAbstract),
      key(entity = r2.value),
      key(window = TimeWindow(2011, 2015)),
      key(window = TimeWindow(2016, 2021)),
      key(window = BaselineWindow),
      key(chunk = 1),
      key(chunk = 10)
    ).map(_.orFail.value)
    assertEquals(variants.distinct.size, variants.size)
  }

  test("window and chunk digits cannot be confused (length-prefixed parts)") {
    // 2016-2020 chunk 11 vs 2016-20201 chunk 1 would collide under plain concatenation.
    assertNotEquals(
      key(window = TimeWindow(2016, 2020), chunk = 11).orFail,
      key(window = TimeWindow(2016, 20201), chunk = 1).orFail
    )
  }

  test("the vector key rejects bad inputs") {
    rejects(key(index = "Researcher_Profile").left.map(List(_)))(invalid("indexName"))
    rejects(key(entity = " ").left.map(List(_)))(invalid("entityId"))
    rejects(key(chunk = -1).left.map(List(_)))(invalid("chunkOrdinal"))
    assertEquals(
      key(window = TimeWindow(2020, 2016)),
      Left(CoreError.InvalidTimeWindow(2020, 2016))
    )
  }

  test("VectorKey parses only vec: IDs and is not a generic record reference") {
    val k = key().orFail
    assertEquals(VectorKey.parse(k.value), Right(k))
    assert(VectorKey.parse("vec:XYZ").isLeft)
    assert(VectorKey.parse(r1.value).isLeft)
    assert(StableRef.parse(k.value).isLeft)
    val json = upickle.default.write(k)
    assertEquals(upickle.default.read[VectorKey](json), k)
  }

  // ---- S3 Vectors naming rule ----------------------------------------------------------

  test("S3 Vectors index names: 3-63 lowercase letters, digits, hyphens, dots") {
    VectorDocumentType.all.foreach(t => assert(AwsNames.isVectorIndex(t.defaultIndexName), t))
    Seq("abc", "a.b-c", "index-1.v2", "a" * 63).foreach(n => assert(AwsNames.isVectorIndex(n), n))
    Seq("ab", "a" * 64, "Index", "idx_1", "-idx", "idx-", ".idx", "idx.", "idx 1", "", null)
      .foreach(n => assert(!AwsNames.isVectorIndex(n), String.valueOf(n)))
  }

  test("S3 Vectors bucket names exclude dots") {
    assert(AwsNames.isVectorBucket("scholarchain-vectors-dev"))
    assert(!AwsNames.isVectorBucket("scholarchain.vectors"))
    assert(AwsNames.isS3Bucket("scholarchain.vectors"))
  }

  // ---- VectorMetadata ------------------------------------------------------------------

  test("VectorMetadata carries no long-text field") {
    val fields = ujson.read(Wire.encode(vectorMetadata)).obj.keySet
    assert(
      !fields.exists(f => f.toLowerCase.contains("text") && f != "textSha256" && f != "textUri")
    )
    assert(!Wire.encode(vectorMetadata).contains(VectorProfileText))
  }

  test("VectorMetadata: an unknown field is ignored, as for every core record") {
    val v = ujson.read(Wire.encode(vectorMetadata))
    v("futureField") = "x"
    assertEquals(Wire.decode[VectorMetadata](v.render()), Right(vectorMetadata))
  }

  test("VectorMetadata: a missing field is a decode failure") {
    Seq("entityId", "textSha256", "runId", "researcherId", "topicIds").foreach { f =>
      val v = ujson.read(Wire.encode(vectorMetadata))
      v.obj.remove(f)
      rejects(Wire.decode[VectorMetadata](v.render())) { case CoreError.DecodeFailure(t, _) =>
        t == "VectorMetadata"
      }
    }
  }

  test("VectorMetadata: a missing or unsupported schema version is rejected") {
    val v = ujson.read(Wire.encode(vectorMetadata))
    v("schemaVersion") = 2
    assertEquals(
      Wire.decode[VectorMetadata](v.render()),
      Left(List(CoreError.UnsupportedSchemaVersion("VectorMetadata", Some(2), List(1))))
    )
    v.obj.remove("schemaVersion")
    assertEquals(
      Wire.decode[VectorMetadata](v.render()),
      Left(List(CoreError.UnsupportedSchemaVersion("VectorMetadata", None, List(1))))
    )
  }

  test("VectorMetadata: malformed values are rejected") {
    def set(f: String, value: ujson.Value) =
      val v = ujson.read(Wire.encode(vectorMetadata))
      v(f) = value
      Wire.decode[VectorMetadata](v.render())
    rejects(set("documentType", "researcher_profile")) { case CoreError.UnknownEnumValue(e, _) =>
      e == "VectorDocumentType"
    }
    rejects(set("runId", "run:nothex")) { case CoreError.MalformedId(k, _, _) => k == "run" }
    rejects(set("topicIds", ujson.Arr("inst:" + "0" * 32))) { case CoreError.MalformedId(k, _, _) =>
      k == "topic"
    }
    // upickle accepts a numeric string for an Int (as for every core record); a non-number fails.
    rejects(set("windowStart", "early")) { case CoreError.DecodeFailure(_, _) => true }
    rejects(set("topicIds", "topic:" + "0" * 32)) { case CoreError.DecodeFailure(_, _) => true }
    rejects(set("textSha256", "sha256:ABC"))(invalid("textSha256"))
    rejects(set("textUri", "semantic-context/x.txt"))(invalid("textUri"))
    rejects(set("chunkOrdinal", -1))(invalid("chunkOrdinal"))
    rejects(set("windowStart", 2021)) { case CoreError.InvalidTimeWindow(2021, 2020) => true }
    rejects(set("embeddingModelVersion", ""))(invalid("embeddingModelVersion"))
  }

  test("VectorMetadata: document-type rules") {
    val m = vectorMetadata
    rejects(Wire.validate(m.copy(researcherId = None)))(invalid("researcherId"))
    rejects(Wire.validate(m.copy(entityId = r2.value)))(invalid("entityId"))
    rejects(Wire.validate(m.copy(topicIds = Seq(topic.topicId, topic.topicId))))(
      invalid("topicIds")
    )
    val paper = m.copy(
      documentType = VectorDocumentType.PaperAbstract,
      entityId = w1.value,
      researcherId = None,
      communityId = None
    )
    assertEquals(Wire.validate(paper), Right(paper))
    rejects(Wire.validate(paper.copy(entityId = "community-0007")))(invalid("entityId"))
    val community = m.copy(
      documentType = VectorDocumentType.CollaborationCommunity,
      entityId = "community-0007",
      researcherId = None
    )
    assertEquals(Wire.validate(community), Right(community))
    rejects(Wire.validate(community.copy(communityId = None)))(invalid("communityId"))
    val path = m.copy(
      documentType = VectorDocumentType.CollaborationPath,
      entityId = "pair-0001",
      researcherId = None,
      communityId = None,
      windowStart = BaselineWindow.startYear,
      windowEnd = BaselineWindow.endYear
    )
    assertEquals(Wire.validate(path), Right(path))
  }

  // ---- RunLedgerEntry ------------------------------------------------------------------

  private val started = runLedgerEntry.copy(
    status = RunStatus.Started,
    finishedAt = None,
    provenanceUri = None
  )
  private val failed = runLedgerEntry.copy(
    status = RunStatus.Failed,
    provenanceUri = None,
    failureReason = Some("export step failed: 3 parquet files missing")
  )

  test("RunLedgerEntry: each status has a valid form that round-trips") {
    Seq(runLedgerEntry, started, failed).foreach { e =>
      assertEquals(Wire.validate(e), Right(e))
      assertEquals(Wire.decode[RunLedgerEntry](Wire.encode(e)), Right(e))
    }
  }

  test("RunLedgerEntry: status rules") {
    rejects(Wire.validate(started.copy(finishedAt = Some(FinishedAt))))(invalid("finishedAt"))
    rejects(Wire.validate(runLedgerEntry.copy(provenanceUri = None)))(invalid("provenanceUri"))
    rejects(Wire.validate(runLedgerEntry.copy(finishedAt = None)))(invalid("finishedAt"))
    rejects(Wire.validate(runLedgerEntry.copy(failureReason = Some("x"))))(invalid("failureReason"))
    rejects(Wire.validate(failed.copy(failureReason = None)))(invalid("failureReason"))
    rejects(Wire.validate(failed.copy(failureReason = Some("  "))))(invalid("failureReason"))
    rejects(Wire.validate(failed.copy(failureReason = Some("x" * 1025))))(invalid("failureReason"))
  }

  test("RunLedgerEntry: malformed values are rejected") {
    rejects(Wire.validate(runLedgerEntry.copy(startedAt = "2026-11-17 09:00")))(
      invalid("startedAt")
    )
    rejects(Wire.validate(runLedgerEntry.copy(finishedAt = Some("2026-11-17T08:59:59Z"))))(
      invalid("finishedAt")
    )
    rejects(Wire.validate(runLedgerEntry.copy(provenanceUri = Some("_provenance.json"))))(
      invalid("provenanceUri")
    )
    rejects(Wire.validate(runLedgerEntry.copy(stage = "")))(invalid("stage"))
    val v = ujson.read(Wire.encode(runLedgerEntry))
    v("status") = "SUCCEEDED"
    assertEquals(
      Wire.decode[RunLedgerEntry](v.render()),
      Left(List(CoreError.UnknownEnumValue("RunStatus", "SUCCEEDED")))
    )
  }

  test("RunLedgerEntry: unknown fields are ignored, missing fields fail") {
    val v = ujson.read(Wire.encode(runLedgerEntry))
    v("extra") = 1
    assertEquals(Wire.decode[RunLedgerEntry](v.render()), Right(runLedgerEntry))
    v.obj.remove("status")
    rejects(Wire.decode[RunLedgerEntry](v.render())) { case CoreError.DecodeFailure(_, _) => true }
    rejects(Wire.decode[RunLedgerEntry]("[]")) { case CoreError.DecodeFailure(_, _) => true }
    rejects(Wire.decode[RunLedgerEntry]("{")) { case CoreError.MalformedJson(_) => true }
  }

  // ---- ArtifactRecord ------------------------------------------------------------------

  test("ArtifactRecord: an unwindowed artifact without checksum is valid") {
    val a = artifactRecord.copy(window = None, contentChecksum = None)
    assertEquals(Wire.decode[ArtifactRecord](Wire.encode(a)), Right(a))
  }

  test("ArtifactRecord: malformed values are rejected") {
    val a = artifactRecord
    rejects(Wire.validate(a.copy(uri = "graph/x")))(invalid("uri"))
    rejects(Wire.validate(a.copy(provenanceUri = "")))(invalid("provenanceUri"))
    rejects(Wire.validate(a.copy(recordCount = -1)))(invalid("recordCount"))
    rejects(Wire.validate(a.copy(contentChecksum = Some("md5:abc"))))(invalid("contentChecksum"))
    rejects(Wire.validate(a.copy(artifactName = " x")))(invalid("artifactName"))
    rejects(Wire.validate(a.copy(format = "")))(invalid("format"))
    rejects(Wire.validate(a.copy(window = Some(TimeWindow(2020, 2016))))) {
      case CoreError.InvalidTimeWindow(2020, 2016) => true
    }
  }

  test("ArtifactRecord: unknown fields are ignored, missing fields fail") {
    val v = ujson.read(Wire.encode(artifactRecord))
    v("extra") = ujson.Arr()
    assertEquals(Wire.decode[ArtifactRecord](v.render()), Right(artifactRecord))
    v.obj.remove("provenanceUri")
    rejects(Wire.decode[ArtifactRecord](v.render())) { case CoreError.DecodeFailure(_, _) => true }
  }

  test("new contracts are v1 and registered") {
    assertEquals(SchemaVersions.VectorMetadata.current, 1)
    assertEquals(SchemaVersions.RunLedgerEntry.current, 1)
    assertEquals(SchemaVersions.ArtifactRecord.current, 1)
    val names = RecordContracts.all.map(_.recordType)
    Seq("VectorMetadata", "RunLedgerEntry", "ArtifactRecord").foreach(n =>
      assert(names.contains(n))
    )
  }
