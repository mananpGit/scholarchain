package scholarchain.core

import scholarchain.core.ids.*
import scholarchain.core.model.*
import scholarchain.core.wire.{RecordContract, SchemaVersions, Wire}

/** The per-record provenance rule on the records Hadoop writes today, and its boundary: Spark and
  * entity-resolution outputs are deliberately not covered yet.
  */
class EmbeddedProvenanceSuite extends munit.FunSuite:
  import Fixtures.*

  private val citation: GraphEdge = GraphEdge(
    SchemaVersions.GraphEdge.current,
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

  /** One entry per record type Hadoop writes that takes the rule in this change. */
  private def hadoopRecords(p: Provenance): Seq[(String, Either[List[CoreError], ?])] = Seq(
    "MatchCandidate" -> Wire.validate(matchCandidate.copy(provenance = p)),
    "BlockingKeyRecord" -> Wire.validate(blockingKeyRecord.copy(provenance = p)),
    "OversizeBlock" -> Wire.validate(oversizeBlock.copy(provenance = p)),
    "ExactIdentifierEntry" -> Wire.validate(exactEntry.copy(provenance = p)),
    "ExactIdentifierMatch" -> Wire.validate(exactConflict.copy(provenance = p)),
    "WorkRecord" -> Wire.validate(work.copy(provenance = p)),
    "AuthorMention" -> Wire.validate(mention.copy(provenance = p)),
    "Venue" -> Wire.validate(venue.copy(provenance = p)),
    "Institution" -> Wire.validate(institution.copy(provenance = p)),
    "Topic" -> Wire.validate(topic.copy(provenance = p)),
    "GraphEdge CITES" -> Wire.validate(citation.copy(provenance = p))
  )

  private def assertField(name: String, result: Either[List[CoreError], ?], field: String)(using
      munit.Location
  ): Unit =
    result match
      case Right(_) => fail(s"$name: expected rejection on $field")
      case Left(errors) =>
        assert(
          errors.exists { case CoreError.InvalidField(`field`, _) => true; case _ => false },
          s"$name: unexpected errors: $errors"
        )

  test("each record Hadoop writes accepts one source record or a whole reducer group") {
    Seq(1L, 2L, 5000L).foreach { n =>
      hadoopRecords(embeddedProvenance.copy(inputRecordCount = n)).foreach { (name, result) =>
        assert(result.isRight, s"$name with $n inputs: $result")
      }
    }
  }

  test("each record Hadoop writes rejects run totals in its embedded provenance") {
    hadoopRecords(sidecarProvenance).foreach { (name, result) =>
      assertField(name, result, "provenance.outputRecordCount")
      assertField(name, result, "provenance.rejectedRecordCount")
      assertField(name, result, "provenance.counters")
    }
  }

  test("each record Hadoop writes rejects each single violation") {
    Seq(
      embeddedProvenance.copy(inputRecordCount = 0L) -> "provenance.inputRecordCount",
      embeddedProvenance.copy(outputRecordCount = 118L) -> "provenance.outputRecordCount",
      embeddedProvenance.copy(
        rejectedRecordCount = 2L,
        rejectedRecordUris = Seq("s3://b/rejected")
      ) -> "provenance.rejectedRecordCount",
      embeddedProvenance.copy(rejectedRecordUris = Seq("s3://b/rejected")) ->
        "provenance.rejectedRecordCount",
      embeddedProvenance.copy(counters = Seq(ProvenanceCounter("g", "n", 1L))) ->
        "provenance.counters"
    ).foreach { (p, field) =>
      hadoopRecords(p).foreach((name, result) => assertField(name, result, field))
    }
  }

  test("decode applies the rule to a payload") {
    val v = ujson.read(Wire.encode(work))
    v("provenance")("outputRecordCount") = 990
    assertField("WorkRecord", Wire.decode[WorkRecord](v.render()), "provenance.outputRecordCount")
    val c = ujson.read(Wire.encode(matchCandidate))
    c("provenance")("outputRecordCount") = 118
    assertField(
      "MatchCandidate",
      Wire.decode[MatchCandidate](c.render()),
      "provenance.outputRecordCount"
    )
  }

  test("a null provenance stays a typed MissingProvenance") {
    assertEquals(
      Wire.validate(work.copy(provenance = null)),
      Left(List(CoreError.MissingProvenance("WorkRecord")))
    )
    assertEquals(
      Wire.validate(citation.copy(provenance = null)),
      Left(List(CoreError.MissingProvenance("GraphEdge")))
    )
  }

  // ---- the boundary: GraphEdge is scoped by edge type -------------------------------------------

  test("only CITES edges take the rule; other graph edges accept any valid provenance") {
    assertField(
      "CITES",
      Wire.validate(citation.copy(provenance = sidecarProvenance)),
      "provenance.outputRecordCount"
    )
    val others = Seq(
      graphEdge.copy(provenance = sidecarProvenance),
      coauthorGraphEdge.copy(provenance = sidecarProvenance)
    )
    assertEquals(others.map(_.edgeType), Seq(EdgeType.Authored, EdgeType.CoauthoredWith))
    others.foreach(e => assert(Wire.validate(e).isRight, e.edgeType.wire))
  }

  // ---- the boundary: outputs of later stages are not covered yet ---------------------------------

  private def later[A](value: A)(using c: RecordContract[A]) =
    c.recordType -> Wire.validate(value)

  test("Spark and entity-resolution outputs are not covered yet") {
    val erTotals = erProvenance.copy(inputRecordCount = 990L, outputRecordCount = 990L)
    val records = Seq(
      later(matchDecision.copy(provenance = erTotals)),
      later(coauthorEdge.copy(provenance = sidecarProvenance)),
      later(metrics.copy(provenance = sidecarProvenance)),
      later(researcher.copy(provenance = sidecarProvenance)),
      later(authorship.copy(provenance = sidecarProvenance)),
      later(team.copy(provenance = sidecarProvenance)),
      later(pairCandidate.copy(provenance = sidecarProvenance)),
      later(graphNode.copy(provenance = sidecarProvenance)),
      later(textEvidence.copy(provenance = sidecarProvenance))
    )
    records.foreach((name, result) => assert(result.isRight, s"$name: $result"))
  }

  test("the sidecar itself stays a plain, valid Provenance") {
    assertEquals(Wire.validate(sidecarProvenance), Right(sidecarProvenance))
    assertEquals(Wire.decode[Provenance](Wire.encode(sidecarProvenance)), Right(sidecarProvenance))
  }
