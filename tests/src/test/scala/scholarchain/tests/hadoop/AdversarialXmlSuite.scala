package scholarchain.tests.hadoop

import scholarchain.hadoop.common.*
import scholarchain.hadoop.pipeline.JobResult

import java.nio.charset.StandardCharsets.UTF_8

/** Adversarial dblp XML. Whole-file behaviour runs through a real J01 job, and split behaviour goes
  * through the real record reader at every byte and through real jobs with one-byte splits.
  */
class AdversarialXmlSuite extends AdversarialSuite:
  private def keysKept(r: JobResult): Set[String] = Out.works(r).map(_.sourceWorkKey).toSet

  private def reasons(r: JobResult): Vector[String] = Out.rejects(r).map(_.reason).sorted

  private def assertBalanced(r: JobResult, input: Long): Unit =
    assertEquals(Out.scholar(r, Counters.Input), input, "INPUT")
    assertEquals(
      Out.scholar(r, Counters.Accepted) + Out.scholar(r, Counters.Rejected),
      input,
      "ACCEPTED + REJECTED"
    )

  private def job(name: String, xml: String): JobResult =
    val base = fresh(name)
    j01(base, write(base, "in.xml", xml))

  // ---- Entities -------------------------------------------------------------------------------

  test(
    "xml: external, parameter, and nested entities never load or expand, and reject the record"
  ) {
    val xml =
      """<?xml version="1.0" encoding="ISO-8859-1"?>
        |<!DOCTYPE dblp SYSTEM "does-not-exist.dtd" [
        |  <!ENTITY stolen SYSTEM "file:///etc/hosts">
        |  <!ENTITY remote PUBLIC "x" "http://scholarchain.invalid/never">
        |  <!ENTITY % param "x">
        |  <!ENTITY a "lol">
        |  <!ENTITY b "&a;&a;&a;&a;">
        |  <!ENTITY c "&b;&b;&b;&b;">
        |]>
        |<dblp>
        |<article key="e/stolen"><title>&stolen;</title><year>2020</year></article>
        |<article key="e/remote"><title>&remote;</title><year>2020</year></article>
        |<article key="e/param"><title>%param;&param;</title><year>2020</year></article>
        |<article key="e/nested"><title>&c;</title><year>2020</year></article>
        |<article key="e/ok"><title>&a;</title><year>2020</year></article>
        |</dblp>
        |""".stripMargin
    val r = job("entities", xml)
    assertBalanced(r, 5)
    assertEquals(keysKept(r), Set("e/ok"))
    assertEquals(Out.works(r).map(_.title), Vector("lol"))
    assertEquals(reasons(r), Vector.fill(4)("undefined-entity"))
  }

  test("xml: undefined entities in an attribute and in an unused field still reject that record") {
    val r = job(
      "undefined-entity-places",
      dblp(
        """<article key="u/a&nope;"><title>In key.</title><year>2020</year></article>""",
        """<article key="u/b" mdate="&nope;"><title>In mdate.</title><year>2020</year></article>""",
        """<article key="u/c"><title>T.</title><year>2020</year><note>&nope;</note></article>""",
        art("u/ok")
      )
    )
    assertBalanced(r, 4)
    assertEquals(keysKept(r), Set("u/ok"))
    assertEquals(reasons(r), Vector.fill(3)("undefined-entity"))
  }

  test("xml: an entity value with a bare ampersand rejects only the records using it") {
    val xml =
      """<!DOCTYPE dblp [ <!ENTITY amp2 "A & B"> ]>
        |<dblp>
        |<article key="b/1"><title>&amp2;</title><year>2020</year></article>
        |<article key="b/2"><title>Fine.</title><year>2020</year></article>
        |</dblp>
        |""".stripMargin
    val r = job("bare-ampersand", xml)
    assertBalanced(r, 2)
    assertEquals(keysKept(r), Set("b/2"))
    assertEquals(reasons(r), Vector("malformed-xml"))
  }

  // ---- CDATA, comments, and nested markup -----------------------------------------------------

  test("xml: CDATA with markup characters reaches the title verbatim, with neighbours intact") {
    val r = job(
      "cdata",
      dblp(
        art("c/1", title = "<![CDATA[A < B & C > D]]>"),
        art("c/2", title = "Before <![CDATA[<b>inner</b>]]> after."),
        art("c/3")
      )
    )
    assertBalanced(r, 3)
    assertEquals(Out.rejects(r), Vector.empty)
    val titles = Out.works(r).map(w => w.sourceWorkKey -> w.title).toMap
    assertEquals(titles("c/1"), "A < B & C > D")
    assertEquals(titles("c/2"), "Before <b>inner</b> after.")
  }

  test("xml: comments between records may hold record-shaped text when the file is one split") {
    val r = job(
      "comments-between",
      dblp(
        art("k/1"),
        """<!-- don't read <article key="ghost"><title>G</title><year>2000</year></article> -- ok? -->""",
        art("k/2"),
        "<!---->",
        art("k/3")
      )
    )
    assertBalanced(r, 3)
    assertEquals(keysKept(r), Set("k/1", "k/2", "k/3"))
  }

  test("xml: nested markup in a title keeps its text and does not fill the fields it imitates") {
    val r = job(
      "nested",
      dblp(
        art("n/1", title = "H<sub>2</sub>O and <i>x<sup>2</sup></i> by <tt>awk</tt>."),
        art("n/2", title = "With <author>Not An Author</author> inside."),
        art("n/3", title = "A <year>1999</year> mention.", year = "2020"),
        art("n/4", title = """A <ref href="x">link</ref>.""")
      )
    )
    assertBalanced(r, 4)
    assertEquals(Out.rejects(r), Vector.empty)
    val works = Out.works(r).map(w => w.sourceWorkKey -> w).toMap
    assertEquals(works("n/1").title, "H2O and x2 by awk.")
    assertEquals(works("n/2").title, "With Not An Author inside.")
    assertEquals(works("n/3").title, "A 1999 mention.")
    assertEquals(works("n/3").year, Some(2020))
    assertEquals(works("n/4").title, "A link.")
    assertEquals(
      Out.mentions(r).filter(_.sourceWorkKey == "n/2").map(_.rawName),
      Vector("Ann Lee")
    )
  }

  test("xml: record-type names in text, in attributes, and as tag prefixes make no new record") {
    val r = job(
      "record-names",
      dblp(
        """<article key="t/1" mdate="2020-01-01"><title>article book data www person.</title><year>2020</year></article>""",
        """<article key="t/2"><title>&lt;article key="ghost"&gt;&lt;/article&gt; escaped.</title><year>2020</year></article>""",
        """<inproceedings key="t/3"><title>T.</title><year>2020</year><booktitle>book</booktitle><bookkeeping>x</bookkeeping><dataset>y</dataset><personal>z</personal></inproceedings>""",
        """<article key="t/4" note="article book"><title>T.</title><year>2020</year></article>"""
      )
    )
    assertBalanced(r, 4)
    assertEquals(keysKept(r), Set("t/1", "t/2", "t/3", "t/4"))
    assert(
      Out.works(r).exists(_.title.contains("""<article key="ghost"></article>""")),
      "the escaped text is a title, not a record"
    )
  }

  test(
    "xml: attributes holding '>' or '/>' or the other quote leave the record's boundary intact"
  ) {
    val r = job(
      "attributes",
      dblp(
        """<article key="a>b" mdate="2020-01-01"><title>One.</title><year>2020</year></article>""",
        """<article key='a"c>' mdate='2020-01-01'><title>Two.</title><year>2020</year></article>""",
        """<article key="a/>d"><title>Three.</title><year>2020</year></article>""",
        """<article key="a/>self"/>""",
        art("a/last")
      )
    )
    assertBalanced(r, 5)
    assertEquals(keysKept(r), Set("a>b", "a\"c>", "a/>d", "a/last"))
    assertEquals(reasons(r), Vector("missing-title"), "the self-closed record has no title")
  }

  test("xml: malformed records reject alone: mismatched tags, a bare '&', '<' in text, a DOCTYPE") {
    val r = job(
      "malformed",
      dblp(
        """<article key="m/1"><title>Wrong</titel><year>2020</year></article>""",
        """<article key="m/2"><title>R&D.</title><year>2020</year></article>""",
        """<article key="m/3"><title>a < b</title><year>2020</year></article>""",
        """<article key="m/4"><!DOCTYPE x [<!ENTITY y "z">]><title>&y;</title></article>""",
        """<article key="m/5" key="m/5"><title>Twice.</title><year>2020</year></article>""",
        art("m/ok")
      )
    )
    assertBalanced(r, 6)
    assertEquals(keysKept(r), Set("m/ok"))
    assert(
      Out.rejects(r).forall(x => Set("malformed-xml", "undefined-entity").contains(x.reason)),
      Out.rejects(r).map(_.reason).toString
    )
    assert(Out.rejects(r).forall(_.raw.nonEmpty), "every reject keeps its source text")
  }

  // ---- Boundaries -----------------------------------------------------------------------------

  /** Valid XML with the tricky-but-safe shapes: entities, '>' in attributes, inline markup. */
  private val splitFixture: String =
    """<?xml version="1.0" encoding="ISO-8859-1"?>
      |<!DOCTYPE dblp [ <!ENTITY v "Venue"> ]>
      |<dblp>
      |<article key="s/1" note="a>b"><author>J&oacute;n</author><title>On <i>x</i>.</title><year>2001</year></article>
      |<book key="s/2"><title>article www</title><year>2002</year><publisher>&v;</publisher></book>
      |<www key="s/3"><title>Home</title></www>
      |<proceedings key="s/4"><title>Proc</title><year>2004</year></proceedings>
      |<article key="s/5"/>
      |</dblp>
      |""".stripMargin

  test("xml: the real record reader keeps each record once at every split point of a tricky file") {
    val base = fresh("every-byte-reader")
    assertEverySplitPointKeepsRecords(write(base, "in.xml", splitFixture))
  }

  test("xml: a real job with a split boundary at every byte equals the same job with one split") {
    val input = write(fresh("every-byte-input"), "in.xml", splitFixture)
    val whole = j01(fresh("every-byte-whole"), input)
    val splitBase = fresh("every-byte-split")
    val splitConf = splitting(splitBase, 1L, sortMb = 1)
    val submitted = org.apache.hadoop.mapreduce.Job.getInstance(splitConf)
    org.apache.hadoop.mapreduce.lib.input.FileInputFormat
      .addInputPath(submitted, new org.apache.hadoop.fs.Path(input.toUri))
    val splits = new scholarchain.hadoop.dblp.DblpXmlInputFormat().getSplits(submitted)
    assert(
      splits.size >= splitFixture.length - 1,
      s"${splits.size} splits of ${splitFixture.length} bytes is not one per byte"
    )
    val split = j01(splitBase, input, configuration = Some(splitConf))
    assertBalanced(whole, 5)
    assertEquals(Out.scholar(split, Counters.Input), 5L, "no record lost or doubled")
    assertEquals(Out.logicalView(Seq(split)), Out.logicalView(Seq(whole)))
  }

  test("xml: a record cut at every byte of the final record is flagged, and earlier ones survive") {
    val prefix = dblp(art("cut/1"), art("cut/2")).stripSuffix("\n</dblp>\n") + "\n"
    val last = art("cut/3", title = "Cut here.")
    val c = conf(fresh("truncated-reader"))
    (0 to last.length).foreach { n =>
      val text = prefix + last.take(n)
      val base = fresh(s"cut-$n")
      val p = write(base, "in.xml", text)
      val found = readSplit(p, 0, text.length.toLong, c)
      assertEquals(found.take(2).map(_._2), Vector("complete", "complete"), s"cut $n")
      val tail = found.drop(2)
      val openTag = last.indexOf(' ') // the tag name "<article" is whole from here on
      if n < openTag then assertEquals(tail, Vector.empty, s"cut $n: no record has opened")
      else if n == last.length then assertEquals(tail.map(_._2), Vector("complete"), s"cut $n")
      else assertEquals(tail.map(_._2), Vector("truncated"), s"cut $n")
    }
  }

  test("xml: truncated final records reject as truncated-record through a job, with their text") {
    val body = dblp(art("tr/1")).stripSuffix("</dblp>\n")
    Seq(
      "in-tag" -> """<article mdate="2020-01-01" key="tr/2""",
      "in-title" -> """<article key="tr/2"><title>Half a tit""",
      "in-close" -> """<article key="tr/2"><title>T.</title><year>2020</year></artic"""
    ).foreach { (name, tail) =>
      val r = job(s"truncated-$name", body + tail)
      assertBalanced(r, 2)
      assertEquals(keysKept(r), Set("tr/1"), name)
      val rejected = Out.rejects(r)
      assertEquals(rejected.map(_.reason), Vector("truncated-record"), name)
      assertEquals(rejected.head.raw, tail, name)
    }
  }

  test("xml: a missing </dblp>, a missing <dblp>, and an empty record list lose nothing") {
    val noClose = job("no-close", "<dblp>\n" + art("x/1") + "\n")
    assertBalanced(noClose, 1)
    val noRoot = job("no-root", art("x/1") + art("x/2"))
    assertBalanced(noRoot, 2)
    assertEquals(keysKept(noRoot), Set("x/1", "x/2"))
    val onlyRoot = job("only-root", "<dblp></dblp>")
    assertBalanced(onlyRoot, 0)
  }

  test("xml: a record over the byte limit rejects alone, whatever its neighbours' sizes") {
    val base = fresh("too-large")
    val c = conf(base)
    c.setInt(ConfKeys.MaxRecordBytes, 300)
    val input = write(
      base,
      "in.xml",
      dblp(
        art("l/1"),
        art("l/big", title = "x" * 1000),
        art("l/2"),
        art("l/big2", title = "</title>" * 200),
        art("l/3")
      )
    )
    val r = j01(base, input, configuration = Some(c))
    assertBalanced(r, 5)
    assertEquals(keysKept(r), Set("l/1", "l/2", "l/3"))
    assertEquals(reasons(r), Vector.fill(2)("record-too-large"))
    assert(Out.rejects(r).forall(_.sourceOffset > 0), "the offset still locates it")
  }

  test("xml: a 2000-author record parses, and its authors stay in document order") {
    val authors = (1 to 2000).map(i => s"Person$i Surname$i")
    val r = job("many-authors", dblp(art("big/team", authors = authors)))
    assertBalanced(r, 1)
    val mentions = Out.mentions(r).sortBy(_.position)
    assertEquals(mentions.map(_.rawName), authors.toVector)
    assertEquals(mentions.map(_.position), (0 until 2000).toVector)
  }

  test("xml: UTF-8 documents read through --dblp-encoding UTF-8 keep multibyte text") {
    val base = fresh("utf8")
    val input = write(
      base,
      "in.xml",
      """<?xml version="1.0" encoding="UTF-8"?><dblp>""" +
        art("u8/1", title = "José 木 😀 مرحبا.", authors = Seq("José Ñandú", "李木")) + "</dblp>",
      UTF_8
    )
    val r = j01(base, input, extra = Seq("--dblp-encoding", "UTF-8"))
    assertBalanced(r, 1)
    assertEquals(Out.works(r).map(_.title), Vector("José 木 😀 مرحبا."))
    assertEquals(Out.mentions(r).sortBy(_.position).map(_.rawName), Vector("José Ñandú", "李木"))
  }

  test("xml: the whole chain over an adversarial file keeps every invariant, at many splits") {
    val xml = dblp(
      art("z/1", title = "<![CDATA[One & two]]>"),
      """<article key="z/bad"><title>Wrong</titel></article>""",
      """<article key="z/undefined"><title>&nope;</title><year>2020</year></article>""",
      """<www key="homepages/1"><author>Home</author><title>Home Page</title></www>""",
      art("z/2", title = "On <i>x</i>."),
      art("z/2", title = "Older.", mdate = "2001-01-01"),
      """<proceedings key="z/p"><editor>Ed Itor</editor><title>Proc</title></proceedings>""",
      art("z/3", authors = Seq("A B", "C D", "E F"), extra = "<ee>https://doi.org/10.1000/Z3</ee>")
    )
    val base = fresh("chain")
    val input = write(base, "in.xml", xml)
    val inputs = Map("dblp" -> Seq(input))
    val c = chain(base, inputs)
    assertInvariants(c.results)
    assertBalanced(c("J01-DblpExtract"), 8)

    val splitBase = fresh("chain-split")
    val split = chain(splitBase, inputs, configuration = Some(splitting(splitBase, 64L)))
    assertInvariants(split.results)
    assertEquals(
      Out.logicalView(split.results).view.filterKeys(_._1 == "J01-DblpExtract").toMap,
      Out.logicalView(c.results).view.filterKeys(_._1 == "J01-DblpExtract").toMap
    )
  }
