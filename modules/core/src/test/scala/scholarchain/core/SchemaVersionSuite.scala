package scholarchain.core

import scholarchain.core.model.*
import scholarchain.core.wire.{RecordContract, Wire}

class SchemaVersionSuite extends munit.FunSuite:
  import Fixtures.*

  private def withVersion(json: String, v: ujson.Value): String =
    val o = ujson.read(json)
    o("schemaVersion") = v
    o.render()

  private def without(json: String, key: String): String =
    val o = ujson.read(json)
    o.obj.remove(key)
    o.render()

  /** The registry, pinned. Changing a version must change this table and SchemaVersions notes. */
  private val expected: Map[String, (Int, Set[Int])] = Map(
    "Provenance" -> (2, Set(2)),
    "WorkRecord" -> (3, Set(3)),
    "AuthorMention" -> (3, Set(3)),
    "CanonicalResearcher" -> (3, Set(3)),
    "AuthorshipRecord" -> (3, Set(3)),
    "MatchDecision" -> (2, Set(2)),
    "PublicationTeam" -> (2, Set(2)),
    "CoauthorPairCandidate" -> (2, Set(2)),
    "CoauthorEdge" -> (3, Set(3)),
    "ResearcherMetrics" -> (4, Set(4)),
    "Venue" -> (3, Set(3)),
    "Institution" -> (3, Set(3)),
    "Topic" -> (3, Set(3)),
    "GraphNode" -> (3, Set(3)),
    "GraphEdge" -> (3, Set(3)),
    "EvidenceItem" -> (3, Set(3)),
    "EvidenceBundle" -> (3, Set(3)),
    "QueryPlan" -> (1, Set(1)),
    "AnswerClaim" -> (2, Set(2)),
    "AnswerResponse" -> (3, Set(3)),
    "MatchCandidate" -> (1, Set(1)),
    "BlockingKeyRecord" -> (1, Set(1)),
    "OversizeBlock" -> (1, Set(1)),
    "ExactIdentifierEntry" -> (1, Set(1)),
    "ExactIdentifierMatch" -> (1, Set(1)),
    "MentionTeamRecord" -> (1, Set(1)),
    "AuthorPaperRecord" -> (1, Set(1)),
    "MentionPairCandidate" -> (1, Set(1)),
    "SourceAttributeRecord" -> (1, Set(1)),
    "MentionInstitutionRecord" -> (1, Set(1)),
    "AbstractTextRecord" -> (1, Set(1))
  )

  test("the schema-version registry matches the documented table") {
    assertEquals(RecordContracts.all.map(_.recordType).toSet, expected.keySet)
    RecordContracts.all.foreach { c =>
      assertEquals((c.currentVersion, c.supportedVersions), expected(c.recordType), c.recordType)
    }
  }

  test("the current schemaVersion is accepted") {
    assertEquals(Wire.decode[WorkRecord](withVersion(Wire.encode(work), 3)), Right(work))
  }

  // ---- compatibility: v1 retired for breaking changes ------------------------------------

  private final case class Retired[A](value: A)(using val c: RecordContract[A]):
    def decodeAsV1: Either[List[CoreError], A] = decodeAs(1)
    def decodeAs(v: Int): Either[List[CoreError], A] =
      Wire.decode[A](withVersion(Wire.encode(value), v))

  private val retired: Seq[Retired[?]] = Seq(
    Retired(work),
    Retired(authorship),
    Retired(coauthorEdge),
    Retired(metrics),
    Retired(graphNode),
    Retired(coauthorGraphEdge),
    Retired(textEvidence),
    Retired(bundle),
    Retired(claim),
    Retired(answer)
  )

  /** Records whose version moved with the run-config-hash change (`Provenance` v2). Their
    * previous versions are retired, including the former additive v1 read path.
    */
  private val retiredByRunConfigHash: Seq[(Retired[?], Int)] = Seq(
    Retired(provenance) -> 2,
    Retired(work) -> 3,
    Retired(mention) -> 3,
    Retired(researcher) -> 3,
    Retired(authorship) -> 3,
    Retired(matchDecision) -> 2,
    Retired(team) -> 2,
    Retired(pairCandidate) -> 2,
    Retired(coauthorEdge) -> 3,
    // v4 since the maximum-team cap; v1-v3 are all rejected (see the v3 golden test below).
    Retired(metrics) -> 4,
    Retired(venue) -> 3,
    Retired(institution) -> 3,
    Retired(topic) -> 3,
    Retired(graphNode) -> 3,
    Retired(coauthorGraphEdge) -> 3,
    Retired(textEvidence) -> 3,
    Retired(bundle) -> 3,
    Retired(answer) -> 3
  )

  test("payloads of every version before the run-config-hash change are rejected") {
    retiredByRunConfigHash.foreach { (r, current) =>
      (1 until current).foreach { v =>
        assertEquals(
          r.decodeAs(v),
          Left(List(CoreError.UnsupportedSchemaVersion(r.c.recordType, Some(v), List(current)))),
          s"${r.c.recordType} v$v"
        )
      }
    }
  }

  test("a Provenance without configHash (the pre-run/v2 shape) is rejected") {
    val o = ujson.read(Wire.encode(provenance))
    o.obj.remove("configHash")
    assert(Wire.decode[Provenance](o.render()).isLeft)
    o("schemaVersion") = 1
    assertEquals(
      Wire.decode[Provenance](o.render()),
      Left(List(CoreError.UnsupportedSchemaVersion("Provenance", Some(1), List(2))))
    )
  }

  test("retired v1 payloads of breaking-change records are rejected with the supported list") {
    retired.foreach { r =>
      assertEquals(
        r.decodeAsV1,
        Left(
          List(
            CoreError.UnsupportedSchemaVersion(r.c.recordType, Some(1), List(r.c.currentVersion))
          )
        ),
        r.c.recordType
      )
    }
  }

  // ---- compatibility: the former additive v1 read path is retired by Provenance v2 ----------
  // Before the run-config-hash change, v1 payloads of these five records still decoded. Their
  // embedded Provenance v1 is now retired, so the read path cannot be kept honestly.

  test("v1 payloads of the formerly additive records are now rejected (read path retired)") {
    def v1[A](value: A)(using c: RecordContract[A]) =
      Wire.decode[A](withVersion(Wire.encode(value), 1))
    Seq(
      "Venue" -> v1(venue),
      "Institution" -> v1(institution),
      "Topic" -> v1(topic),
      "AuthorMention" -> v1(mention),
      "CanonicalResearcher" -> v1(researcher)
    ).foreach { (name, result) =>
      assertEquals(result, Left(List(CoreError.UnsupportedSchemaVersion(name, Some(1), List(3)))))
    }
  }

  // golden/v1/Venue.json is a test fixture: the frozen pre-alignment v1 encoding of the fixture
  // venue. It is committed to git with this suite on purpose, so that v1's retirement stays
  // tested. No stage ever wrote v1 data; the fixture is the only v1 payload in the repository.
  test("the frozen v1 Venue payload (golden/v1/Venue.json, pre-alignment) is now rejected") {
    val in = getClass.getResourceAsStream("/golden/v1/Venue.json")
    assert(in != null, "missing golden/v1/Venue.json")
    val json =
      try new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8).strip()
      finally in.close()
    assertEquals(
      Wire.decode[Venue](json),
      Left(List(CoreError.UnsupportedSchemaVersion("Venue", Some(1), List(3))))
    )
  }

  // golden/v3/ResearcherMetrics.json is the frozen v3 golden from before the maximum-team cap
  // (uncapped list, no count, no pointer). v3 is retired without migration.
  test("the frozen v3 ResearcherMetrics payload (pre-cap) is rejected") {
    val in = getClass.getResourceAsStream("/golden/v3/ResearcherMetrics.json")
    assert(in != null, "missing golden/v3/ResearcherMetrics.json")
    val json =
      try new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8).strip()
      finally in.close()
    val o = ujson.read(json).obj
    assert(!o.contains("maximumTeamWorkCount") && !o.contains("maximumTeamWorksUri"))
    assertEquals(
      Wire.decode[ResearcherMetrics](json),
      Left(List(CoreError.UnsupportedSchemaVersion("ResearcherMetrics", Some(3), List(4))))
    )
    // Relabelling it as v4 does not make it valid either: the envelope now passes, and
    // structural decoding fails because both v4 fields are missing. The message keeps upickle's
    // cause (Wire.structural joins the cause chain), today exactly
    // "$: missing keys in dictionary: maximumTeamWorkCount, maximumTeamWorksUri".
    val relabelled = ujson.read(json)
    relabelled("schemaVersion") = 4
    Wire.decode[ResearcherMetrics](relabelled.render()) match
      case Left(List(CoreError.DecodeFailure("ResearcherMetrics", message))) =>
        assert(message.contains("missing keys in dictionary: "), message)
        assert(message.contains("maximumTeamWorkCount"), message)
        assert(message.contains("maximumTeamWorksUri"), message)
      case other => fail(s"expected one DecodeFailure naming the v4 fields, got $other")
    // Control: adding exactly the two v4 fields makes the same payload decode to the fixture, so
    // the only cause of the failure above is the missing v4 fields.
    relabelled("maximumTeamWorkCount") = 2
    relabelled("maximumTeamWorksUri") = MaximumTeamWorksUri
    // The frozen payload predates the per-record fixtures, so it embeds the sidecar form.
    assertEquals(
      Wire.decode[ResearcherMetrics](relabelled.render()),
      Right(metrics.copy(provenance = sidecarProvenance))
    )
  }

  // ---- stage-exchange records start at v1 ----------------------------------------------------

  test("the stage-exchange records accept only v1") {
    Seq(
      Retired(matchCandidate),
      Retired(blockingKeyRecord),
      Retired(oversizeBlock),
      Retired(exactEntry),
      Retired(exactConflict),
      Retired(mentionTeam),
      Retired(authorPaper),
      Retired(mentionPair),
      Retired(sourceAttribute),
      Retired(mentionInstitution),
      Retired(abstractTextRecord)
    ).foreach { r =>
      assert(r.decodeAs(1).isRight, r.c.recordType)
      Seq(0, 2, 99).foreach { v =>
        assertEquals(
          r.decodeAs(v),
          Left(List(CoreError.UnsupportedSchemaVersion(r.c.recordType, Some(v), List(1)))),
          s"${r.c.recordType} v$v"
        )
      }
    }
  }

  // ---- version envelope ------------------------------------------------------------------

  test("unsupported schema versions are rejected before structural decoding") {
    Seq(0, 1, 2, 4, 99, -1).foreach { v =>
      assertEquals(
        Wire.decode[WorkRecord](withVersion(Wire.encode(work), v)),
        Left(List(CoreError.UnsupportedSchemaVersion("WorkRecord", Some(v), List(3)))),
        s"version $v"
      )
    }
  }

  test("a missing or non-integer schemaVersion is rejected") {
    val expected = Left(List(CoreError.UnsupportedSchemaVersion("AnswerClaim", None, List(2))))
    assertEquals(Wire.decode[AnswerClaim](without(Wire.encode(claim), "schemaVersion")), expected)
    assertEquals(Wire.decode[AnswerClaim](withVersion(Wire.encode(claim), "2")), expected)
    assertEquals(Wire.decode[AnswerClaim](withVersion(Wire.encode(claim), 2.5)), expected)
  }

  test("an unsupported version of a nested record is rejected") {
    val v = ujson.read(Wire.encode(bundle))
    v("items")(0)("schemaVersion") = 1
    assertEquals(
      Wire.decode[EvidenceBundle](v.render()),
      Left(List(CoreError.UnsupportedSchemaVersion("EvidenceItem", Some(1), List(3))))
    )
    val p = ujson.read(Wire.encode(work))
    p("provenance")("schemaVersion") = 3
    assertEquals(
      Wire.decode[WorkRecord](p.render()),
      Left(List(CoreError.UnsupportedSchemaVersion("Provenance", Some(3), List(2))))
    )
  }

  test("in-memory records with an unsupported version fail validation and are not encoded") {
    val bad = work.copy(schemaVersion = 1)
    assertEquals(
      Wire.encodeValidated(bad),
      Left(List(CoreError.UnsupportedSchemaVersion("WorkRecord", Some(1), List(3))))
    )
  }
