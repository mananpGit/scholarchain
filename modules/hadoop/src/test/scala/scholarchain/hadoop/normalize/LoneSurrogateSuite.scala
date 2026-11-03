package scholarchain.hadoop.normalize

import munit.FunSuite
import scholarchain.core.ids.Normalization
import scholarchain.core.model.*
import scholarchain.core.wire.Wire
import scholarchain.hadoop.common.*
import scholarchain.hadoop.dblp.{DblpPerson, DblpRecord, DblpRecordParser}
import scholarchain.hadoop.testsupport.Fixtures

import java.nio.charset.StandardCharsets.UTF_8

/** How a value core's `sourceKey` refuses travels through each normalizer. A lone surrogate is
  * stopped before any key is built, because source text cannot hold one past parsing. Every other
  * refused key must still leave a visible reject.
  */
class LoneSurrogateSuite extends FunSuite:
  private val parser = new DblpRecordParser
  private val Lone = "\\ud83d"

  private def openalex(line: String) =
    OpenAlexNormalizer.normalize(line, Fixtures.context("openalex"))
  private def crossref(line: String) =
    CrossrefNormalizer.normalize(line, Fixtures.context("crossref"))
  private def opencitations(line: String) =
    OpenCitationsNormalizer.normalize(line, Fixtures.context("opencitations"))
  private def dblpXml(xml: String) =
    parser.parse(xml, Map.empty).flatMap(DblpNormalizer.normalize(_, Fixtures.context()))

  private def reason(r: Norm.Result): Option[RejectReason] = r.left.toOption.map(_.reason)

  private def venues(b: NormalizedBundle): Seq[Venue] =
    b.enrichment
      .filter(_.output == Outputs.Venues)
      .map(e => Wire.decode[Venue](e.json).toOption.get)

  private def topics(b: NormalizedBundle): Seq[Topic] =
    b.enrichment
      .filter(_.output == Outputs.Topics)
      .map(e => Wire.decode[Topic](e.json).toOption.get)

  private def workOf(b: NormalizedBundle): WorkRecord =
    b.primary.collectFirst { case (Outputs.Works, j) =>
      Wire.decode[WorkRecord](j).toOption.get
    }.get

  // ---- Reachability: source text never carries one past parsing --------------------------------

  test("core refuses the key, which is what the rest of this suite relies on") {
    assert(Normalization.sourceKey("a\ud83d").isLeft)
    assert(Normalization.sourceKey("a😀").isRight)
  }

  test("OpenAlex: a lone surrogate in any key position rejects the line as malformed-json") {
    val lines = Seq(
      s"""{"id":"W1$Lone","title":"T","publication_year":2020}""",
      s"""{"id":"W1","title":"T","publication_year":2020,"primary_topic":{"id":"https://openalex.org/T1","display_name":"Topic","domain":{"id":"https://openalex.org/domains/3$Lone","display_name":"D"}}}""",
      s"""{"id":"W1","title":"T","publication_year":2020,"primary_location":{"source":{"id":"https://openalex.org/S1$Lone","display_name":"J"}}}"""
    )
    lines.foreach(l => assertEquals(reason(openalex(l)), Some(RejectReason.MalformedJson), l))
  }

  test("Crossref: a lone surrogate in the DOI or a venue key rejects the line as malformed-json") {
    val lines = Seq(
      s"""{"DOI":"10.5555/a$Lone","title":["T"],"issued":{"date-parts":[[2020]]}}""",
      s"""{"DOI":"10.5555/a","title":["T"],"issued":{"date-parts":[[2020]]},"container-title":["J$Lone"]}""",
      s"""{"DOI":"10.5555/a","title":["T"],"issued":{"date-parts":[[2020]]},"container-title":["J"],"ISSN":["1234$Lone"]}"""
    )
    lines.foreach(l => assertEquals(reason(crossref(l)), Some(RejectReason.MalformedJson), l))
  }

  test("OpenCitations: a lone surrogate in the oci or a PID rejects the line as malformed-json") {
    val lines = Seq(
      s"""{"oci":"1-2$Lone","citing":"doi:10.5555/a","cited":"doi:10.5555/b"}""",
      s"""{"oci":"1-2","citing":"omid:br/1$Lone","cited":"doi:10.5555/b"}"""
    )
    lines.foreach(l => assertEquals(reason(opencitations(l)), Some(RejectReason.MalformedJson), l))
  }

  test("an escaped backslash is not a surrogate, so that line is not refused for holding one") {
    val r = openalex("""{"id":"W1","title":"Path \\ud83d","publication_year":2020}""")
    assertEquals(reason(r), None)
    assertEquals(workOf(r.toOption.get).title, "Path \\ud83d")
  }

  test("dblp: a surrogate character reference is malformed-xml, in a key, a name, or a title") {
    Seq("&#xD83D;", "&#55357;", "&#xDE00;", "&#xD83D;&#xDE00;").foreach { ref =>
      val docs = Seq(
        s"""<article key="a$ref"><title>T.</title><year>2020</year></article>""",
        s"""<article key="a"><author>A$ref</author><title>T.</title><year>2020</year></article>""",
        s"""<article key="a"><title>T$ref.</title><year>2020</year></article>""",
        s"""<article key="a"><title>T.</title><year>2020</year><booktitle>B$ref</booktitle></article>"""
      )
      docs.foreach(d => assertEquals(reason(dblpXml(d)), Some(RejectReason.MalformedXml), d))
    }
  }

  test("dblp: a declared entity cannot smuggle a surrogate reference through the parser") {
    val r = parser.parse(
      """<article key="a"><author>A&x;</author><title>T.</title><year>2020</year></article>""",
      Map("x" -> "&#xD83D;")
    )
    assertEquals(r.left.toOption.map(_.reason), Some(RejectReason.MalformedXml))
  }

  // A JDK fact, kept as the premise the rest of this suite rests on. No change in this repository can
  // fail it. RobustnessSuite's "encoded surrogate bytes" tests send the same bytes through the jobs.
  test(
    "JDK fact: decoding bytes cannot make one, as an encoded surrogate decodes to replacements"
  ) {
    val decoded =
      new String(Array(0xed, 0xa0, 0xbd).map(_.toByte), UTF_8)
    assert(decoded.nonEmpty)
    assert(decoded.forall(c => !Character.isSurrogate(c)), decoded)
  }

  // ---- The new Left, reached directly with a crafted record ---------------------------------------

  private def record(
      key: String = "k/1",
      author: String = "Ann Lee",
      booktitle: Option[String] = None
  ) =
    DblpRecord(
      "article",
      Some(key),
      None,
      None,
      Some("T."),
      Seq(DblpPerson(author, None)),
      Nil,
      Some("2020"),
      booktitle,
      None,
      None,
      None,
      None,
      Nil,
      Nil
    )

  test("dblp normalizer: a refused record key rejects the record as missing-key") {
    val r = DblpNormalizer.normalize(record(key = "k\ud83d"), Fixtures.context())
    assertEquals(reason(r), Some(RejectReason.MissingKey))
  }

  test("dblp normalizer: a refused author name keeps the slot with a field reject") {
    val b = DblpNormalizer.normalize(record(author = "Ann\ud83d"), Fixtures.context()).toOption.get
    assertEquals(b.fieldRejects.map(_.reason), Seq(RejectReason.InvalidIdentifier))
    assertEquals(b.fieldRejects.map(_.scope), Seq(RejectScope.Field))
    val mention = b.primary.collectFirst { case (Outputs.Mentions, j) =>
      Wire.decode[AuthorMention](j).toOption.get
    }.get
    assertEquals(mention.sourceAuthorKey, None)
  }

  test("dblp normalizer: a refused venue key costs the venue with a field reject") {
    val b = DblpNormalizer
      .normalize(record(booktitle = Some("B\ud83d")), Fixtures.context())
      .toOption
      .get
    assertEquals(venues(b), Nil)
    assertEquals(workOf(b).venueId, None)
    assertEquals(b.fieldRejects.map(_.reason), Seq(RejectReason.InvalidIdentifier))
  }

  // ---- Any other refused key: the same branch, reachable from source text -----------------------

  private val TooLong = "x" * 1100

  test("dblp: an oversized venue key costs the venue with a field reject, not silently") {
    val b = dblpXml(
      s"""<inproceedings key="a"><title>T.</title><year>2020</year><booktitle>$TooLong</booktitle></inproceedings>"""
    ).toOption.get
    assertEquals(venues(b), Nil)
    assertEquals(workOf(b).venueId, None)
    assertEquals(b.fieldRejects.map(_.reason), Seq(RejectReason.InvalidIdentifier))
    assertEquals(b.fieldRejects.map(_.scope), Seq(RejectScope.Field))
  }

  test("Crossref: an oversized container title costs the venue with a field reject") {
    val b = crossref(
      s"""{"DOI":"10.5555/a","title":["T"],"issued":{"date-parts":[[2020]]},"container-title":["$TooLong"]}"""
    ).toOption.get
    assertEquals(venues(b), Nil)
    assertEquals(workOf(b).venueId, None)
    assertEquals(b.fieldRejects.map(_.reason), Seq(RejectReason.InvalidIdentifier))
  }

  test("Crossref: a control character in an ISSN costs the venue with a field reject") {
    val b = crossref(
      """{"DOI":"10.5555/a","title":["T"],"issued":{"date-parts":[[2020]]},"container-title":["J"],"ISSN":["12\u000134"]}"""
    ).toOption.get
    assertEquals(venues(b), Nil)
    assert(b.fieldRejects.exists(_.reason == RejectReason.InvalidIdentifier))
  }

  private def topicLine(topic: String, topicsField: String = "[]") =
    s"""{"id":"W1","title":"T","publication_year":2020,"primary_topic":$topic,"topics":$topicsField}"""

  test("OpenAlex: a refused hierarchy key costs that level with a field reject") {
    val topic =
      s"""{"id":"https://openalex.org/T1","display_name":"Leaf","domain":{"id":"https://openalex.org/domains/$TooLong","display_name":"D"}}"""
    val b = openalex(topicLine(topic)).toOption.get
    assertEquals(topics(b).map(_.sourceTopicKey), Seq("T1"))
    assertEquals(b.fieldRejects.map(_.reason), Seq(RejectReason.InvalidIdentifier))
  }

  test("OpenAlex: a refused topic ID costs the topic with a field reject") {
    val topic = """{"id":"https://openalex.org/fields/17","display_name":"Leaf"}"""
    val b = openalex(topicLine(topic)).toOption.get
    assertEquals(topics(b), Nil)
    assertEquals(workOf(b).topicIds, Nil)
    assertEquals(b.fieldRejects.map(_.reason), Seq(RejectReason.InvalidIdentifier))
  }

  test("OpenAlex: one bad topic listed twice reports once") {
    val topic = """{"id":"https://openalex.org/fields/17","display_name":"Leaf"}"""
    val b = openalex(topicLine(topic, s"[$topic]")).toOption.get
    assertEquals(b.fieldRejects.map(_.reason), Seq(RejectReason.InvalidIdentifier))
  }

  test("OpenCitations: a refused oci or OMID rejects the whole row as missing-key") {
    val lines = Seq(
      s"""{"oci":"$TooLong","citing":"doi:10.5555/a","cited":"doi:10.5555/b"}""",
      s"""{"oci":"1-2","citing":"omid:$TooLong","cited":"doi:10.5555/b"}""",
      s"""{"oci":"1-2","citing":"doi:10.5555/a omid:$TooLong","cited":"doi:10.5555/b"}"""
    )
    lines.foreach(l => assertEquals(reason(opencitations(l)), Some(RejectReason.MissingKey), l))
  }
