package scholarchain.tests.hadoop

import scholarchain.core.ids.Normalization
import scholarchain.core.model.*
import scholarchain.hadoop.blocking.BlockingKeys
import scholarchain.hadoop.common.*
import scholarchain.hadoop.pipeline.JobResult

import java.nio.charset.StandardCharsets.UTF_8
import java.security.MessageDigest

/** Scanner tag cap, declaration and root rules, digests, core's lone-surrogate refusal, and the new
  * field rejects for refused venue and topic keys. Numbers are not contiguous: cases demonstrating an
  * open defect are held out of the tree until they are ruled on.
  */
class ScannerCapAndSurrogateSuite extends AdversarialSuite:
  private def keysKept(r: JobResult): Set[String] = Out.works(r).map(_.sourceWorkKey).toSet

  private def job(name: String, xml: String): JobResult =
    val base = fresh(name)
    j01(base, write(base, "in.xml", xml))

  private def detail(r: JobResult, name: String): Long = Out.counter(r, Counters.Detail, name)

  private val Ended = "DBLP_INPUT_ENDED_INSIDE_MARKUP"

  private val Cap = 1024 * 1024

  // ---- The open-tag cap ------------------------------------------------------------------------

  /** An attribute value that brings the tag `<article key="k" pad="...` to `size` bytes in total. */
  private def padded(key: String, size: Int, close: String): String =
    val head = s"""<article key="$key" pad=""""
    val tail = "\"" + close
    head + "x" * (size - head.length - tail.length) + tail

  test("R01 well-formed tags around the 1 MiB cap keep their record and the next one") {
    Seq(Cap - 1, Cap, Cap + 1, Cap + 5000).foreach { size =>
      val rec = padded("a", size, ">") + "<title>T.</title><year>2020</year></article>"
      val r = job(s"r01-$size", dblp(rec, art("next")))
      assertEquals(Out.scholar(r, Counters.Input), 2L, s"tag of $size bytes")
      assertEquals(keysKept(r), Set("a", "next"), s"tag of $size bytes")
    }
  }

  test(
    "R02 a '>' past the cap inside an attribute value does not end the tag early for the parser"
  ) {
    val head = """<article key="a" pad=""""
    val rec =
      head + "x" * Cap + """>y" mdate="2020-01-01"><title>T.</title><year>2020</year></article>"""
    val r = job("r02", dblp(rec, art("next")))
    assertEquals(keysKept(r), Set("a", "next"))
    assertEquals(Out.scholar(r, Counters.Input), 2L)
  }

  test("R03 a capped tag gives the same records at split points through and around it") {
    val rec = padded("a", Cap + 100, ">") + "<title>T.</title><year>2020</year></article>"
    val input = write(fresh("r03"), "in.xml", dblp(art("before"), rec, art("after")))
    assertEverySplitPointKeepsRecords(input, sample = 104729)
  }

  test("R04 a self-closed nested tag of the record's name, past the cap, does not open a level") {
    val nested = "<article pad=\"" + "x" * Cap + "\"/>"
    val rec = s"""<article key="a"><title>T.</title>$nested<year>2020</year></article>"""
    val r = job("r04", dblp(rec, art("next")))
    assertEquals(Out.scholar(r, Counters.Input), 2L)
    assertEquals(keysKept(r), Set("a", "next"))
  }

  test(
    "R05 a self-closed record past the cap ends at its own tag, and takes no successor with it"
  ) {
    val r = job(
      "r05",
      dblp(
        padded("a", Cap + 100, "/>"),
        """<article><title>No Key.</title><year>2020</year></article>""",
        art("next")
      )
    )
    assertEquals(Out.scholar(r, Counters.Input), 3L, "self-closed, no key, and next")
    assertEquals(
      Out.rejects(r).map(_.reason).sorted,
      Vector("missing-key", "missing-title")
    )
    assertEquals(keysKept(r), Set("next"))
  }

  // README, "Known limits of the scanner": a key or mdate attribute past the 1 MiB open-tag cap,
  // after a record with no close tag, does not interrupt that record.
  test("R06 accepted limit: a key past the cap does not interrupt an unclosed record") {
    val capped =
      "<article pad=\"" + "x" * Cap + """" key="b"><title>B.</title><year>2020</year></article>"""
    val r = job(
      "r06",
      dblp("""<article key="a"><title>Unclosed.</title>""", capped, art("c"))
    )
    assertEquals(Out.scholar(r, Counters.Input), 2L, "a and b as one, and c")
    assertEquals(keysKept(r), Set("c"))
    val rejected = Out.rejects(r)
    assertEquals(rejected.map(_.reason), Vector("truncated-record"))
    assert(rejected.head.raw.startsWith("""<article key="a">"""), rejected.head.raw.take(40))
    assert(rejected.head.rawTruncated, "the reject holds a preview of a and b together")
  }

  // ---- Declarations and the root ---------------------------------------------------------------

  test("R07 a late or lower-case DOCTYPE, and a declaration holding '>', cost no later record") {
    val late = job(
      "r07-late",
      dblp(art("a"), """<!DOCTYPE x [<!ENTITY e "don't">]>""", art("b"), art("c"))
    )
    assertEquals(keysKept(late), Set("a", "b", "c"))
    val lower = job(
      "r07-lower",
      """<!doctype dblp [<!ENTITY v "V>W">]>""" + dblp(art("a"), art("b"))
    )
    assertEquals(keysKept(lower), Set("a", "b"))
    assertEquals(Out.scholar(lower, Counters.Input), 2L)
    val stray = job("r07-stray", dblp(art("a"), "<!- x'y>", art("b")))
    assertEquals(keysKept(stray), Set("a", "b"))
  }

  test("R08 a malformed '<![' that is not CDATA, between records, costs no later record") {
    val r = job("r08", dblp(art("a"), "<![oops>", art("b"), art("c")))
    assertEquals(
      keysKept(r),
      Set("a", "b", "c"),
      s"INPUT=${Out.scholar(r, Counters.Input)} $Ended=${detail(r, Ended)}"
    )
  }

  // README, "Known limits of the scanner": an unbalanced quote in a real DOCTYPE swallows the file.
  test(
    "R09 accepted limit: an unbalanced quote in the DOCTYPE swallows the file, with the counter"
  ) {
    val base = fresh("r09")
    val input =
      write(base, "in.xml", """<!DOCTYPE dblp [<!ENTITY a "x>]>""" + dblp(art("a"), art("b")))
    val r = j01(base, input)
    assertEquals(Out.scholar(r, Counters.Input), 0L)
    assertEquals(detail(r, Ended), 1L)
    val c = chain(fresh("r09-chain"), Map("dblp" -> Seq(input)))
    assert(c.find("J09-GraphCandidateExport").nonEmpty, "the chain still finishes")
  }

  test("R10 the root rule: a key on the first element makes it a record, and `dblp` never is one") {
    val keyed = job("r10-keyed", s"""<bibliography key="x">${art("a")}${art("b")}</bibliography>""")
    assertEquals(keysKept(keyed), Set("a", "b"))
    assertEquals(Out.scholar(keyed, Counters.Input), 3L, "the keyed first element is a record too")
    val named = job("r10-dblp", s"""<dblp key="x" mdate="2020-01-01">${art("a")}</dblp>""")
    assertEquals(keysKept(named), Set("a"))
    assertEquals(Out.scholar(named, Counters.Input), 1L, "`dblp` is never a record")
  }

  test("R11 the markup counter is set once across splits, for a cut at top level or in a record") {
    Seq(
      "top" -> (dblp(art("a"), art("b")).stripSuffix("</dblp>\n") + "<!-- cut"),
      "record" -> (dblp(art("a")).stripSuffix("</dblp>\n") +
        """<article key="c"><title>T.</title><!-- cut""")
    ).foreach { (name, xml) =>
      val input = write(fresh(s"r11-$name"), "in.xml", xml)
      val whole = j01(fresh(s"r11-$name-whole"), input)
      assertEquals(detail(whole, Ended), 1L, name)
      Seq(7L, 40L, 64L).foreach { bytes =>
        val base = fresh(s"r11-$name-$bytes")
        val split = j01(base, input, configuration = Some(splitting(base, bytes)))
        assertEquals(detail(split, Ended), 1L, s"$name at $bytes bytes")
        assertEquals(Out.logicalView(Seq(split)), Out.logicalView(Seq(whole)), name)
      }
    }
  }

  test("R12 a deeply unbalanced record of 200,000 tags is rejected alone, through a real job") {
    val rec = """<article key="a">""" + "<a>".repeat(100000) + "</b>".repeat(100000) + "</article>"
    val r = job("r12", dblp(rec, art("next")))
    assertEquals(Out.scholar(r, Counters.Input), 2L)
    assertEquals(keysKept(r), Set("next"))
    assertEquals(Out.rejects(r).map(_.reason), Vector("malformed-xml"))
  }

  // ---- Digests and lone surrogates -------------------------------------------------------------

  private def sha(bytes: Array[Byte]): String =
    MessageDigest.getInstance("SHA-256").digest(bytes).map(b => f"${b & 0xff}%02x").mkString

  test("R13 the digest of well-formed text is the SHA-256 of its UTF-8, whatever it holds") {
    Seq("", "abc", "café", "木", "😀", "a𠮷b", "?").foreach { s =>
      assertEquals(Digests.sha256Hex(s), sha(s.getBytes(UTF_8)), s)
    }
  }

  test("R14 lone surrogates hash apart: from each other, from `?`, and in either order") {
    val strings = Seq(
      "a\ud800",
      "a\ud801",
      "a?",
      "a",
      "\ud800a",
      "\udc00\ud800",
      "\ud800\ud800",
      "\udc00",
      "\ud83d",
      "\ude00"
    )
    assertEquals(strings.map(Digests.sha256Hex).distinct.size, strings.size)
    val pair = "😀"
    assertNotEquals(Digests.sha256Hex(pair), Digests.sha256Hex("\ude00\ud83d"))
    val expected = Array[Byte](0xff.toByte, 0xd8.toByte, 0x00)
    assertEquals(Digests.sha256Hex("\ud800"), sha(expected), "0xFF, then big-endian UTF-16 units")
  }

  test("R15 core refuses a lone surrogate in a source key and a token, and keeps a valid pair") {
    Seq("a\ud800", "\udc00", "\udc00\ud800b", "x\ud83d").foreach { s =>
      assert(Normalization.sourceKey(s).isLeft, s)
      assert(Normalization.token("f", s).isLeft, s)
      assert(Normalization.doi(s"10.1000/$s").isLeft, s)
    }
    val pair = "a😀"
    assertEquals(Normalization.sourceKey(pair), Right(pair))
    assertEquals(Normalization.token("f", pair), Right(pair))
    assertEquals(Normalization.doi(s"10.1000/$pair"), Right(s"10.1000/$pair"))
  }

  test("R16 a blocking key from text core refuses is hashed, valid, and distinct") {
    val a = BlockingKeys.bounded("a\ud800").get
    val b = BlockingKeys.bounded("a\ud801").get
    assertNotEquals(a, b)
    Seq(a, b).foreach { k =>
      assert(k.startsWith("sha256:"), k)
      assertEquals(Normalization.sourceKey(k), Right(k))
    }
  }

  test("R17 a lone surrogate anywhere in a JSON line rejects it alone; a valid pair is kept") {
    val base = fresh("r17")
    val input = write(
      base,
      "in.jsonl",
      Seq(
        """{"id":"W1","title":"T","publication_year":2020,"authorships":[{"author":{"display_name":"A\ud83dB"}}]}""",
        """{"id":"W2","title":"T","publication_year":2020,"ids":{"mag":"\udc00"}}""",
        """{"id":"W3","title":"T","publication_year":2020,"\ud800":1}""",
        """{"id":"W4","title":"T😀","publication_year":2020}""",
        """{"id":"W5","title":"T \\ud83d literal","publication_year":2020}"""
      ).mkString("\n") + "\n",
      UTF_8
    )
    val r = j02(base, "openalex", input)
    assertEquals(Out.scholar(r, Counters.Input), 5L)
    assertEquals(keysKept(r), Set("W4", "W5"))
    assertEquals(Out.rejects(r).map(_.reason), Vector.fill(3)("malformed-json"))
    val rejected = Out.rejects(r)
    rejected.foreach(x => assertEquals(x.rawSha256, "sha256:" + Digests.sha256Hex(x.raw)))
    assertEquals(
      Out.works(r).find(_.sourceWorkKey == "W4").map(_.title),
      Some("T😀")
    )
  }

  // ---- Field rejects for refused venue and topic keys --------------------------------------------

  test(
    "R18 refused venue and topic IDs each cost that value, with a field reject, and keep the work"
  ) {
    val base = fresh("r18")
    val long = "x" * 1100
    val oa = write(
      base,
      "o.jsonl",
      Seq(
        s"""{"id":"W1","title":"T","publication_year":2020,"primary_location":{"source":{"id":"bad","display_name":"V"}}}""",
        s"""{"id":"W2","title":"T","publication_year":2020,"primary_topic":{"id":"bad","display_name":"X"}}""",
        s"""{"id":"W3","title":"T","publication_year":2020,"primary_topic":{"id":"T3","display_name":"X","domain":{"id":"$long","display_name":"D"}}}""",
        s"""{"id":"W4","title":"T","publication_year":2020,"primary_topic":{"id":"T4","display_name":"X","field":{"id":"a\\u0000b","display_name":"F"}}}"""
      ).mkString("\n") + "\n",
      UTF_8
    )
    val cr = write(
      base,
      "c.jsonl",
      Seq(
        s"""{"DOI":"10.1000/a","title":["T"],"issued":{"date-parts":[[2020]]},"container-title":["$long"]}""",
        """{"DOI":"10.1000/b","title":["T"],"issued":{"date-parts":[[2020]]},"container-title":["C"],"ISSN":["a\u0000b"]}""",
        """{"DOI":"10.1000/c","title":["T"],"issued":{"date-parts":[[2020]]},"container-title":["C"],"ISSN":["1234-5678"]}"""
      ).mkString("\n") + "\n",
      UTF_8
    )
    val c = chain(base, Map("openalex" -> Seq(oa), "crossref" -> Seq(cr)))
    assertInvariants(c.results)
    val openalex = c("J02-SourceNormalize", "openalex")
    assertEquals(keysKept(openalex), Set("W1", "W2", "W3", "W4"))
    assertEquals(Out.reasonCount(openalex, "invalid-identifier"), 4L)
    assert(Out.rejects(openalex).forall(_.scope == "field"))
    val topics = Out.decoded[Topic](openalex, Outputs.Topics)
    assertEquals(topics.map(_.sourceTopicKey).toSet, Set("T3", "T4"))
    assert(topics.forall(_.parentTopicId.isEmpty), "a refused parent is not linked")
    assertEquals(
      Out.works(openalex).find(_.sourceWorkKey == "W1").flatMap(_.venueId),
      None
    )
    val crossref = c("J02-SourceNormalize", "crossref")
    assertEquals(keysKept(crossref), Set("10.1000/a", "10.1000/b", "10.1000/c"))
    assertEquals(
      Out.rejects(crossref).count(_.reason == "invalid-identifier"),
      2,
      Out.rejects(crossref).map(_.detail).toString
    )
    assertEquals(Out.decoded[Venue](crossref, Outputs.Venues).map(_.name), Vector("C"))
  }

  test("R19 two different refused topic IDs on one work give two field rejects") {
    val base = fresh("r19")
    val input = write(
      base,
      "in.jsonl",
      """{"id":"W1","title":"T","publication_year":2020,"topics":[{"id":"bad1","display_name":"A"},{"id":"bad2","display_name":"B"}]}""" + "\n",
      UTF_8
    )
    val r = j02(base, "openalex", input)
    assertEquals(Out.reasonCount(r, "invalid-identifier"), 2L, "two topics were lost")
  }

  // README, "Missing values": an OpenAlex institution with an ID and no name.
  test("R21 an OpenAlex institution with no name is reported, and its IDs stay on the mention") {
    val base = fresh("r21")
    val input = write(
      base,
      "in.jsonl",
      """{"id":"W1","title":"T","publication_year":2020,"authorships":[""" +
        """{"author":{"display_name":"Both Ids"},"institutions":[{"id":"https://openalex.org/I9","ror":"https://ror.org/01an7q238"}]},""" +
        """{"author":{"display_name":"Only Id"},"institutions":[{"id":"https://openalex.org/I8"}]},""" +
        """{"author":{"display_name":"Named Fine"},"institutions":[{"id":"https://openalex.org/I7","ror":"https://ror.org/05gq02987","display_name":"Uni"}]}]}""" +
        "\n",
      UTF_8
    )
    val c = chain(base, Map("openalex" -> Seq(input)))
    assertInvariants(c.results)
    val j02 = c("J02-SourceNormalize")

    assertEquals(Out.scholar(j02, Counters.Accepted), 1L, "the work is kept")
    assertEquals(Out.scholar(j02, Counters.Rejected), 0L)
    assertEquals(keysKept(j02), Set("W1"))
    assertEquals(Out.reasonCount(j02, "missing-name"), 2L, "one per unnamed institution")
    assert(Out.rejects(j02).forall(_.scope == "field"), Out.rejects(j02).map(_.scope).toString)

    val mentions = Out.mentions(j02).sortBy(_.position)
    assertEquals(mentions.map(_.rawName), Vector("Both Ids", "Only Id", "Named Fine"))

    val kept = Out
      .decoded[SourceAttributeRecord](j02, Outputs.Attributes)
      .filter(_.scheme.startsWith("openalex-affiliation-"))
      .map(a => (a.record.recordId.value, a.scheme, a.value))
      .toSet
    val both = mentions(0).mentionId.value
    val onlyId = mentions(1).mentionId.value
    assertEquals(
      kept,
      Set(
        (both, "openalex-affiliation-ror", "01an7q238"),
        (both, "openalex-affiliation-id", "I9"),
        (onlyId, "openalex-affiliation-id", "I8")
      ),
      "on the mention, each under its own scheme, and nothing for the named institution"
    )

    assertEquals(
      Out.decoded[Institution](j02, Outputs.Institutions).map(_.sourceInstitutionKey),
      Vector("05gq02987"),
      "an unnamed institution is no record"
    )
    assertEquals(Out.lines(j02, Outputs.MentionInstitutions).size, 1, "and no link")

    val exported = Out.lines(c("J09-GraphCandidateExport"), "enrichment-attribute")
    assert(exported.exists(_.contains("01an7q238")), "the ROR ID reaches the export")
    assert(exported.exists(_.contains("openalex-affiliation-id")), "the ID does too")
    assertEquals(Out.lines(c("J09-GraphCandidateExport"), "author-mention").size, 3)
    assertEquals(Out.lines(c("J09-GraphCandidateExport"), "work").size, 1)
  }

  // README, "Missing values": a value with only a key or only a name is a field reject, and what it
  // has is kept as a source attribute.
  test(
    "R20 a topic, venue, or institution missing its ID or name is reported, and what it has kept"
  ) {
    val base = fresh("r20")
    val ids = "https://openalex.org"
    val oa = write(
      base,
      "o.jsonl",
      Seq(
        s"""{"id":"W1","title":"T","publication_year":2020,"topics":[{"display_name":"TopicNoId"},{"id":"$ids/T1"},{"id":"$ids/T2","display_name":"TopicFine"}]}""",
        s"""{"id":"W2","title":"T","publication_year":2020,"primary_topic":{"id":"$ids/T3","display_name":"Leaf","domain":{"display_name":"DomainNoId"},"field":{"id":"$ids/fields/17"},"subfield":{"id":"$ids/subfields/1705","display_name":"SubOk"}}}""",
        """{"id":"W3","title":"T","publication_year":2020,"primary_location":{"source":{"display_name":"VenueNoId","issn_l":"1111-1111"}}}""",
        s"""{"id":"W4","title":"T","publication_year":2020,"primary_location":{"source":{"id":"$ids/S4","issn_l":"2222-2222"}}}""",
        s"""{"id":"W5","title":"T","publication_year":2020,"primary_location":{"source":{"id":"$ids/S5","display_name":"VenueFine"}}}""",
        """{"id":"W6","title":"T","publication_year":2020,"topics":[{}],"primary_location":{"source":{}}}"""
      ).mkString("\n") + "\n",
      UTF_8
    )
    val aff = """{"id":[{"id":"https://ror.org/03yrm5c26","id-type":"ROR"}]}"""
    val cr = write(
      base,
      "c.jsonl",
      Seq(
        s"""{"DOI":"10.1000/a","title":["T"],"issued":{"date-parts":[[2020]]},"author":[{"family":"NoName","affiliation":[$aff]}]}""",
        """{"DOI":"10.1000/b","title":["T"],"issued":{"date-parts":[[2020]]},"author":[{"family":"Named","affiliation":[{"name":"Uni Named","id":[{"id":"https://ror.org/05gq02987","id-type":"ROR"}]}]}]}""",
        """{"DOI":"10.1000/c","title":["T"],"issued":{"date-parts":[[2020]]},"author":[{"family":"NoRor","affiliation":[{"name":"Uni NoRor"}]}]}"""
      ).mkString("\n") + "\n",
      UTF_8
    )
    val c = chain(base, Map("openalex" -> Seq(oa), "crossref" -> Seq(cr)))
    assertInvariants(c.results)

    val openalex = c("J02-SourceNormalize", "openalex")
    assertEquals(Out.scholar(openalex, Counters.Input), 6L)
    assertEquals(Out.scholar(openalex, Counters.Accepted), 6L, "every work is kept")
    assertEquals(Out.scholar(openalex, Counters.Rejected), 0L)
    val rejected = Out.rejects(openalex)
    assert(rejected.forall(_.scope == "field"), rejected.map(_.scope).toString)
    assertEquals(
      Out.reasonCount(openalex, "missing-key"),
      5L,
      "topic, domain, and venue with no ID; topic and venue with neither"
    )
    assertEquals(Out.reasonCount(openalex, "missing-name"), 3L, "topic, field, and venue")

    def attributes(r: JobResult): Set[(String, String, String)] =
      Out
        .decoded[SourceAttributeRecord](r, Outputs.Attributes)
        .map(a => (a.record.sourceKey, a.scheme, a.value))
        .toSet
    val keptValues = Set(
      ("W1", "openalex-topic-name", "TopicNoId"),
      ("W1", "openalex-topic-id", s"$ids/T1"),
      ("W2", "openalex-topic-name", "DomainNoId"),
      ("W2", "openalex-topic-id", s"$ids/fields/17"),
      ("W3", "openalex-venue-name", "VenueNoId"),
      ("W4", "openalex-venue-id", s"$ids/S4")
    )
    assertEquals(keptValues.diff(attributes(openalex)), Set.empty[(String, String, String)])
    assert(attributes(openalex).exists(_._3 == "1111-1111"), "the venue's ISSN stays too")
    assert(attributes(openalex).exists(_._3 == "2222-2222"), "the venue's ISSN stays too")
    assert(
      !attributes(openalex).exists(_._1 == "W6"),
      "a value with neither ID nor name leaves nothing to keep"
    )

    val works = Out.works(openalex).map(w => w.sourceWorkKey -> w).toMap
    assertEquals(works("W3").venueId, None)
    assertEquals(works("W4").venueId, None)
    assert(works("W5").venueId.isDefined)
    assertEquals(works("W1").topicIds.size, 1, "only the topic with both an ID and a name")
    assertEquals(
      Out.decoded[Topic](openalex, Outputs.Topics).map(_.name).toSet,
      Set("TopicFine", "Leaf", "SubOk")
    )
    assertEquals(Out.decoded[Venue](openalex, Outputs.Venues).map(_.name), Vector("VenueFine"))

    val crossref = c("J02-SourceNormalize", "crossref")
    assertEquals(Out.scholar(crossref, Counters.Accepted), 3L)
    assertEquals(Out.reasonCount(crossref, "missing-name"), 1L)
    assert(Out.rejects(crossref).forall(_.scope == "field"))
    val unnamed = Out
      .decoded[SourceAttributeRecord](crossref, Outputs.Attributes)
      .filter(_.scheme == "crossref-affiliation-ror")
    assertEquals(unnamed.map(_.value), Vector("03yrm5c26"))
    assertEquals(unnamed.head.record.sourceKey, "10.1000/a")
    assert(unnamed.head.record.recordId.value.startsWith("mnt:"), "it is on the mention")
    assertEquals(
      Out.decoded[Institution](crossref, Outputs.Institutions).map(_.sourceInstitutionKey),
      Vector("05gq02987"),
      "a nameless institution is still no record"
    )
    assertEquals(Out.lines(crossref, Outputs.MentionInstitutions).size, 1)
    assert(
      Out
        .lines(c("J09-GraphCandidateExport"), "enrichment-attribute")
        .exists(_.contains("03yrm5c26")),
      "the ROR ID reaches the export"
    )
  }
