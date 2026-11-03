package scholarchain.hadoop.normalize

import scholarchain.core.ids.{IdKind, Normalization, SourceKey, StableIds, TopicId}
import scholarchain.core.model.{
  AbstractTextRecord,
  AuthorMention,
  ExactIdentifierEntry,
  IdentifierType,
  Institution,
  MatchEntityKind,
  MentionInstitutionRecord,
  RecordRef,
  SourceAttributeRecord,
  SourceType,
  Topic,
  Venue,
  WorkRecord
}
import scholarchain.core.wire.SchemaVersions
import scholarchain.hadoop.common.*

/** OpenAlex Work object to core records. See `datasets/schemas/openalex.md`.
  *
  * A cited work is known only by its OpenAlex ID, so `citedWorkIds` holds source-anchored IDs. A
  * cited work that has a DOI has a DOI-anchored ID elsewhere; the two meet through the exact
  * identifier index (OpenCitations rows carry both), and matching them is a later stage's work.
  */
object OpenAlexNormalizer:
  private val Base = "https://openalex.org/"

  /** Reassembles an abstract from its word-to-positions form, in position order. */
  private[normalize] def abstractText(inverted: ujson.Value): Option[String] =
    inverted.objOpt.flatMap { words =>
      val placed = words.iterator.flatMap { (word, positions) =>
        positions.arrOpt.iterator.flatten.flatMap(_.numOpt).map(p => p.toInt -> word)
      }.toVector
      val text = placed.sortBy(_._1).map(_._2).mkString(" ").strip()
      Option(text).filter(_.nonEmpty)
    }

  /** A hierarchy ID (`subfields/1705`) is not an entity ID, so it has its own generic key. */
  private def hierarchyKey(url: String): Either[?, String] =
    if url.regionMatches(true, 0, Base, 0, Base.length) then
      Normalization.sourceKey(url.substring(Base.length))
    else Normalization.sourceKey(url)

  private final case class TopicBuild(
      records: Seq[Topic],
      leaf: Option[TopicId],
      kept: Seq[(String, String)]
  )

  /** Builds a topic and its `subfield > field > domain` parents.
    *
    * A level that cannot become a [[Topic]] costs that level and is reported through `problem`, and
    * whichever of its ID and name it does have stays as an attribute of the work. A topic then points
    * to its nearest surviving ancestor, or to none, so a missing `parentTopicId` means no parent is
    * known, not that the topic is a root. The reject on the dropped level says why.
    */
  private def topicChain(
      topic: ujson.Value,
      ctx: NormalizeContext,
      problem: Rejects.Rejection => Unit
  ): TopicBuild =
    val kept = Vector.newBuilder[(String, String)]
    def usable(level: String, raw: String, rule: String => Either[?, String]): Option[String] =
      rule(raw) match
        case Right(k) => Some(k)
        case Left(_) =>
          val shown = Rejects.safeTake(raw, 200)
          problem(
            Rejects.field(RejectReason.InvalidIdentifier, s"topic $level: unusable ID: $shown")
          )
          None
    def make(key: String, name: String, parent: Option[TopicId]): Option[Topic] =
      SourceKey.of(SourceType.OpenAlex, key).toOption.map { k =>
        Topic(
          SchemaVersions.Topic.current,
          StableIds.topicId(k),
          SourceType.OpenAlex,
          k.key,
          name,
          parent,
          ctx.provenance
        )
      }
    def build(
        level: String,
        o: ujson.Value,
        rule: String => Either[?, String],
        parent: Option[Topic]
    ): Option[Topic] =
      (Norm.str(o, "id"), Norm.str(o, "display_name")) match
        case (Some(raw), Some(label)) =>
          usable(level, raw, rule).flatMap(make(_, label, parent.map(_.topicId)))
        case (Some(raw), None) =>
          usable(level, raw, rule).foreach { _ =>
            problem(Rejects.field(RejectReason.MissingName, s"topic $level: no name, ID: $raw"))
            kept += "openalex-topic-id" -> raw
          }
          None
        case (None, Some(label)) =>
          problem(Rejects.field(RejectReason.MissingKey, s"topic $level: no ID, name: $label"))
          kept += "openalex-topic-name" -> label
          None
        case (None, None) =>
          problem(Rejects.field(RejectReason.MissingKey, s"topic $level: no ID and no name"))
          None
    def level(name: String, parent: Option[Topic]): Option[Topic] =
      Norm.obj(topic, name).flatMap(build(name, _, hierarchyKey, parent))
    val domain = level("domain", None)
    val field = level("field", domain)
    val subfield = level("subfield", field.orElse(domain))
    val leaf = build("leaf", topic, Normalization.openAlex, subfield.orElse(field).orElse(domain))
    TopicBuild(Seq(domain, field, subfield, leaf).flatten, leaf.map(_.topicId), kept.result())

  def normalize(line: String, ctx: NormalizeContext): Norm.Result =
    for
      v <- Norm.parseObject(line)
      rawId <- Norm
        .str(v, "id")
        .toRight(Rejects.record(RejectReason.MissingKey, "no id field"))
      id <- Normalization
        .openAlex(rawId)
        .left
        .map(_ => Rejects.record(RejectReason.MissingKey, s"unusable id: $rawId"))
      key <- SourceKey
        .of(SourceType.OpenAlex, id)
        .left
        .map(e => Rejects.record(RejectReason.MissingKey, s"unusable key: $e"))
      title <- Norm
        .str(v, "title")
        .orElse(Norm.str(v, "display_name"))
        .toRight(Rejects.record(RejectReason.MissingTitle, "no title"))
      normalizedTitle <- Normalization
        .title(title)
        .left
        .map(_ => Rejects.record(RejectReason.InvalidTitle, "title has no letters or digits"))
      year <- Norm.enrichmentYear(v.objOpt.flatMap(_.get("publication_year")), ctx.years)
      built <- build(v, key, Norm.nfc(title), normalizedTitle, year._1, year._2, ctx)
    yield built

  private def build(
      v: ujson.Value,
      key: SourceKey,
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

    val ids = Norm.obj(v, "ids")
    val doi = Norm.str(v, "doi").flatMap(identifier("doi", _, Normalization.doi))

    val location = Norm.obj(v, "primary_location")
    val landing = location.flatMap(Norm.str(_, "landing_page_url"))
    val arxiv = landing
      .filter(u => Norm.lower(u).contains("arxiv.org/abs/"))
      .flatMap(identifier("arxiv", _, Normalization.arxiv))
    val semanticScholar = ids
      .flatMap(i => Norm.str(i, "semantic_scholar").orElse(Norm.str(i, "s2")))
      .flatMap(identifier("semanticscholar", _, Normalization.semanticScholar))

    val topicValues = (Norm.arr(v, "topics") ++ Norm.obj(v, "primary_topic").toSeq)
    // `primary_topic` usually repeats an entry of `topics`, so one bad ID is reported once.
    val topicProblems = Vector.newBuilder[Rejects.Rejection]
    val topics = topicValues.map(topicChain(_, ctx, topicProblems += _))
    topicProblems.result().distinct.foreach(problems += _)
    val topicIds = topics.flatMap(_.leaf).distinct

    // Core's Venue needs a key and a name. Whichever of them a source does have stays as an attribute.
    val venueKept = Vector.newBuilder[(String, String)]
    val venue = location.flatMap(Norm.obj(_, "source")).flatMap { source =>
      (Norm.str(source, "id"), Norm.str(source, "display_name")) match
        case (Some(rawId), Some(name)) =>
          for
            id <- identifier("venue", rawId, Normalization.openAlex)
            k <- SourceKey.of(SourceType.OpenAlex, id).toOption
          yield Venue(
            SchemaVersions.Venue.current,
            StableIds.venueId(k),
            SourceType.OpenAlex,
            k.key,
            name,
            None,
            ctx.provenance
          )
        case (Some(rawId), None) =>
          identifier("venue", rawId, Normalization.openAlex).foreach { _ =>
            problems += Rejects.field(RejectReason.MissingName, s"venue: no name, ID: $rawId")
            venueKept += "openalex-venue-id" -> rawId
          }
          None
        case (None, Some(name)) =>
          problems += Rejects.field(RejectReason.MissingKey, s"venue: no ID, name: $name")
          venueKept += "openalex-venue-name" -> name
          None
        case (None, None) =>
          problems += Rejects.field(RejectReason.MissingKey, "venue: no ID and no name")
          None
    }
    val venueScalars =
      location.flatMap(Norm.obj(_, "source")).toSeq.flatMap { s =>
        Norm.str(s, "issn_l").map("openalex-issn-l" -> _).toSeq ++
          Norm.strings(s, "issn").map("openalex-issn" -> _)
      }

    val cited = Norm
      .strings(v, "referenced_works")
      .flatMap(identifier("referenced-work", _, Normalization.openAlex))
      .flatMap(w => SourceKey.of(SourceType.OpenAlex, w).toOption)
      .map(k => StableIds.workId(scholarchain.core.ids.WorkAnchor.Source(k)))
      .distinct

    val abstractValue = v.objOpt
      .flatMap(_.get("abstract_inverted_index"))
      .flatMap(abstractText)

    for
      workId <- StableIds
        .workIdFor(key, doi)
        .left
        .map(e => Rejects.record(RejectReason.SchemaFailure, s"work ID: $e"))
      record = WorkRecord(
        SchemaVersions.WorkRecord.current,
        workId,
        SourceType.OpenAlex,
        key.key,
        doi,
        arxiv,
        title,
        normalizedTitle,
        year,
        venue.map(_.venueId),
        abstractValue.map(_ =>
          s"${ctx.outputUri}/${Outputs.Abstracts}/#${workId.value.stripPrefix(IdKind.Work.prefix + ":")}"
        ),
        topicIds,
        cited.filterNot(_ == workId),
        ctx.provenance
      )
      workJson <- Norm.encode(record)
      ref = RecordRef.ofWork(record)

      authorships = Norm.arr(v, "authorships").zipWithIndex
      slots <- Norm.sequence(authorships.map { (a, position) =>
        val author = Norm.obj(a, "author")
        val name =
          Norm.str(a, "raw_author_name").orElse(author.flatMap(Norm.str(_, "display_name")))
        name match
          case None =>
            problems += Rejects.field(
              RejectReason.MissingAuthorName,
              s"authorship $position has no name"
            )
            Right(None)
          case Some(raw) =>
            authorSlot(a, author, Norm.nfc(raw), position, key, workId, ctx, problems).map(Some(_))
      })
      kept = slots.flatten

      mentionLines <- Norm.encodeAll(Outputs.Mentions, kept.map(_.mention))
      linkLines <- Norm.encodeAll(Outputs.MentionInstitutions, kept.flatMap(_.links).distinct)
      entries <- Norm.sequence(
        semanticScholar.toSeq.map { s =>
          ExactIdentifierEntry
            .create(MatchEntityKind.Work, IdentifierType.SemanticScholar, s, ref, ctx.provenance)
            .left
            .map(e =>
              Rejects.record(RejectReason.SchemaFailure, s"identifier: ${e.mkString("; ")}")
            )
        }
      )
      entryLines <- Norm.encodeAll(Outputs.Identifiers, entries)

      attributes = Seq(
        Norm.str(v, "type").map("openalex-type" -> _),
        v.objOpt
          .flatMap(_.get("is_retracted"))
          .flatMap(_.boolOpt)
          .filter(identity)
          .map(_ => SourceAttributeRecord.Schemes.OpenAlexIsRetracted -> "true"),
        ids.flatMap(Norm.str(_, "mag")).map("openalex-mag" -> _),
        ids.flatMap(Norm.str(_, "pmid")).map("openalex-pmid" -> _),
        ids.flatMap(Norm.str(_, "pmcid")).map("openalex-pmcid" -> _),
        landing.map("openalex-landing-page" -> _)
      ).flatten ++ venueScalars ++ venueKept.result() ++ topics.flatMap(_.kept)
      attributeResult = Norm.attributes(ref, attributes, ctx.provenance)
      mentionAttributes = kept.map { s =>
        Norm.attributes(RecordRef.ofMention(s.mention), s.unnamed, ctx.provenance)
      }
      attributeLines = attributeResult._1 ++ mentionAttributes.flatMap(_._1)
      _ = (attributeResult._2 ++ mentionAttributes.flatMap(_._2)).foreach(problems += _)
      abstractLines <- Norm.encodeAll(
        Outputs.Abstracts,
        abstractValue.toSeq.map { text =>
          AbstractTextRecord(
            SchemaVersions.AbstractTextRecord.current,
            workId,
            SourceType.OpenAlex,
            key.key,
            text,
            ctx.provenance
          )
        }
      )

      venueEnrichment <- Norm.sequence(venue.toSeq.map { r =>
        Norm
          .encode(r)
          .map(j => Enrichment(Outputs.Venues, r.sourceVenueKey, Norm.hashRank(j), j))
      })
      topicEnrichment <- Norm.sequence(topics.flatMap(_.records).distinct.map { t =>
        Norm
          .encode(t)
          .map(j => Enrichment(Outputs.Topics, t.sourceTopicKey, Norm.hashRank(j), j))
      })
      institutionEnrichment <- Norm.sequence(kept.flatMap(_.institutions).distinct.map { i =>
        Norm
          .encode(i)
          .map(j => Enrichment(Outputs.Institutions, i.institutionId.value, Norm.hashRank(j), j))
      })
      institutionEntries <- Norm.sequence(kept.flatMap(_.institutionEntries).distinct.map { e =>
        Norm.encode(e).map(j => Outputs.Identifiers -> j)
      })
    yield NormalizedBundle(
      s"openalex-work|${key.key}",
      "0",
      (Outputs.Works -> workJson) +:
        (mentionLines ++ linkLines ++ entryLines ++ institutionEntries ++ attributeLines ++ abstractLines),
      venueEnrichment ++ topicEnrichment ++ institutionEnrichment,
      problems.result(),
      if year.isEmpty then Seq(Norm.WorkWithoutYear) else Nil
    )

  private final case class Slot(
      mention: AuthorMention,
      links: Seq[MentionInstitutionRecord],
      institutions: Seq[Institution],
      institutionEntries: Seq[ExactIdentifierEntry],
      unnamed: Seq[(String, String)]
  )

  private def authorSlot(
      a: ujson.Value,
      author: Option[ujson.Value],
      name: String,
      position: Int,
      key: SourceKey,
      workId: scholarchain.core.ids.WorkId,
      ctx: NormalizeContext,
      problems: collection.mutable.Builder[Rejects.Rejection, Vector[Rejects.Rejection]]
  ): Either[Rejects.Rejection, Slot] =
    def identifier(label: String, raw: String, rule: String => Either[?, String]): Option[String] =
      rule(raw) match
        case Right(n) => Some(n)
        case Left(_) =>
          problems += Rejects.field(RejectReason.InvalidIdentifier, s"$label: $raw")
          None

    val orcid =
      author.flatMap(Norm.str(_, "orcid")).flatMap(identifier("orcid", _, Normalization.orcid))
    val authorKey =
      author.flatMap(Norm.str(_, "id")).flatMap(identifier("author", _, Normalization.openAlex))
    val rawInstitutions = Norm.arr(a, "institutions")
    val affiliations =
      Norm.strings(a, "raw_affiliation_strings").map(Norm.nfc).distinct match
        case Nil => rawInstitutions.flatMap(Norm.str(_, "display_name")).map(Norm.nfc).distinct
        case some => some

    val unnamed = Vector.newBuilder[(String, String)]
    val institutionBuilds = rawInstitutions.flatMap { inst =>
      val ror = Norm.str(inst, "ror").flatMap(identifier("ror", _, Normalization.ror))
      val openAlexId =
        Norm.str(inst, "id").flatMap(identifier("institution", _, Normalization.openAlex))
      val anchor = ror
        .flatMap(r => SourceKey.of(SourceType.Ror, r).toOption)
        .orElse(openAlexId.flatMap(i => SourceKey.of(SourceType.OpenAlex, i).toOption))
      (anchor, Norm.str(inst, "display_name")) match
        case (Some(k), Some(label)) =>
          Some(
            Institution(
              SchemaVersions.Institution.current,
              StableIds.institutionId(k),
              k.source,
              k.key,
              label,
              ror,
              Norm.str(inst, "country_code").filter(c => c.length == 2 && c.forall(_.isUpper)),
              ctx.provenance
            ) -> openAlexId
          )
        case (Some(k), None) =>
          // Core's Institution needs a name. The IDs stay, as attributes of the mention.
          problems += Rejects.field(
            RejectReason.MissingName,
            s"authorship $position: institution ${k.key} has no name, so its ID is kept as an attribute"
          )
          unnamed ++= ror.map("openalex-affiliation-ror" -> _)
          unnamed ++= openAlexId.map("openalex-affiliation-id" -> _)
          None
        case _ =>
          problems += Rejects.field(
            RejectReason.MissingKey,
            s"authorship $position has an institution with no usable ID or name"
          )
          None
    }

    for
      mentionId <- StableIds
        .mentionId(key, position)
        .left
        .map(e => Rejects.record(RejectReason.SchemaFailure, s"mention ID: $e"))
      entries <- Norm.sequence(institutionBuilds.flatMap { (inst, openAlexId) =>
        openAlexId.map { i =>
          ExactIdentifierEntry
            .create(
              MatchEntityKind.Institution,
              IdentifierType.OpenAlex,
              i,
              RecordRef.ofInstitution(inst),
              ctx.provenance
            )
            .left
            .map(e =>
              Rejects.record(RejectReason.SchemaFailure, s"identifier: ${e.mkString("; ")}")
            )
        }
      })
    yield Slot(
      AuthorMention(
        SchemaVersions.AuthorMention.current,
        mentionId,
        workId,
        SourceType.OpenAlex,
        key.key,
        position,
        name,
        orcid,
        authorKey,
        affiliations,
        ctx.provenance
      ),
      institutionBuilds.map { (inst, _) =>
        MentionInstitutionRecord(
          SchemaVersions.MentionInstitutionRecord.current,
          mentionId,
          inst.institutionId,
          ctx.provenance
        )
      },
      institutionBuilds.map(_._1),
      entries,
      unnamed.result()
    )
