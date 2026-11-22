package scholarchain.rag.workflow

import munit.FunSuite
import scholarchain.core.model.TimeWindow
import scholarchain.rag.RagFixtures.{ok, res, work}
import scholarchain.storage.StorageError
import scholarchain.storage.fakes.InMemoryResearcherDirectory
import scholarchain.storage.ports.collab.DirectoryEntry

class ResolverSuite extends FunSuite:
  private def resolver() =
    val s = CollabWorld.stores()
    (ResearcherResolver(s.ports.directory, s.ports.graph, s.ports.entityLinks), s)

  test(
    "a unique exact name resolves, with source identifier, affiliations, coauthor context and mention resolutions"
  ) {
    val (r, _) = resolver()
    val out = ok(r.resolve("Ada Graphwell", "Who is Ada Graphwell?", Nil, None))
    assertEquals(out.status, ResolutionStatus.Resolved)
    val c = out.chosen.get
    assertEquals(c.entry.researcherId, res("ada"))
    assertEquals(c.entry.anchorKey, "homepages/ada")
    assertEquals(c.entry.institutionNames, Seq("Institute of Network Science"))
    assert(c.coauthorContext.contains("Ben Spectral"), c.coauthorContext)
    assertEquals(c.mentionResolutions, Map("exact-anchor" -> 4))
    assertEquals(c.confidence, 0.9)
    val e = ResearcherResolver.identityEvidence(out).get
    assertEquals(e.kind, EvidenceKind.Identity)
    assertEquals(e.subjects, Seq(res("ada").value))
  }

  test("two researchers with one name are AMBIGUOUS, and every candidate is returned") {
    val (r, _) = resolver()
    val out = ok(r.resolve("Wei Zhang", "How many coauthors does Wei Zhang have?", Nil, None))
    assertEquals(out.status, ResolutionStatus.Ambiguous)
    assertEquals(out.chosen, None)
    assertEquals(out.candidates.map(_.entry.researcherId).toSet, Set(res("wz1"), res("wz2")))
  }

  test("an affiliation named in the question settles the ambiguity") {
    val (r, _) = resolver()
    val q = "How many coauthors does Wei Zhang at Database Systems Laboratory have?"
    val out = ok(r.resolve("Wei Zhang", q, Nil, Some("Database Systems Laboratory")))
    assertEquals(out.chosen.map(_.entry.researcherId), Some(res("wz1")))
    assert(out.chosen.get.reasons.exists(_.contains("affiliation")))
  }

  test("a direct coauthor named in the question settles the ambiguity") {
    val (r, _) = resolver()
    val q = "What is the shortest path between Wei Zhang and Gus Parser?"
    val out = ok(r.resolve("Wei Zhang", q, Seq("Gus Parser"), None))
    assertEquals(out.chosen.map(_.entry.researcherId), Some(res("wz2")))
  }

  test("an initial-only variant is a weak match and is not accepted silently") {
    val (r, _) = resolver()
    val out = ok(r.resolve("J. Moreau", "Who are the coauthors of J. Moreau?", Nil, None))
    assertEquals(out.status, ResolutionStatus.Ambiguous)
    assertEquals(out.candidates.map(_.matchKind), Seq("name-variant"))
  }

  test("a researcher outside the graph subset, and an unknown name") {
    val (r, _) = resolver()
    assertEquals(
      ok(r.resolve("Olga Outsider", "q Olga Outsider", Nil, None)).status,
      ResolutionStatus.OutsideSubset
    )
    assertEquals(
      ok(r.resolve("Zed Nobody", "q Zed Nobody", Nil, None)).status,
      ResolutionStatus.NotFound
    )
  }

  test("a researcher ID in the question resolves directly; an ID outside the graph does not") {
    val (r, _) = resolver()
    assertEquals(
      ok(r.resolve(res("dee").value, "q", Nil, None)).chosen.map(_.confidence),
      Some(1.0)
    )
    assertEquals(ok(r.resolve(res("olga").value, "q", Nil, None)).status, ResolutionStatus.NotFound)
  }

  test("no vector store or embedder can be consulted for identity (constructor and fields)") {
    // Fix round 3b: the previous test asserted only that the fixture index was non-empty. This
    // one fails if the resolver gains any dependency through which it could reach vector search.
    val forbidden = Seq(
      classOf[scholarchain.storage.ports.VectorStore],
      classOf[scholarchain.storage.ports.ObjectStore],
      classOf[scholarchain.rag.embedding.Embedder],
      classOf[SemanticContextAgent]
    )
    val cls = classOf[ResearcherResolver]
    val types = cls.getDeclaredConstructors.toSeq.flatMap(_.getParameterTypes) ++
      cls.getDeclaredFields.toSeq.map(_.getType)
    assert(types.nonEmpty)
    val reachable = types.filter(t => forbidden.exists(f => f.isAssignableFrom(t)))
    assertEquals(reachable, Nil, types.map(_.getName))

    // Fix round 2, item 11: the check above sees direct types only, so a holder (WorkflowStores),
    // a function value, or Any/AnyRef (erased to Object) would pass it. The constructor's exact
    // parameter types are pinned, and every type reachable through the fields of scholarchain
    // classes (constructor parameters and declared fields, transitively) is checked too.
    val ctors = cls.getConstructors.toSeq
    assertEquals(ctors.size, 1, ctors)
    assertEquals(
      ctors.head.getParameterTypes.toSeq,
      Seq(
        classOf[scholarchain.storage.ports.collab.ResearcherDirectory],
        classOf[scholarchain.storage.ports.GraphReader],
        classOf[scholarchain.storage.dynamodb.EntityLinkCacheStore],
        classOf[ResolverSettings],
        classOf[StoreGate]
      )
    )
    def bad(t: Class[?]): Boolean =
      t == classOf[Object] || t == classOf[WorkflowStores] ||
        forbidden.exists(_.isAssignableFrom(t)) ||
        t.getName.startsWith("scala.Function") || t.getName.startsWith("scala.PartialFunction") ||
        t.getName.startsWith("java.util.function.") ||
        classOf[WorkflowStores].isAssignableFrom(t)
    // A Scala 3 `lazy val x` is stored in a field `x$lzyN` typed Object; its real type is the
    // return type of the accessor `x`, which is used instead (a holder without one stays Object
    // and fails the check).
    def fieldTypes(c: Class[?]): Seq[Class[?]] =
      c.getDeclaredFields.toSeq
        .filterNot(f => f.isSynthetic || java.lang.reflect.Modifier.isStatic(f.getModifiers))
        .map { f =>
          val lazyName = "^(.+)\\$lzy[0-9]+$".r
          f.getName match
            case lazyName(n) if f.getType == classOf[Object] =>
              c.getDeclaredMethods
                .find(m => m.getName == n && m.getParameterCount == 0)
                .map(_.getReturnType)
                .getOrElse(f.getType)
            case _ => f.getType
        }
    val seen = collection.mutable.LinkedHashSet.empty[Class[?]]
    def walk(t: Class[?], depth: Int): Unit =
      if !seen.contains(t) && depth <= 4 then
        seen += t
        if t.getName.startsWith("scholarchain.") && !t.isInterface then
          fieldTypes(t).foreach(walk(_, depth + 1))
    (ctors.head.getParameterTypes.toSeq ++ fieldTypes(cls)).foreach(walk(_, 0))
    val offending = seen.toSeq.filter(bad)
    assertEquals(offending, Nil, seen.toSeq.map(_.getName))
    // The walk sees EntityLinkCacheStore's table and StoreGate's deadline holder, so it is not
    // empty. What it cannot prove: what an implementation behind an interface (GraphReader,
    // ResearcherDirectory, KeyValueTable) holds at run time, a static reference to a global
    // object from inside a method, or anything reached by reflection; only the static types of
    // the resolver's own state are checked.
    assert(seen.exists(_ == classOf[scholarchain.storage.dynamodb.EntityLinkCacheStore]), seen)
    // And the resolution itself works on the directory and graph alone.
    val (r, _) = resolver()
    assertEquals(
      ok(r.resolve("Ada Graphwell", "q Ada Graphwell", Nil, None)).status,
      ResolutionStatus.Resolved
    )
  }

  // ---- Documented current behaviour (fix round 3c; Resolver.scala unchanged) ----------------

  private def resolverWith(entries: Seq[DirectoryEntry]) =
    val s = CollabWorld.stores()
    ResearcherResolver(InMemoryResearcherDirectory(entries), s.ports.graph, s.ports.entityLinks)

  private val baseEntries = CollabWorld.people.map(CollabWorld.directoryEntry)

  test("documented current behaviour: an exact name match hides a compatible variant spelling") {
    // "Wei X. Zhang" is a compatible variant of "Wei Zhang" (same surname, same first token), but
    // the variant search runs only when no exact match exists (Resolver.scala, byName).
    val variant = CollabWorld
      .directoryEntry(CollabWorld.person("wz1"))
      .copy(
        researcherId = res("wzx"),
        displayName = "Wei X. Zhang",
        anchorKey = "homepages/wzx"
      )
    val r = resolverWith(baseEntries :+ variant)
    val q = "How many coauthors does Wei Zhang at Database Systems Laboratory have?"
    val out = ok(r.resolve("Wei Zhang", q, Nil, Some("Database Systems Laboratory")))
    assertEquals(out.status, ResolutionStatus.Resolved)
    assertEquals(out.chosen.map(_.entry.researcherId), Some(res("wz1")))
    assertEquals(out.candidates.map(_.entry.researcherId).toSet, Set(res("wz1"), res("wz2")))
    assert(!out.candidates.exists(_.matchKind == "name-variant"), out.candidates)
    // The variant is found when it is the only way to match.
    val alone = ok(r.resolve("W. Zhang", "Who is W. Zhang?", Nil, None))
    assert(alone.candidates.exists(_.entry.researcherId == res("wzx")), alone.candidates)
  }

  test(
    "documented current behaviour: an ORCID in the question settles an ambiguous name at confidence 1.0"
  ) {
    val orcid = "0000-0002-1825-0097"
    val entries = baseEntries.map(e =>
      if e.researcherId == res("wz2") then e.copy(orcid = Some(s"https://orcid.org/$orcid")) else e
    )
    val r = resolverWith(entries)
    val out =
      ok(r.resolve("Wei Zhang", s"How many coauthors does Wei Zhang ($orcid) have?", Nil, None))
    assertEquals(out.status, ResolutionStatus.Resolved)
    assertEquals(out.chosen.map(_.entry.researcherId), Some(res("wz2")))
    assertEquals(out.chosen.map(_.confidence), Some(1.0))
    assert(out.chosen.get.reasons.contains("ORCID in the question matches"), out.chosen.get.reasons)
  }

  test(
    "documented current behaviour: a tie between two candidates that both have hints is AMBIGUOUS"
  ) {
    val (r, _) = resolver()
    // wz1's affiliation is named (one hint); wz2 is a direct coauthor of Gus Parser (one hint).
    val q = "What links Wei Zhang of Database Systems Laboratory and Gus Parser?"
    val out = ok(r.resolve("Wei Zhang", q, Seq("Gus Parser"), None))
    assertEquals(out.status, ResolutionStatus.Ambiguous)
    assertEquals(out.chosen, None)
    val byId = out.candidates.map(c => c.entry.researcherId -> c.reasons).toMap
    assert(byId(res("wz1")).exists(_.contains("affiliation")), byId)
    assert(byId(res("wz2")).exists(_.contains("direct coauthor")), byId)
  }

class PathFinderSuite extends FunSuite:
  private val B = CollabWorld.Baseline
  private def finder(
      limits: GraphLimits = GraphLimits(),
      clock: Clock = CollabWorld.tickingClock()
  ) =
    val s = CollabWorld.stores()
    (PathFinderAgent(s.ports.graph, limits, clock), s)

  private def fact(e: Evidence, k: String) = e.fact(k).get

  test(
    "a two-hop shortest path carries researcher IDs, edge weights, publication IDs, years and provenance per hop"
  ) {
    val (p, _) = finder()
    val out = ok(p.shortestPath(res("ada"), res("dee"), B))
    val path = out.evidence.find(_.kind == EvidenceKind.Path).get
    assertEquals(fact(path, "pathLength"), FactValue.Whole(2))
    assertEquals(
      fact(path, "nodeIds"),
      FactValue.Ids(Seq(res("ada"), res("cleo"), res("dee")).map(_.value))
    )
    val hops =
      out.evidence.filter(e => e.kind == EvidenceKind.Coauthorship && e.fact("hopIndex").isDefined)
    assertEquals(hops.size, 2)
    val first = hops.find(_.fact("hopIndex").contains(FactValue.Whole(1))).get
    assertEquals(fact(first, "supportingWorkIds"), FactValue.Ids(Seq(work("abc").value)))
    assertEquals(fact(first, "supportingWorkYears"), FactValue.Ids(Seq("2019")))
    assertEquals(fact(first, "edgeWeight"), FactValue.Num(1.0))
    assert(first.sourceRecordIds.exists(_.value.startsWith("edge:")))
    assert(first.pointer.exists(_.startsWith("s3://")))
    assert(
      out.evidence.exists(e => e.kind == EvidenceKind.Publication && e.fact("title").isDefined)
    )
  }

  test("a three-hop path is found; a four-hop pair is reported as not found within three hops") {
    val (p, _) = finder()
    val three = ok(p.shortestPath(res("ada"), res("eli"), B))
    assertEquals(
      three.evidence.find(_.kind == EvidenceKind.Path).flatMap(_.fact("pathLength")),
      Some(FactValue.Whole(3))
    )
    val four = ok(p.shortestPath(res("ada"), res("wz1"), B))
    val search = four.evidence.find(_.kind == EvidenceKind.PathSearch).get
    assertEquals(fact(search, "pathFound"), FactValue.Flag(false))
    assertEquals(fact(search, "exhaustive"), FactValue.Flag(true))
    assertEquals(four.missing.map(_.code), Seq(MissingCodes.PathNotFound))
  }

  test("the query cap makes the search non-exhaustive and says so") {
    val (p, _) = finder(GraphLimits(maxQueries = 2))
    val out = ok(p.shortestPath(res("ada"), res("eli"), B))
    assertEquals(
      out.evidence.find(_.kind == EvidenceKind.PathSearch).flatMap(_.fact("exhaustive")),
      Some(FactValue.Flag(false))
    )
    assertEquals(out.missing.map(_.code), Seq(MissingCodes.PathSearchTruncated))
  }

  test("the timeout stops the search before further reads") {
    var t = 0L
    val slow: Clock = () => { t += 1000; t }
    val (p, s) = finder(GraphLimits(timeoutMillis = 1500), slow)
    val out = ok(p.shortestPath(res("ada"), res("eli"), B))
    assertEquals(out.missing.map(_.code), Seq(MissingCodes.PathSearchTruncated))
    assert(s.graph.calls <= 2, s.graph.calls)
  }

  test("a neighbour list at the limit makes the result non-exhaustive") {
    val (p, _) = finder(GraphLimits(neighbourLimit = 1))
    val out = ok(p.shortestPath(res("ada"), res("wz1"), B))
    assertEquals(
      out.evidence.find(_.kind == EvidenceKind.PathSearch).flatMap(_.fact("exhaustive")),
      Some(FactValue.Flag(false))
    )
  }

  test("direct coauthors come back ranked with joint publication counts, in the requested window") {
    val (p, _) = finder()
    val out = ok(p.directCoauthors(res("ben"), TimeWindow(2016, 2020)))
    val rows = out.evidence.filter(_.fact("coauthorId").isDefined)
    assertEquals(
      rows.map(_.fact("coauthorName").get),
      Seq(FactValue.Txt("Ada Graphwell"), FactValue.Txt("Cleo Walker"))
    )
    assertEquals(rows.head.fact("jointPublicationCount"), Some(FactValue.Whole(3)))
  }

  test("fix round 2: equal joint-publication counts share a coauthor rank") {
    val (p, _) = finder()
    // Gus Parser (baseline): Fay Lingua 3 joint publications, Jean Moreau 1, Wei Zhang (wz2) 1.
    val rows = ok(p.directCoauthors(res("gus"), B)).evidence.filter(_.fact("coauthorId").isDefined)
    def place(k: String) =
      val e = rows.find(_.fact("coauthorId").contains(FactValue.Txt(res(k).value))).get
      (e.fact("rank"), e.fact("rankTiedCount"), e.fact("rankShared"))
    assertEquals(
      place("fay"),
      (Some(FactValue.Whole(1)), Some(FactValue.Whole(1)), Some(FactValue.Flag(false)))
    )
    Seq("jean", "wz2").foreach(k =>
      assertEquals(
        place(k),
        (Some(FactValue.Whole(2)), Some(FactValue.Whole(2)), Some(FactValue.Flag(true))),
        k
      )
    )
  }

  test("a graph failure is a value, not an exception") {
    val (p, s) = finder()
    s.graph.failWith = Some(StorageError.RetriesExhausted("neptune", 3, "throttled"))
    assert(p.shortestPath(res("ada"), res("dee"), B).isLeft)
  }
