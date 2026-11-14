package scholarchain.core

import scholarchain.core.ids.*
import scholarchain.core.model.*
import scholarchain.core.wire.Wire

/** Contract tests for [[ExactIdentifierEntry]] and [[ExactIdentifierMatch]]. */
class ExactIdentifierSuite extends munit.FunSuite:
  import Fixtures.*

  private def assertRejects[A](result: Either[List[CoreError], A])(
      pf: PartialFunction[CoreError, Boolean]
  )(using loc: munit.Location): Unit =
    result match
      case Right(a) => fail(s"expected rejection, got $a")
      case Left(errors) =>
        assert(errors.exists(e => pf.applyOrElse(e, _ => false)), s"unexpected errors: $errors")

  private val otherWorkRef = RecordRef(citedWork.asRef, SourceType.Dblp, "journals/cacm/Turing50")

  private def arxiv(value: String, ref: RecordRef) =
    IdentifierClaim(IdentifierType.Arxiv, value, ref)

  private def group(claims: Seq[IdentifierClaim]) =
    ExactIdentifierMatch.create(
      MatchEntityKind.Work,
      IdentifierType.Doi,
      Doi,
      Seq(dblpWorkRef, crossrefWorkRef),
      claims,
      candidateProvenance
    )

  // ---- ExactIdentifierEntry -------------------------------------------------------------

  test("an entry is created with the identifier normalised") {
    assertEquals(exactEntry.identifierValue, Doi)
    assertEquals(exactEntry.record, dblpWorkRef)
  }

  test("an entry rejects a value that is malformed or not normalised") {
    assertRejects(
      ExactIdentifierEntry.create(
        MatchEntityKind.Work,
        IdentifierType.Doi,
        "not-a-doi",
        dblpWorkRef,
        candidateProvenance
      )
    ) { case CoreError.MalformedId("doi", _, _) => true }
    assertRejects(Wire.validate(exactEntry.copy(identifierValue = Doi.toUpperCase))) {
      case CoreError.InvalidField("identifierValue", _) => true
    }
  }

  test("each identifier type is held only by its entity kinds") {
    assertEquals(
      IdentifierType.all.map(t => t.wire -> t.entityKinds.map(_.wire)).toMap,
      Map(
        "doi" -> Set("work"),
        "arxiv" -> Set("work"),
        "orcid" -> Set("researcher"),
        "openalex" -> Set("work", "researcher", "institution"),
        "semanticscholar" -> Set("work", "researcher"),
        "ror" -> Set("institution"),
        "repository-url" -> Set("work")
      )
    )
    assertRejects(Wire.validate(exactEntry.copy(identifierType = IdentifierType.Orcid))) {
      case CoreError.InvalidField("identifierType", _) => true
    }
  }

  test("the record must have the ID kind of the entity kind") {
    assertRejects(Wire.validate(exactEntry.copy(record = dblpMentionRef))) {
      case CoreError.MalformedId("work", _, _) => true
    }
  }

  test("entries exist for every identifier type, on an entity kind that holds it") {
    val workRef = dblpWorkRef
    val instRef = RecordRef.ofInstitution(institution)
    Seq(
      (MatchEntityKind.Work, IdentifierType.Doi, "doi:10.5555/X", "10.5555/x", workRef),
      (MatchEntityKind.Work, IdentifierType.Arxiv, "arXiv:2101.00001v2", "2101.00001", workRef),
      (
        MatchEntityKind.Researcher,
        IdentifierType.Orcid,
        s"https://orcid.org/$Orcid",
        Orcid,
        dblpMentionRef
      ),
      (MatchEntityKind.Work, IdentifierType.OpenAlex, "https://openalex.org/w1", "W1", workRef),
      (MatchEntityKind.Work, IdentifierType.SemanticScholar, "CorpusID:7", "7", workRef),
      (
        MatchEntityKind.Institution,
        IdentifierType.Ror,
        "https://ror.org/03yrm5c26",
        "03yrm5c26",
        instRef
      )
    ).foreach { (kind, t, raw, normalised, ref) =>
      val e = ExactIdentifierEntry.create(kind, t, raw, ref, candidateProvenance).orFail
      assertEquals(e.identifierValue, normalised)
      assertEquals(Wire.decode[ExactIdentifierEntry](Wire.encode(e)), Right(e))
    }
  }

  // ---- ExactIdentifierMatch -------------------------------------------------------------

  test("members that agree on everything are an exact match") {
    val m =
      group(Seq(arxiv("2101.00001", dblpWorkRef), arxiv("2101.00001", crossrefWorkRef))).orFail
    assertEquals(m.outcome, ExactMatchOutcome.ExactMatch)
    assertEquals(m.conflictingClaims, Nil)
    assertEquals(group(Nil).map(_.outcome), Right(ExactMatchOutcome.ExactMatch))
    assertEquals(Wire.decode[ExactIdentifierMatch](Wire.encode(m)), Right(m))
  }

  test("members that disagree on another identifier are a conflict, with the claims kept") {
    assertEquals(exactConflict.outcome, ExactMatchOutcome.Conflict)
    assertEquals(
      exactConflict.conflictingClaims,
      Seq(arxiv("2101.00001", crossrefWorkRef), arxiv("2101.00002", dblpWorkRef))
    )
  }

  test("a value held by only one member is not a conflict") {
    assertEquals(
      group(Seq(arxiv("2101.00001", dblpWorkRef))).map(_.outcome),
      Right(ExactMatchOutcome.ExactMatch)
    )
  }

  test("only the identifier types that disagree are kept as claims") {
    val openAlex = IdentifierClaim(IdentifierType.OpenAlex, "W1", dblpWorkRef)
    val openAlexToo = IdentifierClaim(IdentifierType.OpenAlex, "W1", crossrefWorkRef)
    val claims = Seq(
      openAlex,
      openAlexToo,
      arxiv("2101.00002", dblpWorkRef),
      arxiv("2101.00001", crossrefWorkRef)
    )
    assertEquals(
      group(claims).map(_.conflictingClaims),
      Right(Seq(arxiv("2101.00001", crossrefWorkRef), arxiv("2101.00002", dblpWorkRef)))
    )
  }

  test("claims of the joined identifier type do not count as a conflict") {
    val own = IdentifierClaim(IdentifierType.Doi, Doi, dblpWorkRef)
    assertEquals(group(Seq(own)).map(_.outcome), Right(ExactMatchOutcome.ExactMatch))
  }

  // ---- what "disagree" means: per member, not across all claims --------------------------------

  private val D1 = "10.5555/d1"
  private val D2 = "10.5555/d2"
  private val D3 = "10.5555/d3"

  private def doiClaim(value: String, ref: RecordRef) =
    IdentifierClaim(IdentifierType.Doi, value, ref)

  /** Joined on one arXiv ID, with each member holding the given DOIs. */
  private def joinedOnArxiv(holdings: (RecordRef, Seq[String])*) =
    ExactIdentifierMatch.create(
      MatchEntityKind.Work,
      IdentifierType.Arxiv,
      "2101.00001",
      holdings.map(_._1),
      holdings.flatMap((ref, dois) => dois.map(doiClaim(_, ref))),
      candidateProvenance
    )

  private def outcomeOf(holdings: (RecordRef, Seq[String])*) =
    joinedOnArxiv(holdings*).map(_.outcome)

  test("two members holding the same two values do not disagree") {
    val m = joinedOnArxiv(dblpWorkRef -> Seq(D1, D2), crossrefWorkRef -> Seq(D1, D2)).orFail
    assertEquals(m.outcome, ExactMatchOutcome.ExactMatch)
    assertEquals(m.conflictingClaims, Nil)
  }

  test("one member holding two values and a member holding none do not disagree") {
    assertEquals(
      outcomeOf(dblpWorkRef -> Seq(D1, D2), crossrefWorkRef -> Nil),
      Right(ExactMatchOutcome.ExactMatch)
    )
  }

  test("members sharing at least one value do not disagree") {
    assertEquals(
      outcomeOf(dblpWorkRef -> Seq(D1, D2), crossrefWorkRef -> Seq(D2, D3)),
      Right(ExactMatchOutcome.ExactMatch)
    )
    assertEquals(
      outcomeOf(dblpWorkRef -> Seq(D1, D2), crossrefWorkRef -> Seq(D1)),
      Right(ExactMatchOutcome.ExactMatch)
    )
    assertEquals(
      outcomeOf(
        dblpWorkRef -> Seq(D1, D2),
        crossrefWorkRef -> Seq(D2, D3),
        otherWorkRef -> Seq(D3, D1)
      ),
      Right(ExactMatchOutcome.ExactMatch)
    )
  }

  test("two members with no value in common disagree, and every value of that type is kept") {
    val m = joinedOnArxiv(
      dblpWorkRef -> Seq(D1, D2),
      crossrefWorkRef -> Seq(D3),
      otherWorkRef -> Seq(D1)
    ).orFail
    assertEquals(m.outcome, ExactMatchOutcome.Conflict)
    assertEquals(
      m.conflictingClaims.map(c => c.identifierValue -> c.record).toSet,
      Set(
        D1 -> dblpWorkRef,
        D2 -> dblpWorkRef,
        D3 -> crossrefWorkRef,
        D1 -> otherWorkRef
      )
    )
    assertEquals(Wire.decode[ExactIdentifierMatch](Wire.encode(m)), Right(m))
  }

  test("disagreement need not involve every member") {
    assertEquals(
      outcomeOf(
        dblpWorkRef -> Seq(D1),
        crossrefWorkRef -> Seq(D1, D2),
        otherWorkRef -> Seq(D2)
      ),
      Right(ExactMatchOutcome.Conflict)
    )
  }

  test("the outcome does not depend on claim or member order") {
    val a = joinedOnArxiv(dblpWorkRef -> Seq(D1, D2), crossrefWorkRef -> Seq(D3))
    val b = joinedOnArxiv(crossrefWorkRef -> Seq(D3), dblpWorkRef -> Seq(D2, D1))
    assertEquals(a, b)
  }

  test("create refuses a claim from a record that is not a member") {
    val result = ExactIdentifierMatch.create(
      MatchEntityKind.Work,
      IdentifierType.Arxiv,
      "2101.00001",
      Seq(dblpWorkRef, crossrefWorkRef),
      Seq(doiClaim(D1, otherWorkRef)),
      candidateProvenance
    )
    assertRejects(result) { case CoreError.InvalidField("memberClaims", reason) =>
      reason.contains(otherWorkRef.recordId.value)
    }
  }

  test("a stored conflict must meet the same rule") {
    val stored = joinedOnArxiv(dblpWorkRef -> Seq(D1), crossrefWorkRef -> Seq(D3)).orFail
    val oneHolder = Seq(doiClaim(D1, dblpWorkRef), doiClaim(D2, dblpWorkRef))
    assertRejects(Wire.validate(stored.copy(conflictingClaims = oneHolder))) {
      case CoreError.InvalidField("conflictingClaims", reason) => reason.contains("doi")
    }
    val overlapping = Seq(
      doiClaim(D1, crossrefWorkRef),
      doiClaim(D1, dblpWorkRef),
      doiClaim(D2, dblpWorkRef)
    ).sorted
    assertRejects(Wire.validate(stored.copy(conflictingClaims = overlapping))) {
      case CoreError.InvalidField("conflictingClaims", reason) => reason.contains("doi")
    }
  }

  test("create does not depend on input order and collapses duplicates") {
    val claims = Seq(arxiv("2101.00002", dblpWorkRef), arxiv("2101.00001", crossrefWorkRef))
    val reordered = ExactIdentifierMatch.create(
      MatchEntityKind.Work,
      IdentifierType.Doi,
      Doi,
      Seq(crossrefWorkRef, dblpWorkRef, crossrefWorkRef),
      claims.reverse ++ claims,
      candidateProvenance
    )
    assertEquals(reordered, Right(exactConflict))
    assertEquals(reordered.map(Wire.encode(_)), Right(Wire.encode(exactConflict)))
  }

  test("members with one record ID are distinct source records") {
    assertEquals(exactConflict.members.map(_.recordId).distinct, Seq(w1.asRef))
    assertEquals(exactConflict.members.map(_.source), Seq(SourceType.Crossref, SourceType.Dblp))
  }

  test("a match needs two distinct, sorted members of the entity kind") {
    assertRejects(Wire.validate(exactConflict.copy(members = Seq(dblpWorkRef)))) {
      case CoreError.InvalidField("members.size", _) => true
    }
    assertRejects(Wire.validate(exactConflict.copy(members = exactConflict.members.reverse))) {
      case CoreError.InvalidField("members", reason) => reason.contains("sorted")
    }
    assertRejects(Wire.validate(exactConflict.copy(members = Seq(dblpWorkRef, dblpWorkRef)))) {
      case CoreError.InvalidField("members", reason) => reason.contains("duplicate")
    }
    val mixed = Seq(dblpWorkRef, dblpMentionRef).sorted
    assertRejects(Wire.validate(exactConflict.copy(members = mixed))) {
      case CoreError.MalformedId("work", _, _) => true
    }
  }

  test("the outcome must agree with the claims") {
    assertRejects(Wire.validate(exactConflict.copy(outcome = ExactMatchOutcome.ExactMatch))) {
      case CoreError.InvalidField("outcome", _) => true
    }
    assertRejects(Wire.validate(exactConflict.copy(conflictingClaims = Nil))) {
      case CoreError.InvalidField("conflictingClaims", reason) => reason.contains("claims")
    }
  }

  test("stored claims must be sorted, from members, on another type, and really disagree") {
    val claims = exactConflict.conflictingClaims
    assertRejects(Wire.validate(exactConflict.copy(conflictingClaims = claims.reverse))) {
      case CoreError.InvalidField("conflictingClaims", reason) => reason.contains("sorted")
    }
    val stranger = Seq(arxiv("2101.00001", crossrefWorkRef), arxiv("2101.00002", otherWorkRef))
    assertRejects(Wire.validate(exactConflict.copy(conflictingClaims = stranger))) {
      case CoreError.InvalidField("conflictingClaims.record", _) => true
    }
    val agreeing = Seq(arxiv("2101.00001", crossrefWorkRef), arxiv("2101.00001", dblpWorkRef))
    assertRejects(Wire.validate(exactConflict.copy(conflictingClaims = agreeing))) {
      case CoreError.InvalidField("conflictingClaims", reason) => reason.contains("arxiv")
    }
    val sameType = Seq(
      IdentifierClaim(IdentifierType.Doi, "10.5555/a", crossrefWorkRef),
      IdentifierClaim(IdentifierType.Doi, "10.5555/b", dblpWorkRef)
    )
    assertRejects(Wire.validate(exactConflict.copy(conflictingClaims = sameType))) {
      case CoreError.InvalidField("conflictingClaims.identifierType", _) => true
    }
    val malformed = Seq(arxiv("2101.1", crossrefWorkRef), arxiv("2101.00002", dblpWorkRef))
    assertRejects(Wire.validate(exactConflict.copy(conflictingClaims = malformed))) {
      case CoreError.MalformedId("arxiv", _, _) => true
    }
  }

  test("a conflict is an observation: its outcome names are not decision outcomes") {
    assertEquals(
      ExactMatchOutcome.wireNames.toSet.intersect(MatchOutcome.wireNames.toSet),
      Set.empty[String]
    )
    val json = ujson.read(Wire.encode(exactConflict)).obj
    assertEquals(json("outcome").str, "conflict")
    Seq("decision", "confidence", "score").foreach(k => assert(!json.contains(k), k))
  }

  test("a match without provenance is rejected") {
    val v = ujson.read(Wire.encode(exactConflict))
    v.obj.remove("provenance")
    assertEquals(
      Wire.decode[ExactIdentifierMatch](v.render()),
      Left(List(CoreError.MissingProvenance("ExactIdentifierMatch")))
    )
  }
