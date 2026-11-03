package scholarchain.hadoop.blocking

import munit.FunSuite
import scholarchain.core.ids.{Normalization, SourceKey, StableIds, WorkAnchor}
import scholarchain.core.model.*
import scholarchain.core.wire.SchemaVersions
import scholarchain.hadoop.common.BlockMember
import scholarchain.hadoop.testsupport.Fixtures

class BlockingSuite extends FunSuite:
  private def mention(
      name: String,
      source: SourceType = SourceType.Dblp,
      key: String = "k/1",
      position: Int = 0,
      affiliations: Seq[String] = Nil
  ): AuthorMention =
    val k = SourceKey.of(source, key).toOption.get
    AuthorMention(
      SchemaVersions.AuthorMention.current,
      StableIds.mentionId(k, position).toOption.get,
      StableIds.workId(WorkAnchor.Source(k)),
      source,
      key,
      position,
      name,
      None,
      None,
      affiliations,
      Fixtures.provenance()
    )

  private def work(
      title: String,
      year: Int = 2020,
      key: String = "k/1",
      source: SourceType = SourceType.Dblp
  ): WorkRecord =
    val k = SourceKey.of(source, key).toOption.get
    WorkRecord(
      SchemaVersions.WorkRecord.current,
      StableIds.workId(WorkAnchor.Source(k)),
      source,
      key,
      None,
      None,
      title,
      Normalization.title(title).toOption.get,
      Some(year),
      None,
      None,
      Nil,
      Nil,
      Fixtures.provenance()
    )

  private def keysOf(m: BlockMember, t: BlockingKeyType): Seq[String] =
    BlockingKeys.primary(m).filter(_.keyType == t).map(_.keyValue)

  test("a homonym suffix does not split a name's block, and is kept as a feature input") {
    val a = BlockingKeys.mentionMember(mention("Wei Wang 0001"), Some(2020), Nil)
    val b = BlockingKeys.mentionMember(mention("Wei Wang"), Some(2020), Nil)
    assertEquals(keysOf(a, BlockingKeyType.NormalizedName), Seq("wei wang"))
    assertEquals(keysOf(b, BlockingKeyType.NormalizedName), Seq("wei wang"))
    assertEquals(a.homonymSuffix, Some("0001"))
    assertEquals(b.homonymSuffix, None)
  }

  test("names use core's normalisation: case, diacritics, and apostrophes") {
    val a = BlockingKeys.mentionMember(mention("Jón O'Brien"), None, Nil)
    val b = BlockingKeys.mentionMember(mention("JON OBRIEN"), None, Nil)
    assertEquals(
      keysOf(a, BlockingKeyType.NormalizedName),
      keysOf(b, BlockingKeyType.NormalizedName)
    )
    assertEquals(
      keysOf(a, BlockingKeyType.NormalizedName),
      Seq(Normalization.personName("Jon OBrien").toOption.get)
    )
  }

  test(
    "initials key is first initial plus surname, so a spelled-out and an abbreviated name meet"
  ) {
    val a = BlockingKeys.mentionMember(mention("Josiah S. Carberry"), None, Nil)
    val b = BlockingKeys.mentionMember(mention("J. Carberry"), None, Nil)
    assertEquals(keysOf(a, BlockingKeyType.Initials), Seq("j carberry"))
    assertEquals(keysOf(b, BlockingKeyType.Initials), Seq("j carberry"))
  }

  test("coauthor-context keys use the surname and the two smallest peers") {
    val m = BlockingKeys.mentionMember(mention("Ann Lee"), None, Seq("zhou", "brown", "adams"))
    assertEquals(keysOf(m, BlockingKeyType.CoauthorContext), Seq("lee|adams", "lee|brown"))
  }

  test("an affiliation key is present only when there is an affiliation") {
    val m = BlockingKeys.mentionMember(
      mention("Ann Lee", affiliations = Seq("Dept of CS, MIT, USA")),
      None,
      Nil
    )
    assertEquals(keysOf(m, BlockingKeyType.Affiliation), Seq("lee|dept of cs"))
    val none = BlockingKeys.mentionMember(mention("Ann Lee"), None, Nil)
    assertEquals(keysOf(none, BlockingKeyType.Affiliation), Seq.empty)
  }

  test("a name with no letters builds no key, which J05 reports") {
    val m = BlockingKeys.mentionMember(mention("1234"), None, Nil)
    assertEquals(BlockingKeys.primary(m), Seq.empty)
  }

  test("work keys are the title, year with leading tokens, and venue with leading tokens") {
    val m = BlockingKeys.workMember(work("Deep Learning for Graphs.").copy(venueId = None), Nil)
    assertEquals(keysOf(m, BlockingKeyType.Title), Seq("deep learning for graphs"))
    assertEquals(keysOf(m, BlockingKeyType.Year), Seq("2020|deep learning for"))
    assertEquals(keysOf(m, BlockingKeyType.Venue), Seq.empty)
    val withVenue = m.copy(venue = Some("ven:1"))
    assertEquals(keysOf(withVenue, BlockingKeyType.Venue), Seq("ven:1|deep learning"))
  }

  test("primary keys are sorted, distinct, and independent of peer input order") {
    val a = BlockingKeys.mentionMember(mention("Ann Lee"), None, Seq("b", "a", "c"))
    val b = BlockingKeys.mentionMember(mention("Ann Lee"), None, Seq("c", "a", "b"))
    assertEquals(BlockingKeys.primary(a), BlockingKeys.primary(b))
    assertEquals(BlockingKeys.primary(a), BlockingKeys.primary(a).distinct.sorted)
  }

  test("a key value over core's limit is hashed, not truncated, so long keys cannot collide") {
    val long1 = "x" * 2000 + "a"
    val long2 = "x" * 2000 + "b"
    val a = BlockingKeys.bounded(long1).get
    val b = BlockingKeys.bounded(long2).get
    assert(a.length <= 1024)
    assertNotEquals(a, b)
    assert(a.startsWith("sha256:"))
    assertEquals(BlockingKeys.bounded("   "), None)
    assertEquals(BlockingKeys.bounded(" ok "), Some("ok"))
  }

  test("two values differing only in a lone surrogate never share a hashed key") {
    val keys = Seq("a\ud800", "a\ud801", "a\udc00", "\ud800a", "a?", "a�")
      .map(BlockingKeys.bounded(_).get)
    assertEquals(keys.distinct.size, keys.size, keys.toString)
    keys.take(4).foreach(k => assert(k.startsWith("sha256:"), k))
    keys.foreach(k => assertEquals(Normalization.sourceKey(k), Right(k)))
  }

  test("a member decoded from a crafted line reaches the key function without a collision") {
    def crafted(escape: String) =
      val line = upickle.default
        .write(BlockingKeys.mentionMember(mention("Ann Lee"), None, Nil))
        .replace("\"ann lee\"", s"\"ann$escape lee\"")
      val member = upickle.default.read[BlockMember](line)
      assert(member.normalizedName.exists(_.exists(Character.isSurrogate)), line)
      keysOf(member, BlockingKeyType.NormalizedName)
    assertNotEquals(crafted("\\ud800"), crafted("\\ud801"))
  }

  test("source names and titles cannot put a lone surrogate into a key: core's rules remove it") {
    val m = BlockingKeys.mentionMember(mention("Ann\ud800 Lee"), Some(2020), Nil)
    val w = BlockingKeys.workMember(work("Deep\ud800 Learning"), Nil)
    val keys = (BlockingKeys.primary(m) ++ BlockingKeys.primary(w)).map(_.keyValue)
    assert(keys.nonEmpty)
    keys.foreach(k => assert(!k.exists(Character.isSurrogate), k))
    keys.foreach(k => assert(!k.startsWith("sha256:"), k))
  }

  test("a hashed key for well-formed text is still the plain SHA-256 of its UTF-8") {
    val long = "t" * 1100 + "😀"
    assertEquals(
      BlockingKeys.bounded(long),
      Some(scholarchain.core.ids.StableHash.textSha256(long))
    )
  }

  test("every produced key passes core's key rule") {
    val members = Seq(
      BlockingKeys.mentionMember(mention("Ann\tLee"), Some(2020), Seq("x")),
      BlockingKeys.workMember(work("T" * 5000 + " end."), Nil)
    )
    members.flatMap(BlockingKeys.primary).foreach { k =>
      assertEquals(Normalization.sourceKey(k.keyValue), Right(k.keyValue))
    }
  }

  test(
    "fallback keys narrow the parent: composite, naming the parent, by year, coauthor, and affiliation"
  ) {
    val m = BlockingKeys.mentionMember(
      mention("Ann Lee", affiliations = Seq("MIT")),
      Some(2020),
      Seq("zhou")
    )
    val parent = BlockKey(BlockingKeyType.NormalizedName, "ann lee")
    val keys = BlockingKeys.fallback(m, parent)
    assert(keys.forall(_.keyType == BlockingKeyType.Composite))
    assertEquals(
      keys.map(_.keyValue),
      Seq(
        "normalized-name:ann lee|affiliation=mit",
        "normalized-name:ann lee|coauthor=zhou",
        "normalized-name:ann lee|year=2020"
      )
    )
  }

  test("a work's fallback keys narrow by year, source, and title prefix") {
    val m = BlockingKeys.workMember(work("Deep Learning for Graphs."), Nil)
    val keys = BlockingKeys.fallback(m, BlockKey(BlockingKeyType.Year, "2020|deep learning for"))
    assertEquals(
      keys.map(_.keyValue),
      Seq(
        "year:2020|deep learning for|source=dblp",
        "year:2020|deep learning for|title=deep lea",
        "year:2020|deep learning for|year=2020"
      )
    )
  }

  test("member lists are sorted and distinct, so a block's features do not depend on input order") {
    val m = BlockingKeys.mentionMember(mention("A B"), None, Seq("z", "a", "z"))
    assertEquals(m.peerSurnames, Seq("a", "z"))
  }

  // ---- Features ----------------------------------------------------------------------------

  private val annDblp =
    BlockingKeys.mentionMember(mention("Ann Lee", key = "k/1"), Some(2020), Seq("wu", "zhou"))
  private val annAlex = BlockingKeys.mentionMember(
    mention("Ann M Lee", SourceType.OpenAlex, "W2"),
    Some(2023),
    Seq("wu")
  )

  test("researcher features are hand-checkable measurements") {
    val (n, c) = CandidateFeatures.compute(annDblp, annAlex)
    assertEqualsDouble(n("name_token_jaccard"), 2.0 / 3.0, 1e-12)
    assertEqualsDouble(n("peer_surname_jaccard"), 1.0 / 2.0, 1e-12)
    assertEqualsDouble(n("affiliation_token_jaccard"), 0.0, 1e-12)
    assertEqualsDouble(n("year_gap"), 3.0, 1e-12)
    assertEquals(c("orcid"), "missing")
    assertEquals(c("surname"), "agree")
    assertEquals(c("initials"), "agree")
    assertEquals(c("source_pair"), "dblp+openalex")
    assertEquals(c("same_source_key"), "no")
  }

  test("features do not depend on argument order") {
    assertEquals(
      CandidateFeatures.compute(annDblp, annAlex),
      CandidateFeatures.compute(annAlex, annDblp)
    )
  }

  test("agreement values: agree, disagree, missing") {
    assertEquals(CandidateFeatures.agreement(Some(1), Some(1)), "agree")
    assertEquals(CandidateFeatures.agreement(Some(1), Some(2)), "disagree")
    assertEquals(CandidateFeatures.agreement(Some(1), None), "missing")
    assertEquals(CandidateFeatures.agreement(None, None), "missing")
  }

  test("a missing year leaves out the year gap rather than inventing one") {
    val (n, _) = CandidateFeatures.compute(annDblp.copy(year = None), annAlex)
    assert(!n.contains("year_gap"))
  }

  test("work features are hand-checkable measurements") {
    val a = BlockingKeys.workMember(work("Deep Learning", key = "k/1"), Seq("lee"))
    val b = BlockingKeys.workMember(work("Deep Learning for Graphs", 2021, "k/2"), Seq("lee", "wu"))
    val (n, c) = CandidateFeatures.compute(a, b)
    assertEqualsDouble(n("title_token_jaccard"), 0.5, 1e-12)
    assertEqualsDouble(n("author_surname_jaccard"), 0.5, 1e-12)
    assertEqualsDouble(n("year_gap"), 1.0, 1e-12)
    assertEquals(c("doi"), "missing")
    assertEquals(c("source_pair"), "dblp+dblp")
  }

  test("the feature output fits core's candidate contract, and holds no score or decision field") {
    val (n, c) = CandidateFeatures.compute(annDblp, annAlex)
    val created = MatchCandidate.create(
      MatchEntityKind.Researcher,
      annDblp.ref,
      annAlex.ref,
      BlockingKeys.primary(annDblp),
      CandidateFeatures.SetVersion,
      n,
      c,
      Fixtures.provenance()
    )
    assert(created.isRight, created.toString)
    val names = n.keySet ++ c.keySet
    assert(
      !names.exists(x => x.contains("score") || x.contains("decision") || x.contains("outcome"))
    )
  }
