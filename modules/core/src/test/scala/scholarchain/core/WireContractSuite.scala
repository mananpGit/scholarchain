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
    // The run-level sidecar form. Every other sample embeds the per-record form.
    Sample("Provenance", sidecarProvenance),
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
    Sample("AnswerResponse", answer),
    Sample("MatchCandidate", matchCandidate),
    Sample("BlockingKeyRecord", blockingKeyRecord),
    Sample("OversizeBlock", oversizeBlock),
    Sample("ExactIdentifierEntry", exactEntry),
    // The conflict form: exercises conflictingClaims and two members with one record ID.
    Sample("ExactIdentifierMatch", exactConflict),
    // One person listed twice, in slots with a gap between them.
    Sample("MentionTeamRecord", mentionTeam),
    Sample("AuthorPaperRecord", authorPaper),
    Sample("MentionPairCandidate", mentionPair),
    Sample("SourceAttributeRecord", sourceAttribute),
    Sample("MentionInstitutionRecord", mentionInstitution),
    Sample("AbstractTextRecord", abstractTextRecord),
    Sample("VectorMetadata", vectorMetadata),
    Sample("RunLedgerEntry", runLedgerEntry),
    Sample("ArtifactRecord", artifactRecord)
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

  test("every golden except Provenance embeds per-record counts, never run totals") {
    val output = "\"outputRecordCount\":(\\d+)".r
    val rejected = "\"rejectedRecordCount\":(\\d+)".r
    val noCounters = "\"counters\":[]"
    samples.map(_.name).filterNot(_ == "Provenance").foreach { name =>
      val text = golden(name).getOrElse(fail(s"missing golden/$name.json"))
      assertEquals(
        output.findAllMatchIn(text).map(_.group(1)).toSet -- Set("1"),
        Set.empty[String],
        name
      )
      assertEquals(
        rejected.findAllMatchIn(text).map(_.group(1)).toSet -- Set("0"),
        Set.empty[String],
        name
      )
      assertEquals(
        "\"counters\":".r.findAllIn(text).size,
        java.util.regex.Pattern
          .compile(noCounters, java.util.regex.Pattern.LITERAL)
          .matcher(text)
          .results()
          .count()
          .toInt,
        name
      )
    }
    assert(golden("Provenance").exists(_.contains("\"outputRecordCount\":990")), "the sidecar form")
  }

  test("a stage over several datasets states the sorted IDs joined with +") {
    assertEquals(candidateProvenance.datasetId, "crossref+dblp+openalex")
    val ids = candidateProvenance.datasetId.split('+').toSeq
    assertEquals(ids, ids.sorted.distinct)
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
