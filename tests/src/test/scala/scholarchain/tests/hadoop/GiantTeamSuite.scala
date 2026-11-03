package scholarchain.tests.hadoop

import scholarchain.core.model.*
import scholarchain.hadoop.common.*
import upickle.default.read

import java.nio.charset.StandardCharsets.UTF_8

/** Teams over `--oversize-team-threshold` and `--team-expansion-limit`, scaled small so that exact
  * counts are hand-checkable and the runtime stays low. The limit is a parameter, so the policy is
  * the same one that a team of thousands meets.
  */
class GiantTeamSuite extends AdversarialSuite:
  private def team(key: String, n: Int, prefix: String = "Person"): String =
    art(
      key,
      title = s"Team of $n.",
      authors = (1 to n).map(i => s"$prefix$i Family$key$i".replace("/", ""))
    )

  private def pairCount(n: Long): Long = n * (n - 1) / 2

  private lazy val boundaryBase = fresh("boundaries")

  /** Threshold 5 and limit 20, with a team on each side of both. */
  private lazy val boundary: Chain =
    val input = write(
      boundaryBase,
      "in.xml",
      dblp(
        team("g/0", 0),
        team("g/1", 1),
        team("g/2", 2),
        team("g/5", 5),
        team("g/6", 6),
        team("g/20", 20),
        team("g/21", 21),
        team("g/40", 40)
      )
    )
    chain(
      boundaryBase,
      Map("dblp" -> Seq(input)),
      extra = Seq("--oversize-team-threshold", "5", "--team-expansion-limit", "20")
    )

  test("giant team: invariants hold across a run with teams on both sides of both limits") {
    assertInvariants(boundary.results)
  }

  test("giant team: expanded teams give exactly n(n-1)/2 distinct pairs, in canonical order") {
    val j08 = boundary("J08-CoauthorPairExpansion")
    val pairs = Out.decoded[MentionPairCandidate](j08, Outputs.Pairs)
    val counts = pairs.groupBy(_.sourceWorkKey).view.mapValues(_.size.toLong).toMap
    assertEquals(
      counts,
      Map(
        "g/2" -> pairCount(2),
        "g/5" -> pairCount(5),
        "g/6" -> pairCount(6),
        "g/20" -> pairCount(20)
      )
    )
    assertEquals(Out.scholar(j08, Counters.EmittedPair), 1L + 10L + 15L + 190L)
    pairs.groupBy(_.sourceWorkKey).foreach { (k, ps) =>
      val positions = ps.map(p => p.left.position -> p.right.position)
      assertEquals(positions.distinct.size, positions.size, k)
      assert(positions.forall((a, b) => a < b), k)
      val n = ps.head.teamSize
      assertEquals(
        positions.toSet,
        (for
          i <- 0 until n
          j <- i + 1 until n
        yield i -> j).toSet,
        k
      )
    }
    assertEquals(Out.counter(j08, "scholarchain.max", "largest-pair-expansion"), 190L)
  }

  test("giant team: the oversize flag and counter start above the threshold, not at it") {
    val j08 = boundary("J08-CoauthorPairExpansion")
    val pairs = Out.decoded[MentionPairCandidate](j08, Outputs.Pairs)
    val flags = pairs.groupBy(_.sourceWorkKey).view.mapValues(_.map(_.oversizeTeam).distinct).toMap
    assertEquals(flags("g/2"), Vector(false))
    assertEquals(flags("g/5"), Vector(false), "a team of exactly the threshold is not oversize")
    assertEquals(flags("g/6"), Vector(true))
    assertEquals(flags("g/20"), Vector(true))
    val j07 = boundary("J07-PublicationTeam")
    assertEquals(Out.scholar(j07, Counters.OversizeAuthorTeam), 4L, "6, 20, 21, and 40")
    assertEquals(Out.scholar(j08, Counters.OversizeAuthorTeam), 4L, "6, 20, 21, and 40")
    assertEquals(Out.counter(j07, "scholarchain.max", "max-team-size"), 40L)
  }

  test("giant team: over the limit gives one rejected line with its pair count, and no pairs") {
    val j08 = boundary("J08-CoauthorPairExpansion")
    val rejected = Out.rejects(j08)
    assertEquals(rejected.map(_.reason).distinct, Vector("oversize-team-not-expanded"))
    assertEquals(rejected.map(_.scope).distinct, Vector("field"))
    assertEquals(rejected.size, 2)
    assertEquals(Out.scholar(j08, Counters.RejectedField), 2L)
    assertEquals(Out.scholar(j08, Counters.Rejected), 0L, "the team record itself is kept")
    assertEquals(Out.reasonCount(j08, "oversize-team-not-expanded"), 2L)
    val details = rejected.map(_.detail)
    assert(
      details.exists(_.contains(s"team of 21 would give ${pairCount(21)} pairs")),
      details.toString
    )
    assert(
      details.exists(_.contains(s"team of 40 would give ${pairCount(40)} pairs")),
      details.toString
    )
    val rawTeams = rejected.map(r => Out.Decoders(Outputs.Teams)(r.raw))
    assertEquals(rawTeams, Vector(None, None), "each rejected line holds the decodable team")
  }

  test("giant team: every team stays in J07 and J09, with all of its members and author papers") {
    val j07 = boundary("J07-PublicationTeam")
    val sizes = Out
      .decoded[MentionTeamRecord](j07, Outputs.Teams)
      .map(t => t.sourceWorkKey -> t.teamSize)
      .toMap
    assertEquals(
      sizes,
      Map(
        "g/0" -> 0,
        "g/1" -> 1,
        "g/2" -> 2,
        "g/5" -> 5,
        "g/6" -> 6,
        "g/20" -> 20,
        "g/21" -> 21,
        "g/40" -> 40
      )
    )
    assertEquals(Out.lines(j07, Outputs.AuthorPapers).size, 95)
    val j09 = boundary("J09-GraphCandidateExport")
    assertEquals(Out.lines(j09, "team").size, 8)
    assertEquals(Out.lines(j09, "author-paper").size, 95)
    assertEquals(Out.lines(j09, "pair-candidate").size.toLong, 216L)
  }

  test("giant team: peers are capped at 50 in members, so one big team cannot make huge keys") {
    val base = fresh("peer-cap")
    val input = write(base, "in.xml", dblp(team("cap/1", 70)))
    val c = chain(base, Map("dblp" -> Seq(input)), extra = Seq("--team-expansion-limit", "70"))
    assertInvariants(c.results)
    val members = Out.lines(c("J05a-BlockMembers"), Outputs.Members).map(read[BlockMember](_))
    assertEquals(members.size, 71, "the work and each mention")
    assert(members.forall(_.peerSurnames.size <= 50), members.map(_.peerSurnames.size).max.toString)
    assertEquals(Out.scholar(c("J08-CoauthorPairExpansion"), Counters.EmittedPair), pairCount(70))
  }

  test("giant team: refused slots leave position gaps, and the count still uses real mentions") {
    val base = fresh("gaps")
    val slots = (0 until 25).map { i =>
      if i % 5 == 0 then """{"author":{"display_name":null}}"""
      else s"""{"author":{"display_name":"Member$i Family$i"}}"""
    }
    val input = write(
      base,
      "in.jsonl",
      s"""{"id":"W1","title":"Gappy","publication_year":2020,"authorships":[${slots.mkString(
          ","
        )}]}""" +
        "\n",
      UTF_8
    )
    val c = chain(
      base,
      Map("openalex" -> Seq(input)),
      extra = Seq("--oversize-team-threshold", "19", "--team-expansion-limit", "20")
    )
    assertInvariants(c.results)
    val teams = Out.decoded[MentionTeamRecord](c("J07-PublicationTeam"), Outputs.Teams)
    assertEquals(teams.map(_.teamSize), Vector(20))
    assertEquals(teams.head.members.map(_.position).take(4), Seq(1, 2, 3, 4))
    val j08 = c("J08-CoauthorPairExpansion")
    assertEquals(Out.scholar(j08, Counters.EmittedPair), pairCount(20))
    val pairs = Out.decoded[MentionPairCandidate](j08, Outputs.Pairs)
    assert(pairs.forall(_.oversizeTeam), "20 is over a threshold of 19")
    assert(pairs.forall(p => p.left.position % 5 != 0 && p.right.position % 5 != 0))
    assertEquals(Out.reasonCount(c("J02-SourceNormalize"), "missing-author-name"), 5L)
  }

  test("giant team: a person listed on every slot is flagged on every pair, and none is dropped") {
    val orcid = "0000-0002-1825-0097"
    val base = fresh("same-person")
    val authors =
      (0 until 15).map(_ => s"""<author orcid="$orcid">One Person</author>""").mkString
    val input = write(
      base,
      "in.xml",
      dblp(s"""<article key="p/1">$authors<title>Me Myself.</title><year>2020</year></article>""")
    )
    val c = chain(base, Map("dblp" -> Seq(input)))
    assertInvariants(c.results)
    val pairs = Out.decoded[MentionPairCandidate](c("J08-CoauthorPairExpansion"), Outputs.Pairs)
    assertEquals(pairs.size.toLong, pairCount(15))
    assert(pairs.forall(_.sameAuthorKey))
    assertEquals(Out.lines(c("J09-GraphCandidateExport"), "pair-candidate").size, 105)
  }

  test("giant team: limit 1 expands nothing at all, and a one-author team has no reject line") {
    val base = fresh("limit-one")
    val input = write(base, "in.xml", dblp(team("o/1", 1), team("o/2", 2), team("o/3", 3)))
    val c = chain(
      base,
      Map("dblp" -> Seq(input)),
      extra = Seq("--oversize-team-threshold", "1", "--team-expansion-limit", "1")
    )
    assertInvariants(c.results)
    val j08 = c("J08-CoauthorPairExpansion")
    assertEquals(Out.scholar(j08, Counters.EmittedPair), 0L)
    assertEquals(Out.scholar(j08, Counters.OversizeAuthorTeam), 2L)
    assertEquals(Out.reasonCount(j08, "oversize-team-not-expanded"), 2L)
    assertEquals(j08.has(Outputs.Pairs), false)
    assert(c("J09-GraphCandidateExport").has("team"))
  }

  test("giant team: pair sets equal across 1 and 5 reducers, split between reducers by work only") {
    val input = write(
      fresh("reducers-input"),
      "in.xml",
      dblp(team("r/10", 10), team("r/12", 12), team("r/8", 8))
    )
    val view = Seq(1, 5).map { n =>
      val c = chain(
        fresh(s"reducers-$n"),
        Map("dblp" -> Seq(input)),
        extra = Seq("--reducers", n.toString)
      )
      assertInvariants(c.results)
      Out.logicalView(Seq(c("J08-CoauthorPairExpansion"), c("J07-PublicationTeam")))
    }
    assertEquals(view(1), view(0))
  }
