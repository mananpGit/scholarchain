package scholarchain.storage.ingest

import scholarchain.core.model.{TimeWindow, VectorDocumentType}
import scholarchain.storage.fakes.InMemoryObjectStore
import scholarchain.storage.{Sha256, StorageError, orThrow}

/** The profile-source JSONL contract that rag reads: round trips, strict decoding, facets, and the
  * shard reader's hash and line checks.
  */
class ProfileSourceCodecSuite extends munit.FunSuite:
  private val r = ResearcherFacts(
    1,
    "dblp",
    "run:x",
    "res:a",
    2016,
    2020,
    Some("Alice"),
    None,
    Some(3),
    Some(2),
    Some(4),
    Some(1.5),
    Some(2),
    Some(5.0),
    Some("comp-1"),
    Some(7),
    Some(1),
    Some("com-7"),
    Some(3),
    Seq(NamedRef("inst:1", Some("Uni"))),
    Seq(NamedRef("topic:1", None)),
    Seq(CoauthorRef("res:b", Some("Bob"), 2)),
    false
  )
  private val c = CommunityFacts(
    1,
    "dblp",
    "run:x",
    "com-7",
    2016,
    2020,
    3,
    Some("comp-1"),
    2,
    0,
    Seq(NamedRef("res:a", Some("Alice"))),
    Nil,
    Seq(NamedRef("inst:1", None))
  )
  private val w = WorkFacts(
    1,
    "dblp",
    "run:x",
    "work:1",
    1000,
    2027,
    Some("A \"quoted\" title"),
    None,
    Seq(NamedRef("ven:1", Some("Conf"))),
    Seq(NamedRef("topic:1", Some("Graphs"))),
    Seq(AuthorRef("res:a", Some("Alice"), Some(0))),
    Seq("10.1/x"),
    Some(1),
    Some(2),
    None
  )
  private val p = CollaborationPathFacts(
    1,
    "dblp",
    "run:x",
    "pair-1",
    2016,
    2020,
    Some("random"),
    NamedRef("res:a", Some("Alice")),
    NamedRef("res:b", None),
    Some("path-found"),
    Some(1),
    None,
    None,
    Seq(PathHop(0, "res:a", "res:b", "edge:1", Some(2), Seq("work:1")))
  )
  private val t = TopicInstitutionFacts(
    1,
    "dblp",
    "run:x",
    "topic",
    "topic:1",
    1000,
    2027,
    Some("Graphs"),
    Some(NamedRef("topic:0", None)),
    None,
    None,
    Some(2),
    1,
    Some(2016),
    Some(2019),
    Seq(NamedRef("res:a", None)),
    Nil,
    "slice:neptune-subset"
  )
  private val i = t.copy(
    subjectKind = "institution",
    subjectId = "inst:1",
    parentTopic = None,
    relatedTopics = Seq(NamedRef("topic:1", Some("Graphs")))
  )
  private val all: Seq[ProfileSource] = Seq(r, c, w, p, t, i)

  test("every record type round-trips through one JSON line") {
    all.foreach { x =>
      val line = ProfileSourceCodec.line(x)
      assert(!line.contains("\n"))
      assertEquals(ProfileSourceCodec.decodeLine(line), Right(x))
    }
  }

  test("optional values are written as null and lists as [] (never omitted)") {
    val o = ujson.read(ProfileSourceCodec.line(w)).obj
    assertEquals(o("year"), ujson.Null)
    assertEquals(o("citationCount"), ujson.Null)
    assertEquals(ujson.read(ProfileSourceCodec.line(c)).obj("topics"), ujson.Arr())
    assertEquals(o("type").str, "work-facts")
    assertEquals(o("schemaVersion").num, 1.0)
  }

  test("decoding is strict and names every bad field") {
    val o = ProfileSourceCodec.encode(r)
    o.value.remove("researcherId")
    assert(ProfileSourceCodec.decode(o).left.exists(_.exists(_.startsWith("researcherId"))))
    val v2 = ProfileSourceCodec.encode(w); v2("schemaVersion") = 2
    assert(ProfileSourceCodec.decode(v2).left.exists(_.exists(_.contains("unsupported version"))))
    val bad = ProfileSourceCodec.encode(c); bad("type") = "nope"
    assert(ProfileSourceCodec.decode(bad).left.exists(_.exists(_.contains("unknown 'nope'"))))
    val typed = ProfileSourceCodec.encode(p); typed("length") = "one"
    assert(ProfileSourceCodec.decode(typed).isLeft)
    val kind = ProfileSourceCodec.encode(t); kind("subjectKind") = "venue"
    assert(ProfileSourceCodec.decode(kind).isLeft)
  }

  test("facets: one index per type, and the IDs the vector metadata needs") {
    assertEquals(all.map(_.facets.documentType).distinct.toSet, VectorDocumentType.values.toSet)
    assertEquals(r.facets.researcherId, Some("res:a"))
    assertEquals(r.facets.communityId, Some("com-7"))
    assertEquals(r.facets.window, TimeWindow(2016, 2020))
    assertEquals(c.facets.communityId, Some("com-7"))
    assertEquals(w.facets.topicIds, Seq("topic:1"))
    assertEquals(t.facets.topicIds, Seq("topic:1"))
    assertEquals(i.facets.institutionIds, Seq("inst:1"))
    assertEquals(i.facets.topicIds, Seq("topic:1"))
  }

  test("shard reader: checks the manifest hash, the line format and the shard type") {
    val objects = InMemoryObjectStore("example-runtime-bucket")
    val bytes = ProfileSourceCodec.renderShard(Seq(r))
    objects.putImmutable("semantic-context/s.jsonl", bytes, "application/x-ndjson").orThrow
    val store = ProfileSourceStore(objects)
    val shard = ProfileSourceShard(
      ProfileSourceType.ResearcherFacts,
      "semantic-context/s.jsonl",
      objects.uriOf("semantic-context/s.jsonl"),
      1,
      Sha256.ofBytes(bytes)
    )
    assertEquals(store.shard(shard).orThrow, Seq(r))
    assert(
      store
        .shard(shard.copy(sha256 = "sha256:" + "0" * 64))
        .left
        .exists(_.isInstanceOf[StorageError.Conflict])
    )
    assert(store.shard(shard.copy(sourceType = ProfileSourceType.WorkFacts)).isLeft)
    val broken = bytes ++ "{not json}\n".getBytes("UTF-8")
    objects.putImmutable("semantic-context/b.jsonl", broken, "application/x-ndjson").orThrow
    val b = shard.copy(key = "semantic-context/b.jsonl", sha256 = Sha256.ofBytes(broken))
    assert(store.shard(b).left.exists(_.toString.contains("line 2")))
  }
