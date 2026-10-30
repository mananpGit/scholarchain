package scholarchain.core

import scholarchain.core.model.RecordContracts
import scholarchain.core.wire.{RecordContract, Wire}

import java.nio.charset.StandardCharsets.UTF_8

/** Round-trips and frozen wire examples for every versioned record.
  *
  * Each golden file under `src/test/resources/golden/` is the exact compact JSON the record must
  * encode to. Any change to field names, order, types, enum wire names, or ID formulas changes
  * the output and fails this suite; see `SchemaVersions` for the change policy.
  */
class WireContractSuite extends munit.FunSuite:
  import Fixtures.*

  final case class Sample[A](name: String, value: A)(using val contract: RecordContract[A]):
    def encode: String = Wire.encode(value)
    def decode(json: String): Either[List[CoreError], A] = Wire.decode[A](json)
    def validate: Either[List[CoreError], A] = Wire.validate(value)

  val samples: Seq[Sample[?]] = Seq(
    Sample("Provenance", provenance),
    Sample("WorkRecord", work),
    Sample("AuthorMention", mention),
    Sample("CanonicalResearcher", researcher),
    Sample("AuthorshipRecord", authorship),
    Sample("MatchDecision", matchDecision),
    Sample("PublicationTeam", team),
    Sample("CoauthorPairCandidate", pairCandidate),
    Sample("CoauthorEdge", coauthorEdge),
    Sample("ResearcherMetrics", metrics),
    Sample("Venue", venue),
    Sample("Institution", institution),
    Sample("Topic", topic),
    Sample("GraphNode", graphNode),
    // The COAUTHORED_WITH projection: exercises window, policyVersion, and sorted properties.
    Sample("GraphEdge", coauthorGraphEdge),
    // Text-passage evidence: exercises workId, sourceUri, and chunkId.
    Sample("EvidenceItem", textEvidence),
    Sample("EvidenceBundle", bundle),
    Sample("QueryPlan", plan),
    Sample("AnswerClaim", claim),
    Sample("AnswerResponse", answer)
  )

  private def golden(name: String): Option[String] =
    Option(getClass.getResourceAsStream(s"/golden/$name.json")).map { in =>
      try new String(in.readAllBytes(), UTF_8).strip()
      finally in.close()
    }

  test("every record contract has exactly one sample, under its own record type name") {
    assertEquals(samples.map(_.name).sorted, RecordContracts.all.map(_.recordType).sorted)
    samples.foreach(s => assertEquals(s.contract.recordType, s.name))
  }

  samples.foreach { s =>
    test(s"${s.name}: fixture is valid") {
      assertEquals(s.validate, Right(s.value))
    }

    test(s"${s.name}: encode then decode returns the same record") {
      assertEquals(s.decode(s.encode), Right(s.value))
    }

    test(s"${s.name}: encoding matches the frozen golden JSON") {
      golden(s.name) match
        case None => fail(s"missing golden/${s.name}.json; actual encoding:\n${s.encode}")
        case Some(expected) => assertNoDiff(s.encode, expected)
    }

    test(s"${s.name}: the frozen golden JSON decodes to the fixture") {
      val expected = golden(s.name).getOrElse(fail(s"missing golden/${s.name}.json"))
      assertEquals(s.decode(expected), Right(s.value))
    }
  }
