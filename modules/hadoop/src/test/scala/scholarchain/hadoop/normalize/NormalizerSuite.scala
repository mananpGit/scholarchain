package scholarchain.hadoop.normalize

import munit.FunSuite
import scholarchain.core.ids.{Normalization, SourceKey, StableIds, WorkAnchor}
import scholarchain.core.model.*
import scholarchain.core.wire.Wire
import scholarchain.hadoop.common.*
import scholarchain.hadoop.dblp.{DblpRecordParser, DblpRecordScanner}
import scholarchain.hadoop.testsupport.Fixtures

import java.io.ByteArrayInputStream
import java.nio.charset.StandardCharsets.{ISO_8859_1, UTF_8}
import java.nio.file.{Files, Paths}
import scala.jdk.CollectionConverters.*

class NormalizerSuite extends FunSuite:
  private val parser = new DblpRecordParser

  private def dblp(xml: String): Norm.Result =
    parser.parse(xml, Map.empty).flatMap(DblpNormalizer.normalize(_, Fixtures.context()))

  private def rejected(r: Norm.Result): Option[RejectReason] = r.left.toOption.map(_.reason)

  private def lines(b: NormalizedBundle, output: String): Seq[String] =
    b.primary.collect { case (`output`, j) => j }

  private def works(b: NormalizedBundle): Seq[WorkRecord] =
    lines(b, Outputs.Works).map(j => Wire.decode[WorkRecord](j).toOption.get)

  private def mentions(b: NormalizedBundle): Seq[AuthorMention] =
    lines(b, Outputs.Mentions).map(j => Wire.decode[AuthorMention](j).toOption.get)

  // ---- dblp ------------------------------------------------------------------------------

  /** The synthetic file, whose expectations the dataset engineer wrote in each record. */
  private val syntheticRecords: Map[String, Seq[String]] =
    val bytes =
      Files.readAllBytes(Paths.get("../../datasets/samples/synthetic/dblp-edge-cases.xml"))
    val s = new DblpRecordScanner(new ByteArrayInputStream(bytes), 0L, bytes.length.toLong, 1 << 20)
    Iterator
      .continually(s.next())
      .takeWhile(_.isDefined)
      .flatten
      .map(r => new String(r.bytes, ISO_8859_1))
      .toSeq
      .groupBy(x => """key="([^"]+)"""".r.findFirstMatchIn(x).get.group(1))

  private def synthetic(name: String): Norm.Result = dblp(
    syntheticRecords(s"synthetic/dblp/$name").head
  )

  test("synthetic: a missing title rejects") {
    assertEquals(rejected(synthetic("MissingTitle01")), Some(RejectReason.MissingTitle))
  }

  test("synthetic: a missing year rejects") {
    assertEquals(rejected(synthetic("MissingYear01")), Some(RejectReason.MissingYear))
  }

  test("synthetic: a year outside the configured range rejects") {
    assertEquals(rejected(synthetic("YearOutOfRange01")), Some(RejectReason.YearOutOfRange))
  }

  test("synthetic: an undefined entity rejects that record only") {
    assertEquals(rejected(synthetic("UndefinedEntity01")), Some(RejectReason.UndefinedEntity))
  }

  test("synthetic: an invalid DOI keeps the record without a DOI and reports the field") {
    val b = synthetic("InvalidDoi01").toOption.get
    assertEquals(works(b).head.doi, None)
    assertEquals(b.fieldRejects.map(_.reason), Seq(RejectReason.InvalidIdentifier))
    assertEquals(b.fieldRejects.map(_.scope), Seq(RejectScope.Field))
  }

  test("synthetic: a dx.doi.org link and mixed case normalise, giving the DOI-anchored work ID") {
    val w = works(synthetic("DoiCaseVariant01").toOption.get).head
    assertEquals(w.doi, Some("10.1109/igarss.2003.1295372"))
    val anchored = StableIds.workId(WorkAnchor.doi("10.1109/IGARSS.2003.1295372").toOption.get)
    assertEquals(w.workId.value, anchored.value)
  }

  test("synthetic: NFD names store the NFC spelling") {
    val m = mentions(synthetic("UnicodeNfd01").toOption.get)
    assertEquals(m.map(_.rawName), Seq("Jón Atli Benediktsson", "Matthias Pätzold 0001"))
    assertEquals(
      Normalization.personName(m.head.rawName),
      Normalization.personName("Jon Atli Benediktsson")
    )
  }

  test("synthetic: a bad ORCID check digit drops the identifier and keeps the mention") {
    val b = synthetic("BadOrcidChecksum01").toOption.get
    assertEquals(mentions(b).map(_.orcid), Seq(None))
    assertEquals(b.fieldRejects.map(_.reason), Seq(RejectReason.InvalidIdentifier))
  }

  test("synthetic: two spellings keep one ORCID, and their names stay as written") {
    val a = mentions(synthetic("OrcidAlias01").toOption.get).head
    val b = mentions(synthetic("OrcidAlias02").toOption.get).head
    assertEquals(a.orcid, Some("0000-0002-1825-0097"))
    assertEquals(b.orcid, a.orcid)
    assertNotEquals(a.rawName, b.rawName)
  }

  test("synthetic: duplicate keys share a dedupe key, and the later mdate ranks first") {
    val records = syntheticRecords("synthetic/dblp/DuplicateKey01").map(dblp(_).toOption.get)
    assertEquals(records.map(_.dedupeKey).distinct.size, 1)
    val older = records.find(b => works(b).head.title.contains("Older")).get
    val newer = records.find(b => works(b).head.title.contains("Newer")).get
    assert(newer.dedupeRank < older.dedupeRank, "the shuffle order puts the newest record first")
  }

  test("author position is the zero-based slot, and a repeated author keeps two mentions") {
    val b = dblp(
      """<article key="k/1"><author>Ann Lee</author><author>Bo Wu</author><author>Ann Lee</author>
        |<title>T.</title><year>2020</year></article>""".stripMargin
    ).toOption.get
    assertEquals(mentions(b).map(_.position), Seq(0, 1, 2))
    assertEquals(mentions(b).map(_.mentionId).distinct.size, 3)
    assertEquals(
      mentions(b).map(_.sourceAuthorKey),
      Seq(Some("Ann Lee"), Some("Bo Wu"), Some("Ann Lee"))
    )
  }

  test("a homonym suffix stays in the mention's raw name and source key") {
    val m = mentions(
      dblp(
        """<article key="k/1"><author>Wei Wang 0001</author><title>T.</title><year>2020</year></article>"""
      ).toOption.get
    ).head
    assertEquals(m.rawName, "Wei Wang 0001")
    assertEquals(m.sourceAuthorKey, Some("Wei Wang 0001"))
  }

  test("proceedings become a venue, not a work; www, person, and data are unsupported") {
    val p = dblp(
      """<proceedings key="conf/x/2020"><editor>Ed Itor</editor><title>Proc. X 2020</title><booktitle>X</booktitle><year>2020</year></proceedings>"""
    ).toOption.get
    assertEquals(works(p), Seq.empty)
    assertEquals(p.enrichment.map(_.output), Seq(Outputs.Venues))
    val venue = Wire.decode[Venue](p.enrichment.head.json).toOption.get
    assertEquals(venue.name, "Proc. X 2020")
    assertEquals(venue.acronym, Some("X"))
    Seq("www", "person", "data").foreach { t =>
      assertEquals(
        rejected(dblp(s"""<$t key="k"><title>T.</title><year>2020</year></$t>""")),
        Some(RejectReason.UnsupportedRecordType),
        t
      )
    }
  }

  test("a work's venue points at its crossref parent, and a proceedings record outranks it") {
    val paper = dblp(
      """<inproceedings key="conf/x/P1"><title>T.</title><year>2020</year><booktitle>X</booktitle><crossref>conf/x/2020</crossref></inproceedings>"""
    ).toOption.get
    val proceedings = dblp(
      """<proceedings key="conf/x/2020"><title>Proc. X 2020</title><year>2020</year></proceedings>"""
    ).toOption.get
    val w = works(paper).head
    val venueKey = SourceKey.of(SourceType.Dblp, "conf/x/2020").toOption.get
    assertEquals(w.venueId, Some(StableIds.venueId(venueKey)))
    assert(proceedings.enrichment.head.rank < paper.enrichment.head.rank)
  }

  test("ee identifiers beyond the first DOI and non-identifier links are preserved") {
    val b = dblp(
      """<article key="k/1"><title>T.</title><year>2020</year>
        |<ee>https://doi.org/10.5555/AAA</ee><ee>https://doi.org/10.5555/bbb</ee>
        |<ee>https://arxiv.org/abs/1706.03762v2</ee>
        |<ee>https://example.org/landing</ee><url>db/k/k1.html</url></article>""".stripMargin
    ).toOption.get
    val w = works(b).head
    assertEquals(w.doi, Some("10.5555/aaa"))
    assertEquals(w.arxivId, Some("1706.03762"))
    val extra =
      lines(b, Outputs.Identifiers).map(j => Wire.decode[ExactIdentifierEntry](j).toOption.get)
    assertEquals(
      extra.map(e => e.identifierType -> e.identifierValue),
      Seq(IdentifierType.Doi -> "10.5555/bbb")
    )
    val schemes = lines(b, Outputs.Attributes)
      .map(j => Wire.decode[SourceAttributeRecord](j).toOption.get.scheme)
      .toSet
    assertEquals(schemes, Set("dblp-record-type", "dblp-ee", "dblp-url"))
  }

  test("a Semantic Scholar link in ee is indexed although the dataset is not selected") {
    val b = dblp(
      s"""<article key="k/1"><title>T.</title><year>2020</year><ee>https://www.semanticscholar.org/paper/x/${"a" * 40}</ee></article>"""
    ).toOption.get
    val e =
      lines(b, Outputs.Identifiers).map(j => Wire.decode[ExactIdentifierEntry](j).toOption.get)
    assertEquals(e.map(_.identifierType), Seq(IdentifierType.SemanticScholar))
    assertEquals(e.map(_.identifierValue), Seq("a" * 40))
  }

  test("editors are not mentions, and are kept as attributes") {
    val b = dblp(
      """<book key="k/1"><editor>Ed Itor</editor><title>T.</title><year>2020</year></book>"""
    ).toOption.get
    assertEquals(mentions(b), Seq.empty)
    val values =
      lines(b, Outputs.Attributes).map(j => Wire.decode[SourceAttributeRecord](j).toOption.get)
    assert(values.exists(a => a.scheme == "dblp-editor" && a.value == "Ed Itor"))
  }

  private def attributesOf(b: NormalizedBundle): Seq[SourceAttributeRecord] =
    lines(b, Outputs.Attributes).map(j => Wire.decode[SourceAttributeRecord](j).toOption.get)

  test("attributes name their record through core's nested reference") {
    val b = dblp("""<article key="k/1"><title>T.</title><year>2020</year></article>""").toOption.get
    val w = works(b).head
    assertEquals(attributesOf(b).map(_.record).distinct, Seq(RecordRef.ofWork(w)))
    assertEquals(
      attributesOf(b).map(_.scheme),
      Seq(SourceAttributeRecord.Schemes.DblpRecordType)
    )
  }

  test("an editor's ORCID iD is kept in its normalised form, beside the name") {
    val b = dblp(
      """<book key="k/1"><editor orcid="0000-0002-1825-0097">Ed Itor</editor><editor>No Id</editor><title>T.</title><year>2020</year></book>"""
    ).toOption.get
    val values = attributesOf(b).map(a => a.scheme -> a.value)
    assert(values.contains("dblp-editor" -> "Ed Itor"))
    assert(values.contains("dblp-editor" -> "No Id"))
    assert(values.contains(DblpNormalizer.EditorOrcidScheme -> "0000-0002-1825-0097"))
    assertEquals(b.fieldRejects, Nil)
  }

  test("a bad editor ORCID drops the identifier, keeps the name, and is reported") {
    val b = dblp(
      """<book key="k/1"><editor orcid="0000-0002-1825-0098">Ed Itor</editor><title>T.</title><year>2020</year></book>"""
    ).toOption.get
    val schemes = attributesOf(b).map(_.scheme)
    assert(schemes.contains("dblp-editor"))
    assert(!schemes.contains(DblpNormalizer.EditorOrcidScheme))
    assertEquals(b.fieldRejects.map(_.reason), Seq(RejectReason.InvalidIdentifier))
  }

  test("a proceedings volume keeps its editors and their ORCID iDs, attributed to the venue") {
    val b = dblp(
      """<proceedings key="conf/x/2020"><editor orcid="0000-0002-1825-0097">Ed Itor</editor><title>Proc.</title><year>2020</year></proceedings>"""
    ).toOption.get
    val key = SourceKey.of(SourceType.Dblp, "conf/x/2020").toOption.get
    val attributes = attributesOf(b)
    assertEquals(
      attributes.map(a => a.scheme -> a.value),
      Seq("dblp-editor" -> "Ed Itor", DblpNormalizer.EditorOrcidScheme -> "0000-0002-1825-0097")
    )
    assert(attributes.forall(_.record.recordId.value == StableIds.venueId(key).value))
  }

  test("an attribute that fails its contract costs that value and not the record") {
    val b = OpenCitationsNormalizer
      .normalize(
        """{"oci":"1-2","citing":"doi:10.5555/a omid:br/1 Bad_Scheme!:x","cited":"doi:10.5555/b omid:br/2"}""",
        Fixtures.context("opencitations")
      )
      .toOption
      .get
    assertEquals(lines(b, Outputs.Citations).size, 1)
    assertEquals(
      b.fieldRejects.map(r => r.reason -> r.scope),
      Seq(RejectReason.SchemaFailure -> RejectScope.Field)
    )
    assert(!lines(b, Outputs.Attributes).exists(_.contains("Bad_Scheme")))
  }

  test("embedded provenance states one source record in, one record out, and none rejected") {
    val b = dblp("""<article key="k/1"><title>T.</title><year>2020</year></article>""").toOption.get
    val p = works(b).head.provenance
    assertEquals((p.inputRecordCount, p.outputRecordCount, p.rejectedRecordCount), (1L, 1L, 0L))
    assertEquals(p.outputUris, Seq(Fixtures.OutputUri))
    assertEquals(p.datasetId, "dblp")
  }

  // ---- OpenAlex ----------------------------------------------------------------------------

  private def openalex(line: String): Norm.Result =
    OpenAlexNormalizer.normalize(line, Fixtures.context("openalex"))

  private val syntheticOpenAlex: Vector[String] =
    Files
      .readAllLines(Paths.get("../../datasets/samples/synthetic/openalex-edge-cases.jsonl"), UTF_8)
      .asScala
      .toVector

  test("OpenAlex synthetic: a missing id and a truncated line reject") {
    assertEquals(rejected(openalex(syntheticOpenAlex(4))), Some(RejectReason.MissingKey))
    assertEquals(rejected(openalex(syntheticOpenAlex(5))), Some(RejectReason.MalformedJson))
  }

  test("OpenAlex synthetic: no DOI gives a source-anchored ID; the URL and bare ID key the same") {
    val w = works(openalex(syntheticOpenAlex(0)).toOption.get).head
    assertEquals(w.doi, None)
    assertEquals(w.sourceWorkKey, "W90000000001")
    val key = SourceKey.of(SourceType.OpenAlex, "W90000000001").toOption.get
    assertEquals(w.workId.value, StableIds.workId(WorkAnchor.Source(key)).value)
  }

  test("OpenAlex synthetic: an upper-case DOI URL normalises to the shared DOI-anchored work ID") {
    val w = works(openalex(syntheticOpenAlex(1)).toOption.get).head
    assertEquals(w.doi, Some("10.1109/igarss.2003.1295372"))
    val d = dblp(syntheticRecords("synthetic/dblp/DoiCaseVariant01").head).toOption.get
    assertEquals(w.workId.value, works(d).head.workId.value)
  }

  test(
    "OpenAlex synthetic: a null author ID keeps the raw name, and an unkeyed institution is reported"
  ) {
    val b = openalex(syntheticOpenAlex(2)).toOption.get
    val m = mentions(b).head
    assertEquals(m.rawName, "Bob Example")
    assertEquals(m.sourceAuthorKey, None)
    assertEquals(m.rawAffiliations, Seq("Unaffiliated Research Lab, Nowhere"))
    assertEquals(b.fieldRejects.map(_.reason), Seq(RejectReason.MissingKey))
    assertEquals(b.enrichment.filter(_.output == Outputs.Institutions), Seq.empty)
  }

  test("OpenAlex synthetic: a retraction is kept as an attribute") {
    val b = openalex(syntheticOpenAlex(3)).toOption.get
    val a =
      lines(b, Outputs.Attributes).map(j => Wire.decode[SourceAttributeRecord](j).toOption.get)
    assert(a.exists(x => x.scheme == "openalex-is-retracted" && x.value == "true"))
  }

  private val fullOpenAlexWork =
    """{"id":"https://openalex.org/W1","doi":"https://doi.org/10.5555/ABC","title":"A Title",
      |"publication_year":2020,"type":"article","ids":{"mag":"77"},"is_retracted":false,
      |"referenced_works":["https://openalex.org/W2","https://openalex.org/W2"],
      |"abstract_inverted_index":{"world":[1],"hello":[0]},
      |"primary_location":{"source":{"id":"https://openalex.org/S1","display_name":"J","issn":["1234-5678"]}},
      |"primary_topic":{"id":"https://openalex.org/T1","display_name":"Topic",
      |  "subfield":{"id":"https://openalex.org/subfields/1705","display_name":"Sub"},
      |  "field":{"id":"https://openalex.org/fields/17","display_name":"Field"},
      |  "domain":{"id":"https://openalex.org/domains/3","display_name":"Domain"}},
      |"topics":[],
      |"authorships":[{"author":{"id":"https://openalex.org/A1","display_name":"Ann Lee","orcid":"https://orcid.org/0000-0002-1825-0097"},
      |  "raw_author_name":"A. Lee","raw_affiliation_strings":["Dept X"],
      |  "institutions":[{"id":"https://openalex.org/I1","display_name":"Uni","ror":"https://ror.org/015h0qg34","country_code":"PL"},
      |                  {"id":"https://openalex.org/I2","display_name":"NoRor"}]}]}""".stripMargin
      .replace("\n", "")

  test("OpenAlex keeps source IDs: author, ORCID, venue, topics, institutions, abstract") {
    val b = openalex(fullOpenAlexWork).toOption.get
    val w = works(b).head
    assertEquals(w.doi, Some("10.5555/abc"))
    assertEquals(w.topicIds.size, 1)
    assert(w.abstractTextRef.exists(_.contains(s"/abstracts/#${w.workId.value.drop(5)}")))
    assertEquals(w.citedWorkIds.size, 1, "duplicate references collapse")

    val m = mentions(b).head
    assertEquals(m.rawName, "A. Lee")
    assertEquals(m.sourceAuthorKey, Some("A1"))
    assertEquals(m.orcid, Some("0000-0002-1825-0097"))
    assertEquals(m.rawAffiliations, Seq("Dept X"))

    val abstracts =
      lines(b, Outputs.Abstracts).map(j => Wire.decode[AbstractTextRecord](j).toOption.get)
    assertEquals(abstracts.map(_.text), Seq("hello world"), "words are in position order")

    val topics = b.enrichment
      .filter(_.output == Outputs.Topics)
      .map(e => Wire.decode[Topic](e.json).toOption.get)
    assertEquals(
      topics.map(_.sourceTopicKey).toSet,
      Set("T1", "subfields/1705", "fields/17", "domains/3")
    )
    val leaf = topics.find(_.sourceTopicKey == "T1").get
    val sub = topics.find(_.sourceTopicKey == "subfields/1705").get
    assertEquals(leaf.parentTopicId, Some(sub.topicId))

    val institutions = b.enrichment
      .filter(_.output == Outputs.Institutions)
      .map(e => Wire.decode[Institution](e.json).toOption.get)
    assertEquals(
      institutions.map(i => i.source -> i.sourceInstitutionKey).toSet,
      Set(SourceType.Ror -> "015h0qg34", SourceType.OpenAlex -> "I2")
    )
    val links = lines(b, Outputs.MentionInstitutions).map(j =>
      Wire.decode[MentionInstitutionRecord](j).toOption.get
    )
    assertEquals(links.size, 2)
    val entries =
      lines(b, Outputs.Identifiers).map(j => Wire.decode[ExactIdentifierEntry](j).toOption.get)
    assert(
      entries.exists(e => e.identifierType == IdentifierType.OpenAlex && e.identifierValue == "I1")
    )
  }

  test("OpenAlex: an authorship with no name is reported, and later positions are unchanged") {
    val line =
      """{"id":"https://openalex.org/W1","title":"T","publication_year":2020,"authorships":[
        |{"author":{"id":null,"display_name":null}},{"author":{"display_name":"Bo Wu"}}]}""".stripMargin
        .replace("\n", "")
    val b = openalex(line).toOption.get
    assertEquals(mentions(b).map(_.position), Seq(1))
    assertEquals(b.fieldRejects.map(_.reason), Seq(RejectReason.MissingAuthorName))
  }

  // ---- Crossref ----------------------------------------------------------------------------

  private def crossref(line: String): Norm.Result =
    CrossrefNormalizer.normalize(line, Fixtures.context("crossref"))

  test("Crossref maps DOI, date parts, authors, ORCID, containers, ISSN, and references") {
    val b = crossref(
      """{"DOI":"10.5555/ABC","title":["The Title"],"issued":{"date-parts":[[2019,5]]},"type":"journal-article",
        |"container-title":["Journal"],"short-container-title":["J"],"ISSN":["1234-5678"],
        |"author":[{"given":"Ann","family":"Lee","ORCID":"http://orcid.org/0000-0002-1825-0097","affiliation":[{"name":"Uni"}]},
        |{"name":"A Consortium"}],
        |"reference":[{"key":"r1","DOI":"10.5555/REF"},{"key":"r2"}]}""".stripMargin.replace(
        "\n",
        ""
      )
    ).toOption.get
    val w = works(b).head
    assertEquals(w.sourceWorkKey, "10.5555/abc")
    assertEquals(w.year, Some(2019))
    assertEquals(w.citedWorkIds, Seq(StableIds.workId(WorkAnchor.doi("10.5555/ref").toOption.get)))
    val m = mentions(b)
    assertEquals(m.map(_.rawName), Seq("Ann Lee", "A Consortium"))
    assertEquals(m.head.orcid, Some("0000-0002-1825-0097"))
    assertEquals(m.head.rawAffiliations, Seq("Uni"))
    val venue = b.enrichment
      .find(_.output == Outputs.Venues)
      .map(e => Wire.decode[Venue](e.json).toOption.get)
      .get
    assertEquals(venue.sourceVenueKey, "issn:1234-5678")
    assertEquals(venue.acronym, Some("J"))
  }

  test("Crossref rejections: no DOI and empty title") {
    assertEquals(rejected(crossref("""{"title":["T"]}""")), Some(RejectReason.MissingKey))
    assertEquals(
      rejected(crossref("""{"DOI":"10.5555/a","title":[]}""")),
      Some(RejectReason.MissingTitle)
    )
  }

  test("Crossref: no date parts keeps the work with no year, and counts it") {
    Seq(
      """{"DOI":"10.5555/a","title":["T"],"issued":{"date-parts":[[null]]}}""",
      """{"DOI":"10.5555/a","title":["T"],"issued":null}""",
      """{"DOI":"10.5555/a","title":["T"]}"""
    ).foreach { line =>
      val b = crossref(line).toOption.get
      assertEquals(works(b).map(_.year), Seq(None), line)
      assertEquals(b.fieldRejects, Nil, line)
      assertEquals(b.details, Seq(Norm.WorkWithoutYear), line)
    }
  }

  test("Crossref: published stands in for issued, and a stated year has no count") {
    val b = crossref(
      """{"DOI":"10.5555/a","title":["T"],"issued":{"date-parts":[[null]]},"published":{"date-parts":[[2019]]}}"""
    ).toOption.get
    assertEquals(works(b).map(_.year), Seq(Some(2019)))
    assertEquals(b.details, Nil)
  }

  test("enrichment: a year that is not a number is a field reject, and the work stays") {
    Seq(
      """{"DOI":"10.5555/a","title":["T"],"issued":2020}""",
      """{"DOI":"10.5555/a","title":["T"],"issued":{"date-parts":[["2020"]]}}"""
    ).foreach { line =>
      val b = crossref(line).toOption.get
      assertEquals(works(b).map(_.year), Seq(None), line)
      assertEquals(
        b.fieldRejects.map(r => r.reason -> r.scope),
        Seq(RejectReason.MissingYear -> RejectScope.Field)
      )
    }
    Seq(""""2020"""", "true", "[2020]").foreach { year =>
      val b = OpenAlexNormalizer
        .normalize(
          s"""{"id":"W1","title":"T","publication_year":$year}""",
          Fixtures.context("openalex")
        )
        .toOption
        .get
      assertEquals(works(b).map(_.year), Seq(None), year)
      assertEquals(b.fieldRejects.map(_.reason), Seq(RejectReason.MissingYear), year)
    }
  }

  private def crossrefDates(dates: String): NormalizedBundle =
    crossref(s"""{"DOI":"10.5555/a","title":["T"],$dates}""").toOption.get

  test("Crossref: a malformed date structure is a field reject, and states no date") {
    Seq(
      """"issued":{"date-parts":2020}""",
      """"issued":{"date-parts":[2020]}""",
      """"issued":{"date-parts":"2020"}""",
      """"issued":{}""",
      """"issued":"2020"""",
      """"issued":[2020]"""
    ).foreach { dates =>
      val b = crossrefDates(dates)
      assertEquals(works(b).map(_.year), Seq(None), dates)
      assertEquals(
        b.fieldRejects.map(r => (r.reason, r.scope, r.detail)),
        Seq((RejectReason.MissingYear, RejectScope.Field, "issued: the value is not a date")),
        dates
      )
      assertEquals(b.details, Seq(Norm.WorkWithoutYear), dates)
    }
  }

  test("Crossref: an empty date is no date, with no reject") {
    Seq(
      """"issued":{"date-parts":[]}""",
      """"issued":{"date-parts":[[]]}""",
      """"issued":{"date-parts":[null]}""",
      """"issued":{"date-parts":null}"""
    ).foreach { dates =>
      val b = crossrefDates(dates)
      assertEquals(works(b).map(_.year), Seq(None), dates)
      assertEquals(b.fieldRejects, Nil, dates)
    }
  }

  test("Crossref: a malformed issued falls through to a valid published, and is still reported") {
    Seq(
      """"issued":2020,"published":{"date-parts":[[2019]]}""",
      """"issued":{"date-parts":[2020]},"published":{"date-parts":[[2019]]}"""
    ).foreach { dates =>
      val b = crossrefDates(dates)
      assertEquals(works(b).map(_.year), Seq(Some(2019)), dates)
      assertEquals(b.fieldRejects.map(_.reason), Seq(RejectReason.MissingYear), dates)
      assertEquals(b.details, Nil, dates)
    }
  }

  test("Crossref: both dates malformed are both reported") {
    val b = crossrefDates(""""issued":2020,"published":"x"""")
    assertEquals(works(b).map(_.year), Seq(None))
    assertEquals(
      b.fieldRejects.map(_.detail),
      Seq("issued: the value is not a date", "published: the value is not a date")
    )
  }

  test("Crossref: a valid issued never reads published, so a malformed published is not reported") {
    val b = crossrefDates(""""issued":{"date-parts":[[2020]]},"published":"x"""")
    assertEquals(works(b).map(_.year), Seq(Some(2020)))
    assertEquals(b.fieldRejects, Nil)
  }

  test("Crossref: a published year out of range still rejects the record") {
    assertEquals(
      rejected(
        crossref(
          """{"DOI":"10.5555/a","title":["T"],"issued":2020,"published":{"date-parts":[[3000]]}}"""
        )
      ),
      Some(RejectReason.YearOutOfRange)
    )
  }

  test("Crossref: an ISSN with no container title is a field reject, and stays as an attribute") {
    val b = crossrefDates(""""issued":{"date-parts":[[2020]]},"ISSN":["1234-5678"]""")
    assertEquals(works(b).head.venueId, None)
    assertEquals(b.enrichment.filter(_.output == Outputs.Venues), Nil)
    assertEquals(
      b.fieldRejects.map(r => r.reason -> r.detail),
      Seq(RejectReason.MissingName -> "venue: no container title, kept: 1234-5678")
    )
    assert(attributePairs(b).contains("crossref-venue-id" -> "1234-5678"))
    assert(attributePairs(b).contains("crossref-issn" -> "1234-5678"))
  }

  test("Crossref: a short title with no container title is reported and kept") {
    val b = crossrefDates(""""issued":{"date-parts":[[2020]]},"short-container-title":["J"]""")
    assertEquals(b.fieldRejects.map(_.reason), Seq(RejectReason.MissingName))
    assert(attributePairs(b).contains("crossref-venue-short-name" -> "J"))
  }

  test("Crossref: no venue data at all, or a container title, gives no such reject") {
    val none = crossrefDates(""""issued":{"date-parts":[[2020]]}""")
    assertEquals(none.fieldRejects, Nil)
    val named = crossrefDates(
      """"issued":{"date-parts":[[2020]]},"container-title":["C"],"ISSN":["1234-5678"]"""
    )
    assertEquals(named.fieldRejects, Nil)
    assert(!attributePairs(named).exists(_._1 == "crossref-venue-id"))
    assertEquals(named.enrichment.count(_.output == Outputs.Venues), 1)
  }

  test("enrichment: a stated year outside the range or fractional still rejects the record") {
    Seq("999", "3000", "2020.5").foreach { year =>
      assertEquals(
        rejected(
          OpenAlexNormalizer.normalize(
            s"""{"id":"W1","title":"T","publication_year":$year}""",
            Fixtures.context("openalex")
          )
        ),
        Some(RejectReason.YearOutOfRange),
        year
      )
    }
  }

  test("OpenAlex: no year, or a null year, keeps the work") {
    Seq("""{"id":"W1","title":"T"}""", """{"id":"W1","title":"T","publication_year":null}""")
      .foreach { line =>
        val b = OpenAlexNormalizer.normalize(line, Fixtures.context("openalex")).toOption.get
        assertEquals(works(b).map(_.year), Seq(None), line)
        assertEquals(b.fieldRejects, Nil, line)
        assertEquals(b.details, Seq(Norm.WorkWithoutYear), line)
      }
  }

  // ---- A source value that cannot become its core record ----------------------------------------

  private def attributePairs(b: NormalizedBundle): Seq[(String, String)] =
    lines(b, Outputs.Attributes)
      .map(j => Wire.decode[SourceAttributeRecord](j).toOption.get)
      .map(a => a.scheme -> a.value)

  private def oaWork(extra: String): NormalizedBundle =
    OpenAlexNormalizer
      .normalize(
        s"""{"id":"W1","title":"T","publication_year":2020,$extra}""",
        Fixtures.context("openalex")
      )
      .toOption
      .get

  private def outOf(b: NormalizedBundle, reason: RejectReason): Seq[String] =
    b.fieldRejects.filter(_.reason == reason).map(_.detail)

  private def topicsOf(b: NormalizedBundle): Seq[Topic] =
    b.enrichment
      .filter(_.output == Outputs.Topics)
      .map(e => Wire.decode[Topic](e.json).toOption.get)

  test("a topic with no ID: a field reject, and its name stays as an attribute") {
    val b = oaWork(""""topics":[{"display_name":"Named"}]""")
    assertEquals(topicsOf(b), Nil)
    assertEquals(outOf(b, RejectReason.MissingKey), Seq("topic leaf: no ID, name: Named"))
    assert(attributePairs(b).contains("openalex-topic-name" -> "Named"))
  }

  test("a topic with no name: a field reject, and its ID stays as an attribute") {
    val b = oaWork(""""topics":[{"id":"https://openalex.org/T1"}]""")
    assertEquals(topicsOf(b), Nil)
    assertEquals(works(b).head.topicIds, Nil)
    assertEquals(
      outOf(b, RejectReason.MissingName),
      Seq("topic leaf: no name, ID: https://openalex.org/T1")
    )
    assert(attributePairs(b).contains("openalex-topic-id" -> "https://openalex.org/T1"))
  }

  test("a topic with neither ID nor name is reported") {
    val b = oaWork(""""topics":[{"score":0.5}]""")
    assertEquals(outOf(b, RejectReason.MissingKey), Seq("topic leaf: no ID and no name"))
  }

  test("dropped hierarchy levels are reported, and a topic left with no parent says none") {
    val b = oaWork(
      """"primary_topic":{"id":"T3","display_name":"Leaf",
        |"domain":{"display_name":"DomainNoId"},
        |"field":{"id":"https://openalex.org/fields/17"},
        |"subfield":{"id":"https://openalex.org/subfields/1705","display_name":"Sub"}}""".stripMargin
        .replace("\n", "")
    )
    val topics = topicsOf(b)
    assertEquals(topics.map(_.sourceTopicKey).toSet, Set("subfields/1705", "T3"))
    assertEquals(topics.find(_.sourceTopicKey == "subfields/1705").get.parentTopicId, None)
    assertEquals(
      topics.find(_.sourceTopicKey == "T3").get.parentTopicId,
      Some(topics.find(_.sourceTopicKey == "subfields/1705").get.topicId)
    )
    assertEquals(outOf(b, RejectReason.MissingKey), Seq("topic domain: no ID, name: DomainNoId"))
    assertEquals(
      outOf(b, RejectReason.MissingName),
      Seq("topic field: no name, ID: https://openalex.org/fields/17")
    )
    assert(attributePairs(b).contains("openalex-topic-name" -> "DomainNoId"))
    assert(attributePairs(b).contains("openalex-topic-id" -> "https://openalex.org/fields/17"))
  }

  test("an absent hierarchy level is no reject, because the source says nothing about it") {
    val b = oaWork(""""primary_topic":{"id":"T3","display_name":"Leaf"}""")
    assertEquals(b.fieldRejects, Nil)
    assertEquals(topicsOf(b).map(_.sourceTopicKey), Seq("T3"))
  }

  test("R19 two different refused topic IDs give two rejects, and one listed twice gives one") {
    val two = oaWork(
      """"topics":[{"id":"bad1","display_name":"A"},{"id":"bad2","display_name":"B"}]"""
    )
    assertEquals(two.fieldRejects.map(_.reason), Seq.fill(2)(RejectReason.InvalidIdentifier))
    val bad = """{"id":"bad1","display_name":"A"}"""
    val repeat = oaWork(s""""topics":[$bad],"primary_topic":$bad""")
    assertEquals(repeat.fieldRejects.map(_.reason), Seq(RejectReason.InvalidIdentifier))
  }

  test("a venue with no ID or no name: a field reject, and what it has stays as an attribute") {
    val noId = oaWork(
      """"primary_location":{"source":{"display_name":"VenueNoId","issn_l":"1111-1111"}}"""
    )
    assertEquals(works(noId).head.venueId, None)
    assertEquals(outOf(noId, RejectReason.MissingKey), Seq("venue: no ID, name: VenueNoId"))
    assert(attributePairs(noId).contains("openalex-venue-name" -> "VenueNoId"))
    assert(attributePairs(noId).contains("openalex-issn-l" -> "1111-1111"))
    val noName = oaWork(
      """"primary_location":{"source":{"id":"https://openalex.org/S4"}}"""
    )
    assertEquals(works(noName).head.venueId, None)
    assertEquals(
      outOf(noName, RejectReason.MissingName),
      Seq("venue: no name, ID: https://openalex.org/S4")
    )
    assert(attributePairs(noName).contains("openalex-venue-id" -> "https://openalex.org/S4"))
    val neither = oaWork(""""primary_location":{"source":{"issn_l":"2222-2222"}}""")
    assertEquals(outOf(neither, RejectReason.MissingKey), Seq("venue: no ID and no name"))
  }

  test("a Crossref institution with no name keeps its ROR ID on the mention, with a field reject") {
    val b = crossref(
      """{"DOI":"10.5555/a","title":["T"],"issued":{"date-parts":[[2020]]},"author":[{"family":"NoName","affiliation":[{"id":[{"id":"https://ror.org/03yrm5c26","id-type":"ROR"}]}]}]}"""
    ).toOption.get
    assertEquals(b.enrichment.filter(_.output == Outputs.Institutions), Nil)
    assertEquals(lines(b, Outputs.MentionInstitutions), Nil)
    assertEquals(
      outOf(b, RejectReason.MissingName),
      Seq("author 0: institution 03yrm5c26 has no name, so its ID is kept as an attribute")
    )
    val attribute = lines(b, Outputs.Attributes)
      .map(j => Wire.decode[SourceAttributeRecord](j).toOption.get)
      .find(_.scheme == "crossref-affiliation-ror")
      .get
    assertEquals(attribute.value, "03yrm5c26")
    assertEquals(attribute.record.recordId.value, mentions(b).head.mentionId.value)
  }

  test("an OpenAlex institution with no name keeps its IDs on the mention, with a field reject") {
    val b = oaWork(
      """"authorships":[{"author":{"display_name":"A B"},"institutions":[{"id":"https://openalex.org/I1","ror":"https://ror.org/03yrm5c26"}]}]"""
    )
    assertEquals(b.enrichment.filter(_.output == Outputs.Institutions), Nil)
    assertEquals(outOf(b, RejectReason.MissingName).size, 1)
    assert(attributePairs(b).contains("openalex-affiliation-ror" -> "03yrm5c26"))
    assert(attributePairs(b).contains("openalex-affiliation-id" -> "I1"))
  }

  test("Crossref ignores an abstract, whose license excludes it") {
    val b = crossref(
      """{"DOI":"10.5555/a","title":["T"],"issued":{"date-parts":[[2019]]},"abstract":"secret"}"""
    ).toOption.get
    assertEquals(works(b).head.abstractTextRef, None)
    assert(b.primary.forall((_, j) => !j.contains("secret")))
  }

  // ---- OpenCitations -----------------------------------------------------------------------

  private def opencitations(line: String): Norm.Result =
    OpenCitationsNormalizer.normalize(line, Fixtures.context("opencitations"))

  test("OpenCitations gives a CITES edge between DOI-anchored works, whatever the token order") {
    val a = opencitations(
      """{"oci":"1-2","citing":"omid:br/1 doi:10.5555/A openalex:W1","cited":"doi:10.5555/B omid:br/2","creation":"2010","timespan":"P2Y","journal_sc":"no","author_sc":"yes"}"""
    ).toOption.get
    val b = opencitations(
      """{"oci":"1-2","citing":"openalex:W1 doi:10.5555/a omid:br/1","cited":"omid:br/2 doi:10.5555/b","creation":"2010","timespan":"P2Y","journal_sc":"no","author_sc":"yes"}"""
    ).toOption.get
    val edge = Wire.decode[GraphEdge](lines(a, Outputs.Citations).head).toOption.get
    assertEquals(edge.edgeType, EdgeType.Cites)
    assertEquals(
      edge.fromId.value,
      StableIds.workId(WorkAnchor.doi("10.5555/a").toOption.get).value
    )
    assertEquals(edge.toId.value, StableIds.workId(WorkAnchor.doi("10.5555/b").toOption.get).value)
    assertEquals(edge.properties("oci"), "1-2")
    assertEquals(lines(b, Outputs.Citations), lines(a, Outputs.Citations))
    val entries =
      lines(a, Outputs.Identifiers).map(j => Wire.decode[ExactIdentifierEntry](j).toOption.get)
    assertEquals(entries.map(_.identifierValue).toSet, Set("10.5555/a", "10.5555/b", "W1"))
    assert(entries.forall(_.record.source == SourceType.OpenCitations))
  }

  test("OpenCitations: a side with two DOIs anchors on the smallest and indexes both") {
    val b = opencitations(
      """{"oci":"1-2","citing":"doi:10.5555/z doi:10.5555/c omid:br/1","cited":"doi:10.5555/b omid:br/2"}"""
    ).toOption.get
    val edge = Wire.decode[GraphEdge](lines(b, Outputs.Citations).head).toOption.get
    assertEquals(
      edge.fromId.value,
      StableIds.workId(WorkAnchor.doi("10.5555/c").toOption.get).value
    )
    val values = lines(b, Outputs.Identifiers).map(j =>
      Wire.decode[ExactIdentifierEntry](j).toOption.get.identifierValue
    )
    assert(values.contains("10.5555/z"))
  }

  test("OpenCitations rejections: no oci, a side without a PID, and a self-citation") {
    assertEquals(
      rejected(opencitations("""{"citing":"doi:10.5555/a","cited":"doi:10.5555/b"}""")),
      Some(RejectReason.MissingKey)
    )
    assertEquals(
      rejected(opencitations("""{"oci":"1-2","citing":"isbn:1","cited":"doi:10.5555/b"}""")),
      Some(RejectReason.MissingKey)
    )
    assertEquals(
      rejected(
        opencitations(
          """{"oci":"1-2","citing":"doi:10.5555/a omid:br/1","cited":"doi:10.5555/A omid:br/2"}"""
        )
      ),
      Some(RejectReason.SelfCitation)
    )
  }

  // ---- ROR ---------------------------------------------------------------------------------

  private def ror(line: String): Norm.Result =
    RorNormalizer.normalize(line, Fixtures.context("ror"))

  test("ROR uses the ror_display name, the ROR anchor, and keeps other IDs as attributes") {
    val b = ror(
      """{"id":"https://ror.org/000917t60","names":[{"value":"UASLP","types":["acronym"]},{"value":"Autonomous University","types":["ror_display","label"]}],
        |"status":"active","locations":[{"geonames_details":{"country_code":"MX"}}],
        |"external_ids":[{"type":"grid","all":["grid.412862.b"]},{"type":"wikidata","all":["Q7894242"]}]}""".stripMargin
        .replace("\n", "")
    ).toOption.get
    val i = Wire.decode[Institution](lines(b, Outputs.Institutions).head).toOption.get
    assertEquals(i.name, "Autonomous University")
    assertEquals(i.rorId, Some("000917t60"))
    assertEquals(i.source, SourceType.Ror)
    assertEquals(i.countryCode, Some("MX"))
    val a =
      lines(b, Outputs.Attributes).map(j => Wire.decode[SourceAttributeRecord](j).toOption.get)
    assert(a.exists(x => x.scheme == "ror-grid" && x.value == "grid.412862.b"))
    assert(a.exists(x => x.scheme == "ror-wikidata" && x.value == "Q7894242"))
    assert(a.exists(x => x.scheme == "ror-other-name" && x.value == "UASLP"))
  }

  test("ROR rejections: a bad ID and no display name") {
    assertEquals(rejected(ror("""{"id":"nope","names":[]}""")), Some(RejectReason.MissingKey))
    assertEquals(
      rejected(
        ror("""{"id":"https://ror.org/000917t60","names":[{"value":"X","types":["alias"]}]}""")
      ),
      Some(RejectReason.MissingTitle)
    )
  }

  // ---- Every real sample line ------------------------------------------------------------

  private def sampleLines(path: String): Vector[String] =
    Files.readAllLines(Paths.get("../../datasets/samples").resolve(path), UTF_8).asScala.toVector

  /** Every real sample line normalises, except for the ones named here: their source says so. */
  private def normalizeSample(
      path: String,
      normalize: (String, NormalizeContext) => Norm.Result,
      dataset: String
  ): Map[RejectReason, Int] =
    sampleLines(path)
      .map(normalize(_, Fixtures.context(dataset)))
      .collect { case Left(r) => r.reason }
      .groupMapReduce(identity)(_ => 1)(_ + _)

  test("every real OpenAlex and ROR sample line normalises and validates") {
    assertEquals(
      normalizeSample(
        "openalex/openalex-works-sample.jsonl",
        OpenAlexNormalizer.normalize,
        "openalex"
      ),
      Map.empty
    )
    assertEquals(
      normalizeSample("ror/ror-organizations-sample.jsonl", RorNormalizer.normalize, "ror"),
      Map.empty
    )
  }

  test("real Crossref rows: the two whose date-parts are [[null]] are kept with no year") {
    val path = "crossref/crossref-works-sample.jsonl"
    assertEquals(normalizeSample(path, CrossrefNormalizer.normalize, "crossref"), Map.empty)
    val noYear = sampleLines(path).filter { line =>
      works(
        CrossrefNormalizer.normalize(line, Fixtures.context("crossref")).toOption.get
      ).head.year.isEmpty
    }
    assertEquals(noYear.size, 2)
    assert(noYear.forall(_.contains("\"issued\":{\"date-parts\":[[null]]}")))
  }

  test("real OpenCitations rows: the one citing itself is refused") {
    val path = "opencitations/opencitations-references-sample.jsonl"
    assertEquals(
      normalizeSample(path, OpenCitationsNormalizer.normalize, "opencitations"),
      Map(RejectReason.SelfCitation -> 1)
    )
  }

  test("mdate ranks: later first, and a missing mdate last") {
    assert(
      DblpNormalizer.mdateRank(Some("2026-10-27")) < DblpNormalizer.mdateRank(Some("2026-10-01"))
    )
    assert(DblpNormalizer.mdateRank(Some("2026-10-01")) < DblpNormalizer.mdateRank(None))
  }

  test("bundle payloads round trip the raw record, offset, source, and lines") {
    val encoded = BundlePayload.encode(
      "file:///a",
      12L,
      "raw\n\twith \"breaks\"",
      Seq("works" -> """{"a":1}""")
    )
    val d = BundlePayload.decode(encoded)
    assertEquals(d.sourceUri, "file:///a")
    assertEquals(d.offset, 12L)
    assertEquals(d.raw, "raw\n\twith \"breaks\"")
    assertEquals(d.primary, Seq("works" -> """{"a":1}"""))
  }
