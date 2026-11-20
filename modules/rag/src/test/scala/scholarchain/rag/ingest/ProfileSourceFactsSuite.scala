package scholarchain.rag.ingest

import munit.FunSuite
import scholarchain.core.model.VectorDocumentType
import scholarchain.rag.RagFixtures.{inst, ok, res, topic, ven, work}
import scholarchain.rag.chunk.ChunkingPolicy
import scholarchain.rag.ingest.ProfileSourceFixtures.*
import scholarchain.rag.render.{PathOutcome, Template}

/** Each storage profile-source type mapped to rag facts and then to a document. Nothing absent in
  * the record may appear in the text.
  */
class ProfileSourceFactsSuite extends FunSuite:

  private def lines(t: String) = t.linesIterator.toSeq

  test("researcher facts map to a researcher profile with metrics, community and coauthors") {
    val f = ok(ProfileSourceFacts.researcher(alice))
    assertEquals(f.researcherId, res("alice"))
    assertEquals(f.displayName, Some("Alice Smith"))
    assertEquals(f.bridgeScore, None)
    assertEquals(f.representativeWorks, Nil)
    val d = ok(ProfileSourceFacts.render(alice))
    assertEquals(d.template, Template.ResearcherProfile)
    assertEquals(d.documentType, VectorDocumentType.ResearcherProfile)
    assertEquals(
      lines(d.text),
      Seq(
        "Researcher profile",
        "Name: Alice Smith",
        s"Researcher ID: ${res("alice").value}",
        "Window: 2016-2020",
        "Publications: 3",
        "Distinct coauthors: 1",
        "Weighted degree: 2.50",
        "Coreness: 1",
        "Community: com-7",
        "Topics: Graph Mining",
        "Institutions: University of Example",
        "Frequent coauthors: Bob Jones (2 joint works)",
        "Source dataset: dblp"
      )
    )
    assertEquals(d.researcherId, Some(res("alice")))
    assertEquals(d.communityId, Some("com-7"))
    assertEquals(d.topicIds, Seq(topic("t1")))
    assertEquals(d.institutionIds, Seq(inst("i1")))
  }

  test("absent researcher values stay absent: no name, metric, list or placeholder lines") {
    val d = ok(ProfileSourceFacts.render(nameless.copy(institutions = Nil, topics = Nil)))
    val ls = lines(d.text)
    assertEquals(
      ls,
      Seq(
        "Researcher profile",
        s"Researcher ID: ${res("nameless").value}",
        "Window: 2016-2020",
        "Coreness: 1",
        "Source dataset: dblp"
      )
    )
    Seq("unknown", "none", "undated", "(unnamed)", "n/a").foreach(p =>
      assert(!d.text.contains(p), s"$p in\n${d.text}")
    )
    assert(!ProfileSourceFacts.meaningful(nameless))
    assert(ProfileSourceFacts.meaningful(alice))
  }

  test("a referenced entity without a name is shown by its stable ID, never a made-up label") {
    val d = ok(ProfileSourceFacts.render(community))
    assert(
      d.text.linesIterator.contains(s"Most connected members: Alice Smith; ${res("bob").value}"),
      d.text
    )
  }

  test("community facts map to a community profile with the export's size and no degrees") {
    val f = ok(ProfileSourceFacts.community(community))
    assertEquals(f.algorithm, ProfileSourceFacts.CommunityAlgorithm)
    assertEquals(f.memberCount, 3L)
    assertEquals(f.internalEdgeCount, None)
    assert(f.members.forall(_.count.isEmpty))
    val d = ok(ProfileSourceFacts.render(community))
    assertEquals(d.documentType, VectorDocumentType.CollaborationCommunity)
    assert(d.text.contains("Members: 3"))
    assert(d.text.contains("Algorithm: label-propagation (approximate"))
    assert(!d.text.contains("degree"), d.text)
    assert(!d.text.contains("Internal coauthor edges"))
    assert(!d.text.contains("Institutions:"), d.text)
    assertEquals(d.communityId, Some("com-7"))
  }

  test("work facts map to a GENERATED paper summary; a null citation count is never mentioned") {
    assertEquals(w1.citationCount, None)
    val d = ok(ProfileSourceFacts.render(w1))
    assertEquals(d.template, Template.PaperSummary)
    assertEquals(d.documentType, VectorDocumentType.PaperAbstract)
    assert(Template.PaperSummary.generated)
    assert(!d.text.toLowerCase.contains("citation"), d.text)
    assert(!d.text.contains("Abstract"), d.text)
    assert(d.text.contains("Summary basis: bibliographic metadata only; no abstract text"))
    assert(d.text.contains("Title: Spectral clustering of sparse graphs"))
    assert(d.text.contains("Year: 2017"))
    assert(d.text.contains("Venue: Example Conference"))
    // Authors in position order: Alice (1) before Bob (2).
    assert(d.text.contains("Authors: Alice Smith; Bob Jones"), d.text)
    assertEquals(
      d.sourceRecordIds.map(_.value).toSet,
      Set(
        work("w1").value,
        ven("v1").value,
        res("alice").value,
        res("bob").value,
        topic("t1").value
      )
    )
    assertEquals(ProfileSourceFacts.PaperPolicy.enabled, false)
  }

  test("a citation count the record does carry is rendered as it is") {
    val d = ok(ProfileSourceFacts.render(paper("w9", Some("T"), citationCount = Some(5))))
    assert(d.text.linesIterator.contains("Citations: 5"), d.text)
  }

  test("a work without title or year leaves those lines out") {
    val noTitle = ok(ProfileSourceFacts.render(w2))
    assert(!noTitle.text.contains("Title:"), noTitle.text)
    assert(!ProfileSourceFacts.meaningful(w2))
    val noYear = ok(ProfileSourceFacts.render(w3))
    assert(!noYear.text.contains("Year:"), noYear.text)
    assert(!noYear.text.contains("undated"))
  }

  test("collaboration path facts map hops in order, with IDs for unnamed intermediates") {
    val f = ok(ProfileSourceFacts.path(pathFound))
    assertEquals(f.outcome, PathOutcome.Found)
    assertEquals(f.hops.map(_.from.id), Seq(res("alice"), res("bob")))
    val d = ok(ProfileSourceFacts.render(pathFound))
    assertEquals(d.documentType, VectorDocumentType.CollaborationPath)
    val ls = lines(d.text)
    assert(
      ls.contains(
        s"Hop 1: Alice Smith -> ${res("bob").value} (2 joint works; ${work("w1").value})"
      ),
      d.text
    )
    assert(
      ls.contains(s"Hop 2: ${res("bob").value} -> Carol Lee (1 joint work; ${work("w3").value})"),
      d.text
    )
    assert(ls.contains("Length: 2 hops"))
  }

  test("a no-path status maps to a token reason; unknown or inconsistent paths are refused") {
    val d = ok(ProfileSourceFacts.render(pathNone))
    assert(d.text.linesIterator.contains("Outcome: no path (different-components)"), d.text)
    assertEquals(
      ProfileSourceFacts.pathOutcome(Some(ProfileSourceFacts.NoPathNotReached)),
      Right(PathOutcome.NoPath("not-reached"))
    )
    assert(ProfileSourceFacts.render(pathFound.copy(status = Some("maybe"))).isLeft)
    assert(ProfileSourceFacts.render(pathFound.copy(status = None)).isLeft)
    val mismatch = ProfileSourceFacts.render(pathFound.copy(length = Some(3)))
    assert(mismatch.left.toOption.get.exists(_.contains("differs")), mismatch)
  }

  test("topic facts map to a topic summary that states the count scope") {
    val d = ok(ProfileSourceFacts.render(topicT1))
    assertEquals(d.template, Template.TopicInstitutionSummary)
    assertEquals(d.entityId, topic("t1").value)
    assert(d.topicIds.contains(topic("t1")))
    val ls = lines(d.text)
    assert(ls.contains("Topic: Graph Mining"))
    assert(ls.contains("Works: 3"))
    assert(ls.contains("Researchers: 2"))
    assert(ls.contains("Count scope: slice:neptune-subset"))
    assert(ls.contains("First work year: 2017"))
    assert(ls.contains("Leading researchers: Alice Smith"), d.text)
  }

  test("institution facts map to an institution summary with country and facet") {
    val d = ok(ProfileSourceFacts.render(instI1))
    assertEquals(d.entityId, inst("i1").value)
    assert(d.institutionIds.contains(inst("i1")))
    assert(d.topicIds.contains(topic("t1")))
    assert(d.text.linesIterator.contains("Country: NZ"))
    assert(d.text.startsWith("Institution summary\nInstitution: University of Example\n"))
  }

  test(
    "a value blank after Text.clean (U+00A0, U+2003) is absent: no placeholder, not meaningful"
  ) {
    val nbsp = "   "
    assert(scholarchain.rag.text.Text.isBlank(nbsp))
    assertEquals(nbsp.strip, " ") // what the old String.strip check kept
    val r = nameless.copy(displayName = Some(nbsp))
    assert(!ProfileSourceFacts.meaningful(r))
    val rd = ok(ProfileSourceFacts.render(r)).text
    assert(!rd.contains("Name:"), rd)
    assert(!rd.contains("(unnamed)"), rd)
    val w = w1.copy(title = Some(nbsp))
    assert(!ProfileSourceFacts.meaningful(w))
    val wd = ok(ProfileSourceFacts.render(w)).text
    assert(!wd.contains("Title:"), wd)
    assert(!wd.contains("(untitled)"), wd)
    val t = topicT1.copy(name = Some(nbsp))
    assert(!ProfileSourceFacts.meaningful(t))
    assert(!ok(ProfileSourceFacts.render(t)).text.contains("Topic:"))
    // A referenced entity with a blank name is shown by its stable ID.
    val c = community.copy(topMembers =
      Seq(scholarchain.storage.ingest.NamedRef(res("alice").value, Some(nbsp)))
    )
    val cd = ok(ProfileSourceFacts.render(c)).text
    assert(cd.linesIterator.contains(s"Most connected members: ${res("alice").value}"), cd)
  }

  test("templates given blank names directly print IDs or nothing, never a placeholder") {
    import scholarchain.rag.RagFixtures
    import scholarchain.rag.render.{PersonRef, Templates, WorkRef}
    val f = RagFixtures.alice.copy(
      displayName = Some(" "),
      topCoauthors = Seq(PersonRef(res("bob"), " ", Some(2))),
      representativeWorks = Seq(WorkRef(work("w1"), Some(" "), Some(2017)))
    )
    val text = ok(Templates.researcherProfile(f)).text
    assert(!text.contains("(unnamed)") && !text.contains("(untitled)"), text)
    assert(!text.contains("Name:"), text)
    assert(text.contains(s"Frequent coauthors: ${res("bob").value} (2 joint works)"), text)
    assert(text.contains(s"Representative works: ${work("w1").value} (2017)"), text)
  }

  test("an ID that is not a stable ID refuses the record with the field named") {
    val bad = alice.copy(topics = Seq(scholarchain.storage.ingest.NamedRef("not-a-topic", None)))
    val err = ProfileSourceFacts.render(bad).left.toOption.get
    assert(err.exists(_.startsWith("topics:")), err)
  }

  test("rendered documents become storage documents with facets and the exact source record") {
    val shardUri = s"s3://$Bucket/$RunPrefix/researcher-facts/part-00000.jsonl"
    val docs = ok(SemanticRender.documents(alice, shardUri, ChunkingPolicy.Default))
    assertEquals(docs.size, 1)
    val d = docs.head
    assertEquals(d.chunkOrdinal, 0)
    assertEquals(d.sourceUri, s"$shardUri#researcher-facts/${res("alice").value}/2016-2020")
    assertEquals(d.facets.documentType, VectorDocumentType.ResearcherProfile)
    assertEquals(d.facets.entityId, res("alice").value)
    assertEquals(d.facets.researcherId, Some(res("alice").value))
    assertEquals(d.facets.communityId, Some("com-7"))
    assertEquals(d.facets.topicIds, Seq(topic("t1").value))
    assertEquals(d.facets.sourceDataset, "dblp")
    assertEquals(d.text, ok(ProfileSourceFacts.render(alice)).text)
  }
