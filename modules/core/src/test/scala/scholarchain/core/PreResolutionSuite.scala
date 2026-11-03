package scholarchain.core

import scholarchain.core.ids.*
import scholarchain.core.model.*
import scholarchain.core.wire.{RecordContract, Wire}

/** Contract tests for the pre-resolution records: teams, author-paper records, mention pairs, and
  * enrichment.
  */
class PreResolutionSuite extends munit.FunSuite:
  import Fixtures.*

  private def assertRejects[A](result: Either[List[CoreError], A])(
      pf: PartialFunction[CoreError, Boolean]
  )(using loc: munit.Location): Unit =
    result match
      case Right(a) => fail(s"expected rejection, got $a")
      case Left(errors) =>
        assert(errors.exists(e => pf.applyOrElse(e, _ => false)), s"unexpected errors: $errors")

  private def member(position: Int, orcid: Option[String] = None, key: Option[String] = None) =
    MentionTeamMember(
      StableIds.mentionId(workKey, position).orFail,
      position,
      s"Author $position",
      orcid,
      key
    )

  private def team(members: Seq[MentionTeamMember]) =
    MentionTeamRecord
      .create(w1, SourceType.Dblp, DblpWorkKey, Some(2020), members, embeddedProvenance)
      .orFail

  private def allPairs(t: MentionTeamRecord): Seq[MentionPairCandidate] =
    t.members.combinations(2).toSeq.map { case Seq(a, b) =>
      MentionPairCandidate.create(t, a, b, false, embeddedProvenance).orFail
    }

  // ---- golden values -------------------------------------------------------------------
  // Cross-checked outside the JVM with macOS `shasum -a 256`, as in StableIdSuite.
  //   printf '%s' '23:scholarchain/mention/v14:dblp20:conf/kdd/CarberryL201:2' | shasum -a 256
  //   -> e749485b28a164219babf2cdc38ae35b7748b073c663265f924ca6d151fe688d
  // Run ID of the fixture embedded provenance:
  //   printf '%s' '19:scholarchain/run/v223:hadoop-publication-team40:0f1e2d3c4b5a69788796a5b4c3d2e1f00f1e2d3c11:dblp-sample10:2026-10-0171:sha256:0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef71:sha256:570e2217a9360d1db69b106ade4e57683a519e2a913bd7e41b1ec8e33bbfeb6f1:150:s3://scholarchain-curated-example/normalized/dblp/' | shasum -a 256
  //   -> c4fcac129ffcf97f9f6f8bce54fd3bf3ce64492f3d983823370f24c5a86c6baf
  test("mention and run ID golden values") {
    assertEquals(m2.value, "mnt:e749485b28a164219babf2cdc38ae35b")
    assertEquals(embeddedProvenance.runId.value, "run:c4fcac129ffcf97f9f6f8bce54fd3bf3")
  }

  // ---- no resolved values ---------------------------------------------------------------

  test("no pre-resolution wire form holds a researcher ID, outcome, or confidence") {
    def keys[A](a: A)(using RecordContract[A]) = ujson.read(Wire.encode(a)).obj.keys.toSeq
    assertEquals(
      keys(mentionTeam),
      Seq(
        "schemaVersion",
        "workId",
        "source",
        "sourceWorkKey",
        "year",
        "teamSize",
        "members",
        "provenance"
      )
    )
    assertEquals(
      keys(authorPaper),
      Seq(
        "schemaVersion",
        "mentionId",
        "workId",
        "source",
        "sourceWorkKey",
        "position",
        "year",
        "provenance"
      )
    )
    assertEquals(
      keys(mentionPair),
      Seq(
        "schemaVersion",
        "workId",
        "source",
        "sourceWorkKey",
        "year",
        "teamSize",
        "left",
        "right",
        "sameAuthorKey",
        "oversizeTeam",
        "provenance"
      )
    )
    val all = Seq(
      Wire.encode(mentionTeam),
      Wire.encode(authorPaper),
      Wire.encode(mentionPair),
      Wire.encode(sourceAttribute),
      Wire.encode(mentionInstitution),
      Wire.encode(abstractTextRecord)
    )
    all.foreach { json =>
      Seq("researcherId", "\"outcome\"", "\"decision\"", "confidence", "res:").foreach {
        forbidden =>
          assert(!json.contains(forbidden), s"$forbidden in $json")
      }
    }
  }

  // ---- team -----------------------------------------------------------------------------

  test("a team is ordered by position, and its size is its member count") {
    assertEquals(mentionTeam.members.map(_.position), Seq(0, 2))
    assertEquals(mentionTeam.teamSize, 2)
  }

  test("a retained work with no authors has an empty team") {
    val empty = team(Nil)
    assertEquals(empty.teamSize, 0)
    assertEquals(Wire.decode[MentionTeamRecord](Wire.encode(empty)), Right(empty))
  }

  test("a stored team must have a matching size and strictly ascending positions") {
    assertRejects(Wire.validate(mentionTeam.copy(teamSize = 3))) {
      case CoreError.InvalidField("teamSize", _) => true
    }
    val reversed = mentionTeam.members.reverse
    assertRejects(Wire.validate(mentionTeam.copy(members = reversed))) {
      case CoreError.InvalidField("members", reason) => reason.contains("ascending")
    }
    val twice = Seq(firstMember, firstMember)
    assertRejects(Wire.validate(mentionTeam.copy(members = twice))) {
      case CoreError.InvalidField("members", reason) => reason.contains("ascending")
    }
  }

  test("a team member's mention ID must be the ID of its slot on this work") {
    val moved = repeatedMember.copy(position = 3)
    assertRejects(Wire.validate(mentionTeam.copy(members = Seq(firstMember, moved)))) {
      case CoreError.IdMismatch("members.mentionId", _, _) => true
    }
    assertRejects(Wire.validate(mentionTeam.copy(sourceWorkKey = "conf/kdd/Other20"))) {
      case CoreError.IdMismatch("members.mentionId", _, _) => true
    }
    assertRejects(Wire.validate(mentionTeam.copy(source = SourceType.Crossref))) {
      case CoreError.IdMismatch("members.mentionId", _, _) => true
    }
  }

  test("team member names and identifiers are checked") {
    def withMember(m: MentionTeamMember) = mentionTeam.copy(members = Seq(firstMember, m))
    assertRejects(Wire.validate(withMember(repeatedMember.copy(rawName = " ")))) {
      case CoreError.InvalidField("members.rawName", _) => true
    }
    assertRejects(Wire.validate(withMember(repeatedMember.copy(orcid = Some("bad"))))) {
      case CoreError.MalformedId("orcid", _, _) => true
    }
    assertRejects(Wire.validate(withMember(repeatedMember.copy(sourceAuthorKey = Some(" k"))))) {
      case CoreError.InvalidField("members.sourceAuthorKey", _) => true
    }
    assertRejects(Wire.validate(mentionTeam.copy(year = Some(-1)))) {
      case CoreError.InvalidField("year", _) => true
    }
    val negative = MentionTeamMember(m0, -1, "A", None, None)
    assertRejects(Wire.validate(mentionTeam.copy(members = Seq(negative, firstMember)))) {
      case CoreError.InvalidField("members.position", _) => true
    }
  }

  // ---- author-paper ---------------------------------------------------------------------

  test("an author-paper record is keyed by mention and work, from the mention's own fields") {
    assertEquals((authorPaper.mentionId, authorPaper.workId), (m0, w1))
    assertEquals(authorPaper.position, 0)
    assertEquals(authorPaper.sourceWorkKey, DblpWorkKey)
  }

  test("an author-paper record must have the mention ID of its slot") {
    assertRejects(Wire.validate(authorPaper.copy(position = 1))) {
      case CoreError.IdMismatch("mentionId", _, _) => true
    }
    assertRejects(Wire.validate(authorPaper.copy(position = -1))) {
      case CoreError.InvalidField("position", _) => true
    }
    assertRejects(Wire.validate(authorPaper.copy(sourceWorkKey = " x"))) {
      case CoreError.InvalidField("sourceWorkKey", _) => true
    }
  }

  // ---- pairs ----------------------------------------------------------------------------

  test("a team of n has exactly n(n-1)/2 distinct valid pairs, by hand for 1, 2, 3, and 5") {
    Seq(1 -> 0, 2 -> 1, 3 -> 3, 5 -> 10).foreach { (n, expected) =>
      val pairs = allPairs(team((0 until n).map(member(_))))
      assertEquals(pairs.size, expected, s"n=$n")
      val identities =
        pairs.map(p => (p.source, p.sourceWorkKey, p.left.position, p.right.position))
      assertEquals(identities.distinct.size, expected, s"n=$n")
      pairs.foreach(p => assertEquals(Wire.decode[MentionPairCandidate](Wire.encode(p)), Right(p)))
    }
  }

  test("everyone on a team being the same person still gives n(n-1)/2 pairs") {
    val members = (0 until 4).map(member(_, Some(Orcid)))
    val pairs = allPairs(team(members))
    assertEquals(pairs.size, 6)
    assert(pairs.forall(_.sameAuthorKey))
  }

  test("a pair keeps the work, year, both positions, team size, and provenance") {
    assertEquals(mentionPair.workId, w1)
    assertEquals(mentionPair.year, Some(2020))
    assertEquals(mentionPair.source, SourceType.Dblp)
    assertEquals(mentionPair.sourceWorkKey, DblpWorkKey)
    assertEquals((mentionPair.left.position, mentionPair.right.position), (0, 2))
    assertEquals(mentionPair.teamSize, 2)
    assertEquals(mentionPair.provenance, embeddedProvenance)
  }

  test("create gives one pair for either argument order") {
    assertEquals(
      MentionPairCandidate
        .create(mentionTeam, firstMember, repeatedMember, false, embeddedProvenance),
      Right(mentionPair)
    )
  }

  test("a pair in the wrong order or of one position is rejected") {
    val swapped = mentionPair.copy(left = mentionPair.right, right = mentionPair.left)
    assertEquals(
      Wire.validate(swapped),
      Left(List(CoreError.NonCanonicalPair(m2.value, m0.value)))
    )
    assertEquals(
      MentionPairCandidate
        .create(mentionTeam, firstMember, firstMember, false, embeddedProvenance),
      Left(List(CoreError.SelfPair(m0.value)))
    )
  }

  test("decode rejects a non-canonical pair") {
    val v = ujson.read(Wire.encode(mentionPair))
    val left = v("left")
    v("left") = v("right")
    v("right") = left
    assertEquals(
      Wire.decode[MentionPairCandidate](v.render()),
      Left(List(CoreError.NonCanonicalPair(m2.value, m0.value)))
    )
  }

  test("each end must have the mention ID of its slot on this work") {
    val otherEnd = mentionPair.right.copy(position = 5)
    assertRejects(Wire.validate(mentionPair.copy(right = otherEnd))) {
      case CoreError.IdMismatch("right.mentionId", _, _) => true
    }
    assertRejects(Wire.validate(mentionPair.copy(sourceWorkKey = "conf/kdd/Other20"))) {
      case CoreError.IdMismatch("left.mentionId", _, _) => true
    }
  }

  test("a pair needs a team of at least two") {
    assertRejects(Wire.validate(mentionPair.copy(teamSize = 1))) {
      case CoreError.InvalidField("teamSize", _) => true
    }
  }

  test("sameAuthorKey must equal what the two ends carry") {
    assertEquals(mentionPair.sameAuthorKey, true)
    assertRejects(Wire.validate(mentionPair.copy(sameAuthorKey = false))) {
      case CoreError.InvalidField("sameAuthorKey", _) => true
    }
    val t = team(Seq(member(0, key = Some("k")), member(1, key = Some("k")), member(2)))
    val Seq(sharedKey, firstWithNone, secondWithNone) = allPairs(t)
    assert(sharedKey.sameAuthorKey)
    assert(!firstWithNone.sameAuthorKey)
    assert(!secondWithNone.sameAuthorKey)
    // Two absent keys are not the same key.
    assert(!allPairs(team(Seq(member(0), member(1)))).head.sameAuthorKey)
    assertRejects(Wire.validate(firstWithNone.copy(sameAuthorKey = true))) {
      case CoreError.InvalidField("sameAuthorKey", _) => true
    }
  }

  test("the oversize flag round-trips") {
    val p = mentionPair.copy(oversizeTeam = true)
    assertEquals(Wire.decode[MentionPairCandidate](Wire.encode(p)), Right(p))
  }

  test("one work ID from two sources gives two distinct pair identities") {
    val crossrefKey = SourceKey.of(SourceType.Crossref, Doi).orFail
    def crossrefMember(position: Int) =
      MentionTeamMember(
        StableIds.mentionId(crossrefKey, position).orFail,
        position,
        s"Author $position",
        None,
        None
      )
    val crossrefTeam = MentionTeamRecord
      .create(
        w1,
        SourceType.Crossref,
        Doi,
        Some(2020),
        Seq(crossrefMember(0), crossrefMember(1)),
        embeddedProvenance
      )
      .orFail
    val a = allPairs(crossrefTeam).head
    val b = allPairs(team(Seq(member(0), member(1)))).head
    assertEquals(a.workId, b.workId)
    assertEquals((a.left.position, a.right.position), (b.left.position, b.right.position))
    assertNotEquals((a.source, a.sourceWorkKey), (b.source, b.sourceWorkKey))
    assertNotEquals(a.left.mentionId, b.left.mentionId)
  }

  // ---- source attributes ----------------------------------------------------------------

  test("a scheme is the record's source name followed by a lowercase name") {
    Seq("dblp-publtype", "dblp-record-type", "dblp-a_b", "dblp-2nd").foreach { s =>
      assert(Wire.validate(sourceAttribute.copy(scheme = s)).isRight, s)
    }
    Seq("", "publtype", "dblp-", "dblp", "openalex-type", "dblp-Pub", "dblp-a b", " dblp-a")
      .foreach { s =>
        assertRejects(Wire.validate(sourceAttribute.copy(scheme = s))) {
          case CoreError.InvalidField("scheme", _) => true
        }
      }
  }

  test("attributes attach to source records, not to runs or researchers") {
    val onResearcher = sourceAttribute.record.copy(recordId = r1.asRef)
    assertRejects(Wire.validate(sourceAttribute.copy(record = onResearcher))) {
      case CoreError.InvalidField("record.recordId", _) => true
    }
    val inst = RecordRef.ofInstitution(institution)
    val status = sourceAttribute.copy(record = inst, scheme = "ror-status", value = "active")
    assertEquals(Wire.validate(status), Right(status))
    val padded = sourceAttribute.record.copy(sourceKey = " k")
    assertRejects(Wire.validate(sourceAttribute.copy(record = padded))) {
      case CoreError.InvalidField("record.sourceKey", _) => true
    }
  }

  test("an attribute value is verbatim and non-blank") {
    val verbatim = sourceAttribute.copy(value = " Informal  Value ")
    assertEquals(Wire.decode[SourceAttributeRecord](Wire.encode(verbatim)), Right(verbatim))
    assertRejects(Wire.validate(sourceAttribute.copy(value = "  "))) {
      case CoreError.InvalidField("value", _) => true
    }
  }

  test("the retraction attribute holds only true or false") {
    val ref = RecordRef(w1.asRef, SourceType.OpenAlex, OpenAlexWorkKey)
    val retracted = sourceAttribute.copy(
      record = ref,
      scheme = SourceAttributeRecord.Schemes.OpenAlexIsRetracted,
      value = "true"
    )
    assertEquals(Wire.validate(retracted), Right(retracted))
    assert(Wire.validate(retracted.copy(value = "false")).isRight)
    assertRejects(Wire.validate(retracted.copy(value = "yes"))) {
      case CoreError.InvalidField("value", _) => true
    }
  }

  test("the named schemes are frozen") {
    assertEquals(SourceAttributeRecord.Schemes.DblpRecordType, "dblp-record-type")
    assertEquals(SourceAttributeRecord.Schemes.DblpPublType, "dblp-publtype")
    assertEquals(SourceAttributeRecord.Schemes.DblpEditor, "dblp-editor")
    assertEquals(SourceAttributeRecord.Schemes.OpenAlexIsRetracted, "openalex-is-retracted")
  }

  // ---- links and abstracts --------------------------------------------------------------

  test("decode rejects a mention-institution link with an ID of the wrong kind") {
    val v = ujson.read(Wire.encode(mentionInstitution))
    v("institutionId") = w1.value
    assertRejects(Wire.decode[MentionInstitutionRecord](v.render())) {
      case CoreError.MalformedId("inst", _, _) => true
    }
  }

  test("abstract text is verbatim and non-blank, and its key must be normalised") {
    val spaced = abstractTextRecord.copy(text = "  Two  spaces.\nA new line. ")
    assertEquals(Wire.decode[AbstractTextRecord](Wire.encode(spaced)), Right(spaced))
    assertRejects(Wire.validate(abstractTextRecord.copy(text = " "))) {
      case CoreError.InvalidField("text", _) => true
    }
    assertRejects(Wire.validate(abstractTextRecord.copy(sourceWorkKey = " x"))) {
      case CoreError.InvalidField("sourceWorkKey", _) => true
    }
  }

  // ---- embedded provenance --------------------------------------------------------------

  private def everyRecordWith(p: Provenance): Seq[Either[List[CoreError], ?]] = Seq(
    Wire.validate(mentionTeam.copy(provenance = p)),
    Wire.validate(authorPaper.copy(provenance = p)),
    Wire.validate(mentionPair.copy(provenance = p)),
    Wire.validate(sourceAttribute.copy(provenance = p)),
    Wire.validate(mentionInstitution.copy(provenance = p)),
    Wire.validate(abstractTextRecord.copy(provenance = p))
  )

  test("the embedded rule accepts one source record or a whole reducer group") {
    everyRecordWith(embeddedProvenance.copy(inputRecordCount = 1L)).foreach(r => assert(r.isRight))
    everyRecordWith(embeddedProvenance.copy(inputRecordCount = 5000L)).foreach(r =>
      assert(r.isRight)
    )
  }

  test("every pre-resolution record rejects run totals in its embedded provenance") {
    val cases = Seq(
      embeddedProvenance.copy(inputRecordCount = 0L) -> "provenance.inputRecordCount",
      embeddedProvenance.copy(outputRecordCount = 118L) -> "provenance.outputRecordCount",
      embeddedProvenance.copy(
        rejectedRecordCount = 2L,
        rejectedRecordUris = Seq("s3://b/rejected")
      ) -> "provenance.rejectedRecordCount",
      embeddedProvenance.copy(counters =
        Seq(ProvenanceCounter("g", "n", 1L))
      ) -> "provenance.counters"
    )
    cases.foreach { (p, field) =>
      everyRecordWith(p).foreach { result =>
        assertRejects(result) { case CoreError.InvalidField(`field`, _) => true }
      }
    }
  }

  test("a run-level sidecar provenance is still valid on its own") {
    assert(Wire.validate(sidecarProvenance).isRight)
    assert(sidecarProvenance.outputRecordCount > 1L)
    assertRejects(Wire.validate(authorPaper.copy(provenance = sidecarProvenance))) {
      case CoreError.InvalidField("provenance.outputRecordCount", _) => true
    }
  }

  test("a pre-resolution record without provenance is rejected, typed") {
    val v = ujson.read(Wire.encode(mentionPair))
    v("provenance") = ujson.Null
    assertEquals(
      Wire.decode[MentionPairCandidate](v.render()),
      Left(List(CoreError.MissingProvenance("MentionPairCandidate")))
    )
    assertEquals(
      Wire.validate(authorPaper.copy(provenance = null)),
      Left(List(CoreError.MissingProvenance("AuthorPaperRecord")))
    )
  }
