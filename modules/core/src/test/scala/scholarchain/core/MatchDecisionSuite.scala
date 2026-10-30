package scholarchain.core

import scholarchain.core.ids.*
import scholarchain.core.model.*
import scholarchain.core.wire.Wire

/** Contract tests for [[MatchDecision]] (moved into core by human directive). */
class MatchDecisionSuite extends munit.FunSuite:
  import Fixtures.*

  private val d = matchDecision

  private def edit(json: String)(f: ujson.Value => Unit): String =
    val v = ujson.read(json)
    f(v)
    v.render()

  private def assertRejects[A](result: Either[List[CoreError], A])(
      pf: PartialFunction[CoreError, Boolean]
  )(using loc: munit.Location): Unit =
    result match
      case Right(a) => fail(s"expected rejection, got $a")
      case Left(errors) =>
        assert(errors.exists(e => pf.applyOrElse(e, _ => false)), s"unexpected errors: $errors")

  private def conflict(reasonCodes: Seq[String]) =
    MatchDecision.create(
      m0.asRef,
      r1.asRef,
      Map("orcid.equal" -> 0.0, "name.jaro-winkler" -> 0.98),
      MatchOutcome.Conflict,
      0.5,
      reasonCodes,
      Seq("orcid-mismatch"),
      ErPolicy,
      None,
      DecidedAt,
      erProvenance
    )

  // ---- confidence ------------------------------------------------------------------------

  test("confidence outside [0, 1] or NaN is rejected (Checks.confidence)") {
    Seq(-0.01, 1.01, Double.NaN, Double.PositiveInfinity).foreach { c =>
      assertRejects(Wire.validate(d.copy(confidence = c))) {
        case CoreError.ConfidenceOutOfRange("confidence", _) => true
      }
    }
    assert(Wire.validate(d.copy(confidence = 0.0)).isRight)
    assert(Wire.validate(d.copy(confidence = 1.0)).isRight)
  }

  test("decode rejects an out-of-range confidence") {
    val json = edit(Wire.encode(d))(_("confidence") = 1.5)
    assertRejects(Wire.decode[MatchDecision](json)) {
      case CoreError.ConfidenceOutOfRange("confidence", 1.5) => true
    }
  }

  // ---- runId -----------------------------------------------------------------------------

  test("a missing runId is rejected on decode") {
    val json = edit(Wire.encode(d))(_.obj.remove("runId"))
    assertRejects(Wire.decode[MatchDecision](json)) {
      case CoreError.DecodeFailure("MatchDecision", _) => true
    }
  }

  test("a null or malformed runId is rejected on decode") {
    assertRejects(Wire.decode[MatchDecision](edit(Wire.encode(d))(_("runId") = ujson.Null))) {
      case CoreError.DecodeFailure("MatchDecision", _) => true
      case CoreError.MalformedId("run", _, _) => true
    }
    assertRejects(Wire.decode[MatchDecision](edit(Wire.encode(d))(_("runId") = "run:xyz"))) {
      case CoreError.MalformedId("run", "run:xyz", _) => true
    }
  }

  test("a runId that differs from provenance.runId is rejected") {
    assertRejects(Wire.validate(d.copy(runId = provenance.runId))) {
      case CoreError.IdMismatch("runId", expected, found) =>
        expected == erProvenance.runId.value && found == provenance.runId.value
    }
  }

  test("a decision without provenance is rejected on decode") {
    val json = edit(Wire.encode(d))(_.obj.remove("provenance"))
    assertEquals(
      Wire.decode[MatchDecision](json),
      Left(List(CoreError.MissingProvenance("MatchDecision")))
    )
  }

  // ---- CONFLICT and reason codes ----------------------------------------------------------

  test("a CONFLICT decision that carries reason codes is accepted and round-trips") {
    val c = conflict(Seq("ORCID_MISMATCH", "NAME_MATCH")).orFail
    assertEquals(c.decision, MatchOutcome.Conflict)
    assertEquals(Wire.decode[MatchDecision](Wire.encode(c)), Right(c))
  }

  test("a CONFLICT decision without reason codes is rejected") {
    assertRejects(conflict(Nil)) { case CoreError.InvalidField("reasonCodes", reason) =>
      reason.contains("CONFLICT")
    }
  }

  test("non-CONFLICT decisions may omit reason codes") {
    Seq(MatchOutcome.Accepted, MatchOutcome.Rejected, MatchOutcome.Unresolved).foreach { o =>
      assert(Wire.validate(d.copy(decision = o, reasonCodes = Nil)).isRight, o.wire)
    }
  }

  test("reason codes and fired rules must be distinct, non-blank tokens") {
    assertRejects(Wire.validate(d.copy(reasonCodes = Seq("A", "A")))) {
      case CoreError.InvalidField("reasonCodes", _) => true
    }
    assertRejects(Wire.validate(d.copy(reasonCodes = Seq(" ")))) {
      case CoreError.InvalidField("reasonCodes", _) => true
    }
    assertRejects(Wire.validate(d.copy(rulesFired = Seq("r", "r")))) {
      case CoreError.InvalidField("rulesFired", _) => true
    }
  }

  // ---- features, endpoints, versions -------------------------------------------------------

  test("features must be finite with non-blank keys, and a decision needs a feature or rule") {
    assertRejects(Wire.validate(d.copy(features = d.features + ("x" -> Double.NaN)))) {
      case CoreError.InvalidField("features.x", _) => true
    }
    assertRejects(Wire.validate(d.copy(features = Map(" " -> 1.0)))) {
      case CoreError.InvalidField("features.key", _) => true
    }
    assertRejects(Wire.validate(d.copy(features = Map.empty, rulesFired = Nil))) {
      case CoreError.InvalidField("features", _) => true
    }
    assert(Wire.validate(d.copy(features = Map.empty)).isRight)
  }

  test("features are written with keys in ascending order regardless of insertion order") {
    val many = (1 to 12).map(i => s"f${(12 - i).toString.reverse}" -> i.toDouble).toMap
    val keys = ujson.read(Wire.encode(d.copy(features = many)))("features").obj.keys.toSeq
    assertEquals(keys, keys.sorted)
    assertEquals(keys.size, 12)
  }

  test("endpoints must differ and come from the same entity family") {
    assertRejects(Wire.validate(d.copy(targetId = d.sourceId))) { case CoreError.SelfPair(_) =>
      true
    }
    assertRejects(Wire.validate(d.copy(targetId = w1.asRef))) {
      case CoreError.InvalidField("targetId", _) => true
    }
    assertRejects(Wire.validate(d.copy(sourceId = abstractChunk.asRef))) {
      case CoreError.InvalidField("sourceId", _) => true
    }
    val workPair = MatchDecision.create(
      w1.asRef,
      citedWork.asRef,
      Map("title.similarity" -> 0.1),
      MatchOutcome.Rejected,
      0.99,
      Nil,
      Nil,
      ErPolicy,
      None,
      DecidedAt,
      erProvenance
    )
    assert(workPair.isRight, workPair.toString)
  }

  test("policy and model versions must be tokens") {
    assertRejects(Wire.validate(d.copy(policyVersion = " "))) {
      case CoreError.InvalidField("policyVersion", _) => true
    }
    assertRejects(Wire.validate(d.copy(modelVersion = Some(" fs-model-3")))) {
      case CoreError.InvalidField("modelVersion", _) => true
    }
    assert(Wire.validate(d.copy(modelVersion = None)).isRight)
  }

  test("a stored decision ID that does not match its fields is rejected") {
    assertRejects(Wire.validate(d.copy(policyVersion = "er-policy-2026.2"))) {
      case CoreError.IdMismatch("decisionId", _, _) => true
    }
  }

  // ---- timestamp --------------------------------------------------------------------------

  test("decidedAt must be a canonical ISO-8601 UTC instant") {
    assertEquals(DecidedAt, "2026-10-28T14:03:07Z")
    Seq(
      "2026-10-28T14:03:07+00:00", // offset instead of Z
      "2026-10-28 14:03:07Z", // space instead of T
      "2026-10-28T14:03:07.000Z", // non-canonical zero fraction
      "2026-10-28", // date only
      "1761660187000", // epoch millis
      ""
    ).foreach { t =>
      assertRejects(Wire.validate(d.copy(decidedAt = t))) {
        case CoreError.InvalidField("decidedAt", _) => true
      }
    }
    assert(Wire.validate(d.copy(decidedAt = "2026-10-28T14:03:07.250Z")).isRight)
  }

  test("the timestamp feeds no ID: decisions differing only in decidedAt have equal IDs") {
    val later = MatchDecision
      .create(
        d.sourceId,
        d.targetId,
        d.features,
        d.decision,
        d.confidence,
        d.reasonCodes,
        d.rulesFired,
        d.policyVersion,
        d.modelVersion,
        "2027-01-01T00:00:00Z",
        erProvenance
      )
      .orFail
    assertNotEquals(later.decidedAt, d.decidedAt)
    assertEquals(later.decisionId, d.decisionId)
    assertEquals(later.runId, d.runId)
    // Changing only the timestamp on a stored decision keeps it valid (its ID still matches).
    assert(Wire.validate(d.copy(decidedAt = "2030-06-01T12:00:00Z")).isRight)
  }
