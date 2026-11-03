package scholarchain.tests.hadoop

import scholarchain.core.model.*
import scholarchain.hadoop.common.*
import scholarchain.hadoop.pipeline.JobResult
import upickle.default.read

import java.nio.charset.StandardCharsets.UTF_8

/** A common name far over `--max-block-size`: bounded candidates, audited blocks, and fallback. */
class CommonNameSuite extends AdversarialSuite:
  private def oversize(r: JobResult): Vector[OversizeBlock] =
    Out.decoded[OversizeBlock](r, Outputs.OversizeBlocks)

  private def ready(r: JobResult): Vector[KeyedMember] =
    Out.lines(r, Outputs.ReadyBlocks).map(read[KeyedMember](_))

  private def blockKeys(r: JobResult): Vector[BlockingKeyRecord] =
    Out.decoded[BlockingKeyRecord](r, Outputs.BlockKeys)

  private def pairs(s: Long): Long = s * (s - 1) / 2

  /** Checks the whole oversize policy of a chain against the block size `max`. */
  private def assertBounded(c: Chain, max: Int): Unit =
    val primary = c("J05b-BlockingKey")
    val fallback = c.find("J05c-BlockingKeyFallback")
    val stages = Seq(primary) ++ fallback

    stages.foreach { r =>
      assertEquals(
        Out.scholar(r, Counters.OversizeBlock),
        oversize(r).size.toLong,
        s"${r.stage}: one audit record per counted block"
      )
      oversize(r).foreach { b =>
        assertEquals(b.maxBlockSize, max.toLong, b.key.toString)
        assert(b.memberCount > max, s"${b.key} is not over the maximum")
        assert(b.membersUri.startsWith(r.outputUri), b.membersUri)
        assertEquals(
          blockKeys(r).count(k => k.key == b.key && k.entityKind == b.entityKind).toLong,
          b.memberCount,
          s"${r.stage}: the audit artifact holds every member of ${b.key}"
        )
      }
    }
    oversize(primary).foreach(b =>
      assertEquals(b.disposition, OversizeBlockDisposition.FallbackKeys, b.key.toString)
    )
    fallback.foreach(r =>
      oversize(r).foreach(b =>
        assertEquals(b.disposition, OversizeBlockDisposition.NotExpanded, b.key.toString)
      )
    )

    // Only blocks within the maximum are expanded, and each gives exactly its pairs.
    val readyGroups = stages.flatMap(ready).groupBy(k => (k.member.entityKind, k.key))
    readyGroups.foreach((k, g) => assert(g.size <= max, s"$k has ${g.size} members"))
    val oversizedKeys = stages.flatMap(oversize).map(b => (b.entityKind, b.key)).toSet
    assertEquals(
      readyGroups.keySet.intersect(oversizedKeys),
      Set.empty,
      "an oversize block is ready"
    )

    c.find("J06a-CandidatePairs").foreach { j06a =>
      val sameId = Out.counter(j06a, Counters.Detail, "PAIR_WITH_SAME_RECORD_ID")
      val keyed = Out.lines(j06a, Outputs.KeyedPairs).map(read[KeyedPair](_))
      assertEquals(
        keyed.size.toLong + sameId,
        readyGroups.values.map(g => pairs(g.size.toLong)).sum,
        "keyed pairs = sum of s(s-1)/2 over ready blocks"
      )
      assert(keyed.forall(p => !oversizedKeys.contains((p.entityKind, p.key))))
      assert(
        keyed.size.toLong <= readyGroups.size * pairs(max.toLong),
        "bounded by B(B-1)/2 per key"
      )
      c.find("J06b-CandidateJoin").foreach { j06b =>
        val candidates = Out.decoded[MatchCandidate](j06b, Outputs.Candidates)
        assertEquals(candidates.map(_.candidateId).distinct.size, candidates.size)
        assert(candidates.size <= keyed.size)
        assertEquals(
          candidates.map(_.blockingKeys.size.toLong).sum,
          keyed.size.toLong,
          "every keyed pair lands in exactly one candidate's key list"
        )
        val keys = candidates.flatMap(_.blockingKeys).toSet
        assert(!oversizedKeys.exists((_, key) => keys.contains(key)))
      }
    }

  /** `n` one-author papers by one name, spread over `years` years. */
  private def commonName(n: Int, years: Int, name: String = "Wei Wang"): String =
    dblp((0 until n).map { i =>
      art(
        s"c/$i",
        title = s"Unique topic$i number$i.",
        year = (2000 + (i % years)).toString,
        authors = Seq(name)
      )
    }*)

  test("common name: 60 mentions at B=5 are audited, narrowed by year, and bounded to 120 pairs") {
    val base = fresh("sixty")
    val input = write(base, "in.xml", commonName(60, years = 12))
    val c = chain(base, Map("dblp" -> Seq(input)), extra = Seq("--max-block-size", "5"))
    assertInvariants(c.results)
    assertBounded(c, 5)

    val j05b = c("J05b-BlockingKey")
    val name =
      oversize(j05b).find(_.key == BlockKey(BlockingKeyType.NormalizedName, "wei wang")).get
    assertEquals(name.memberCount, 60L)
    assertEquals(name.disposition, OversizeBlockDisposition.FallbackKeys)
    val initials = oversize(j05b).find(_.key == BlockKey(BlockingKeyType.Initials, "w wang")).get
    assertEquals(initials.memberCount, 60L)

    val j05c = c("J05c-BlockingKeyFallback")
    assertEquals(oversize(j05c), Vector.empty, "12 years of 5 each fit under B")
    val fallbackKeys = ready(j05c).map(_.key).distinct
    assert(fallbackKeys.forall(_.keyType == BlockingKeyType.Composite))
    assertEquals(fallbackKeys.size, 24, "two parents, twelve years")

    val candidates = Out.decoded[MatchCandidate](c("J06b-CandidateJoin"), Outputs.Candidates)
    val researchers = candidates.filter(_.entityKind == MatchEntityKind.Researcher)
    assertEquals(researchers.size, 120, "12 * C(5, 2), far below C(60, 2) = 1770")
    assert(
      researchers.forall(_.blockingKeys.size == 2),
      "both parents found each pair, and J06b consolidated them"
    )
    assert(
      researchers.forall(_.numericFeatures.get("year_gap").contains(0.0)),
      "a year-narrowed block pairs only same-year mentions"
    )
  }

  test("common name: a block that stays oversize under every fallback key gives no pair at all") {
    val base = fresh("not-expanded")
    val input = write(base, "in.xml", commonName(30, years = 1))
    val c = chain(base, Map("dblp" -> Seq(input)), extra = Seq("--max-block-size", "4"))
    assertInvariants(c.results)
    assertBounded(c, 4)
    val j05c = c("J05c-BlockingKeyFallback")
    val blocks = oversize(j05c)
    assert(
      blocks.exists(_.key.keyValue == "normalized-name:wei wang|year=2000"),
      blocks.map(_.key).toString
    )
    assert(blocks.exists(_.key.keyValue == "initials:w wang|year=2000"))
    assert(blocks.forall(_.memberCount == 30L))
    val researchers = c
      .find("J06b-CandidateJoin")
      .toVector
      .flatMap(Out.decoded[MatchCandidate](_, Outputs.Candidates))
      .filter(_.entityKind == MatchEntityKind.Researcher)
    assertEquals(researchers, Vector.empty, "a name with no narrowing fact yields no candidate")
  }

  test("common name: a block of exactly B is expanded, and B + 1 is not") {
    val exact = fresh("exactly-b")
    val atLimit = chain(
      exact,
      Map("dblp" -> Seq(write(exact, "in.xml", commonName(5, years = 1)))),
      extra = Seq("--max-block-size", "5")
    )
    assertInvariants(atLimit.results)
    assertBounded(atLimit, 5)
    assertEquals(oversize(atLimit("J05b-BlockingKey")), Vector.empty)
    assertEquals(atLimit.find("J05c-BlockingKeyFallback"), None, "no fallback job when none needed")
    val atCandidates =
      Out.decoded[MatchCandidate](atLimit("J06b-CandidateJoin"), Outputs.Candidates)
    assertEquals(atCandidates.count(_.entityKind == MatchEntityKind.Researcher), 10)

    val over = fresh("b-plus-one")
    val past = chain(
      over,
      Map("dblp" -> Seq(write(over, "in.xml", commonName(6, years = 1)))),
      extra = Seq("--max-block-size", "5")
    )
    assertInvariants(past.results)
    assertBounded(past, 5)
    val oversized =
      oversize(past("J05b-BlockingKey")).filter(_.entityKind == MatchEntityKind.Researcher)
    assertEquals(oversized.map(_.memberCount).distinct, Vector(6L))
  }

  test("common name: at B=1 nothing expands, and the chain still finishes") {
    val base = fresh("b-one")
    val c = chain(
      base,
      Map("dblp" -> Seq(write(base, "in.xml", commonName(4, years = 2)))),
      extra = Seq("--max-block-size", "1")
    )
    assertInvariants(c.results)
    assertBounded(c, 1)
    assertEquals(c.find("J06b-CandidateJoin"), None, "no pair exists to join")
  }

  test(
    "common name: homonym suffixes, case, and diacritics fall into one block, and keep features"
  ) {
    val spellings = (1 to 8).map(i => f"Wei Wang $i%04d") ++
      Seq("WEI WANG", "wei wang", "W&eacute;i W&aacute;ng", "Wei&nbsp;Wang")
    val base = fresh("homonyms")
    val records = spellings.zipWithIndex.map { (s, i) =>
      art(s"h/$i", title = s"Paper topic$i.", year = (2000 + i % 3).toString, authors = Seq(s))
    }
    val c = chain(
      base,
      Map("dblp" -> Seq(write(base, "in.xml", dblp(records*)))),
      extra = Seq("--max-block-size", "6")
    )
    assertInvariants(c.results)
    assertBounded(c, 6)
    val name = oversize(c("J05b-BlockingKey"))
      .find(_.key == BlockKey(BlockingKeyType.NormalizedName, "wei wang"))
      .get
    assertEquals(name.memberCount, spellings.size.toLong)
    val features = Out
      .decoded[MatchCandidate](c("J06b-CandidateJoin"), Outputs.Candidates)
      .filter(_.entityKind == MatchEntityKind.Researcher)
      .map(_.categoricalFeatures("homonym_suffix"))
      .toSet
    assert(features.contains("disagree"), s"two different suffixes: $features")
  }

  test("common name: one block is bounded across every source that it joins") {
    val base = fresh("cross-source")
    val xml = write(base, "d.xml", commonName(10, years = 3))
    val oa = write(
      base,
      "o.jsonl",
      (0 until 10)
        .map(i =>
          s"""{"id":"W$i","title":"OpenAlex topic$i","publication_year":${2000 + i % 3},""" +
            """"authorships":[{"author":{"display_name":"WEI WANG"}}]}"""
        )
        .mkString("\n") + "\n",
      UTF_8
    )
    val cr = write(
      base,
      "c.jsonl",
      (0 until 10)
        .map(i =>
          s"""{"DOI":"10.1000/cr$i","title":["Crossref topic$i"],""" +
            s""""issued":{"date-parts":[[${2000 + i % 3}]]},""" +
            """"author":[{"given":"Wei","family":"Wang"}]}"""
        )
        .mkString("\n") + "\n",
      UTF_8
    )
    val c = chain(
      base,
      Map("dblp" -> Seq(xml), "openalex" -> Seq(oa), "crossref" -> Seq(cr)),
      extra = Seq("--max-block-size", "12")
    )
    assertInvariants(c.results)
    assertBounded(c, 12)
    val j05b = c("J05b-BlockingKey")
    assertEquals(j05b.datasetId, "crossref+dblp+openalex")
    assertEquals(
      oversize(j05b)
        .find(_.key == BlockKey(BlockingKeyType.NormalizedName, "wei wang"))
        .get
        .memberCount,
      30L
    )
    val sourcePairs = Out
      .decoded[MatchCandidate](c("J06b-CandidateJoin"), Outputs.Candidates)
      .filter(_.entityKind == MatchEntityKind.Researcher)
      .map(_.categoricalFeatures("source_pair"))
      .toSet
    assertEquals(
      sourcePairs,
      Set(
        "crossref+crossref",
        "crossref+dblp",
        "crossref+openalex",
        "dblp+dblp",
        "dblp+openalex",
        "openalex+openalex"
      )
    )
  }

  test("common name: one name repeated across a whole team is bounded, and pairs still all exist") {
    val base = fresh("same-name-team")
    val input = write(
      base,
      "in.xml",
      dblp(art("same/1", title = "Everyone Is Wei.", authors = Seq.fill(40)("Wei Wang")))
    )
    val c = chain(base, Map("dblp" -> Seq(input)), extra = Seq("--max-block-size", "10"))
    assertInvariants(c.results)
    assertBounded(c, 10)
    val pairsOut = Out.decoded[MentionPairCandidate](c("J08-CoauthorPairExpansion"), Outputs.Pairs)
    assertEquals(pairsOut.size, 780, "40 * 39 / 2 mention pairs, unconsolidated")
    assert(pairsOut.forall(_.sameAuthorKey), "the same source name is flagged, not judged")
    val nameBlock = oversize(c("J05b-BlockingKey"))
      .find(_.key == BlockKey(BlockingKeyType.NormalizedName, "wei wang"))
      .get
    assertEquals(nameBlock.memberCount, 40L)
  }

  test("common name: a common title and a title over the key limit are also bounded") {
    val long = "very long title " * 80
    val base = fresh("common-title")
    val records =
      (0 until 8).map(i =>
        art(s"t/$i", title = "Introduction.", authors = Seq(s"Solo$i Person$i"))
      ) ++
        (0 until 7).map(i => art(s"long/$i", title = long, authors = Seq(s"Long$i Writer$i")))
    val c = chain(
      base,
      Map("dblp" -> Seq(write(base, "in.xml", dblp(records*)))),
      extra = Seq("--max-block-size", "6")
    )
    assertInvariants(c.results)
    assertBounded(c, 6)
    val blocks = oversize(c("J05b-BlockingKey")).filter(_.entityKind == MatchEntityKind.Work)
    assert(blocks.exists(_.key == BlockKey(BlockingKeyType.Title, "introduction")))
    assert(
      blocks.exists(b =>
        b.key.keyType == BlockingKeyType.Title && b.key.keyValue.startsWith("sha256:")
      ),
      "a title over core's key limit is hashed"
    )
    val notExpanded = oversize(c("J05c-BlockingKeyFallback"))
    assert(notExpanded.exists(_.key.keyValue == "title:introduction|title=introduc"))
    assert(notExpanded.exists(_.key.keyValue == "title:introduction|source=dblp"))
    assert(notExpanded.exists(_.key.keyValue == "title:introduction|year=2020"))
  }

  test("common name: an exact identifier group over its maximum is audited and gives no match") {
    val orcid = "0000-0002-1825-0097"
    val base = fresh("exact-oversize")
    val records = (0 until 6).map { i =>
      s"""<article key="o/$i"><author orcid="$orcid">Name$i Person$i</author><title>Paper$i.</title>""" +
        s"""<year>2020</year><ee>https://doi.org/10.1000/shared</ee></article>"""
    }
    val c = chain(
      base,
      Map("dblp" -> Seq(write(base, "in.xml", dblp(records*)))),
      extra = Seq("--max-exact-group-size", "5")
    )
    assertInvariants(c.results)
    val j04 = c("J04b-ExactIdentifierJoin")
    assertEquals(Out.scholar(j04, Counters.OversizeBlock), 2L, "the ORCID and the DOI groups")
    val blocks = oversize(j04)
    assertEquals(
      blocks.map(_.key.keyValue).toSet,
      Set(s"exact:orcid=$orcid", "exact:doi=10.1000/shared")
    )
    assert(blocks.forall(_.disposition == OversizeBlockDisposition.NotExpanded))
    assert(blocks.forall(_.memberCount == 6L))
    assertEquals(Out.lines(j04, Outputs.ExactMatches), Vector.empty)
    assertEquals(Out.counter(j04, "scholarchain.max", "largest-exact-group"), 6L)
  }
