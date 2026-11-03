package scholarchain.hadoop.team

import munit.FunSuite
import scholarchain.core.ids.{SourceKey, StableIds, WorkAnchor}
import scholarchain.core.model.{MentionPairCandidate, MentionTeamMember, MentionTeamRecord}
import scholarchain.core.model.SourceType
import scholarchain.core.wire.Wire
import scholarchain.hadoop.testsupport.Fixtures

class PairExpansionSuite extends FunSuite:
  private val key = SourceKey.of(SourceType.Dblp, "k/1").toOption.get
  private val workId = StableIds.workId(WorkAnchor.Source(key))

  private def member(name: String, position: Int): MentionTeamMember =
    MentionTeamMember(
      StableIds.mentionId(key, position).toOption.get,
      position,
      name,
      None,
      Some(name)
    )

  private def teamOf(members: Seq[MentionTeamMember]): MentionTeamRecord =
    MentionTeamRecord
      .create(workId, SourceType.Dblp, "k/1", Some(2020), members, Fixtures.provenance())
      .fold(e => throw IllegalStateException(e.toString), identity)

  private def team(names: String*): MentionTeamRecord =
    teamOf(names.zipWithIndex.map(member))

  /** Every pair must pass core's contract: a failure here fails the test. */
  private def expanded(
      t: MentionTeamRecord,
      oversize: Boolean = false
  ): Iterator[MentionPairCandidate] =
    PairExpansion.expand(t, oversize, t.provenance).map {
      case Right(p) => p
      case Left(errors) => fail(s"core refused a pair: $errors")
    }

  private def positions(t: MentionTeamRecord): Seq[(Int, Int)] =
    expanded(t).map(p => p.left.position -> p.right.position).toSeq

  test("one author gives no pair") {
    assertEquals(positions(team("A")), Seq.empty)
    assertEquals(PairExpansion.pairCount(1), 0L)
  }

  test("no author gives no pair") {
    assertEquals(positions(team()), Seq.empty)
    assertEquals(PairExpansion.pairCount(0), 0L)
  }

  test("two authors give the one pair") {
    assertEquals(positions(team("A", "B")), Seq(0 -> 1))
  }

  test("three authors give (0,1), (0,2), and (1,2)") {
    assertEquals(positions(team("A", "B", "C")), Seq(0 -> 1, 0 -> 2, 1 -> 2))
  }

  test("five authors give ten pairs, hand-listed") {
    assertEquals(
      positions(team("A", "B", "C", "D", "E")),
      Seq(0 -> 1, 0 -> 2, 0 -> 3, 0 -> 4, 1 -> 2, 1 -> 3, 1 -> 4, 2 -> 3, 2 -> 4, 3 -> 4)
    )
  }

  test("every size from 0 to 60 gives exactly n * (n - 1) / 2 distinct pairs") {
    (0 to 60).foreach { n =>
      val pairs = positions(team((0 until n).map(i => s"Name $i")*))
      assertEquals(pairs.size.toLong, n.toLong * (n - 1) / 2, s"n=$n")
      assertEquals(pairs.distinct.size, pairs.size, s"n=$n")
      assert(pairs.forall((l, r) => l < r), s"n=$n")
    }
  }

  test("a pair count for a huge team does not overflow an Int") {
    assertEquals(PairExpansion.pairCount(100000), 4999950000L)
  }

  test("each pair carries work ID, year, both positions, and source provenance") {
    val t = team("A", "B")
    val p = expanded(t).next()
    assertEquals(p.workId, workId)
    assertEquals(p.year, Some(2020))
    assertEquals(p.left.position, 0)
    assertEquals(p.right.position, 1)
    assertEquals(p.left.mentionId, t.members(0).mentionId)
    assertEquals(p.right.mentionId, t.members(1).mentionId)
    assertEquals(p.source, SourceType.Dblp)
    assertEquals(p.sourceWorkKey, "k/1")
    assertEquals(p.teamSize, 2)
    assertEquals(p.provenance.datasetId, "dblp")
    assert(Wire.encodeValidated(p).isRight)
  }

  test("a person listed twice still pairs, flagged rather than dropped") {
    val t = team("Same", "Other", "Same")
    val pairs = expanded(t).toSeq
    assertEquals(pairs.size, 3)
    assertEquals(pairs.map(_.sameAuthorKey), Seq(false, true, false))
  }

  test(
    "oversize policy: at the threshold is normal, over it is flagged, over the limit is not expanded"
  ) {
    assertEquals(PairExpansion.decide(100, 100, 5000), PairExpansion.Decision.Expand(false))
    assertEquals(PairExpansion.decide(101, 100, 5000), PairExpansion.Decision.Expand(true))
    assertEquals(PairExpansion.decide(5000, 100, 5000), PairExpansion.Decision.Expand(true))
    assertEquals(PairExpansion.decide(5001, 100, 5000), PairExpansion.Decision.NotExpanded)
  }

  test("expansion is lazy, so nothing is built before it is read") {
    val t = team((0 until 3000).map(i => s"Name $i")*)
    val first = expanded(t, oversize = true).take(2).toSeq
    assertEquals(first.map(_.right.position), Seq(1, 2))
    assert(first.forall(_.oversizeTeam))
  }

  test("team and pair contracts refuse inconsistent records") {
    val t = team("A", "B")
    assert(Wire.validate(t.copy(teamSize = 3)).isLeft, "team size must equal the member count")
    assert(Wire.validate(t.copy(members = t.members.reverse)).isLeft, "positions must ascend")
    val p = expanded(t).next()
    assert(
      Wire.validate(p.copy(left = p.right, right = p.left)).isLeft,
      "left must be the lower position"
    )
    assert(Wire.validate(p.copy(teamSize = 1)).isLeft, "a pair needs a team of two")
  }

  test(
    "a slot refused at the source leaves a position gap, and the pair count follows the mentions"
  ) {
    val t = teamOf(Seq(member("A", 0), member("B", 2), member("C", 5)))
    assertEquals(t.teamSize, 3)
    assertEquals(positions(t), Seq(0 -> 2, 0 -> 5, 2 -> 5))
    assert(expanded(t).forall(_.teamSize == 3))
  }

  test("a person listed twice, by hand: four slots give six pairs, with only theirs flagged") {
    val pairs = expanded(team("Same", "B", "Same", "C")).toSeq
    assertEquals(
      pairs.map(p => (p.left.position, p.right.position, p.sameAuthorKey)),
      Seq(
        (0, 1, false),
        (0, 2, true),
        (0, 3, false),
        (1, 2, false),
        (1, 3, false),
        (2, 3, false)
      )
    )
  }

  test("an ORCID iD shared by two slots also sets the flag, whatever their spelling") {
    val orcid = Some("0000-0002-1825-0097")
    val a = member("Josiah Carberry", 0).copy(orcid = orcid)
    val b = member("J. Carberry", 1).copy(orcid = orcid)
    assertEquals(expanded(teamOf(Seq(a, b))).map(_.sameAuthorKey).toSeq, Seq(true))
  }

  test("core's mention ID rule holds: a pair naming another slot's mention is refused") {
    val t = team("A", "B")
    val p = expanded(t).next()
    assert(Wire.validate(p.copy(right = p.right.copy(position = 7))).isLeft)
    assert(
      Wire.validate(t.copy(members = Seq(t.members(0).copy(position = 7), t.members(1)))).isLeft
    )
  }

  test(
    "core's embedded provenance rule holds: output 1, rejected 0, no counters, input at least 1"
  ) {
    val t = team("A", "B")
    val p = expanded(t).next()
    val good = p.provenance
    assert(Wire.validate(p.copy(provenance = good.copy(outputRecordCount = 2L))).isLeft)
    assert(Wire.validate(p.copy(provenance = good.copy(rejectedRecordCount = 1L))).isLeft)
    assert(Wire.validate(p.copy(provenance = good.copy(inputRecordCount = 0L))).isLeft)
    assert(
      Wire
        .validate(
          p.copy(provenance =
            good.copy(counters = Seq(scholarchain.core.model.ProvenanceCounter("g", "n", 1L)))
          )
        )
        .isLeft
    )
  }
