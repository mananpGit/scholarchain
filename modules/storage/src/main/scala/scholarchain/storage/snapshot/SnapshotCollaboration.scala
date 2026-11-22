package scholarchain.storage.snapshot

import scholarchain.core.ids.ResearcherId
import scholarchain.core.model.TimeWindow
import scholarchain.storage.dynamodb.ResearcherMetricItem
import scholarchain.storage.ingest.JsonFields
import scholarchain.storage.ports.collab.*
import scholarchain.storage.ports.{KeyValueTable, ObjectInfo, ObjectStore}
import scholarchain.storage.{Sha256, StorageError}

import java.nio.charset.StandardCharsets.UTF_8

/** Bounds on what a snapshot load may read. The current Neptune subset needs far less (1,417
  * directory entries and 3,982 metric rows), so these leave headroom and still stop a wrong or
  * oversized manifest before it fills the heap: [[SnapshotCollaboration.load]] checks every
  * object's stored size with `ObjectStore.head` against these bounds before it calls `get`.
  */
final case class SnapshotLimits(
    maxParts: Int = 64,
    maxPartBytes: Long = 16L * 1024 * 1024,
    maxTotalBytes: Long = 64L * 1024 * 1024,
    maxRecords: Int = 250_000
):
  require(maxParts >= 1 && maxPartBytes >= 1 && maxTotalBytes >= 1 && maxRecords >= 1)

object SnapshotLimits:
  val Default: SnapshotLimits = SnapshotLimits()

/** [[ResearcherDirectory]], [[CommunityReader]] and [[MetricRanking]] over a collaboration
  * snapshot held in memory. The snapshot is read once, at startup, by [[SnapshotCollaboration.load]]
  * (through an [[ObjectStore]]: build it with `RequestPathReads.objects` so every read is
  * bounded); after that no port call does any I/O. Semantics are those of the port contracts:
  * the same normalisation, bounds and ordering as the DynamoDB adapters and the fakes.
  */
final class SnapshotCollaboration private (
    val manifest: Option[SnapshotManifest],
    entries: Seq[DirectoryEntry],
    communities: Seq[CommunityRecord],
    metrics: Seq[ResearcherMetricItem]
) extends ResearcherDirectory
    with CommunityReader
    with MetricRanking:

  private val sortedEntries =
    entries.sortBy(_.researcherId.value)(using KeyValueTable.Utf8Order)
  private val byName: Map[String, Seq[DirectoryEntry]] =
    sortedEntries.filter(_.normalizedName.nonEmpty).groupBy(_.normalizedName)
  private val bySurnameKey: Map[String, Seq[DirectoryEntry]] =
    sortedEntries.filter(_.normalizedName.nonEmpty).groupBy(_.surname)
  private val communityIndex: Map[(String, TimeWindow), CommunityRecord] =
    communities.map(c => (c.communityId, c.window) -> c.canonical).toMap
  private val metricsByWindow: Map[TimeWindow, Seq[ResearcherMetricItem]] =
    metrics.groupBy(_.window)

  def directoryCount: Int = entries.size
  def communityCount: Int = communities.size
  def metricCount: Int = metrics.size

  def exact(normalizedName: String, limit: Int): Either[StorageError, Seq[DirectoryEntry]] =
    ResearcherDirectory.checkLimit(limit).map { l =>
      ResearcherDirectory
        .exactKey(normalizedName)
        .fold(Seq.empty[DirectoryEntry])(k => byName.getOrElse(k, Nil).take(l))
    }

  def bySurname(surname: String, limit: Int): Either[StorageError, Seq[DirectoryEntry]] =
    ResearcherDirectory.checkLimit(limit).map { l =>
      ResearcherDirectory
        .surnameKey(surname)
        .fold(Seq.empty[DirectoryEntry])(k => bySurnameKey.getOrElse(k, Nil).take(l))
    }

  def community(id: String, window: TimeWindow): Either[StorageError, Option[CommunityRecord]] =
    CommunityReader.checkQuery(id, window).map(_.flatMap(i => communityIndex.get((i, window))))

  def top(
      field: String,
      window: TimeWindow,
      limit: Int
  ): Either[StorageError, Seq[ResearcherMetricItem]] =
    MetricRanking.check(field, window, limit).map { value =>
      val items = metricsByWindow.getOrElse(window, Nil)
      val byId: Map[ResearcherId, ResearcherMetricItem] = items.map(i => i.researcherId -> i).toMap
      MetricRanking.rank(items, window, value, limit).map((id, _) => byId(id))
    }

  override def toString: String =
    s"SnapshotCollaboration(${entries.size} directory, ${communities.size} communities, ${metrics.size} metrics)"

object SnapshotCollaboration:
  /** Validated records, without a manifest (tests and local runs). Duplicates are refused. */
  def fromRecords(
      entries: Seq[DirectoryEntry],
      communities: Seq[CommunityRecord],
      metrics: Seq[ResearcherMetricItem]
  ): Either[StorageError, SnapshotCollaboration] =
    build(None, entries, communities, metrics)

  private def build(
      manifest: Option[SnapshotManifest],
      entries: Seq[DirectoryEntry],
      communities: Seq[CommunityRecord],
      metrics: Seq[ResearcherMetricItem]
  ): Either[StorageError, SnapshotCollaboration] =
    def dups[A, K](xs: Seq[A])(k: A => K): Seq[K] =
      xs.groupBy(k).collect { case (key, vs) if vs.size > 1 => key }.toSeq
    val invalid =
      entries.flatMap(e => e.validate.map(r => s"directory ${e.researcherId.value}: $r")) ++
        communities.flatMap(c => c.validate.map(r => s"community ${c.communityId}: $r")) ++
        metrics.flatMap(m => m.validate.map(r => s"metric ${m.researcherId.value}: $r"))
    val duplicates =
      dups(entries)(_.researcherId.value).map(k => s"duplicate directory entry $k") ++
        dups(communities)(c => (c.communityId, c.window)).map(k => s"duplicate community $k") ++
        dups(metrics)(m => (m.researcherId.value, m.window)).map(k => s"duplicate metric $k")
    val errors = invalid ++ duplicates
    if errors.nonEmpty then
      Left(StorageError.InvalidRecord("CollaborationSnapshot", errors.take(20).toList))
    else Right(new SnapshotCollaboration(manifest, entries, communities, metrics))

  /** Reads the manifest at `manifestKey`, then every part it lists, and builds the ports.
    *
    *   - Size before download: the manifest's stored size (from `head`) must be within
    *     `maxPartBytes` before it is read. Then every part is checked with `head`, all of them
    *     before any part is read: its stored size must be within `maxPartBytes`, must not push
    *     the running total over `maxTotalBytes`, and must equal the manifest's `bytes`. A wrong
    *     key, or a manifest that lies about sizes, is refused without downloading the object.
    *   - Every part must live under the manifest's own run prefix, and after download its size
    *     must again equal the manifest's `bytes` and its SHA-256 must match.
    *   - Every line is decoded strictly and validated with the port record's own `validate`.
    *   - Record counts must equal the manifest's; duplicates are refused.
    *
    * Head-then-get race: an object replaced between `head` and `get` is not re-bounded before
    * its download, but the after-download size and SHA-256 checks (kept for this reason) still
    * refuse it, so a changed object is never served. Snapshot keys are written once through
    * `putImmutable`, so such a replacement can only happen out of band.
    *
    * Any failure refuses the whole snapshot; nothing partial is served.
    */
  def load(
      objects: ObjectStore,
      manifestKey: String,
      limits: SnapshotLimits = SnapshotLimits.Default
  ): Either[StorageError, SnapshotCollaboration] =
    val prefix = manifestKey.stripSuffix(SnapshotManifest.FileName)
    def fail(reason: String) = StorageError.InvalidRecord("CollaborationSnapshot", List(reason))
    for
      _ <- Either.cond(
        manifestKey.endsWith("/" + SnapshotManifest.FileName),
        (),
        fail(s"manifest key must end with /${SnapshotManifest.FileName}")
      )
      mInfo <- stat(objects, manifestKey)
      _ <- Either.cond(mInfo.size <= limits.maxPartBytes, (), fail("manifest is too large"))
      mBytes <- objects
        .get(manifestKey)
        .flatMap(_.toRight(StorageError.NotFound("s3", manifestKey)))
      _ <- Either.cond(mBytes.length <= limits.maxPartBytes, (), fail("manifest is too large"))
      m <- SnapshotManifest.parse(mBytes)
      _ <- Either.cond(m.parts.size <= limits.maxParts, (), fail("too many parts"))
      _ <- Either.cond(
        m.parts.forall(p =>
          p.key.startsWith(prefix) && !p.key.split('/').contains("..") && p.bytes >= 0 &&
            p.bytes <= limits.maxPartBytes
        ),
        (),
        fail("a part is outside the manifest's run prefix or over the part size bound")
      )
      _ <- Either.cond(
        m.parts.map(_.bytes).sum <= limits.maxTotalBytes,
        (),
        fail("parts exceed the total size bound")
      )
      _ <- Either.cond(
        m.parts.map(_.records.toLong).sum <= limits.maxRecords,
        (),
        fail("parts exceed the record bound")
      )
      _ <- preflight(objects, m.parts, limits)
      decoded <- m.parts.foldLeft[Either[StorageError, Vector[(SnapshotKind, Seq[Any])]]](
        Right(Vector.empty)
      )((acc, p) => acc.flatMap(v => readPart(objects, p).map(rs => v :+ (p.kind -> rs))))
      entries = decoded.collect { case (SnapshotKind.Directory, rs) => rs }.flatten.collect {
        case e: DirectoryEntry => e
      }
      communities = decoded.collect { case (SnapshotKind.Community, rs) => rs }.flatten.collect {
        case c: CommunityRecord => c
      }
      metrics = decoded.collect { case (SnapshotKind.Metric, rs) => rs }.flatten.collect {
        case x: ResearcherMetricItem => x
      }
      counts = Map(
        SnapshotKind.Directory.wire -> entries.size,
        SnapshotKind.Community.wire -> communities.size,
        SnapshotKind.Metric.wire -> metrics.size
      )
      _ <- Either.cond(
        counts.forall((k, n) => m.counts.getOrElse(k, 0) == n),
        (),
        fail("record counts differ from the manifest")
      )
      s <- build(Some(m), entries, communities, metrics)
    yield s

  /** The stored metadata of `key`; a missing object is [[StorageError.NotFound]]. */
  private def stat(objects: ObjectStore, key: String): Either[StorageError, ObjectInfo] =
    objects.head(key).flatMap(_.toRight(StorageError.NotFound("s3", key)))

  /** Checks every part's stored size (from `head`) before any part is downloaded: within
    * `maxPartBytes`, the running total within `maxTotalBytes`, and equal to the manifest's
    * `bytes`. The first failure refuses the whole snapshot.
    */
  private def preflight(
      objects: ObjectStore,
      parts: Seq[SnapshotPart],
      limits: SnapshotLimits
  ): Either[StorageError, Unit] =
    parts
      .foldLeft[Either[StorageError, Long]](Right(0L)) { (acc, p) =>
        def fail(reason: String) =
          StorageError.InvalidRecord("CollaborationSnapshot", List(s"${p.key}: $reason"))
        for
          total <- acc
          info <- stat(objects, p.key)
          _ <- Either.cond(
            info.size >= 0 && info.size <= limits.maxPartBytes,
            (),
            fail(s"stored size ${info.size} is over the part size bound")
          )
          next = total + info.size
          _ <- Either.cond(
            next <= limits.maxTotalBytes,
            (),
            fail("stored sizes exceed the total size bound")
          )
          _ <- Either.cond(
            info.size == p.bytes,
            (),
            fail(s"stored size ${info.size} differs from the manifest's ${p.bytes}")
          )
        yield next
      }
      .map(_ => ())

  private def readPart(objects: ObjectStore, p: SnapshotPart): Either[StorageError, Seq[Any]] =
    def fail(reason: String) =
      StorageError.InvalidRecord("CollaborationSnapshot", List(s"${p.key}: $reason"))
    for
      bytes <- objects.get(p.key).flatMap(_.toRight(StorageError.NotFound("s3", p.key)))
      _ <- Either.cond(bytes.length.toLong == p.bytes, (), fail("size differs from the manifest"))
      _ <- Either.cond(Sha256.ofBytes(bytes) == p.sha256, (), fail("sha256 differs"))
      lines = new String(bytes, UTF_8).split('\n').toSeq.filter(_.nonEmpty)
      _ <- Either.cond(lines.size == p.records, (), fail("record count differs from the manifest"))
      records <- lines.zipWithIndex.foldLeft[Either[StorageError, Vector[Any]]](
        Right(Vector.empty)
      ) { case (acc, (line, i)) =>
        acc.flatMap { v =>
          val decoded: Either[List[String], Any] = p.kind match
            case SnapshotKind.Directory => JsonFields.parse(line)(CollaborationSnapshot.directory)
            case SnapshotKind.Community => JsonFields.parse(line)(CollaborationSnapshot.community)
            case SnapshotKind.Metric => JsonFields.parse(line)(CollaborationSnapshot.metric)
          decoded
            .map(v :+ _)
            .left
            .map(es => fail(s"line ${i + 1}: ${es.take(5).mkString("; ")}"))
        }
      }
    yield records
