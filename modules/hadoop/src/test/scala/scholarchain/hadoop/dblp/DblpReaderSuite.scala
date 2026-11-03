package scholarchain.hadoop.dblp

import munit.FunSuite
import scholarchain.core.ids.StableHash
import scholarchain.hadoop.common.{RejectReason, Rejects}

import java.io.ByteArrayInputStream
import java.nio.charset.StandardCharsets.ISO_8859_1
import java.nio.file.{Files, Paths}

class DblpReaderSuite extends FunSuite:
  private val Prolog =
    """<?xml version="1.0" encoding="ISO-8859-1"?>
      |<!DOCTYPE dblp SYSTEM "dblp-2023-06-28.dtd" [
      |  <!-- an apostrophe in a comment doesn't matter, nor <article key="in-a-comment"> -->
      |  <!ENTITY venue "Test Conference">
      |  <!ENTITY stolen SYSTEM "file:///etc/hostname">
      |]>
      |<!-- <article key="also-in-a-comment"></article> -->
      |<dblp>
      |""".stripMargin

  private val Records = Seq(
    """<article mdate="2020-01-01" key="a/1"><author>A One</author><title>One.</title><year>2001</year></article>""",
    """<inproceedings mdate="2020-01-01" key="a/2"><author>B Two</author><title>Two
      |  Lines.</title><year>2002</year><booktitle>BT</booktitle></inproceedings>""".stripMargin,
    """<book mdate="2020-01-01" key="a/3"><title>Three.</title><year>2003</year></book>""",
    """<www key="a/4"><title>Home Page</title></www>""",
    """<data mdate="2020-01-01" key="a/5"><title>Five.</title></data>"""
  )

  private val Document = (Prolog + Records.mkString("\n") + "\n</dblp>\n").getBytes(ISO_8859_1)

  /** As the record reader does: the scanner always reads from the file's first byte. */
  private def scan(
      bytes: Array[Byte],
      start: Long,
      end: Long,
      maxRecord: Int = 1 << 20
  ): Vector[RawDblpRecord] =
    val s = new DblpRecordScanner(new ByteArrayInputStream(bytes), start, end, maxRecord)
    Iterator.continually(s.next()).takeWhile(_.isDefined).flatten.toVector

  private def doc(records: String*): Array[Byte] =
    ("<dblp>\n" + records.mkString("\n") + "\n</dblp>\n").getBytes(ISO_8859_1)

  private def whole(bytes: Array[Byte]) = scan(bytes, 0, bytes.length.toLong)

  private def assertEverySplit(bytes: Array[Byte]): Unit =
    val all = whole(bytes).map(r => r.offset -> new String(r.bytes, ISO_8859_1))
    (0 to bytes.length).foreach { split =>
      val parts = scan(bytes, 0, split.toLong) ++ scan(bytes, split.toLong, bytes.length.toLong)
      assertEquals(
        parts.map(r => r.offset -> new String(r.bytes, ISO_8859_1)),
        all,
        s"split $split"
      )
    }

  private def art(key: String) =
    s"""<article mdate="2020-01-01" key="$key"><title>T.</title><year>2020</year></article>"""

  // ---- What a record's content, or the space between records, can do -----------------------------

  test("D01 CDATA holding the record's close tag does not end the record") {
    val r = whole(
      doc("""<article key="a"><title><![CDATA[x </article> y]]></title></article>""", art("b"))
    )
    assertEquals(keys(r), Vector("a", "b"))
    assert(r.forall(_.complete))
    assert(new String(r(0).bytes, ISO_8859_1).endsWith("</title></article>"))
  }

  test("D02 a whole record inside CDATA is text") {
    val r = whole(
      doc(
        """<article key="a"><title><![CDATA[</article><article key="g"></article>]]></title></article>"""
      )
    )
    assertEquals(keys(r), Vector("a"))
  }

  test("D04 a comment or processing instruction inside a record cannot close it") {
    val r = whole(
      doc(
        """<article key="a"><!-- </article> --><?pi </article> ?><title>T</title></article>""",
        art("b")
      )
    )
    assertEquals(keys(r), Vector("a", "b"))
    assert(r.forall(_.complete))
  }

  test("D05 CDATA with an apostrophe between records swallows nothing") {
    assertEquals(
      keys(whole(doc(art("a"), "<![CDATA[ don't ]]>", art("b"), art("c")))),
      Vector("a", "b", "c")
    )
  }

  test("D06 a processing instruction or comment holding a record shape is not a record") {
    val bytes = doc(
      art("a"),
      """<?n <article key="g"></article> ?>""",
      """<!-- <book key="g"/> -->""",
      art("b")
    )
    assertEquals(keys(whole(bytes)), Vector("a", "b"))
  }

  test(
    "D07 a record with no close tag ends at the next record, incomplete, and costs only itself"
  ) {
    val r = whole(
      doc(
        """<article key="open"><title>Never closed.</title><year>2020</year>""",
        art("n"),
        art("l")
      )
    )
    assertEquals(r.map(_.complete), Vector(false, true, true))
    assertEquals(keys(r), Vector("open", "n", "l"))
  }

  test("D07 an unclosed child does not hide the next record") {
    val r = whole(doc("""<article key="open"><title>Never closed.""", art("n")))
    assertEquals(keys(r), Vector("open", "n"))
    assertEquals(r.map(_.complete), Vector(false, true))
  }

  test("D08 an unbalanced quote in an open tag costs that record only") {
    val r = whole(doc("""<article key="bad><title>Q.</title></article>""", art("n"), art("l")))
    assertEquals(r.size, 3)
    assertEquals(keys(r.tail), Vector("n", "l"))
  }

  test("D09 any element under the root is a record, whether or not its type is known") {
    val r = whole(
      doc(
        art("a"),
        """<software key="s"><title>T</title></software>""",
        """<ARTICLE key="u"></ARTICLE>"""
      )
    )
    assertEquals(r.map(_.tag), Vector("article", "software", "ARTICLE"))
  }

  test("a nested tag of the record's own name does not end it") {
    val r =
      whole(doc("""<book key="a"><title>The <book>Great</book> One</title></book>""", art("b")))
    assertEquals(keys(r), Vector("a", "b"))
    assert(r.forall(_.complete))
  }

  test("a mismatched close tag is left for the XML parser, and does not end the record early") {
    val r = whole(doc("""<article key="a"><title>Wrong</titel></article>""", art("b")))
    assertEquals(keys(r), Vector("a", "b"))
    assert(r.forall(_.complete))
    assert(parser.parse(new String(r(0).bytes, ISO_8859_1), Map.empty).isLeft)
  }

  private def scanner(text: String) =
    val bytes = text.getBytes(ISO_8859_1)
    new DblpRecordScanner(new ByteArrayInputStream(bytes), 0L, bytes.length.toLong, 1 << 20)

  extension (s: DblpRecordScanner)
    private def pipeNext: DblpRecordScanner =
      while s.next().isDefined do ()
      s

  test("a stream cut inside a tag name or a comment opens no record, and is flagged") {
    Seq("<artic", "<", "<!-- oh", "<?pi").foreach { tail =>
      val s = scanner(s"""<dblp><article key="a"></article>$tail""")
      assertEquals(s.next().map(_.complete), Some(true), tail)
      assertEquals(s.next(), None, tail)
      assert(s.endedInsideMarkup, tail)
    }
  }

  test("a record cut at every byte, through its close tag, is incomplete until its last byte") {
    val record = art("cut")
    val prefix = "<dblp>\n" + art("first") + "\n"
    (record.indexOf(' ') until record.length).foreach { n =>
      val found = whole((prefix + record.take(n)).getBytes(ISO_8859_1))
      assertEquals(found.map(_.complete), Vector(true, false), s"cut at $n")
    }
    assertEquals(whole((prefix + record).getBytes(ISO_8859_1)).map(_.complete), Vector(true, true))
  }

  test(
    "P04 an unterminated comment inside a record is flagged, by one split only, at every split"
  ) {
    val bytes = doc("""<article key="a"><!-- oops<title>T.</title></article>""", art("b"))
    val comment = bytes.indexOfSlice("<!--".getBytes(ISO_8859_1))
    assert(scanner(new String(bytes, ISO_8859_1)).pipeNext.endedInsideMarkup)
    (0 to bytes.length).foreach { split =>
      def flagged(from: Long, to: Long) =
        val s = new DblpRecordScanner(new ByteArrayInputStream(bytes), from, to, 1 << 20)
        while s.next().isDefined do ()
        s.endedInsideMarkup
      val flags = Seq(flagged(0, split.toLong), flagged(split.toLong, bytes.length.toLong))
      assertEquals(flags.count(identity), 1, s"split $split")
      assertEquals(flags.head, comment < split, s"split $split")
    }
  }

  test("P04 unterminated CDATA and instructions inside a record are flagged too") {
    Seq("<![CDATA[ oops", "<?oops").foreach { opener =>
      val s = scanner(s"""<dblp><article key="a">$opener<title>T.</title></article></dblp>""")
      assertEquals(s.next().map(_.complete), Some(false), opener)
      assertEquals(s.next(), None, opener)
      assert(s.endedInsideMarkup, opener)
    }
  }

  test("P06 a stray declaration with an apostrophe costs no later record, between or in records") {
    assertEquals(
      keys(whole(doc(art("a"), "<!NOTE don't>", art("b"), art("c")))),
      Vector("a", "b", "c")
    )
    val r = whole(doc("""<article key="a"><!NOTE don't><title>T</title></article>""", art("b")))
    assertEquals(keys(r), Vector("a", "b"))
    assert(r.forall(_.complete))
    assertEquals(keys(whole(doc(art("a"), "<!DOCTYPE don't>", art("b")))), Vector("a", "b"))
    assertEquals(keys(whole(doc(art("a"), "<!-x don't>", art("b")))), Vector("a", "b"))
  }

  test("a real DOCTYPE keeps its quotes and subset: `>` in a value does not end it") {
    val bytes =
      """<!DOCTYPE d [ <!ENTITY e "a>b"> <!-- it's --> ]><dblp><book key="a"/></dblp>"""
        .getBytes(ISO_8859_1)
    assertEquals(
      whole(bytes).map(_.offset),
      Vector(bytes.indexOfSlice("<book".getBytes(ISO_8859_1)).toLong)
    )
  }

  test("known limit: an unbalanced quote in a real DOCTYPE swallows the file, and is flagged") {
    val s = scanner("""<!DOCTYPE dblp don't><dblp><book key="a"/></dblp>""")
    assertEquals(s.next(), None)
    assert(s.endedInsideMarkup)
  }

  test("P07 a first element with a key or mdate attribute is a record, not the root") {
    val r =
      whole(s"""<software key="s"><title>T</title></software>${art("x")}""".getBytes(ISO_8859_1))
    assertEquals(r.map(_.tag), Vector("software", "article"))
    val m = whole(s"""<software mdate="2020-01-01"></software>${art("x")}""".getBytes(ISO_8859_1))
    assertEquals(m.map(_.tag), Vector("software", "article"))
    assertEquals(
      keys(whole(s"<bibliography>${art("a")}</bibliography>".getBytes(ISO_8859_1))),
      Vector("a")
    )
  }

  test("the root cut at the end of the input is flagged, and is never a record") {
    Seq("<dblp", "<dblp ", """<dblp x="1""", "<bibliography ").foreach { text =>
      val s = scanner(text)
      assertEquals(s.next(), None, text)
      assert(s.endedInsideMarkup, text)
    }
    val after = scanner(s"""<dblp>${art("a")}<dblp """)
    assertEquals(after.next().map(_.tag), Some("article"))
    assertEquals(after.next(), None)
    assert(after.endedInsideMarkup)
  }

  test("known limit, pinned: a nested key or mdate attribute splits its record") {
    val cite = whole(
      doc(
        """<article key="a"><title>See <cite key="b">ref</cite>.</title><year>2020</year></article>""",
        art("next")
      )
    )
    assertEquals(cite.map(_.tag), Vector("article", "cite", "year", "article"))
    assertEquals(cite.map(_.complete), Vector(false, true, true, true))
    val note = whole(
      doc(
        """<article key="a"><title>T.</title><note mdate="2020-01-01">n</note><year>2020</year></article>"""
      )
    )
    assertEquals(note.map(_.tag), Vector("article", "note", "year"))
  }

  test(
    "P12 scanning is linear: deep nesting with unmatched closes takes well under a second a MB"
  ) {
    def scanSeconds(n: Int): Double =
      val out = new java.io.ByteArrayOutputStream()
      out.write("""<dblp><article key="a">""".getBytes(ISO_8859_1))
      out.write("<a>".repeat(n).getBytes(ISO_8859_1))
      out.write("</b>".repeat(n).getBytes(ISO_8859_1))
      out.write("</article></dblp>".getBytes(ISO_8859_1))
      val started = System.nanoTime()
      val r = whole(out.toByteArray, max = 1024)
      assertEquals(r.map(_.complete), Vector(true))
      assert(r.head.tooLarge)
      (System.nanoTime() - started) / 1e9
    scanSeconds(20000)
    assert(scanSeconds(200000) < 5.0)
  }

  test("own-name nesting still balances, and a child left open cannot delay the record's close") {
    val r = whole(doc("""<book key="a"><book>x<book/><book>y</book></book></book>""", art("b")))
    assertEquals(keys(r), Vector("a", "b"))
    assert(r.forall(_.complete))
    val open = whole(doc("""<article key="a"><title>Unclosed</article>""", art("b")))
    assertEquals(open.map(_.complete), Vector(true, true))
    assert(parser.parse(new String(open(0).bytes, ISO_8859_1), Map.empty).isLeft)
  }

  test("a huge open tag loses no byte of its record, and holds no more than a bounded buffer") {
    val text = s"""<article key="a" x="${"y" * (2 * 1024 * 1024)}"><title>T</title></article>"""
    val r = whole(doc(text, art("b")), max = 8 * 1024 * 1024)
    assertEquals(keys(r), Vector("a", "b"))
    assertEquals(new String(r(0).bytes, ISO_8859_1), text)
    val small = whole(doc(text, art("b")), max = 100)
    assert(small(0).tooLarge)
    assertEquals(small(0).byteCount, text.length.toLong)
    assertEquals(small(0).sha256, Some(StableHash.textSha256(text)))
    assertEquals(small(1).tag, "article")
  }

  test("markup checks: ASCII-compatible encodings pass, and the rest do not") {
    Seq("ISO-8859-1", "UTF-8", "US-ASCII", "windows-1252").foreach { n =>
      assert(DblpXmlInputFormat.asciiCompatible(java.nio.charset.Charset.forName(n)), n)
    }
    Seq("UTF-16", "UTF-16LE", "UTF-16BE", "UTF-32", "IBM037").foreach { n =>
      assert(!DblpXmlInputFormat.asciiCompatible(java.nio.charset.Charset.forName(n)), n)
    }
  }

  test("a clean end is not flagged, and a whole record name or an attribute does open a record") {
    val clean = scanner("""<dblp><article key="a"></article></dblp>""")
    clean.next()
    assertEquals(clean.next(), None)
    assert(!clean.endedInsideMarkup)
    Seq("<article", """<software key="b""").foreach { tail =>
      val s = scanner(s"""<dblp><article key="a"></article>$tail""")
      s.next()
      assertEquals(s.next().map(_.complete), Some(false), tail)
      assert(!s.endedInsideMarkup, tail)
    }
  }

  test("D18 a record over the limit carries its full size and a checksum of all its bytes") {
    val text = s"""<article key="big"><title>${"x" * 500}</title></article>"""
    val r = whole(("<dblp>" + text + "</dblp>").getBytes(ISO_8859_1), max = 100).head
    assert(r.tooLarge)
    assertEquals(r.byteCount, text.length.toLong)
    assertEquals(r.sha256, Some(StableHash.textSha256(text)))
    assert(new String(r.preview, ISO_8859_1).startsWith("""<article key="big">"""))
    assert(r.preview.length <= 1024)
  }

  // ---- Split independence ------------------------------------------------------------------------

  test("D10 a comment holding a record shape gives the same records at every split point") {
    assertEverySplit(
      doc(art("a"), """<!-- <article key="g"><title>G</title></article> -->""", art("b"))
    )
  }

  test("D11 CDATA holding a record shape gives the same records at every split point") {
    assertEverySplit(
      doc(
        """<article key="a"><title><![CDATA[<book key="g"></book>]]></title></article>""",
        art("b")
      )
    )
  }

  test("D12 a nested record-type tag gives the same records at every split point") {
    assertEverySplit(
      doc("""<article key="a"><title>The <book>Great</book> Gatsby.</title></article>""", art("b"))
    )
  }

  test("D13 a record with no close tag gives the same records at every split point") {
    assertEverySplit(doc("""<article key="open"><title>Never closed.</title>""", art("n")))
  }

  test("a record shape in a DOCTYPE's quoted entity value is not a record") {
    val bytes =
      """<!DOCTYPE d [ <!ENTITY e "<article key='g'>"> ]><dblp><book key="a"/></dblp>""".getBytes(
        ISO_8859_1
      )
    assertEquals(whole(bytes).map(_.tag), Vector("book"))
    assertEverySplit(bytes)
  }

  private def whole(bytes: Array[Byte], max: Int): Vector[RawDblpRecord] =
    scan(bytes, 0, bytes.length.toLong, max)

  // ---- Entities ----------------------------------------------------------------------------------

  test("D03 CDATA, comments, and instructions are not scanned for entity references") {
    assertEquals(
      DblpEntities
        .resolve("<a><![CDATA[AT&T; &eacute;]]><!-- &x; --><?p &y; ?>&eacute;</a>", Map.empty),
      Right("<a><![CDATA[AT&T; &eacute;]]><!-- &x; --><?p &y; ?>&#233;</a>")
    )
    val r = parser.parse(
      """<article key="a"><title><![CDATA[AT&T; caf&eacute;]]></title></article>""",
      Map.empty
    )
    assertEquals(r.toOption.flatMap(_.title), Some("AT&T; caf&eacute;"))
  }

  test("D14 an entity declared only inside a comment is not declared") {
    assertEquals(
      DblpEntities.declaredIn("""<!-- <!ENTITY h "x"> --><!ENTITY r "y">"""),
      Map("r" -> "y")
    )
  }

  test("D15 a declared value is text: it cannot close an attribute or inject one") {
    val declared = Map("inj" -> "\" mdate=\"9999-12-31")
    val r =
      parser.parse("""<article key="k&inj;"><title>T</title></article>""", declared).toOption.get
    assertEquals(r.mdate, None)
    assertEquals(r.key, Some("k\" mdate=\"9999-12-31"))
  }

  test("a declared value with a bare ampersand is malformed XML, and rejects its record") {
    val r =
      parser.parse("""<article key="a"><title>&bad;</title></article>""", Map("bad" -> "A & B"))
    assertEquals(r.left.toOption.map(_.reason), Some(RejectReason.MalformedXml))
  }

  test("a declared value keeps its character references") {
    val r =
      parser.parse("""<article key="a"><title>&e;</title></article>""", Map("e" -> "caf&#233;"))
    assertEquals(r.toOption.flatMap(_.title), Some("café"))
  }

  test("D16 expansion past the cap is refused as too large") {
    val declared = Map("big" -> "x" * 1000)
    val text = s"""<article key="a"><title>${"&big;" * 50}</title></article>"""
    assertEquals(
      parser.parse(text, declared, 4096).left.toOption.map(_.reason),
      Some(RejectReason.RecordTooLarge)
    )
    assert(parser.parse(text, declared, 1000000).isRight, "under the cap it expands")
  }

  test("the XML declaration's encoding is read, and a byte order mark does not hide it") {
    def enc(s: String) = DblpEntities.declaredEncoding(s.getBytes(ISO_8859_1))
    assertEquals(enc("""<?xml version="1.0" encoding="UTF-8"?><dblp>"""), Some("UTF-8"))
    assertEquals(enc("""<?xml version='1.0' encoding='ISO-8859-1'?><dblp>"""), Some("ISO-8859-1"))
    assertEquals(enc("ï»¿<?xml encoding=\"UTF-8\"?>"), Some("UTF-8"))
    assertEquals(enc("<dblp>"), None)
  }

  private def keys(r: Vector[RawDblpRecord]): Vector[String] =
    r.map(x => """key="([^"]+)"""".r.findFirstMatchIn(new String(x.bytes, ISO_8859_1)).get.group(1))

  test("finds every top-level record and skips the DOCTYPE subset, comments, and booktitle") {
    val found = scan(Document, 0, Document.length.toLong)
    assertEquals(found.map(_.tag), Vector("article", "inproceedings", "book", "www", "data"))
    assertEquals(keys(found), Vector("a/1", "a/2", "a/3", "a/4", "a/5"))
    assert(found.forall(_.complete))
    assertEquals(new String(found(0).bytes, ISO_8859_1), Records(0))
    assertEquals(new String(found(1).bytes, ISO_8859_1), Records(1))
  }

  test("every possible split point gives each record to exactly one scanner") {
    val whole = scan(Document, 0, Document.length.toLong)
    (0 to Document.length).foreach { split =>
      val left = scan(Document, 0, split.toLong)
      val right = scan(Document, split.toLong, Document.length.toLong)
      assertEquals(
        (left ++ right).map(r => r.offset -> new String(r.bytes, ISO_8859_1)),
        whole.map(r => r.offset -> new String(r.bytes, ISO_8859_1)),
        s"split at byte $split"
      )
    }
  }

  test("three way splits at every pair of a coarse grid also keep every record once") {
    val whole = scan(Document, 0, Document.length.toLong).map(_.offset)
    val grid = 0 to Document.length by 37
    for
      a <- grid
      b <- grid if b >= a
    do
      val all =
        scan(Document, 0, a.toLong) ++ scan(Document, a.toLong, b.toLong) ++
          scan(Document, b.toLong, Document.length.toLong)
      assertEquals(all.map(_.offset), whole, s"splits at $a and $b")
  }

  test("the first record offset ignores record-shaped text in the prolog's comments") {
    val first = DblpRecordScanner.firstRecordOffset(Document, Document.length).get
    assertEquals(first, Document.indexOfSlice("<article mdate".getBytes(ISO_8859_1)).toLong)
    assertEquals(
      DblpRecordScanner.firstRecordOffset("<dblp></dblp>".getBytes(ISO_8859_1), 13),
      None
    )
  }

  test("a record that a split boundary passes through is read whole, past the boundary") {
    val second = Document.indexOfSlice("<inproceedings".getBytes(ISO_8859_1))
    val boundary = second + 20L
    val left = scan(Document, 0, boundary)
    assertEquals(keys(left), Vector("a/1", "a/2"))
    assert(left.last.complete)
    assertEquals(
      keys(scan(Document, boundary, Document.length.toLong)),
      Vector("a/3", "a/4", "a/5")
    )
  }

  test("a record cut by the end of the stream is reported as incomplete") {
    val cut = Document.take(Document.indexOfSlice("<title>Three".getBytes(ISO_8859_1)) + 8)
    val found = scan(cut, 0, cut.length.toLong)
    assertEquals(found.last.tag, "book")
    assert(!found.last.complete)
    assert(found.init.forall(_.complete))
  }

  test("a record over the size limit is flagged and its bytes are not held") {
    val big =
      s"""<dblp><article key="big"><title>${"x" * 500}</title></article><book key="b"/></dblp>"""
    val found = scan(big.getBytes(ISO_8859_1), 0, big.length.toLong, maxRecord = 100)
    assert(found(0).tooLarge)
    assertEquals(found(0).bytes.length, 0)
    assertEquals(found(1).tag, "book", "the next record still parses")
    assert(found(1).complete)
  }

  test("the real samples hold the record counts in the dataset manifest") {
    val samples = Paths.get("../../datasets/samples")
    val sample = Files.readAllBytes(samples.resolve("dblp/dblp-sample.xml"))
    assertEquals(scan(sample, 0, sample.length.toLong).size, 63)
    val synthetic = Files.readAllBytes(samples.resolve("synthetic/dblp-edge-cases.xml"))
    assertEquals(scan(synthetic, 0, synthetic.length.toLong).size, 13)
  }

  private val parser = new DblpRecordParser

  test("parser extracts key, record type, author order, venue fields, ee links, and URL") {
    val xml =
      """<inproceedings mdate="2023-05-01" key="conf/x/A23" publtype="informal">
        |<author orcid="0000-0002-1825-0097">Josiah Carberry</author>
        |<author>Bo Li 0007</author>
        |<title>On <i>Italic</i> and H<sub>2</sub>O.</title>
        |<booktitle>CONF</booktitle><year>2023</year>
        |<ee type="oa">https://doi.org/10.5555/X</ee><ee>https://example.org/a</ee>
        |<crossref>conf/x/2023</crossref><url>db/conf/x/x2023.html#A23</url>
        |</inproceedings>""".stripMargin
    val r = parser.parse(xml, Map.empty).toOption.get
    assertEquals(r.tag, "inproceedings")
    assertEquals(r.key, Some("conf/x/A23"))
    assertEquals(r.publtype, Some("informal"))
    assertEquals(r.authors.map(_.name), Seq("Josiah Carberry", "Bo Li 0007"))
    assertEquals(r.authors.map(_.orcid), Seq(Some("0000-0002-1825-0097"), None))
    assertEquals(r.title, Some("On Italic and H2O."))
    assertEquals(r.booktitle, Some("CONF"))
    assertEquals(r.crossref, Some("conf/x/2023"))
    assertEquals(r.ee, Seq("https://doi.org/10.5555/X", "https://example.org/a"))
    assertEquals(r.urls, Seq("db/conf/x/x2023.html#A23"))
  }

  test("multiline titles collapse to one line") {
    val xml = "<article key=\"a\"><title>First\n   second\n\tthird.</title></article>"
    assertEquals(parser.parse(xml, Map.empty).toOption.get.title, Some("First second third."))
  }

  test("named Latin-1 entities, numeric references, and combining marks become one NFC string") {
    val named = """<article key="a"><author>J&oacute;n P&auml;tzold</author></article>"""
    val decimal = """<article key="b"><author>J&#243;n P&#228;tzold</author></article>"""
    val combining = """<article key="c"><author>Jo&#769;n Pa&#776;tzold</author></article>"""
    val expected = "Jón Pätzold"
    assertEquals(parser.parse(named, Map.empty).toOption.get.authors.head.name, expected)
    assertEquals(parser.parse(decimal, Map.empty).toOption.get.authors.head.name, expected)
    assertEquals(parser.parse(combining, Map.empty).toOption.get.authors.head.name, expected)
  }

  test("characters outside Latin-1 arrive through numeric references") {
    val xml = """<article key="a"><title>Pawe&#322; &#8230; &#26408;.</title></article>"""
    assertEquals(parser.parse(xml, Map.empty).toOption.get.title, Some("Paweł … 木."))
  }

  test("an undefined entity rejects the record and names the entity") {
    val xml = """<article key="a"><author>A &notanentity; B</author></article>"""
    assertEquals(
      parser.parse(xml, Map.empty).left.toOption.map(_.reason),
      Some(RejectReason.UndefinedEntity)
    )
    assertEquals(DblpEntities.resolve(xml, Map.empty), Left("notanentity"))
  }

  test("malformed XML rejects the record without throwing") {
    val r = parser.parse("<article key=\"a\"><title>unclosed</article>", Map.empty)
    assertEquals(r.left.toOption.map(_.reason), Some(RejectReason.MalformedXml))
  }

  test("entities declared in the file prolog are resolved; external ones never are") {
    val prolog = DblpEntities.prologOf(Document, Document.length, ISO_8859_1)
    val declared = DblpEntities.declaredIn(prolog)
    assertEquals(declared, Map("venue" -> "Test Conference"))
    val ok = parser.parse("""<article key="a"><journal>&venue;</journal></article>""", declared)
    assertEquals(ok.toOption.flatMap(_.journal), Some("Test Conference"))
    val stolen = parser.parse("""<article key="a"><title>&stolen;</title></article>""", declared)
    assertEquals(stolen.left.toOption.map(_.reason), Some(RejectReason.UndefinedEntity))
  }

  test("an entity value holding markup or another entity is not expanded, so cannot grow") {
    val declared = DblpEntities.declaredIn(
      """<!ENTITY a "x"><!ENTITY b "&a;&a;"><!ENTITY c "<i>y</i>">"""
    )
    assertEquals(declared, Map("a" -> "x"))
  }

  test("missing optional fields are absent, not errors") {
    val r = parser.parse("""<article key="a"></article>""", Map.empty).toOption.get
    assertEquals(r.title, None)
    assertEquals(r.year, None)
    assertEquals(r.authors, Seq.empty)
    assertEquals(r.ee, Seq.empty)
    assertEquals(r.urls, Seq.empty)
    assertEquals(r.mdate, None)
  }

  test("a repeated author keeps both slots, in order") {
    val xml =
      """<article key="a"><author>Same Name</author><author>Other</author><author>Same Name</author></article>"""
    val r = parser.parse(xml, Map.empty).toOption.get
    assertEquals(r.authors.map(_.name), Seq("Same Name", "Other", "Same Name"))
  }

  test("the record value round trips its status and declared entities") {
    val encoded = DblpRecordValue.encode(DblpRecordValue.Complete, Seq("a\tb", "c\td"), "<x>\n</x>")
    val d = DblpRecordValue.decode(encoded)
    assertEquals(d.status, DblpRecordValue.Complete)
    assertEquals(d.declared, Map("a" -> "b", "c" -> "d"))
    assertEquals(d.xml, "<x>\n</x>")
  }
