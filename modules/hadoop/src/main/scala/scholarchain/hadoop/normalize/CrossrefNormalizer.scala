package scholarchain.hadoop.normalize

import scholarchain.core.ids.{Normalization, SourceKey, StableIds, WorkAnchor}
import scholarchain.core.model.{
  AuthorMention,
  Institution,
  MentionInstitutionRecord,
  RecordRef,
  SourceType,
  Venue,
  WorkRecord
}
import scholarchain.core.wire.SchemaVersions
import scholarchain.hadoop.common.*

/** Crossref work message to core records. See `datasets/schemas/crossref.md`.
  *
  * The source key is the normalised DOI, and `reference[].DOI` gives DOI-anchored `citedWorkIds`.
  * Crossref abstracts are never read: their license excludes redistribution, and the sample drops
  * them (`datasets/licenses/crossref.md`).
  */
object CrossrefNormalizer:
  /** The year a date field states: `Right(Some)`, a number; `Right(None)`, absent, null, or empty, so
    * no date is stated; `Left`, a structure that is present but is not a date, which also states no
    * date, and is reported. A number in the wrong place is not read as a year.
    */
  private def yearOf(
      v: ujson.Value,
      field: String
  ): Either[Rejects.Rejection, Option[ujson.Value]] =
    val malformed =
      Left(Rejects.field(RejectReason.MissingYear, s"$field: the value is not a date"))
    v.objOpt.flatMap(_.get(field)).filter(_ != ujson.Null) match
      case None => Right(None)
      case Some(o: ujson.Obj) =>
        o.value.get("date-parts") match
          case Some(ujson.Null) => Right(None)
          case Some(parts: ujson.Arr) =>
            parts.value.headOption.filter(_ != ujson.Null) match
              case None => Right(None)
              case Some(first: ujson.Arr) =>
                first.value.headOption.filter(_ != ujson.Null) match
                  case None => Right(None)
                  case Some(y: ujson.Num) => Right(Some(y))
                  case Some(_) => malformed
              case Some(_) => malformed
          case _ => malformed
      case Some(_) => malformed

  /** `issued`, else `published`. A malformed field is reported, and then the next one is read. */
  private def statedYear(v: ujson.Value): (Option[ujson.Value], Seq[Rejects.Rejection]) =
    val issued = yearOf(v, "issued")
    issued match
      case Right(Some(_)) => (issued.toOption.flatten, Nil)
      case _ =>
        val published = yearOf(v, "published")
        (published.toOption.flatten, issued.left.toSeq ++ published.left.toSeq)

  def normalize(line: String, ctx: NormalizeContext): Norm.Result =
    for
      v <- Norm.parseObject(line)
      rawDoi <- Norm.str(v, "DOI").toRight(Rejects.record(RejectReason.MissingKey, "no DOI field"))
      doi <- Normalization
        .doi(rawDoi)
        .left
        .map(_ => Rejects.record(RejectReason.MissingKey, s"unusable DOI: $rawDoi"))
      key <- SourceKey
        .of(SourceType.Crossref, doi)
        .left
        .map(e => Rejects.record(RejectReason.MissingKey, s"unusable key: $e"))
      title <- Norm
        .strings(v, "title")
        .headOption
        .toRight(Rejects.record(RejectReason.MissingTitle, "empty title list"))
      normalizedTitle <- Normalization
        .title(title)
        .left
        .map(_ => Rejects.record(RejectReason.InvalidTitle, "title has no letters or digits"))
      stated = statedYear(v)
      year <- Norm.enrichmentYear(stated._1, ctx.years)
      built <- build(v, key, doi, Norm.nfc(title), normalizedTitle, year._1, stated._2, ctx)
    yield built

  private def build(
      v: ujson.Value,
      key: SourceKey,
      doi: String,
      title: String,
      normalizedTitle: String,
      year: Option[Int],
      yearProblems: Seq[Rejects.Rejection],
      ctx: NormalizeContext
  ): Norm.Result =
    val problems = Vector.newBuilder[Rejects.Rejection]
    problems ++= yearProblems

    def identifier(label: String, raw: String, rule: String => Either[?, String]): Option[String] =
      rule(raw) match
        case Right(n) => Some(n)
        case Left(_) =>
          problems += Rejects.field(RejectReason.InvalidIdentifier, s"$label: $raw")
          None

    val container = Norm.strings(v, "container-title").headOption
    val shortContainer = Norm.strings(v, "short-container-title").headOption
    val issn = Norm.strings(v, "ISSN").headOption
    // Core's Venue needs a name. Whatever else names the venue stays as an attribute.
    val venueKept =
      if container.isDefined then Nil
      else
        issn.map("crossref-venue-id" -> _).toSeq ++
          shortContainer.map("crossref-venue-short-name" -> _)
    if venueKept.nonEmpty then
      problems += Rejects.field(
        RejectReason.MissingName,
        s"venue: no container title, kept: ${venueKept.map(_._2).mkString(", ")}"
      )
    val venue =
      for
        name <- container
        k <- SourceKey
          .of(SourceType.Crossref, issn.fold(s"container:$name")(i => s"issn:$i")) match
          case Right(k) => Some(k)
          case Left(_) =>
            problems += Rejects.field(
              RejectReason.InvalidIdentifier,
              "venue: the ISSN or container title cannot be a source key"
            )
            None
      yield Venue(
        SchemaVersions.Venue.current,
        StableIds.venueId(k),
        SourceType.Crossref,
        k.key,
        name,
        shortContainer,
        ctx.provenance
      )

    val cited = Norm
      .arr(v, "reference")
      .flatMap(Norm.str(_, "DOI"))
      .flatMap(identifier("reference-doi", _, Normalization.doi))
      .flatMap(d => WorkAnchor.doi(d).toOption.map(StableIds.workId))
      .distinct

    for
      workId <- StableIds
        .workIdFor(key, Some(doi))
        .left
        .map(e => Rejects.record(RejectReason.SchemaFailure, s"work ID: $e"))
      record = WorkRecord(
        SchemaVersions.WorkRecord.current,
        workId,
        SourceType.Crossref,
        key.key,
        Some(doi),
        None,
        title,
        normalizedTitle,
        year,
        venue.map(_.venueId),
        None,
        Nil,
        cited.filterNot(_ == workId),
        ctx.provenance
      )
      workJson <- Norm.encode(record)

      authors = Norm.arr(v, "author").zipWithIndex
      slots <- Norm.sequence(authors.map { (a, position) =>
        val givenName = Norm.str(a, "given")
        val family = Norm.str(a, "family")
        val name = Norm
          .str(a, "name")
          .orElse(Option(Seq(givenName, family).flatten.mkString(" ")).filter(_.nonEmpty))
        name match
          case None =>
            problems += Rejects.field(
              RejectReason.MissingAuthorName,
              s"author $position has no name"
            )
            Right(None)
          case Some(raw) =>
            val affiliations = Norm.arr(a, "affiliation")
            val rorIds = affiliations.map { aff =>
              Norm.str(aff, "name") -> Norm
                .arr(aff, "id")
                .filter(i => Norm.str(i, "id-type").exists(t => Norm.lower(t) == "ror"))
                .flatMap(Norm.str(_, "id"))
                .headOption
                .flatMap(identifier("ror", _, Normalization.ror))
            }
            val institutions = rorIds.flatMap { (label, ror) =>
              for
                r <- ror
                l <- label
                k <- SourceKey.of(SourceType.Ror, r).toOption
              yield Institution(
                SchemaVersions.Institution.current,
                StableIds.institutionId(k),
                SourceType.Ror,
                r,
                l,
                Some(r),
                None,
                ctx.provenance
              )
            }
            // Core's Institution needs a name. The ROR ID stays, as an attribute of the mention.
            val unnamed = rorIds.collect { case (None, Some(r)) => r }.distinct
            unnamed.foreach { r =>
              problems += Rejects.field(
                RejectReason.MissingName,
                s"author $position: institution $r has no name, so its ID is kept as an attribute"
              )
            }
            StableIds
              .mentionId(key, position)
              .left
              .map(e => Rejects.record(RejectReason.SchemaFailure, s"mention ID: $e"))
              .map { id =>
                Some(
                  (
                    AuthorMention(
                      SchemaVersions.AuthorMention.current,
                      id,
                      workId,
                      SourceType.Crossref,
                      key.key,
                      position,
                      Norm.nfc(raw),
                      Norm.str(a, "ORCID").flatMap(identifier("orcid", _, Normalization.orcid)),
                      None,
                      affiliations.flatMap(Norm.str(_, "name")).map(Norm.nfc).distinct,
                      ctx.provenance
                    ),
                    institutions,
                    unnamed
                  )
                )
              }
      })
      kept = slots.flatten
      mentionLines <- Norm.encodeAll(Outputs.Mentions, kept.map(_._1))
      linkLines <- Norm.encodeAll(
        Outputs.MentionInstitutions,
        kept.flatMap { (m, institutions, _) =>
          institutions.map(i =>
            MentionInstitutionRecord(
              SchemaVersions.MentionInstitutionRecord.current,
              m.mentionId,
              i.institutionId,
              ctx.provenance
            )
          )
        }.distinct
      )
      attributes = Seq(
        Norm.str(v, "type").map("crossref-type" -> _),
        Norm.str(v, "publisher").map("crossref-publisher" -> _),
        Norm.str(v, "URL").map("crossref-url" -> _)
      ).flatten ++ Norm.strings(v, "ISSN").map("crossref-issn" -> _) ++
        Norm.strings(v, "ISBN").map("crossref-isbn" -> _) ++ venueKept
      attributeResult = Norm.attributes(RecordRef.ofWork(record), attributes, ctx.provenance)
      mentionAttributes = kept.map { (m, _, unnamed) =>
        Norm.attributes(
          RecordRef.ofMention(m),
          unnamed.map("crossref-affiliation-ror" -> _),
          ctx.provenance
        )
      }
      attributeLines = attributeResult._1 ++ mentionAttributes.flatMap(_._1)
      _ = (attributeResult._2 ++ mentionAttributes.flatMap(_._2)).foreach(problems += _)
      venueEnrichment <- Norm.sequence(venue.toSeq.map { r =>
        Norm
          .encode(r)
          .map(j => Enrichment(Outputs.Venues, r.sourceVenueKey, Norm.hashRank(j), j))
      })
      institutionEnrichment <- Norm.sequence(kept.flatMap(_._2).distinct.map { i =>
        Norm
          .encode(i)
          .map(j => Enrichment(Outputs.Institutions, i.institutionId.value, Norm.hashRank(j), j))
      })
    yield NormalizedBundle(
      s"crossref-work|${key.key}",
      "0",
      (Outputs.Works -> workJson) +: (mentionLines ++ linkLines ++ attributeLines),
      venueEnrichment ++ institutionEnrichment,
      problems.result(),
      if year.isEmpty then Seq(Norm.WorkWithoutYear) else Nil
    )
