package scholarchain.hadoop.normalize

import scholarchain.core.ids.{Normalization, SourceKey, StableIds}
import scholarchain.core.model.{
  AuthorMention,
  ExactIdentifierEntry,
  IdentifierType,
  MatchEntityKind,
  RecordRef,
  SourceAttributeRecord,
  SourceType,
  Venue,
  WorkRecord
}
import scholarchain.core.wire.SchemaVersions
import scholarchain.hadoop.common.{Outputs, RejectReason, Rejects}
import scholarchain.hadoop.dblp.DblpRecord

/** dblp record to core records.
  *
  * Record types: `article`, `inproceedings`, `incollection`, `book`, `phdthesis`, and
  * `mastersthesis` become works. `proceedings` is a volume container and becomes a [[Venue]] only.
  * `www`, `person`, and `data` are written to the rejected output as `unsupported-record-type`
  * (they are not bibliographic works; see `work_exclusions` in the dataset manifest).
  *
  * Editors have no slot in core's `AuthorMention` (which has no role), so they are not mentions.
  * The editors of a work or a proceedings volume are kept as source attributes rather than dropped.
  */
object DblpNormalizer:
  val EditorOrcidScheme: String = "dblp-editor-orcid"

  val WorkTags: Set[String] =
    Set("article", "inproceedings", "incollection", "book", "phdthesis", "mastersthesis")

  /** Later `mdate` first: each digit is complemented, so byte order is newest first. */
  def mdateRank(mdate: Option[String]): String =
    mdate.fold("~")(_.map(c => if c.isDigit then ('9' - c + '0').toChar else c))

  private def isDoiLink(ee: String): Boolean =
    val l = Norm.lower(ee.strip())
    l.startsWith("https://doi.org/") || l.startsWith("http://doi.org/") ||
    l.startsWith("https://dx.doi.org/") || l.startsWith("http://dx.doi.org/") ||
    l.startsWith("doi:")

  private def isArxivLink(ee: String): Boolean =
    val l = Norm.lower(ee.strip())
    l.startsWith("https://arxiv.org/abs/") || l.startsWith("http://arxiv.org/abs/")

  private def isSemanticScholarLink(ee: String): Boolean =
    Norm.lower(ee.strip()).startsWith("https://www.semanticscholar.org/paper/")

  /** Identifiers found in `ee` links: normalised values in document order, plus refused links. */
  private def identifiers(
      ee: Seq[String]
  ): (Seq[String], Seq[String], Seq[String], Seq[Rejects.Rejection]) =
    val problems = Vector.newBuilder[Rejects.Rejection]
    def collect(pick: String => Boolean, normalise: String => Either[?, String], label: String) =
      ee.filter(pick)
        .flatMap { link =>
          normalise(link) match
            case Right(v) => Some(v)
            case Left(_) =>
              problems += Rejects.field(RejectReason.InvalidIdentifier, s"$label: $link")
              None
        }
        .distinct
    val dois = collect(isDoiLink, Normalization.doi, "doi")
    val arxivs = collect(isArxivLink, Normalization.arxiv, "arxiv")
    val s2 = collect(isSemanticScholarLink, Normalization.semanticScholar, "semanticscholar")
    (dois, arxivs, s2, problems.result())

  def normalize(r: DblpRecord, ctx: NormalizeContext): Norm.Result =
    if r.tag == "proceedings" then proceedings(r, ctx)
    else if WorkTags(r.tag) then work(r, ctx)
    else
      Left(
        Rejects.record(
          RejectReason.UnsupportedRecordType,
          s"dblp record type ${r.tag} is not a work"
        )
      )

  private def keyOf(r: DblpRecord): Either[Rejects.Rejection, SourceKey] =
    r.key.toRight(Rejects.record(RejectReason.MissingKey, "no key attribute")).flatMap { k =>
      SourceKey
        .of(SourceType.Dblp, k)
        .left
        .map(e => Rejects.record(RejectReason.MissingKey, s"unusable key: $e"))
    }

  private def venueRecord(
      key: SourceKey,
      name: String,
      acronym: Option[String],
      ctx: NormalizeContext
  ) =
    Venue(
      SchemaVersions.Venue.current,
      StableIds.venueId(key),
      SourceType.Dblp,
      key.key,
      name,
      acronym,
      ctx.provenance
    )

  private def proceedings(r: DblpRecord, ctx: NormalizeContext): Norm.Result =
    for
      key <- keyOf(r)
      title <- r.title.toRight(Rejects.record(RejectReason.MissingTitle, "no title element"))
      json <- Norm.encode(venueRecord(key, title, r.booktitle, ctx))
      (editors, editorRejects) = editorValues(r)
      attributes = Norm.attributes(
        RecordRef(StableIds.venueId(key).asRef, SourceType.Dblp, key.key),
        editors,
        ctx.provenance
      )
    yield NormalizedBundle(
      s"dblp-venue|${key.key}",
      mdateRank(r.mdate),
      attributes._1,
      Seq(Enrichment(Outputs.Venues, key.key, "0" + Norm.hashRank(json), json)),
      editorRejects ++ attributes._2
    )

  /** Editors as attributes: names under `dblp-editor`, and valid ORCID iDs, normalised, under
    * `dblp-editor-orcid`. A record with several editors does not say which iD is whose: core's
    * attribute is one value per line, and a name-and-iD value would not be verbatim.
    */
  private def editorValues(r: DblpRecord): (Seq[(String, String)], Seq[Rejects.Rejection]) =
    val problems = Vector.newBuilder[Rejects.Rejection]
    val orcids = r.editors.flatMap(_.orcid).flatMap { raw =>
      Normalization.orcid(raw) match
        case Right(v) => Some(EditorOrcidScheme -> v)
        case Left(_) =>
          problems += Rejects.field(RejectReason.InvalidIdentifier, s"editor orcid: $raw")
          None
    }
    (
      r.editors.map(e => SourceAttributeRecord.Schemes.DblpEditor -> e.name) ++ orcids,
      problems.result()
    )

  /** The venue a work points to: its `crossref` parent, else its named container, else none. */
  private def venueOf(r: DblpRecord): Option[(String, String)] =
    val named = r.booktitle
      .map(n => s"booktitle:$n" -> n)
      .orElse(r.journal.map(n => s"journal:$n" -> n))
      .orElse(r.school.map(n => s"school:$n" -> n))
    r.crossref match
      case Some(parent) => Some(parent -> r.booktitle.orElse(r.journal).getOrElse(parent))
      case None => named

  /** A refused venue key costs the venue and is reported. The work stays, with no venue. */
  private def venueKey(
      r: DblpRecord
  ): (Option[(SourceKey, String)], Seq[Rejects.Rejection]) =
    venueOf(r) match
      case None => (None, Nil)
      case Some((k, name)) =>
        SourceKey.of(SourceType.Dblp, k) match
          case Right(key) => (Some(key -> name), Nil)
          case Left(_) =>
            (
              None,
              Seq(
                Rejects.field(
                  RejectReason.InvalidIdentifier,
                  "venue: the crossref or container name cannot be a source key"
                )
              )
            )

  private def work(r: DblpRecord, ctx: NormalizeContext): Norm.Result =
    val (dois, arxivs, s2, idRejects) = identifiers(r.ee)
    val (venue, venueRejects) = venueKey(r)
    for
      key <- keyOf(r)
      title <- r.title.toRight(Rejects.record(RejectReason.MissingTitle, "no title element"))
      normalizedTitle <- Normalization
        .title(title)
        .left
        .map(_ => Rejects.record(RejectReason.InvalidTitle, "title has no letters or digits"))
      rawYear <- r.year.toRight(Rejects.record(RejectReason.MissingYear, "no year element"))
      parsedYear <- rawYear.toIntOption.toRight(
        Rejects.record(RejectReason.YearOutOfRange, s"year is not a number: $rawYear")
      )
      year <- Norm.year(Some(parsedYear), ctx.years)
      doi = dois.headOption
      workId <- StableIds
        .workIdFor(key, doi)
        .left
        .map(e => Rejects.record(RejectReason.SchemaFailure, s"work ID: $e"))
      record = WorkRecord(
        SchemaVersions.WorkRecord.current,
        workId,
        SourceType.Dblp,
        key.key,
        doi,
        arxivs.headOption,
        title,
        normalizedTitle,
        Some(year),
        venue.map((k, _) => StableIds.venueId(k)),
        None,
        Nil,
        Nil,
        ctx.provenance
      )
      workJson <- Norm.encode(record)
      ref = RecordRef.ofWork(record)

      orcidRejects = Vector.newBuilder[Rejects.Rejection]
      mentions <- Norm.sequence(r.authors.zipWithIndex.map { (person, position) =>
        val orcid = person.orcid.flatMap { raw =>
          Normalization.orcid(raw) match
            case Right(v) => Some(v)
            case Left(_) =>
              orcidRejects += Rejects.field(RejectReason.InvalidIdentifier, s"orcid: $raw")
              None
        }
        // A name that cannot be a source key keeps its author slot, under its raw name, without a
        // key: one bad name must not cost the work, and dropping the slot would change the team.
        val authorKey = Normalization.sourceKey(person.name) match
          case Right(k) => Some(k)
          case Left(_) =>
            orcidRejects += Rejects.field(
              RejectReason.InvalidIdentifier,
              s"author $position: the name cannot be a source key"
            )
            None
        for mentionId <- StableIds
            .mentionId(key, position)
            .left
            .map(e => Rejects.record(RejectReason.SchemaFailure, s"mention ID: $e"))
        yield AuthorMention(
          SchemaVersions.AuthorMention.current,
          mentionId,
          workId,
          SourceType.Dblp,
          key.key,
          position,
          person.name,
          orcid,
          authorKey,
          Nil,
          ctx.provenance
        )
      })
      mentionLines <- Norm.encodeAll(Outputs.Mentions, mentions)

      extraEntries = dois.drop(1).map(d => (IdentifierType.Doi, d)) ++
        arxivs.drop(1).map(a => (IdentifierType.Arxiv, a)) ++
        s2.map(s => (IdentifierType.SemanticScholar, s))
      entries <- Norm.sequence(extraEntries.map { (t, v) =>
        ExactIdentifierEntry
          .create(MatchEntityKind.Work, t, v, ref, ctx.provenance)
          .left
          .map(e => Rejects.record(RejectReason.SchemaFailure, s"identifier: ${e.mkString("; ")}"))
      })
      entryLines <- Norm.encodeAll(Outputs.Identifiers, entries)

      (editors, editorRejects) = editorValues(r)
      attributeValues =
        Seq(SourceAttributeRecord.Schemes.DblpRecordType -> r.tag) ++
          r.publtype.map(SourceAttributeRecord.Schemes.DblpPublType -> _) ++
          r.ee.map("dblp-ee" -> _) ++ r.urls.map("dblp-url" -> _) ++
          r.publisher.map("dblp-publisher" -> _) ++ editors
      attributes = Norm.attributes(ref, attributeValues, ctx.provenance)

      venueEnrichment <- Norm.sequence(venue.toSeq.map { (k, name) =>
        Norm
          .encode(venueRecord(k, name, None, ctx))
          .map(j => Enrichment(Outputs.Venues, k.key, "1" + Norm.hashRank(j), j))
      })
    yield NormalizedBundle(
      s"dblp-work|${key.key}",
      mdateRank(r.mdate),
      (Outputs.Works -> workJson) +: (mentionLines ++ entryLines ++ attributes._1),
      venueEnrichment,
      idRejects ++ venueRejects ++ orcidRejects.result() ++ editorRejects ++ attributes._2
    )
