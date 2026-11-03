package scholarchain.tests.hadoop

import scholarchain.core.model.*
import scholarchain.hadoop.common.*
import scholarchain.hadoop.pipeline.JobResult

import java.nio.charset.StandardCharsets.UTF_8

/** Missing fields and wrong JSON types in each source, table-driven: every line has one expected
  * outcome, so no line can be lost and no reason can change unnoticed.
  */
class MissingFieldSuite extends AdversarialSuite:
  /** One input line. `reason` is the expected record-level reject, or `None` when it is kept. A case
    * with `yearless` set names the work kept with `year = None`, under the human's ruling that an
    * enrichment source keeps a work with no year, and `fieldReason` is the field reject it must have
    * when the source gave a year of the wrong type.
    */
  private final case class Case(
      name: String,
      line: String,
      reason: Option[String],
      yearless: Option[String] = None,
      fieldReason: Option[String] = None
  )

  private def kept(name: String, line: String): Case = Case(name, line, None)
  private def refused(name: String, reason: String, line: String): Case =
    Case(name, line, Some(reason))

  /** Kept with no year, and nothing reported: the source simply has no year. */
  private def noYear(name: String, key: String, line: String): Case =
    Case(name, line, None, Some(key))

  /** Kept with no year, and a field reject: the source's year has the wrong type. */
  private def badYear(name: String, key: String, line: String): Case =
    Case(name, line, None, Some(key), Some("missing-year"))

  /** Runs a dataset through the whole chain, then checks every line's outcome. */
  private def runTable(
      name: String,
      dataset: String,
      cases: Seq[Case],
      acceptedKeys: JobResult => Int
  ): Chain =
    val base = fresh(name)
    val input = write(base, "in.jsonl", cases.map(_.line).mkString("\n") + "\n", UTF_8)
    val c = chain(base, Map(dataset -> Seq(input)))
    assertInvariants(c.results)
    val j02 = c("J02-SourceNormalize", dataset)
    assertEquals(Out.scholar(j02, Counters.Input), cases.size.toLong, "every line was read")
    val recordRejects = Out.rejects(j02).filter(_.scope == "record")
    val byRaw = recordRejects.groupMap(_.raw)(_.reason)
    cases.foreach { k =>
      assertEquals(byRaw.get(k.line).map(_.toList), k.reason.map(List(_)), k.name)
    }
    val fieldRejects = Out.rejects(j02).filter(_.scope == "field").groupMap(_.raw)(_.reason)
    val years = Out.works(j02).map(w => w.sourceWorkKey -> w.year).toMap
    cases.filter(_.yearless.isDefined).foreach { k =>
      assertEquals(years.get(k.yearless.get), Some(None), s"${k.name}: kept, with year = None")
      assertEquals(
        fieldRejects.getOrElse(k.line, Vector.empty).toList,
        k.fieldReason.toList,
        s"${k.name}: field rejects"
      )
    }
    val expectedKept = cases.count(_.reason.isEmpty)
    assertEquals(Out.scholar(j02, Counters.Accepted), expectedKept.toLong, "accepted count")
    assertEquals(acceptedKeys(j02), expectedKept, "kept records in the output")
    c

  // ---- OpenAlex -------------------------------------------------------------------------------

  private def oa(fields: String*): String = fields.mkString("{", ",", "}")
  private val T = """"title":"T""""
  private val Y = """"publication_year":2020"""
  private def id(n: Int) = s""""id":"https://openalex.org/W$n""""

  private val openAlexCases: Seq[Case] = Seq(
    refused("no id", "missing-key", oa(T, Y)),
    refused("null id", "missing-key", oa(""""id":null""", T, Y)),
    refused("number id", "missing-key", oa(""""id":123""", T, Y)),
    refused("array id", "missing-key", oa(""""id":["W1"]""", T, Y)),
    refused("object id", "missing-key", oa(""""id":{"a":1}""", T, Y)),
    refused("empty id", "missing-key", oa(""""id":"   """", T, Y)),
    refused("hierarchy id", "missing-key", oa(""""id":"https://openalex.org/fields/17"""", T, Y)),
    refused("no title", "missing-title", oa(id(1), Y)),
    refused("null title", "missing-title", oa(id(2), """"title":null""", Y)),
    refused("number title", "missing-title", oa(id(3), """"title":7""", Y)),
    refused("array title", "missing-title", oa(id(4), """"title":["T"]""", Y)),
    refused("blank title", "missing-title", oa(id(5), """"title":"  """", Y)),
    refused("punctuation title", "invalid-title", oa(id(6), """"title":"?!."""", Y)),
    kept("null title with display_name", oa(id(7), """"title":null,"display_name":"D"""", Y)),
    noYear("no year", "W8", oa(id(8), T)),
    noYear("null year", "W9", oa(id(9), T, """"publication_year":null""")),
    badYear("string year", "W10", oa(id(10), T, """"publication_year":"2020"""")),
    badYear("boolean year", "W11", oa(id(11), T, """"publication_year":true""")),
    badYear("array year", "W12", oa(id(12), T, """"publication_year":[2020]""")),
    refused("year zero", "year-out-of-range", oa(id(13), T, """"publication_year":0""")),
    refused("negative year", "year-out-of-range", oa(id(14), T, """"publication_year":-5""")),
    refused("huge year", "year-out-of-range", oa(id(15), T, """"publication_year":1e300""")),
    kept("no authorships", oa(id(20), T, Y)),
    kept("null authorships", oa(id(21), T, Y, """"authorships":null""")),
    kept("empty authorships", oa(id(22), T, Y, """"authorships":[]""")),
    kept("string authorships", oa(id(23), T, Y, """"authorships":"x"""")),
    kept("object authorships", oa(id(24), T, Y, """"authorships":{"a":1}""")),
    kept("junk slots", oa(id(25), T, Y, """"authorships":[1,"x",null,[],{}]""")),
    kept("string author", oa(id(26), T, Y, """"authorships":[{"author":"A"}]""")),
    kept("number name", oa(id(27), T, Y, """"authorships":[{"author":{"display_name":1}}]""")),
    kept("string ids", oa(id(28), T, Y, """"ids":"x"""")),
    kept("string location", oa(id(29), T, Y, """"primary_location":"x"""")),
    kept("number source", oa(id(30), T, Y, """"primary_location":{"source":5}""")),
    kept("string topics", oa(id(31), T, Y, """"topics":"x"""")),
    kept("junk topics", oa(id(32), T, Y, """"topics":[1,null,{"id":5,"display_name":[]}]""")),
    kept("junk references", oa(id(33), T, Y, """"referenced_works":[1,null,{},"bad"]""")),
    kept("string abstract", oa(id(34), T, Y, """"abstract_inverted_index":"x"""")),
    kept(
      "junk abstract",
      oa(id(35), T, Y, """"abstract_inverted_index":{"a":"x","b":[null,"y"]}""")
    ),
    kept("number doi", oa(id(36), T, Y, """"doi":7""")),
    kept("bad doi", oa(id(37), T, Y, """"doi":"not-a-doi"""")),
    kept(
      "junk institutions",
      oa(
        id(38),
        T,
        Y,
        """"authorships":[{"author":{"display_name":"A B"},"institutions":[1,{},{"id":5}]}]"""
      )
    ),
    refused("top-level array", "malformed-json", "[1,2]"),
    refused("top-level null", "malformed-json", "null"),
    refused("top-level number", "malformed-json", "7"),
    refused("top-level string", "malformed-json", "\"x\""),
    refused("empty object", "missing-key", "{}"),
    refused("blank line", "malformed-json", ""),
    refused("truncated", "malformed-json", """{"id":"https://openalex.org/W99","title":"Half"""),
    refused("byte-order mark", "malformed-json", "﻿" + oa(id(98), T, Y))
  )

  test("missing fields: OpenAlex: every missing ID, title, year, list, and wrong type by line") {
    val c = runTable("openalex", "openalex", openAlexCases, r => Out.works(r).size)
    val j02 = c("J02-SourceNormalize")
    val empties = Out.decoded[MentionTeamRecord](c("J07-PublicationTeam"), Outputs.Teams)
    assert(empties.exists(_.teamSize == 0), "a work with no authors keeps its empty team")
    assertEquals(
      Out.reasonCount(j02, "missing-author-name"),
      7L,
      "five junk slots, a string author, and a number name"
    )
    assertEquals(Out.reasonCount(j02, "invalid-identifier"), 2L, "a bad reference and a bad DOI")
  }

  test("missing fields: OpenAlex: a work with no usable author still has an empty team, no pairs") {
    val base = fresh("openalex-empty-team")
    val input = write(
      base,
      "in.jsonl",
      Seq(
        oa(id(1), T, Y),
        oa(id(2), T, Y, """"authorships":[{"author":{"display_name":null}}]""")
      ).mkString("\n") + "\n",
      UTF_8
    )
    val c = chain(base, Map("openalex" -> Seq(input)))
    assertInvariants(c.results)
    val teams = Out.decoded[MentionTeamRecord](c("J07-PublicationTeam"), Outputs.Teams)
    assertEquals(teams.map(_.teamSize), Vector(0, 0))
    assertEquals(Out.scholar(c("J08-CoauthorPairExpansion"), Counters.EmittedPair), 0L)
    assertEquals(Out.lines(c("J08-CoauthorPairExpansion"), Outputs.Pairs), Vector.empty)
  }

  test(
    "missing fields: OpenAlex: JSON nested 200,000 levels deep neither stops a job nor loses a line"
  ) {
    val deep = "[" * 200000 + "]" * 200000
    val base = fresh("openalex-deep")
    val input = write(
      base,
      "in.jsonl",
      oa(id(1), T, Y, s""""x":$deep""") + "\n" + oa(id(2), T, Y) + "\n" + deep + "\n",
      UTF_8
    )
    val r = j02(base, "openalex", input)
    assertEquals(Out.scholar(r, Counters.Input), 3L)
    assertEquals(Out.scholar(r, Counters.Accepted), 2L)
    assertEquals(Out.rejects(r).map(_.reason), Vector("malformed-json"))
    assertEquals(Out.works(r).map(_.sourceWorkKey).toSet, Set("W1", "W2"))
  }

  // ---- Crossref -------------------------------------------------------------------------------

  private val Issued = """"issued":{"date-parts":[[2020]]}"""
  private val CT = """"title":["T"]"""
  private def doi(n: Int) = s""""DOI":"10.1000/$n""""

  private val crossrefCases: Seq[Case] = Seq(
    refused("no DOI", "missing-key", oa(CT, Issued)),
    refused("null DOI", "missing-key", oa(""""DOI":null""", CT, Issued)),
    refused("number DOI", "missing-key", oa(""""DOI":10.1000""", CT, Issued)),
    refused("array DOI", "missing-key", oa(""""DOI":["10.1000/1"]""", CT, Issued)),
    refused("bad DOI", "missing-key", oa(""""DOI":"nope"""", CT, Issued)),
    refused("no title", "missing-title", oa(doi(1), Issued)),
    refused("string title", "missing-title", oa(doi(2), """"title":"T"""", Issued)),
    refused("empty title list", "missing-title", oa(doi(3), """"title":[]""", Issued)),
    refused("junk title list", "missing-title", oa(doi(4), """"title":[1,null,{}]""", Issued)),
    refused("blank titles", "missing-title", oa(doi(5), """"title":[""," "]""", Issued)),
    refused("punctuation title", "invalid-title", oa(doi(6), """"title":["..."]""", Issued)),
    noYear("no date", "10.1000/7", oa(doi(7), CT)),
    badYear("number issued", "10.1000/8", oa(doi(8), CT, """"issued":2020""")),
    badYear("number date-parts", "10.1000/9", oa(doi(9), CT, """"issued":{"date-parts":2020}""")),
    badYear("flat date-parts", "10.1000/10", oa(doi(10), CT, """"issued":{"date-parts":[2020]}""")),
    noYear("empty date-parts", "10.1000/11", oa(doi(11), CT, """"issued":{"date-parts":[[]]}""")),
    noYear("null year", "10.1000/12", oa(doi(12), CT, """"issued":{"date-parts":[[null]]}""")),
    badYear("text year", "10.1000/13", oa(doi(13), CT, """"issued":{"date-parts":[["2020"]]}""")),
    kept("published fallback", oa(doi(14), CT, """"published":{"date-parts":[[2020]]}""")),
    kept("no authors", oa(doi(20), CT, Issued)),
    kept("string authors", oa(doi(21), CT, Issued, """"author":"x"""")),
    kept("junk authors", oa(doi(22), CT, Issued, """"author":[1,null,{},[]]""")),
    kept("number given name", oa(doi(23), CT, Issued, """"author":[{"given":1,"family":2}]""")),
    kept("junk references", oa(doi(24), CT, Issued, """"reference":[1,{"DOI":5},{"DOI":"x"}]""")),
    kept("string references", oa(doi(25), CT, Issued, """"reference":"x"""")),
    kept("number ISSN", oa(doi(26), CT, Issued, """"ISSN":7,"container-title":"x"""")),
    kept(
      "junk affiliation",
      oa(doi(27), CT, Issued, """"author":[{"family":"F","affiliation":[1,{"id":"x"}]}]""")
    )
  )

  test("missing fields: Crossref: every missing DOI, title, date, list, and wrong type by line") {
    val c = runTable("crossref", "crossref", crossrefCases, r => Out.works(r).size)
    val j02 = c("J02-SourceNormalize")
    assertEquals(
      Out.reasonCount(j02, "missing-author-name"),
      5L,
      "four junk slots and number names"
    )
    assertEquals(Out.reasonCount(j02, "invalid-identifier"), 1L, "a bad reference DOI")
  }

  // ---- OpenCitations --------------------------------------------------------------------------

  private def row(fields: String*): String = fields.mkString("{", ",", "}")
  private def oci(n: Int) = s""""oci":"oci-$n""""
  private val Citing = """"citing":"doi:10.1000/a""""
  private val Cited = """"cited":"doi:10.1000/b""""

  private val openCitationsCases: Seq[Case] = Seq(
    refused("no oci", "missing-key", row(Citing, Cited)),
    refused("null oci", "missing-key", row(""""oci":null""", Citing, Cited)),
    refused("number oci", "missing-key", row(""""oci":7""", Citing, Cited)),
    refused("blank oci", "missing-key", row(""""oci":" """", Citing, Cited)),
    refused("no citing", "missing-key", row(oci(1), Cited)),
    refused("no cited", "missing-key", row(oci(2), Citing)),
    refused("number citing", "missing-key", row(oci(3), """"citing":5""", Cited)),
    refused("array cited", "missing-key", row(oci(4), Citing, """"cited":["doi:10.1000/b"]""")),
    refused("no scheme", "missing-key", row(oci(5), """"citing":"10.1000/a"""", Cited)),
    refused("bad DOI only", "missing-key", row(oci(6), """"citing":"doi:nope"""", Cited)),
    refused("empty PID", "missing-key", row(oci(7), Citing, """"cited":"doi:"""")),
    refused(
      "self-citation",
      "self-citation",
      row(oci(8), Citing, """"cited":"doi:10.1000/A"""")
    ),
    kept("omid only", row(oci(9), """"citing":"omid:br/1"""", """"cited":"omid:br/2"""")),
    kept("openalex only", row(oci(10), """"citing":"openalex:W1"""", """"cited":"openalex:W2"""")),
    kept("number extras", row(oci(11), Citing, Cited, """"creation":2020,"timespan":[]"""))
  )

  test("missing fields: OpenCitations: every missing ID, side, PID, and wrong type by line") {
    runTable(
      "opencitations",
      "opencitations",
      openCitationsCases,
      r => Out.lines(r, Outputs.Citations).size
    )
  }

  // ---- ROR ------------------------------------------------------------------------------------

  private val Display = """"names":[{"value":"X","types":["ror_display"]}]"""
  private def ror(suffix: Int) = f""""id":"https://ror.org/03yrm5c$suffix%02d""""

  private val rorCases: Seq[Case] = Seq(
    refused("no id", "missing-key", row(Display)),
    refused("null id", "missing-key", row(""""id":null""", Display)),
    refused("number id", "missing-key", row(""""id":5""", Display)),
    refused("bad id", "missing-key", row(""""id":"https://ror.org/nope"""", Display)),
    refused("no names", "missing-title", row(ror(1))),
    refused("string names", "missing-title", row(ror(2), """"names":"x"""")),
    refused("junk names", "missing-title", row(ror(3), """"names":[1,null]""")),
    refused(
      "no display",
      "missing-title",
      row(ror(4), """"names":[{"value":"X","types":["alias"]}]""")
    ),
    refused(
      "string types",
      "missing-title",
      row(ror(5), """"names":[{"value":"X","types":"ror_display"}]""")
    ),
    refused(
      "number value",
      "missing-title",
      row(ror(6), """"names":[{"value":5,"types":["ror_display"]}]""")
    ),
    kept("string locations", row(ror(10), Display, """"locations":"x"""")),
    kept("junk locations", row(ror(11), Display, """"locations":[1,{"geonames_details":5}]""")),
    kept("junk externals", row(ror(12), Display, """"external_ids":[1,{"type":5}]""")),
    kept("number status", row(ror(13), Display, """"status":5""")),
    kept("junk relationships", row(ror(14), Display, """"relationships":[1,{"type":"x"}]"""))
  )

  test("missing fields: ROR: every missing ID, name, and wrong type by line") {
    runTable("ror", "ror", rorCases, r => Out.lines(r, Outputs.Institutions).size)
  }

  // ---- dblp -----------------------------------------------------------------------------------

  test(
    "missing fields: dblp: no key, title, year, or authors, by key and reason, through a chain"
  ) {
    val records = Seq(
      "no-key" -> ("""<article><title>T.</title><year>2020</year></article>""", "missing-key"),
      "empty-key" -> (
        """<article key=""><title>T.</title><year>2020</year></article>""",
        "missing-key"
      ),
      "space-key" -> (
        """<article key="  "><title>T.</title><year>2020</year></article>""",
        "missing-key"
      ),
      "ctl-key" -> (
        """<article key="&#xA0;&#x85;"><title>T.</title><year>2020</year></article>""",
        "missing-key"
      ),
      "no-title" -> ("""<article key="m/1"><year>2020</year></article>""", "missing-title"),
      "empty-title" -> (
        """<article key="m/2"><title></title><year>2020</year></article>""",
        "missing-title"
      ),
      "space-title" -> (
        """<article key="m/3"><title>  </title><year>2020</year></article>""",
        "missing-title"
      ),
      "punct-title" -> (
        """<article key="m/4"><title>?!</title><year>2020</year></article>""",
        "invalid-title"
      ),
      "no-year" -> ("""<article key="m/5"><title>T.</title></article>""", "missing-year"),
      "empty-year" -> (
        """<article key="m/6"><title>T.</title><year></year></article>""",
        "missing-year"
      ),
      "text-year" -> (
        """<article key="m/7"><title>T.</title><year>next</year></article>""",
        "year-out-of-range"
      ),
      "low-year" -> (
        """<article key="m/8"><title>T.</title><year>999</year></article>""",
        "year-out-of-range"
      ),
      "high-year" -> (
        """<article key="m/9"><title>T.</title><year>2028</year></article>""",
        "year-out-of-range"
      ),
      "self-closed" -> ("""<article key="m/10"/>""", "missing-title"),
      "no-key-self" -> ("""<article/>""", "missing-key")
    )
    val keptRecords = Seq(
      """<article key="k/no-authors"><title>T.</title><year>2020</year></article>""",
      """<article key="k/empty-author"><author></author><author>  </author><title>T.</title><year>2020</year></article>""",
      """<article key="k/bad-orcid"><author orcid="nope">A B</author><title>T.</title><year>2020</year></article>""",
      """<article key="k/two-titles"><title>First.</title><title>Second.</title><year>2020</year><year>1999</year></article>"""
    )
    val base = fresh("dblp")
    val input = write(base, "in.xml", dblp((records.map(_._2._1) ++ keptRecords)*))
    val c = chain(base, Map("dblp" -> Seq(input)))
    assertInvariants(c.results)
    val j01Result = c("J01-DblpExtract")
    assertEquals(
      Out.scholar(j01Result, Counters.Input),
      (records.size + keptRecords.size).toLong
    )
    assertEquals(Out.scholar(j01Result, Counters.Accepted), keptRecords.size.toLong)
    val rs = Out.rejects(j01Result).filter(_.scope == "record")
    records.foreach { case (name, (xml, reason)) =>
      assertEquals(rs.filter(_.raw == xml).map(_.reason), Vector(reason), name)
    }
    val works = Out.works(j01Result).map(w => w.sourceWorkKey -> w).toMap
    assertEquals(works("k/two-titles").title, "First.")
    assertEquals(works("k/two-titles").year, Some(2020))
    val teams = Out
      .decoded[MentionTeamRecord](c("J07-PublicationTeam"), Outputs.Teams)
      .map(t => t.sourceWorkKey -> t.teamSize)
      .toMap
    assertEquals(teams("k/no-authors"), 0)
    assertEquals(teams("k/empty-author"), 0, "blank author elements hold no slot")
    assertEquals(teams("k/bad-orcid"), 1)
    assertEquals(Out.reasonCount(j01Result, "invalid-identifier"), 1L)
  }

  test("missing fields: one dataset with every record rejected does not stop the other datasets") {
    val base = fresh("one-all-bad")
    val bad = write(base, "bad.jsonl", "nope\n{}\n[]\n", UTF_8)
    val good = write(base, "good.xml", dblp(art("g/1"), art("g/2", authors = Seq("A B", "C D"))))
    val c = chain(base, Map("openalex" -> Seq(bad), "dblp" -> Seq(good)))
    assertInvariants(c.results)
    assertEquals(Out.scholar(c("J02-SourceNormalize"), Counters.Rejected), 3L)
    assertEquals(c.find("J07-PublicationTeam", "openalex"), None)
    assertEquals(Out.scholar(c("J08-CoauthorPairExpansion", "dblp"), Counters.EmittedPair), 1L)
  }
