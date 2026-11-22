package scholarchain.storage.snapshot

import scholarchain.core.model.TimeWindow
import scholarchain.storage.collab.{CollabFixtures, CollaborationContract}
import scholarchain.storage.dynamodb.ResearcherMetricItem
import scholarchain.storage.fakes.{InMemoryObjectStore, InMemoryQueryAuditStore}
import scholarchain.storage.ports.{ObjectInfo, ObjectStore}
import scholarchain.storage.ports.collab.*
import scholarchain.storage.retry.{JitterSource, RetryPolicy, Sleeper}
import scholarchain.storage.runtime.{HangingS3, RequestPathReads}
import scholarchain.storage.testkit.{RequestPathFixtures, VirtualTimeouts}
import scholarchain.storage.{Sha256, StorageError, orThrow}

import java.nio.charset.StandardCharsets.UTF_8

/** Writes a snapshot (parts and manifest) to an object store, as the extract does. */
object SnapshotWriter:
  val Prefix = "semantic-context/collaboration-snapshot/run-0123456789abcdef0123456789abcdef/"
  val ManifestKey: String = Prefix + SnapshotManifest.FileName

  def manifest(parts: Seq[SnapshotPart], counts: Map[String, Int]): SnapshotManifest =
    SnapshotManifest(
      CollaborationSnapshot.SchemaVersion,
      "run:0123456789abcdef0123456789abcdef",
      "storage-collaboration-snapshot",
      "0123456789abcdef0123456789abcdef01234567",
      "dblp",
      "run:9ac1c8748a9a7f5b07947130ed10c699",
      "sha256:" + "0" * 64,
      Nil,
      SnapshotSlice("test", 3, "sha256:" + "1" * 64),
      Seq(TimeWindow(1000, 2027)),
      parts,
      counts,
      0,
      None
    )

  def part(objects: ObjectStore, kind: SnapshotKind, lines: Seq[ujson.Obj]): SnapshotPart =
    val bytes = CollaborationSnapshot.renderPart(lines)
    val key = s"$Prefix${kind.wire}/part-00000.jsonl"
    objects.putImmutable(key, bytes, "application/x-ndjson").orThrow
    SnapshotPart(kind, key, lines.size, bytes.length.toLong, Sha256.ofBytes(bytes))

  def write(
      objects: ObjectStore,
      entries: Seq[DirectoryEntry] = Nil,
      communities: Seq[CommunityRecord] = Nil,
      metrics: Seq[ResearcherMetricItem] = Nil,
      edit: SnapshotManifest => SnapshotManifest = identity
  ): String =
    val parts = Seq(
      part(objects, SnapshotKind.Directory, entries.map(CollaborationSnapshot.directoryJson)),
      part(objects, SnapshotKind.Community, communities.map(CollaborationSnapshot.communityJson)),
      part(objects, SnapshotKind.Metric, metrics.map(CollaborationSnapshot.metricJson))
    )
    val counts = Map(
      SnapshotKind.Directory.wire -> entries.size,
      SnapshotKind.Community.wire -> communities.size,
      SnapshotKind.Metric.wire -> metrics.size
    )
    objects
      .putImmutable(ManifestKey, edit(manifest(parts, counts)).render, "application/json")
      .orThrow
    ManifestKey

/** An [[ObjectStore]] that records, in order, every key passed to `head` and `get`. */
final class CountingObjectStore(underlying: ObjectStore) extends ObjectStore:
  private val headCalls = Vector.newBuilder[String]
  private val getCalls = Vector.newBuilder[String]
  def heads: Seq[String] = synchronized(headCalls.result())
  def gets: Seq[String] = synchronized(getCalls.result())
  def bucket: String = underlying.bucket
  def head(key: String): Either[StorageError, Option[ObjectInfo]] =
    synchronized(headCalls += key)
    underlying.head(key)
  def get(key: String): Either[StorageError, Option[Array[Byte]]] =
    synchronized(getCalls += key)
    underlying.get(key)
  def putImmutable(
      key: String,
      bytes: Array[Byte],
      contentType: String
  ): Either[StorageError, scholarchain.storage.ports.PutOutcome] =
    underlying.putImmutable(key, bytes, contentType)
  def list(prefix: String, maxKeys: Int): Either[StorageError, Seq[String]] =
    underlying.list(prefix, maxKeys)

/** The collaboration port contract on the snapshot adapter, end to end: the records are written
  * as a snapshot (JSON Lines parts plus manifest) to an object store and loaded back.
  */
class SnapshotCollaborationContractSuite extends CollaborationContract:
  private def loaded(
      entries: Seq[DirectoryEntry] = Nil,
      communities: Seq[CommunityRecord] = Nil,
      metrics: Seq[ResearcherMetricItem] = Nil
  ): SnapshotCollaboration =
    val objects = InMemoryObjectStore("example-runtime-bucket")
    SnapshotCollaboration
      .load(objects, SnapshotWriter.write(objects, entries, communities, metrics))
      .orThrow

  def directory(entries: Seq[DirectoryEntry]): ResearcherDirectory = loaded(entries = entries)
  def communities(records: Seq[CommunityRecord]): CommunityReader = loaded(communities = records)
  def ranking(items: Seq[ResearcherMetricItem]): MetricRanking = loaded(metrics = items)
  def audit(): QueryAuditStore = InMemoryQueryAuditStore()

/** Loading refuses anything it cannot verify, and a load through a request-path object store is
  * bounded.
  */
class SnapshotLoadSuite extends munit.FunSuite:
  import CollabFixtures.*

  private def store() = InMemoryObjectStore("example-runtime-bucket")

  private def refused(r: Either[StorageError, SnapshotCollaboration])(using munit.Location) =
    assert(r.left.exists(_.isInstanceOf[StorageError.InvalidRecord]), r.toString)

  test("a loaded snapshot reports its counts and manifest") {
    val o = store()
    val s = SnapshotCollaboration
      .load(o, SnapshotWriter.write(o, people, Seq(community()), metrics))
      .orThrow
    assertEquals((s.directoryCount, s.communityCount, s.metricCount), (5, 1, 4))
    assertEquals(s.manifest.map(_.runId), Some("run:0123456789abcdef0123456789abcdef"))
  }

  test("a part whose bytes differ from the manifest (size or sha256) is refused") {
    val o = store()
    val key = SnapshotWriter.write(
      o,
      people,
      edit = m => m.copy(parts = m.parts.map(p => p.copy(sha256 = "sha256:" + "f" * 64)))
    )
    refused(SnapshotCollaboration.load(o, key))
    val o2 = store()
    val key2 =
      SnapshotWriter.write(
        o2,
        people,
        edit = m => m.copy(parts = m.parts.map(p => p.copy(bytes = p.bytes + 1)))
      )
    refused(SnapshotCollaboration.load(o2, key2))
  }

  test("a part outside the manifest's run prefix is refused before it is read") {
    val o = store()
    o.putImmutable("other/x.jsonl", Array.emptyByteArray, "application/x-ndjson").orThrow
    val key = SnapshotWriter.write(
      o,
      people,
      edit = m =>
        m.copy(parts =
          m.parts :+ SnapshotPart(
            SnapshotKind.Directory,
            "other/x.jsonl",
            0,
            0,
            Sha256.ofBytes(Array.emptyByteArray)
          )
        )
    )
    refused(SnapshotCollaboration.load(o, key))
  }

  test("counts that differ from the manifest, duplicates and invalid records are refused") {
    val o = store()
    refused(
      SnapshotCollaboration.load(
        o,
        SnapshotWriter.write(
          o,
          people,
          edit = m => m.copy(counts = m.counts.updated("directory-entry", 4))
        )
      )
    )
    val o2 = store()
    refused(SnapshotCollaboration.load(o2, SnapshotWriter.write(o2, Seq(alice, alice))))
    val o3 = store()
    val bad = alice.copy(anchorKey = " ")
    refused(SnapshotCollaboration.load(o3, SnapshotWriter.write(o3, Seq(bad))))
    assert(SnapshotCollaboration.fromRecords(Seq(alice, alice), Nil, Nil).isLeft)
  }

  test("a malformed line, a wrong manifest kind or version, and a wrong key are refused") {
    val o = store()
    val k = SnapshotWriter.Prefix + "directory-entry/part-00000.jsonl"
    val line = "{\"schemaVersion\":1,\"researcherId\":42}\n".getBytes(UTF_8)
    o.putImmutable(k, line, "application/x-ndjson").orThrow
    val m = SnapshotWriter.manifest(
      Seq(SnapshotPart(SnapshotKind.Directory, k, 1, line.length.toLong, Sha256.ofBytes(line))),
      Map("directory-entry" -> 1)
    )
    o.putImmutable(SnapshotWriter.ManifestKey, m.render, "application/json").orThrow
    refused(SnapshotCollaboration.load(o, SnapshotWriter.ManifestKey))
    val o2 = store()
    val mk = SnapshotWriter.Prefix + SnapshotManifest.FileName
    val wrongKind = m.toJson
    wrongKind("kind") = "profile-source-manifest"
    o2.putImmutable(mk, ujson.write(wrongKind).getBytes(UTF_8), "application/json").orThrow
    refused(SnapshotCollaboration.load(o2, mk))
    val o3 = store()
    val v2 = m.toJson
    v2("schemaVersion") = 2
    o3.putImmutable(mk, ujson.write(v2).getBytes(UTF_8), "application/json").orThrow
    refused(SnapshotCollaboration.load(o3, mk))
    refused(SnapshotCollaboration.load(store(), "semantic-context/x/not-a-manifest.json"))
    assert(
      SnapshotCollaboration
        .load(store(), mk)
        .left
        .exists(_.isInstanceOf[StorageError.NotFound])
    )
  }

  test("the size and record bounds refuse an oversized snapshot") {
    val o = store()
    val key = SnapshotWriter.write(o, people, Seq(community()), metrics)
    refused(SnapshotCollaboration.load(o, key, SnapshotLimits(maxRecords = 5)))
    refused(SnapshotCollaboration.load(o, key, SnapshotLimits(maxParts = 2)))
    refused(SnapshotCollaboration.load(o, key, SnapshotLimits(maxPartBytes = 100)))
    refused(SnapshotCollaboration.load(o, key, SnapshotLimits(maxTotalBytes = 200)))
    assert(SnapshotCollaboration.load(o, key, SnapshotLimits.Default).isRight)
  }

  // ---- size checked with head before any get (phase 9 finding 5) ---------------------------

  private def reasons(r: Either[StorageError, SnapshotCollaboration]): List[String] =
    r.left.toOption.collect { case StorageError.InvalidRecord(_, rs) => rs }.getOrElse(Nil)

  /** A part key under the run prefix holding `n` bytes, not listed by the writer. */
  private def rogue(o: ObjectStore, n: Int): String =
    val k = SnapshotWriter.Prefix + "directory-entry/part-00001.jsonl"
    o.putImmutable(k, Array.fill(n)('x'.toByte), "application/x-ndjson").orThrow
    k

  private def listed(key: String, declared: Long) =
    SnapshotPart(SnapshotKind.Directory, key, 0, declared, "sha256:" + "a" * 64)

  test("the normal load heads every object before reading it and gets each once") {
    val o = CountingObjectStore(store())
    val key = SnapshotWriter.write(o, people, Seq(community()), metrics)
    val s = SnapshotCollaboration.load(o, key).orThrow
    assertEquals((s.directoryCount, s.communityCount, s.metricCount), (5, 1, 4))
    val partKeys = s.manifest.toSeq.flatMap(_.parts.map(_.key))
    assertEquals(o.heads, key +: partKeys)
    assertEquals(o.gets, key +: partKeys)
  }

  test("an oversized part is refused from its stored size without get being called") {
    val o = CountingObjectStore(store())
    val big = rogue(o, 64 * 1024)
    // The manifest lies: it declares 10 bytes, within the part bound.
    val key =
      SnapshotWriter.write(o, people, edit = m => m.copy(parts = m.parts :+ listed(big, 10)))
    val r = SnapshotCollaboration.load(o, key, SnapshotLimits(maxPartBytes = 16 * 1024))
    refused(r)
    assert(reasons(r).exists(_.contains("over the part size bound")), r.toString)
    assert(o.heads.contains(big), o.heads.toString)
    assertEquals(o.gets, Seq(key), "only the manifest may be downloaded")
  }

  test("an oversized manifest is refused from its stored size without get being called") {
    val o = CountingObjectStore(store())
    val key = SnapshotWriter.write(o, people)
    val r = SnapshotCollaboration.load(o, key, SnapshotLimits(maxPartBytes = 16))
    refused(r)
    assertEquals(o.heads, Seq(key))
    assertEquals(o.gets, Nil)
  }

  test("a part whose stored size differs from the manifest is refused before download") {
    for delta <- Seq(1L, -1L) do
      val o = CountingObjectStore(store())
      val key = SnapshotWriter.write(
        o,
        people,
        Seq(community()),
        metrics,
        edit = m => m.copy(parts = m.parts.map(p => p.copy(bytes = p.bytes + delta)))
      )
      val r = SnapshotCollaboration.load(o, key)
      refused(r)
      assert(reasons(r).exists(_.contains("differs from the manifest's")), r.toString)
      assertEquals(o.gets, Seq(key), s"delta $delta: only the manifest may be downloaded")
  }

  test("the running total bound is enforced from stored sizes before any part download") {
    // Declared total (4 bytes) is within the bound; the first part's stored 4,096 bytes are not.
    val o = CountingObjectStore(store())
    val big = rogue(o, 4096)
    val key = SnapshotWriter.write(
      o,
      edit = m => m.copy(parts = listed(big, 1) +: m.parts.map(_.copy(bytes = 1)))
    )
    val r = SnapshotCollaboration.load(o, key, SnapshotLimits(maxTotalBytes = 2048))
    refused(r)
    assert(reasons(r).exists(_.contains("exceed the total size bound")), r.toString)
    assertEquals(o.gets, Seq(key))
    // An honest manifest over the total bound is also refused with no part read.
    val o2 = CountingObjectStore(store())
    val key2 = SnapshotWriter.write(o2, people, Seq(community()), metrics)
    refused(SnapshotCollaboration.load(o2, key2, SnapshotLimits(maxTotalBytes = 200)))
    assertEquals(o2.gets, Seq(key2))
  }

  test("a listed part that does not exist is NotFound before any part download") {
    val o = CountingObjectStore(store())
    val missing = SnapshotWriter.Prefix + "directory-entry/part-00009.jsonl"
    val key =
      SnapshotWriter.write(o, people, edit = m => m.copy(parts = m.parts :+ listed(missing, 0)))
    val r = SnapshotCollaboration.load(o, key)
    assert(r.left.exists(_ == StorageError.NotFound("s3", missing)), r.toString)
    assertEquals(o.gets, Seq(key))
  }

  test("a load through a request-path object store that hangs fails within the budget") {
    for rp <- Seq(RequestPathFixtures.Default, RequestPathFixtures.Custom) do
      val t = VirtualTimeouts(rp.callTimeout)
      given Sleeper = t.sleeper
      given JitterSource = JitterSource.fixed(0.999)
      val p = RequestPathReads.objectsFromClient(
        HangingS3(t),
        "example-runtime-bucket",
        RetryPolicy.requestPath(rp).withClock(t.clock)
      )
      val r = SnapshotCollaboration.load(p.port, SnapshotWriter.ManifestKey)
      assert(r.left.exists(_.isInstanceOf[StorageError.RetriesExhausted]), r.toString)
      assert(t.calls <= rp.maxAttempts, t.calls.toString)
      assert(t.elapsed <= rp.totalBudget, t.elapsed.toString)
      p.close()
  }
