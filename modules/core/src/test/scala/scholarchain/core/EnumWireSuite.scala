package scholarchain.core

import scholarchain.core.model.*
import scholarchain.core.wire.{Wire, WireEnumCompanion}
import upickle.default.{read, write}

/** Frozen wire names for every core enum. Renaming or removing one is a breaking change;
  * adding one must update this suite and `SchemaVersions`.
  */
class EnumWireSuite extends munit.FunSuite:

  /** A casing variant that must not decode: lowercased for UPPER_SNAKE names, uppercased
    * otherwise.
    */
  private def wrongCase(s: String): String =
    if s == s.toUpperCase then s.toLowerCase else s.toUpperCase

  private def frozen[E](c: WireEnumCompanion[E], expected: Seq[String])(using
      loc: munit.Location
  ): Unit =
    test(s"${c.enumName} wire names are frozen and round-trip") {
      assertEquals(c.wireNames, expected)
      c.all.foreach { e =>
        val json = write(e)(using c.wireEnumReadWriter)
        assertEquals(read[E](json)(using c.wireEnumReadWriter), e)
        assertEquals(c.fromWire(c.wireName(e)), Right(e))
      }
    }
    test(s"${c.enumName} rejects unknown and wrongly cased names") {
      Seq("unknown", wrongCase(expected.head), s" ${expected.head}", "").foreach { s =>
        assertEquals(c.fromWire(s), Left(CoreError.UnknownEnumValue(c.enumName, s)))
      }
    }

  frozen(
    SourceType,
    Seq(
      "dblp",
      "openalex",
      "crossref",
      "orcid",
      "ror",
      "arxiv",
      "opencitations",
      "semanticscholar"
    )
  )
  frozen(MatchOutcome, Seq("ACCEPTED", "REJECTED", "UNRESOLVED", "CONFLICT"))
  frozen(
    EvidenceType,
    Seq(
      "work-metadata",
      "authorship",
      "coauthorship",
      "citation",
      "affiliation",
      "graph-path",
      "metric",
      "text-passage"
    )
  )
  frozen(
    CollaborationMetric,
    Seq(
      "work-count",
      "coauthor-count",
      "citation-count",
      "degree-centrality",
      "betweenness-centrality",
      "pagerank",
      "clustering-coefficient",
      "bridge-score"
    )
  )
  frozen(
    QueryOperation,
    Seq(
      "entity-lookup",
      "coauthor-neighbors",
      "shortest-path",
      "rank-by-metric",
      "bridge-detection",
      "citation-expansion",
      "vector-search",
      "keyword-search"
    )
  )
  frozen(
    VerificationStatus,
    Seq("VERIFIED", "PARTIALLY_SUPPORTED", "UNSUPPORTED", "CONFLICTING")
  )
  frozen(DocumentType, Seq("work-abstract", "work-metadata", "researcher-profile"))
  frozen(
    NodeType,
    Seq(
      "RESEARCHER",
      "WORK",
      "VENUE",
      "INSTITUTION",
      "TOPIC",
      "AUTHOR_MENTION",
      "TEXT_CHUNK",
      "DATASET_SNAPSHOT"
    )
  )
  frozen(
    EdgeType,
    Seq(
      "AUTHORED",
      "COAUTHORED_WITH",
      "CITES",
      "PUBLISHED_IN",
      "AFFILIATED_WITH",
      "HAS_TOPIC",
      "RESOLVES_TO",
      "DERIVED_FROM",
      "SUPPORTED_BY"
    )
  )

  frozen(MatchEntityKind, Seq("researcher", "work", "institution"))
  frozen(
    BlockingKeyType,
    Seq(
      "normalized-name",
      "initials",
      "coauthor-context",
      "title",
      "year",
      "venue",
      "affiliation",
      "source",
      "composite"
    )
  )
  frozen(OversizeBlockDisposition, Seq("fallback-keys", "not-expanded"))
  frozen(
    IdentifierType,
    Seq("doi", "arxiv", "orcid", "openalex", "semanticscholar", "ror", "repository-url")
  )
  frozen(ExactMatchOutcome, Seq("exact-match", "conflict"))
  frozen(
    VectorDocumentType,
    Seq(
      "researcher-profile",
      "collaboration-community",
      "paper-abstract",
      "collaboration-path",
      "topic-institution-summary"
    )
  )
  frozen(RunStatus, Seq("started", "succeeded", "failed"))

  // Casing rules. Every enum is in exactly one group. The kebab-case group is unchanged except
  // that MatchOutcome and VerificationStatus left it by explicit human directive, and NodeType
  // and EdgeType left it because the specification names edge types in UPPER_SNAKE
  // (COAUTHORED_WITH) and the graph vocabulary uses one casing. Those four are held to an
  // equally strict UPPER_SNAKE rule below.
  private val kebabCase: Seq[WireEnumCompanion[?]] =
    Seq(
      SourceType,
      EvidenceType,
      CollaborationMetric,
      QueryOperation,
      DocumentType,
      MatchEntityKind,
      BlockingKeyType,
      OversizeBlockDisposition,
      IdentifierType,
      ExactMatchOutcome,
      VectorDocumentType,
      RunStatus
    )
  private val upperSnake: Seq[WireEnumCompanion[?]] =
    Seq(MatchOutcome, VerificationStatus, NodeType, EdgeType)

  test("every enum is pinned to exactly one casing group") {
    val names = (kebabCase ++ upperSnake).map(_.enumName)
    assertEquals(names.distinct.size, names.size)
    assertEquals(names.size, 16)
  }

  test("wire names are lowercase kebab-case") {
    kebabCase.flatMap(_.wireNames).foreach(n => assert("^[a-z]+(-[a-z]+)*$".r.matches(n), n))
  }

  test("MatchOutcome, VerificationStatus, NodeType, EdgeType wire names are UPPER_SNAKE") {
    upperSnake.flatMap(_.wireNames).foreach(n => assert("^[A-Z]+(_[A-Z]+)*$".r.matches(n), n))
  }

  test("decoding a record with an unknown enum value fails with UnknownEnumValue") {
    val v = ujson.read(Wire.encode(Fixtures.authorship))
    v("outcome") = "probable-match"
    assertEquals(
      Wire.decode[AuthorshipRecord](v.render()),
      Left(List(CoreError.UnknownEnumValue("MatchOutcome", "probable-match")))
    )
    val w = ujson.read(Wire.encode(Fixtures.work))
    w("source") = "DBLP"
    assertEquals(
      Wire.decode[WorkRecord](w.render()),
      Left(List(CoreError.UnknownEnumValue("SourceType", "DBLP")))
    )
  }

  test("retired v1 wire names are rejected") {
    Seq("match", "possible-match", "non-match").foreach { old =>
      assertEquals(
        MatchOutcome.fromWire(old),
        Left(CoreError.UnknownEnumValue("MatchOutcome", old))
      )
    }
    Seq("supported", "contradicted").foreach { old =>
      assertEquals(
        VerificationStatus.fromWire(old),
        Left(CoreError.UnknownEnumValue("VerificationStatus", old))
      )
    }
    assertEquals(
      EdgeType.fromWire("coauthored"),
      Left(CoreError.UnknownEnumValue("EdgeType", "coauthored"))
    )
    assertEquals(NodeType.fromWire("work"), Left(CoreError.UnknownEnumValue("NodeType", "work")))
  }

  test("only UNSUPPORTED claims may omit evidence") {
    assertEquals(
      VerificationStatus.all.filterNot(_.requiresEvidence),
      Seq(VerificationStatus.Unsupported)
    )
  }
