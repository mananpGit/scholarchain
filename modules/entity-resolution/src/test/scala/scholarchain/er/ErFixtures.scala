package scholarchain.er

import scholarchain.core.ids.*
import scholarchain.core.model.*
import scholarchain.er.features.*
import scholarchain.er.policy.{LoadedPolicy, PolicyConfig}

/** Synthetic, valid core records for tests. Nothing here is gold data. */
object ErFixtures:
  extension [E, A](e: Either[E, A])
    def orFail: A = e.fold(err => throw AssertionError(s"invalid fixture: $err"), identity)

  val GitCommit = "0f1e2d3c4b5a69788796a5b4c3d2e1f00f1e2d3c"
  val ManifestChecksum = "sha256:" + "ab" * 32
  val DecidedAt = "2026-11-06T16:00:00Z"

  lazy val loaded: LoadedPolicy = PolicyConfig.load().orFail
  def policy: PolicyConfig = loaded.config

  def provenance(stage: String, dataset: String = "dblp", in: Long = 1L): Provenance =
    Provenance
      .create(
        dataset,
        Some("2026-11-06.1"),
        Some(ManifestChecksum),
        StableIds.runConfigHash(Map("k" -> "v")),
        stage,
        GitCommit,
        Seq("file:///tmp/in"),
        Seq("file:///tmp/out"),
        in,
        1L,
        0L,
        Nil,
        Nil
      )
      .orFail

  def mentionRef(source: SourceType, workKey: String, position: Int): RecordRef =
    val sk = SourceKey.of(source, workKey).orFail
    RecordRef(StableIds.mentionId(sk, position).orFail.asRef, source, workKey)

  def workRef(source: SourceType, workKey: String, doi: Option[String] = None): RecordRef =
    val sk = SourceKey.of(source, workKey).orFail
    RecordRef(StableIds.workIdFor(sk, doi).orFail.asRef, source, workKey)

  def mentionSide(
      ref: RecordRef,
      name: String,
      position: Int = 0,
      team: Int = 3,
      orcid: Option[String] = None,
      authorKey: Option[String] = None,
      affiliations: Boolean = false,
      year: Option[Int] = Some(2020),
      venue: Option[String] = None,
      dblpKeys: Option[Int] = None
  ): MentionSide =
    MentionSide
      .of(
        ref.recordId.value,
        ref.source,
        ref.sourceKey,
        position,
        Some(team),
        name,
        orcid,
        authorKey,
        affiliations,
        year,
        venue,
        Some("A title")
      )
      .copy(dblpPersonKeysForName = dblpKeys)

  def workSide(
      ref: RecordRef,
      title: String,
      year: Option[Int] = Some(2020),
      authors: IndexedSeq[String] = IndexedSeq("smith", "jones"),
      citations: Set[String] = Set.empty,
      venue: Option[String] = None,
      doi: Option[String] = None
  ): WorkSide =
    WorkSide(
      ref.recordId.value,
      ref.source,
      ref.sourceKey,
      title,
      Normalization.title(title).orFail,
      year,
      venue,
      doi,
      None,
      authors,
      citations
    )

  final class MapSide(
      mentions: Map[String, MentionSide] = Map.empty,
      works: Map[String, WorkSide] = Map.empty,
      venues: Map[String, VenueSide] = Map.empty
  ) extends SideLookup:
    def mention(ref: RecordRef): Option[MentionSide] = mentions.get(ref.recordId.value)
    def work(ref: RecordRef): Option[WorkSide] = works.get(s"${ref.source.wire}|${ref.sourceKey}")
    def venue(venueId: String): Option[VenueSide] = venues.get(venueId)

  def sideOf(
      ms: Seq[MentionSide] = Nil,
      ws: Seq[WorkSide] = Nil,
      vs: Seq[VenueSide] = Nil
  ): MapSide =
    MapSide(
      ms.map(m => m.mentionId -> m).toMap,
      ws.map(w => s"${w.source.wire}|${w.sourceWorkKey}" -> w).toMap,
      vs.map(v => v.venueId -> v).toMap
    )

  def researcherPair(
      a: RecordRef,
      b: RecordRef,
      numeric: Map[String, Double] = Map.empty,
      categorical: Map[String, String] = Map.empty
  ): PairInputs =
    val (l, r) = if a.recordId.value < b.recordId.value then (a, b) else (b, a)
    PairInputs(MatchEntityKind.Researcher, l, r, Some("mcand:" + "1" * 32), numeric, categorical)

  def workPair(
      a: RecordRef,
      b: RecordRef,
      numeric: Map[String, Double] = Map.empty,
      categorical: Map[String, String] = Map.empty
  ): PairInputs =
    val (l, r) = if a.recordId.value < b.recordId.value then (a, b) else (b, a)
    PairInputs(MatchEntityKind.Work, l, r, Some("mcand:" + "2" * 32), numeric, categorical)
