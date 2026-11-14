package scholarchain.er

import scholarchain.core.model.*
import scholarchain.er.exact.ExactIdResolution

class ExactIdResolutionSuite extends munit.FunSuite:
  import ErFixtures.*

  val prov = provenance("J04b-ExactIdentifierJoin", "dblp+openalex")
  val orcid = "0000-0002-1825-0097"

  def group(
      kind: MatchEntityKind,
      t: IdentifierType,
      value: String,
      members: Seq[RecordRef],
      claims: Seq[IdentifierClaim] = Nil
  ): ExactIdentifierMatch =
    ExactIdentifierMatch.create(kind, t, value, members, claims, prov).orFail

  val d1 = mentionRef(SourceType.Dblp, "conf/a/A1", 0)
  val d2 = mentionRef(SourceType.Dblp, "conf/a/A2", 0)
  val d3 = mentionRef(SourceType.Dblp, "conf/a/A3", 0)
  val o1 = mentionRef(SourceType.OpenAlex, "W1", 0)
  val o2 = mentionRef(SourceType.OpenAlex, "W2", 0)

  test("an exact-match ORCID group links its records as ACCEPTED (star) and forms a cluster") {
    val r = ExactIdResolution(
      Seq(group(MatchEntityKind.Researcher, IdentifierType.Orcid, orcid, Seq(d1, d2, d3))),
      "er-policy-v1"
    )
    assertEquals(r.pairs.size, 2)
    assert(r.pairs.forall(_.outcome == MatchOutcome.Accepted))
    assertEquals(r.view.sameCluster(d2.recordId.value, d3.recordId.value), Some("orcid"))
    assertEquals(r.conflicts, Vector.empty)
  }

  test(
    "kind B: shared ORCID, different OpenAlex author IDs is blocking and never merged transitively"
  ) {
    val claims = Seq(
      IdentifierClaim(IdentifierType.OpenAlex, "A1", o1),
      IdentifierClaim(IdentifierType.OpenAlex, "A2", o2)
    )
    val g =
      group(MatchEntityKind.Researcher, IdentifierType.Orcid, orcid, Seq(d1, d2, o1, o2), claims)
    assertEquals(g.outcome, ExactMatchOutcome.Conflict)
    val r = ExactIdResolution(Seq(g), "er-policy-v1")
    val conflicts = r.pairs.filter(_.outcome == MatchOutcome.Conflict)
    val accepted = r.pairs.filter(_.outcome == MatchOutcome.Accepted)
    assertEquals(accepted.size, 1) // d1-d2, the core
    assertEquals(conflicts.size, 2) // core rep vs o1, core rep vs o2
    assert(r.view.sameCluster(d1.recordId.value, o1.recordId.value).isEmpty)
    assert(r.view.sameCluster(o1.recordId.value, o2.recordId.value).isEmpty)
    assert(r.view.conflictBetween(d2.recordId.value, o2.recordId.value).isDefined)
    assert(r.view.conflictBetween(o1.recordId.value, o2.recordId.value).isDefined)
    assertEquals(r.conflicts.size, 1)
    val c = r.conflicts.head
    assert(c.blocking)
    assertEquals(c.policyKind, "B-orcid-shared-openalex-author-ids-differ")
    assertEquals(c.conflictingClaims.map(_.identifierValue).sorted, Seq("A1", "A2"))
  }

  test(
    "kind A: one DOI, two OpenAlex work IDs is non-blocking and recorded in the conflict output"
  ) {
    val doi = "10.1007/11591962"
    val wa = workRef(SourceType.OpenAlex, "W2481797510", Some(doi))
    val wb = workRef(SourceType.OpenAlex, "W595316397", Some(doi))
    val wd = workRef(SourceType.Dblp, "series/lncs/3778", Some(doi))
    assertEquals(wa.recordId, wb.recordId) // DOI-anchored: one work ID
    val claims = Seq(
      IdentifierClaim(IdentifierType.OpenAlex, "W2481797510", wa),
      IdentifierClaim(IdentifierType.OpenAlex, "W595316397", wb)
    )
    val g = group(MatchEntityKind.Work, IdentifierType.Doi, doi, Seq(wa, wb, wd), claims)
    val r = ExactIdResolution(Seq(g), "er-policy-v1")
    assertEquals(r.pairs, Vector.empty) // nothing to decide: they already share one ID
    assertEquals(r.conflicts.size, 1)
    assert(!r.conflicts.head.blocking)
    assertEquals(r.conflicts.head.policyKind, "A-work-identifier-shared-openalex-work-ids-differ")
    assert(r.conflicts.head.resolution.startsWith("non-blocking"))
  }

  test("kind C: shared OpenAlex author ID with different ORCIDs is blocking") {
    val claims = Seq(
      IdentifierClaim(IdentifierType.Orcid, "0000-0002-1825-0097", o1),
      IdentifierClaim(IdentifierType.Orcid, "0000-0001-5109-3700", o2)
    )
    val g = group(MatchEntityKind.Researcher, IdentifierType.OpenAlex, "A5", Seq(o1, o2), claims)
    val r = ExactIdResolution(Seq(g), "er-policy-v1")
    assertEquals(r.pairs.map(_.outcome), Vector(MatchOutcome.Conflict))
    assertEquals(r.conflicts.head.policyKind, "C-openalex-author-id-shared-orcids-differ")
  }

  test("a held-apart part linked by another group is flagged as bypassed by transitivity") {
    val claims = Seq(
      IdentifierClaim(IdentifierType.OpenAlex, "A1", o1),
      IdentifierClaim(IdentifierType.OpenAlex, "A2", o2)
    )
    val g = group(MatchEntityKind.Researcher, IdentifierType.Orcid, orcid, Seq(o1, o2), claims)
    val link = group(MatchEntityKind.Researcher, IdentifierType.OpenAlex, "A9", Seq(o1, o2))
    val r = ExactIdResolution(Seq(g, link), "er-policy-v1")
    assert(r.conflicts.head.bypassedByTransitivity)
  }

  test("same-record rule: coauthors of one record sharing an ORCID are rejected, not starred") {
    val co = mentionRef(SourceType.Dblp, "conf/a/A1", 1) // same record as d1, another position
    val g = group(MatchEntityKind.Researcher, IdentifierType.Orcid, orcid, Seq(d1, co, d2, d3))
    val r = ExactIdResolution(Seq(g), "er-policy-v2", sameRecordRule = true)
    val held = Set(d1.recordId.value, co.recordId.value)
    val rejected = r.pairs.filter(_.sameRecord)
    assertEquals(rejected.size, 1)
    assertEquals(rejected.head.outcome, MatchOutcome.Rejected)
    assertEquals(Set(rejected.head.left.recordId.value, rejected.head.right.recordId.value), held)
    // The two coauthors are held out of the star; the other two members still link.
    assert(
      r.pairs
        .filter(_.outcome == MatchOutcome.Accepted)
        .forall(p => !held(p.left.recordId.value) && !held(p.right.recordId.value))
    )
    assertEquals(r.view.sameCluster(d2.recordId.value, d3.recordId.value), Some("orcid"))
    assertEquals(r.view.sameCluster(d1.recordId.value, co.recordId.value), None)
    assertEquals(r.sameRecordGroups, 1L)
    // v1 behaviour (rule off) still stars all four.
    assertEquals(
      ExactIdResolution(Seq(g), "er-policy-v1").pairs.count(_.outcome == MatchOutcome.Accepted),
      3
    )
  }

  test("m1: coauthors of one record as representatives of two conflict parts are REJECTED") {
    val co0 = mentionRef(SourceType.OpenAlex, "W1", 0)
    val co1 = mentionRef(SourceType.OpenAlex, "W1", 1) // same work record, another position
    val claims = Seq(
      IdentifierClaim(IdentifierType.OpenAlex, "A1", co0),
      IdentifierClaim(IdentifierType.OpenAlex, "A2", co1)
    )
    val g = group(MatchEntityKind.Researcher, IdentifierType.Orcid, orcid, Seq(co0, co1), claims)
    val r = ExactIdResolution(Seq(g), "er-policy-v2", sameRecordRule = true)
    assertEquals(r.pairs.size, 1)
    val p = r.pairs.head
    assertEquals(p.outcome, MatchOutcome.Rejected)
    assert(p.sameRecord)
    assertEquals(r.sameRecordRepresentativePairs, 1L)
    assertEquals(r.pairs.count(_.outcome == MatchOutcome.Conflict), 0)
    // The group stays blocking (its parts are still held apart).
    assert(r.conflicts.head.blocking)
    assert(r.view.conflictBetween(co0.recordId.value, co1.recordId.value).isDefined)
    // With the rule off (v1) the representative pair is still a CONFLICT.
    assertEquals(
      ExactIdResolution(Seq(g), "er-policy-v1").pairs.map(_.outcome),
      Vector(MatchOutcome.Conflict)
    )
  }

  test("exact path before blocking: a source mention missing from its J04b group is added") {
    import scholarchain.er.exact.{MentionIdentifiers, SourceIdentifierIndex}
    val g = group(MatchEntityKind.Researcher, IdentifierType.Orcid, orcid, Seq(d1, d2))
    val src = Seq(
      MentionIdentifiers(d1, Some(orcid), None),
      MentionIdentifiers(d2, Some(orcid), None),
      MentionIdentifiers(d3, Some(s"https://orcid.org/$orcid"), None), // missing from J04b
      MentionIdentifiers(o1, None, Some("A5077123456")),
      MentionIdentifiers(o2, None, Some("https://openalex.org/A5077123456")) // absent from J04b
    )
    val s = SourceIdentifierIndex.supplement(Seq(g), src.iterator)
    assertEquals(s.counts("source-index/orcid/members-added-to-j04b-group"), 1L)
    assertEquals(s.counts("source-index/openalex/groups-missing-from-j04b"), 1L)
    val r = ExactIdResolution(s.groups, "er-policy-v2", sameRecordRule = true)
    assertEquals(r.view.sameCluster(d1.recordId.value, d3.recordId.value), Some("orcid"))
    assertEquals(r.view.sameCluster(o1.recordId.value, o2.recordId.value), Some("openalex"))
  }

  test("exact path before blocking: a J04b conflict group is never changed, so it keeps blocking") {
    import scholarchain.er.exact.{MentionIdentifiers, SourceIdentifierIndex}
    val claims = Seq(
      IdentifierClaim(IdentifierType.OpenAlex, "A1", o1),
      IdentifierClaim(IdentifierType.OpenAlex, "A2", o2)
    )
    val g = group(MatchEntityKind.Researcher, IdentifierType.Orcid, orcid, Seq(o1, o2), claims)
    val src = Seq(
      MentionIdentifiers(o1, Some(orcid), Some("A1")),
      MentionIdentifiers(o2, Some(orcid), Some("A2")),
      MentionIdentifiers(d1, Some(orcid), None)
    )
    val s = SourceIdentifierIndex.supplement(Seq(g), src.iterator)
    assertEquals(s.groups.filter(_.identifierType == IdentifierType.Orcid), Vector(g))
    assertEquals(
      s.counts("source-index/orcid/missing-members-in-conflict-group-left-unchanged"),
      1L
    )
    val r = ExactIdResolution(s.groups, "er-policy-v2")
    assert(r.conflicts.head.blocking)
  }

  test("decisions are deterministic regardless of group order") {
    val g1 = group(MatchEntityKind.Researcher, IdentifierType.Orcid, orcid, Seq(d1, d2))
    val g2 = group(MatchEntityKind.Researcher, IdentifierType.OpenAlex, "A7", Seq(o1, o2))
    assertEquals(
      ExactIdResolution(Seq(g1, g2), "v").pairs,
      ExactIdResolution(Seq(g2, g1), "v").pairs
    )
  }

  // Code-review finding 1: a kind-B ORCID group with parts core {d1, d2}, {o1}, {o2}, and an
  // OpenAlex A9 exact-match group (it sorts before the ORCID group) linking records across parts.
  def finding1(link: Seq[RecordRef]): ExactIdResolution =
    val claims = Seq(
      IdentifierClaim(IdentifierType.OpenAlex, "A1", o1),
      IdentifierClaim(IdentifierType.OpenAlex, "A2", o2)
    )
    val b =
      group(MatchEntityKind.Researcher, IdentifierType.Orcid, orcid, Seq(d1, d2, o1, o2), claims)
    val a9 = group(MatchEntityKind.Researcher, IdentifierType.OpenAlex, "A9", link)
    ExactIdResolution(Seq(b, a9), "er-policy-v2")

  def keyOf(a: RecordRef, b: RecordRef) =
    scholarchain.er.exact.ExactPair.key(a.recordId.value, b.recordId.value)

  test("finding 1: an exact ACCEPTED pair across blocking conflict parts is written as CONFLICT") {
    val r = finding1(Seq(o1, o2)) // o1 and o2 are part representatives with no CONFLICT pair yet
    val ps = r.pairs.filter(_.key == keyOf(o1, o2))
    assertEquals(ps.size, 1)
    val p = ps.head
    assertEquals(p.outcome, MatchOutcome.Conflict)
    assertEquals(p.reasonCodes, Seq("exact-group-identifier-disagreement"))
    assertEquals(p.rulesFired, Seq("exact-id-conflict-hold-back"))
    assertEquals(p.identifierType, IdentifierType.OpenAlex)
    assertEquals(r.acceptedHeldBackByConflict, 1L)
    assertEquals(r.acceptedHeldBackAlreadyConflict, 0L)
    // The bypass is still observed and reported; the union-find is unchanged.
    assert(r.conflicts.exists(_.bypassedByTransitivity))
  }

  test("finding 1: a held-back pair that already has an exact CONFLICT is not written twice") {
    val coreRep = Seq(d1, d2).minBy(_.recordId.value)
    val r = finding1(Seq(coreRep, o1))
    val ps = r.pairs.filter(_.key == keyOf(coreRep, o1))
    assertEquals(ps.map(_.outcome), Vector(MatchOutcome.Conflict))
    assertEquals(ps.head.identifierType, IdentifierType.Orcid) // the conflict group's own decision
    assertEquals(r.acceptedHeldBackByConflict, 1L)
    assertEquals(r.acceptedHeldBackAlreadyConflict, 1L)
  }

  test("finding 1: no exact pair key is both ACCEPTED and CONFLICT, any link shape") {
    val all = Seq(d1, d2, o1, o2)
    for
      i <- all.indices
      j <- (i + 1) until all.size
    do
      val r = finding1(Seq(all(i), all(j)))
      val acc = r.pairs.filter(_.outcome == MatchOutcome.Accepted).map(_.key).toSet
      val con = r.pairs.filter(_.outcome == MatchOutcome.Conflict).map(_.key).toSet
      assertEquals(acc.intersect(con), Set.empty[String], s"link ${all(i)} ${all(j)}")
      assertEquals(con.size, r.pairs.count(_.outcome == MatchOutcome.Conflict))
  }
