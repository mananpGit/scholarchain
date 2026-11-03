package scholarchain.tests.hadoop

import scholarchain.core.model.*
import scholarchain.hadoop.common.*
import scholarchain.hadoop.dblp.DblpRecordScanner
import scholarchain.hadoop.pipeline.JobResult

import java.io.{ByteArrayInputStream, ByteArrayOutputStream}
import java.nio.charset.StandardCharsets.{ISO_8859_1, UTF_16LE, UTF_8}
import java.nio.file.{Files, Path}
import java.security.MessageDigest
import java.util.zip.GZIPOutputStream
import scala.jdk.CollectionConverters.*
import scala.util.Using

/** The rewritten record scanner, the bounded line reader, encoding selection, and output reuse. A
  * test named "accepted limit" pins behaviour the README lists as a known limit, not desired
  * behaviour: a future fix of that limit should have to change the pin.
  */
class NewSurfaceProbesSuite extends AdversarialSuite:
  private def keysKept(r: JobResult): Set[String] = Out.works(r).map(_.sourceWorkKey).toSet

  private def job(name: String, xml: String): JobResult =
    val base = fresh(name)
    j01(base, write(base, "in.xml", xml))

  private def detail(r: JobResult, name: String): Long = Out.counter(r, Counters.Detail, name)

  private val Ended = "DBLP_INPUT_ENDED_INSIDE_MARKUP"

  private def line(id: String, title: String = "T"): String =
    s"""{"id":"$id","title":"$title","publication_year":2020}"""

  // ---- Scanner ---------------------------------------------------------------------------------

  // README, "Known limits of the scanner": a nested element with a key or mdate attribute splits
  // its record, because it cannot be told from a missing close tag.
  test("P01 accepted limit: a nested element with a key attribute splits its record into four") {
    val r = job(
      "p01",
      dblp(
        """<article key="a"><title>See <cite key="b">ref</cite>.</title><year>2020</year></article>""",
        art("next")
      )
    )
    assertEquals(Out.scholar(r, Counters.Input), 4L, "article, cite, year, and next")
    assertEquals(keysKept(r), Set("next"))
    val byReason = Out.rejects(r).groupMap(_.reason)(_.raw)
    assertEquals(byReason.keySet, Set("truncated-record", "unsupported-record-type"))
    assertEquals(byReason("truncated-record").size, 1)
    assert(byReason("truncated-record").head.startsWith("""<article key="a">"""))
    assertEquals(
      byReason("unsupported-record-type").map(_.takeWhile(_ != ' ').takeWhile(_ != '>')).toSet,
      Set("<cite", "<year")
    )
    assertEquals(byReason("unsupported-record-type").size, 2)
  }

  // README, "Known limits of the scanner", as for P01.
  test(
    "P02 accepted limit: a nested element with an mdate attribute splits its record into three"
  ) {
    val r = job(
      "p02",
      dblp(
        """<article key="a"><title>T.</title><note mdate="2020-01-01">n</note><year>2020</year></article>"""
      )
    )
    assertEquals(Out.scholar(r, Counters.Input), 3L, "article, note, and year")
    assertEquals(Out.works(r), Vector.empty)
    assertEquals(
      Out.rejects(r).map(_.reason).sorted,
      Vector("truncated-record", "unsupported-record-type", "unsupported-record-type")
    )
  }

  test(
    "P03 the named limit: an absorbed successor is refused with its host, and the scan recovers"
  ) {
    val r = job(
      "p03",
      dblp(
        """<article key="a"><title>Unclosed.</title><year>2020</year>""",
        """<article><title>Absorbed.</title><year>2020</year></article>""",
        art("c")
      )
    )
    assertEquals(keysKept(r), Set("c"), "the record after the absorbed one survives")
    assertEquals(Out.scholar(r, Counters.Input), 2L)
    val rejected = Out.rejects(r)
    assertEquals(rejected.size, 1)
    assert(rejected.head.raw.contains("Absorbed."), "the absorbed text stays visible in the reject")
  }

  // README, "Known limits of the scanner": an unterminated comment, instruction, or CDATA section
  // inside a record swallows the rest of the file. The counter is the signal.
  test(
    "P04 accepted limit: an unterminated comment in a record swallows the rest, with the counter"
  ) {
    val r = job(
      "p04",
      dblp(
        """<article key="a"><!-- oops<title>T.</title><year>2020</year></article>""",
        art("b"),
        art("c")
      )
    )
    assertEquals(Out.scholar(r, Counters.Input), 1L, "b and c were never read as records")
    assertEquals(Out.rejects(r).map(_.reason), Vector("truncated-record"))
    assertEquals(detail(r, Ended), 1L)
    assertEquals(keysKept(r), Set.empty[String], "no later record is kept")
    assert(
      Out.rejects(r).head.raw.contains("""key="c""""),
      "what was swallowed stays visible in the reject"
    )
  }

  test("P05 an unterminated comment, instruction, or CDATA between records sets the counter") {
    Seq("comment" -> "<!-- oops", "instruction" -> "<?oops", "cdata" -> "<![CDATA[ oops").foreach {
      (name, opener) =>
        val r = job(s"p05-$name", dblp(art("a"), opener, art("b")))
        assertEquals(Out.scholar(r, Counters.Input), 1L, name)
        assertEquals(detail(r, Ended), 1L, name)
    }
  }

  test("P06 a malformed declaration with an apostrophe between records costs no later record") {
    val r = job(
      "p06",
      dblp(art("a"), "<!NOTE don't>", art("b"), art("c", title = "It's fine."), art("d"))
    )
    assertEquals(keysKept(r), Set("a", "b", "c", "d"))
  }

  test("P07 a rootless file starting with an unknown record type loses nothing") {
    val r = job(
      "p07",
      """<software key="s"><title>Tool.</title><year>2020</year></software>""" + art("x")
    )
    assertEquals(Out.scholar(r, Counters.Input), 2L, "the software record and the article")
    assertEquals(Out.reasonCount(r, "unsupported-record-type"), 1L)
    assertEquals(keysKept(r), Set("x"))
  }

  test("P08 a custom root element, and two concatenated documents, read every record") {
    val custom = job("p08-custom", s"<bibliography>${art("a")}${art("b")}</bibliography>")
    assertEquals(keysKept(custom), Set("a", "b"))
    assertEquals(Out.scholar(custom, Counters.Input), 2L)
    val joined = job(
      "p08-joined",
      """<?xml version="1.0"?>""" + dblp(art("a")) + """<?xml version="1.0"?>""" + dblp(art("b"))
    )
    assertEquals(keysKept(joined), Set("a", "b"))
    assertEquals(Out.scholar(joined, Counters.Input), 2L)
  }

  test("P09 a record tag nested in its own type stays one record, at every split point") {
    val xml = dblp(
      """<article key="a"><title>x <article>y</article> z.</title><year>2020</year></article>""",
      art("b")
    )
    val r = job("p09", xml)
    assertEquals(Out.scholar(r, Counters.Input), 2L)
    assertEquals(Out.works(r).find(_.sourceWorkKey == "a").map(_.title), Some("x y z."))
    assertEverySplitPointKeepsRecords(write(fresh("p09-split"), "in.xml", xml))
  }

  test("P10 markup straddling the scanner's 64 KiB buffer is read the same at every alignment") {
    val tail =
      """<title>T<![CDATA[]]]>x<!-- -- -->y<?p ?>.</title><a<b></b></a><year>2020</year></article>"""
    (65480 to 65580).foreach { padding =>
      val text = "<dblp>\n" + " " * padding + """<article key="a">""" + tail +
        """<article key="b"/></dblp>"""
      val bytes = text.getBytes(ISO_8859_1)
      val scanner =
        new DblpRecordScanner(new ByteArrayInputStream(bytes), 0L, Long.MaxValue, 1 << 20)
      val found = Iterator.continually(scanner.next()).takeWhile(_.isDefined).flatten.toVector
      assertEquals(found.map(_.tag), Vector("article", "article"), s"padding $padding")
      assert(found.head.complete, s"padding $padding")
      assertEquals(
        new String(found.head.bytes, ISO_8859_1),
        """<article key="a">""" + tail,
        s"padding $padding"
      )
    }
  }

  test("P11 a too-large reject's checksum is of the record's bytes in the file, and locates it") {
    val base = fresh("p11")
    val c = conf(base)
    c.setInt(ConfKeys.MaxRecordBytes, 200)
    val big = art("big", title = "café " * 200)
    val input = write(base, "in.xml", dblp(art("a"), big, art("b")))
    val r = j01(base, input, configuration = Some(c))
    assertEquals(keysKept(r), Set("a", "b"))
    val rejected = Out.rejects(r).find(_.reason == "record-too-large").get
    val digest = MessageDigest.getInstance("SHA-256").digest(big.getBytes(ISO_8859_1))
    assertEquals(rejected.rawSha256, "sha256:" + digest.map(b => f"${b & 0xff}%02x").mkString)
    val all = Files.readAllBytes(input)
    assertEquals(
      new String(all, rejected.sourceOffset.toInt, 8, ISO_8859_1),
      "<article",
      "the offset points at the record"
    )
    assert(rejected.rawTruncated)
  }

  test("P12 a deeply nested record takes linear time in the scanner") {
    def deep(n: Int): Array[Byte] =
      val out = new ByteArrayOutputStream()
      out.write("""<dblp><article key="a">""".getBytes(ISO_8859_1))
      out.write("<a>".repeat(n).getBytes(ISO_8859_1))
      out.write("</b>".repeat(n).getBytes(ISO_8859_1))
      out.write("</article></dblp>".getBytes(ISO_8859_1))
      out.toByteArray
    def scan(bytes: Array[Byte]): Vector[scholarchain.hadoop.dblp.RawDblpRecord] =
      val scanner = new DblpRecordScanner(new ByteArrayInputStream(bytes), 0L, Long.MaxValue, 1024)
      Iterator.continually(scanner.next()).takeWhile(_.isDefined).flatten.toVector

    /** The quickest of three, which is the run least disturbed by other work on the machine. */
    def seconds(bytes: Array[Byte]): Double =
      (1 to 3).map { _ =>
        val started = System.nanoTime()
        val found = scan(bytes)
        val taken = (System.nanoTime() - started) / 1e9
        assertEquals(found.map(_.complete), Vector(true), "the record's own close tag ends it")
        taken
      }.min
    val small = deep(100000)
    val large = deep(400000)
    seconds(small) // warm up
    val smallTime = seconds(small)
    val largeTime = seconds(large)
    // Four times the input: about 4 times the time if linear, and about 16 if quadratic. Below the
    // floor the measurement is mostly noise, and a quadratic scan is far above it at this size.
    assert(
      largeTime < 1.0 || largeTime < smallTime * 10,
      s"100,000 tag pairs took $smallTime s, and 400,000 took $largeTime s"
    )
  }

  test("P12b a nested tag of the record's own name left unclosed gives truncated-record") {
    val r = job(
      "p12b",
      dblp(
        """<article key="a"><title>x <article>y</title><year>2020</year></article>""",
        art("next")
      )
    )
    assertEquals(Out.scholar(r, Counters.Input), 2L)
    assertEquals(keysKept(r), Set("next"))
    assertEquals(Out.rejects(r).map(_.reason), Vector("truncated-record"))
  }

  // ---- Encoding --------------------------------------------------------------------------------

  private def failure(run: => Any): String =
    intercept[IllegalStateException] { run }.getMessage

  test("P13 a declared UTF-16 document in ASCII-compatible bytes fails the job with its cause") {
    val base = fresh("p13")
    val input =
      write(base, "in.xml", """<?xml version="1.0" encoding="UTF-16"?>""" + dblp(art("a")))
    val message = failure(j01(base, input))
    assert(message.contains("UTF-16"), message)
  }

  test("P14 UTF-16 bytes with no byte order mark or declaration fail rather than read as empty") {
    val base = fresh("p14")
    val input = write(base, "in.xml", dblp(art("a")), UTF_16LE)
    val message = failure(j01(base, input))
    assert(message.contains("UTF-16"), message)
  }

  test("P15 an unsupported declared encoding and UTF-16 with a byte order mark state their cause") {
    val unsupported = fresh("p15-unsupported")
    val input =
      write(
        unsupported,
        "in.xml",
        """<?xml version="1.0" encoding="NO-SUCH-CHARSET"?>""" + dblp(art("a"))
      )
    val message = failure(j01(unsupported, input))
    assert(message.contains("NO-SUCH-CHARSET"), message)

    val bom = fresh("p15-bom")
    val path = bom.resolve("in.xml")
    Files.write(path, Array(0xff.toByte, 0xfe.toByte) ++ dblp(art("a")).getBytes(UTF_16LE))
    val bomMessage = failure(j01(bom, path))
    assert(bomMessage.contains("UTF-16"), bomMessage)
  }

  test("P16 the declared encoding wins over the option and a byte order mark, at every split") {
    val base = fresh("p16")
    val latin = write(
      base,
      "latin.xml",
      """<?xml version="1.0" encoding="ISO-8859-1"?>""" + dblp(art("a", title = "José.")),
      ISO_8859_1
    )
    val r = j01(base, latin, extra = Seq("--dblp-encoding", "UTF-8"))
    assertEquals(Out.works(r).map(_.title), Vector("José."))
    val bomBase = fresh("p16-bom")
    val bom = bomBase.resolve("in.xml")
    Files.write(
      bom,
      Array(0xef.toByte, 0xbb.toByte, 0xbf.toByte) ++
        dblp(art("a", title = "José."), art("b", title = "木.")).getBytes(UTF_8)
    )
    val whole = j01(bomBase, bom)
    assertEquals(
      Out.works(whole).map(w => w.sourceWorkKey -> w.title).toMap,
      Map("a" -> "José.", "b" -> "木.")
    )
    val splitBase = fresh("p16-split")
    val split = j01(splitBase, bom, configuration = Some(splitting(splitBase, 7L)))
    assertEquals(Out.logicalView(Seq(split)), Out.logicalView(Seq(whole)))
  }

  // ---- Bounded line reader ---------------------------------------------------------------------

  private def capped(base: Path, bytes: Int) =
    val c = conf(base)
    c.setInt(ConfKeys.MaxLineBytes, bytes)
    c

  test(
    "P17 the first line of a UTF-8 file with a byte order mark is read, as Hadoop's reader does"
  ) {
    val base = fresh("p17")
    val input = base.resolve("in.jsonl")
    Files.write(
      input,
      Array(0xef.toByte, 0xbb.toByte, 0xbf.toByte) ++
        (line("W1") + "\n" + line("W2") + "\n").getBytes(UTF_8)
    )
    val r = j02(base, "openalex", input)
    assertEquals(Out.rejects(r).map(_.reason), Vector.empty)
    assertEquals(keysKept(r), Set("W1", "W2"))
  }

  test("P18 a line one byte under the cap is kept, and at and past the cap it is too large") {
    val cap = 200
    def sized(id: String, total: Int): String =
      val empty = line(id, "")
      line(id, "x" * (total - empty.length))
    val under = sized("W1", cap - 1)
    val at = sized("W2", cap)
    val over = sized("W3", cap + 1)
    val base = fresh("p18")
    val input =
      write(base, "in.jsonl", Seq(line("W0"), under, at, over, line("W9")).mkString("\n") + "\n")
    val r = j02(base, "openalex", input, configuration = Some(capped(base, cap)))
    assertEquals(Out.scholar(r, Counters.Input), 5L)
    assertEquals(keysKept(r), Set("W0", "W1", "W9"))
    assertEquals(Out.rejects(r).map(_.reason), Vector.fill(2)("record-too-large"))
    assertEquals(Out.rejects(r).map(_.raw.length).distinct, Vector(cap), "cut at the cap")
    val offsets = Out.rejects(r).map(_.sourceOffset).sorted
    val bytes = Files.readAllBytes(input)
    offsets.foreach(o => assertEquals(bytes(o.toInt).toChar, '{', s"offset $o starts a line"))
  }

  test("P19 a line cut inside a multibyte character is rejected and its neighbours survive") {
    val cap = 100
    val prefix = """{"id":"W1","title":""""
    val text = prefix + "木" * 60 + """","publication_year":2020}"""
    val base = fresh("p19")
    val input =
      write(base, "in.jsonl", Seq(line("W0"), text, line("W2")).mkString("\n") + "\n", UTF_8)
    val r = j02(base, "openalex", input, configuration = Some(capped(base, cap)))
    assertEquals(keysKept(r), Set("W0", "W2"))
    assertEquals(Out.rejects(r).map(_.reason), Vector("record-too-large"))
  }

  test("P20 line splits at every byte keep each line once: CRLF, blanks, and no final newline") {
    val text = line("W1") + "\r\n\n" + line("W2") + "\r\n" + line("W3") + "\n\n" + line("W4")
    val input = write(fresh("p20-input"), "in.jsonl", text, UTF_8)
    val whole = j02(fresh("p20-whole"), "openalex", input)
    assertEquals(keysKept(whole), Set("W1", "W2", "W3", "W4"))
    assertEquals(Out.scholar(whole, Counters.Input), 6L, "four records and two blank lines")
    assertEquals(Out.reasonCount(whole, "malformed-json"), 2L)
    val splitBase = fresh("p20-split")
    val split =
      j02(
        splitBase,
        "openalex",
        input,
        configuration = Some(splitting(splitBase, 1L, sortMb = 1))
      )
    assertEquals(Out.logicalView(Seq(split)), Out.logicalView(Seq(whole)))
  }

  test("P21 a gzip JSON Lines file, and an empty one, read through the line reader") {
    val base = fresh("p21")
    val zipped = base.resolve("in.jsonl.gz")
    Using.resource(new GZIPOutputStream(Files.newOutputStream(zipped))) { out =>
      out.write((line("W1") + "\n" + line("W2") + "\n").getBytes(UTF_8))
    }
    val r = j02(base, "openalex", zipped)
    assertEquals(keysKept(r), Set("W1", "W2"))
    assertEquals(Out.scholar(r, Counters.Input), 2L)
    val emptyBase = fresh("p21-empty")
    val empty = j02(emptyBase, "openalex", write(emptyBase, "in.jsonl", ""))
    assertEquals(Out.scholar(empty, Counters.Input), 0L)
  }

  test(
    "P22 a source line that fits the cap, with a team line that does not, is never silently lost"
  ) {
    val base = fresh("p22")
    val authors = (1 to 120)
      .map(i => s"""{"author":{"display_name":"A$i B$i"}}""")
      .mkString(",")
    val source =
      s"""{"id":"W1","title":"T","publication_year":2020,"authorships":[$authors]}"""
    val input = write(base, "in.jsonl", source + "\n", UTF_8)
    val c = conf(base)
    c.setInt(ConfKeys.MaxLineBytes, 8000)
    assert(source.length < 8000)
    // A crash here fails the test: the chain has to finish, reporting the line it could not read.
    val result = chain(base, Map("openalex" -> Seq(input)), configuration = Some(c))
    assertInvariants(result.results)

    val j07 = result("J07-PublicationTeam")
    val team = Out.lines(j07, Outputs.Teams)
    assertEquals(team.size, 1, "J07 wrote the whole team")
    assert(team.head.getBytes(UTF_8).length >= 8000, "the fixture must pass the cap")
    assertEquals(Out.scholar(j07, Counters.Rejected), 0L)

    // J08 reads the team line cut at the cap, so it fails the contract and is rejected there.
    val j08 = result("J08-CoauthorPairExpansion")
    assertEquals(Out.scholar(j08, Counters.Input), 1L)
    assertEquals(Out.scholar(j08, Counters.Accepted), 0L)
    assertEquals(Out.scholar(j08, Counters.Rejected), 1L, "the cut team line is reported")
    assertEquals(Out.scholar(j08, Counters.SchemaFailure), 1L)
    assertEquals(Out.scholar(j08, Counters.EmittedPair), 0L)
    val rejected = Out.rejects(j08)
    assertEquals(rejected.map(r => (r.scope, r.reason)), Vector(("record", "schema-failure")))
    assertEquals(rejected.head.raw.length, 8000, "the reject holds the line as it was cut")
    assert(team.head.startsWith(rejected.head.raw), "and it is the start of the team line")
    assert(!j08.has(Outputs.Pairs))

    // J09 reads the same cut line, reports it the same way, and exports everything else.
    val j09 = result("J09-GraphCandidateExport")
    assertEquals(Out.scholar(j09, Counters.Rejected), 1L)
    assertEquals(Out.reasonCount(j09, "schema-failure"), 1L)
    assertEquals(Out.lines(j09, "team"), Vector.empty)
    assertEquals(Out.lines(j09, "author-mention").size, 120)
    assertEquals(Out.lines(j09, "work").size, 1)
  }

  // ---- Attributes holding control characters -----------------------------------------------------

  test("P23 NUL in every attribute value costs that value, and the chain finishes") {
    val base = fresh("p23")
    val oa = write(
      base,
      "o.jsonl",
      """{"id":"W1","title":"T","publication_year":2020,"type":"a\u0000b","ids":{"mag":"1\u00002","pmid":"\u0000"},""" +
        """"primary_location":{"landing_page_url":"http://x/\u0000","source":{"id":"S1","display_name":"V\u0000","issn_l":"\u0000"}},""" +
        """"authorships":[{"author":{"display_name":"A\u0000B"},"raw_affiliation_strings":["U\u0000V"]}],""" +
        """"abstract_inverted_index":{"a\u0000b":[0]}}""" + "\n",
      UTF_8
    )
    val cr = write(
      base,
      "c.jsonl",
      """{"DOI":"10.1000/a","title":["T"],"issued":{"date-parts":[[2020]]},"publisher":"P\u0000","URL":"\u0000","ISSN":["\u0000"],"container-title":["C\u0000"]}""" + "\n",
      UTF_8
    )
    val ror = write(
      base,
      "r.jsonl",
      """{"id":"03yrm5c26","status":"a\u0000","names":[{"value":"X\u0000","types":["ror_display"]},{"value":"Y\u0000","types":["alias"]}],"external_ids":[{"type":"grid","all":["\u0000"]}]}""" + "\n",
      UTF_8
    )
    val oc = write(
      base,
      "oc.jsonl",
      """{"oci":"1","citing":"omid:br/\u00001","cited":"omid:br/2","creation":"\u0000"}""" + "\n",
      UTF_8
    )
    val c = chain(
      base,
      Map(
        "openalex" -> Seq(oa),
        "crossref" -> Seq(cr),
        "ror" -> Seq(ror),
        "opencitations" -> Seq(oc)
      )
    )
    assertInvariants(c.results)
    assert(c.find("J09-GraphCandidateExport").nonEmpty)
    assertEquals(Out.works(c("J02-SourceNormalize", "openalex")).size, 1)
  }

  // ---- Paths -----------------------------------------------------------------------------------

  test("P24 input names with '#', '%20', '+', and non-ASCII letters run through the whole chain") {
    Seq("a#b.xml", "a%20b.xml", "a+b.xml", "木é.xml").foreach { name =>
      val base = fresh("p24")
      val input = write(base, name, dblp(art("x")))
      val c = chain(base, Map("dblp" -> Seq(input)))
      assertInvariants(c.results)
      val r = c("J01-DblpExtract")
      assertEquals(keysKept(r), Set("x"), name)
    }
  }

  test("P25 an entity declared in one file does not apply to another file of the same job") {
    val base = fresh("p25")
    val a = write(
      base,
      "a.xml",
      """<!DOCTYPE dblp [<!ENTITY v "Declared">]>""" +
        dblp("""<article key="a"><title>&v;</title><year>2020</year></article>""")
    )
    val b =
      write(
        base,
        "b.xml",
        dblp("""<article key="b"><title>&v;</title><year>2020</year></article>""")
      )
    val c = chain(base, Map("dblp" -> Seq(a, b)))
    val r = c("J01-DblpExtract")
    assertEquals(keysKept(r), Set("a"))
    assertEquals(Out.rejects(r).map(_.reason), Vector("undefined-entity"))
  }

  // ---- Two-phase J01 and J02, and input ending inside markup ------------------------------------

  test("P31 two Hadoop jobs read as one result: one sidecar, merged counters, no working files") {
    val base = fresh("p31")
    val xml = dblp(
      art("a", tag = "inproceedings", extra = "<booktitle>Shared Venue</booktitle>"),
      art("b", tag = "inproceedings", extra = "<booktitle>Shared Venue</booktitle>"),
      art("bad", title = "?!")
    )
    val c = chain(base, Map("dblp" -> Seq(write(base, "in.xml", xml))))
    assertInvariants(c.results)
    val r = c("J01-DblpExtract")
    assertEquals(c.results.count(_.stage == "J01-DblpExtract"), 1)
    assertEquals(Out.scholar(r, Counters.Input), 3L, "the second phase adds no INPUT")
    assertEquals(Out.counter(r, "hadoop.task", "MAP_INPUT_RECORDS"), 3L, "the first phase's count")
    assertEquals(detail(r, "ENRICHMENT_CONSOLIDATED"), 1L)
    val venues = Out.decoded[Venue](r, Outputs.Venues)
    assertEquals(venues.map(_.name), Vector("Shared Venue"))
    assertEquals(venues.map(_.provenance.inputRecordCount), Vector(2L))
    val left = Using
      .resource(Files.list(Out.dir(r, "")))(_.iterator.asScala.toVector)
      .map(_.getFileName.toString)
      .toSet
    assertEquals(
      left.intersect(Set(Outputs.EnrichmentPending, "_consolidate", TaskFailures.Dir)),
      Set.empty[String],
      "no working file is left in finished output"
    )
    assert(left.contains(Outputs.Venues), left.toString)
    assert(!r.outputs.contains(Outputs.EnrichmentPending), r.outputs.toString)
  }

  test(
    "P32 through a job: a partial tag sets the counter; a whole name or attributes is truncated"
  ) {
    val body = dblp(art("a")).stripSuffix("</dblp>\n")
    Seq("<artic", "<", "<!-- cut", "<?cut").foreach { tail =>
      val r = job("p32-markup", body + tail)
      assertEquals(Out.scholar(r, Counters.Input), 1L, tail)
      assertEquals(detail(r, Ended), 1L, tail)
      assertEquals(Out.rejects(r), Vector.empty, tail)
    }
    Seq("<article", "<article ", """<article key="b""", "<foo bar").foreach { tail =>
      val r = job("p32-record", body + tail)
      assertEquals(Out.scholar(r, Counters.Input), 2L, tail)
      assertEquals(Out.rejects(r).map(_.reason), Vector("truncated-record"), tail)
      assertEquals(detail(r, Ended), 0L, tail)
      assertEquals(keysKept(r), Set("a"), tail)
    }
    val complete = job("p32-complete", dblp(art("a")))
    assertEquals(detail(complete, Ended), 0L, "a whole file sets nothing")
  }

  // ---- Reuse -----------------------------------------------------------------------------------

  private val Clean = Seq("--git-dirty", "false")

  private def partOf(r: JobResult, output: String): Path =
    Using.resource(Files.list(Out.dir(r, output))) { s =>
      s.iterator.asScala
        .filter(_.getFileName.toString.startsWith("part-"))
        .filter(p => Files.size(p) > 0)
        .toVector
        .sortBy(_.toString)
        .head
    }

  private def cleanChain(name: String): (Path, Map[String, Seq[Path]], Chain) =
    val base = fresh(name)
    val xml =
      dblp(
        art("a", authors = Seq("A B", "C D")),
        """<article key="bad"><title>Wrong</titel></article>"""
      )
    val inputs = Map("dblp" -> Seq(write(base, "in.xml", xml)))
    (base, inputs, chain(base, inputs, extra = Clean))

  test("P26 on a clean tree, a rerun over intact output reuses every job") {
    val (base, inputs, first) = cleanChain("p26")
    val again = chain(base, inputs, extra = Clean)
    assert(again.results.forall(_.reused))
    assertEquals(again.results.map(_.provenance), first.results.map(_.provenance))
  }

  test("P27 a rerun refuses an upstream output with a part file deleted") {
    val (base, inputs, first) = cleanChain("p27")
    Files.delete(partOf(first("J01-DblpExtract"), Outputs.Works))
    val message = failure(chain(base, inputs, extra = Clean))
    assert(message.contains("part files"), message)
  }

  test("P28 a rerun does not reuse a final output whose part file was deleted") {
    val (base, inputs, first) = cleanChain("p28")
    val j09 = first("J09-GraphCandidateExport")
    Files.delete(partOf(j09, "work"))
    val message = failure(chain(base, inputs, extra = Clean))
    assert(message.contains(s"${Out.dir(j09, "work")}: holds 0 part files and 0 bytes"), message)
    assert(message.contains("which its sidecar does not state"), message)
  }

  test("P29 a rerun does not reuse a job whose rejected file was deleted") {
    val (base, inputs, first) = cleanChain("p29")
    val j01Result = first("J01-DblpExtract")
    Files.delete(partOf(j01Result, Outputs.RejectedDir))
    val message = failure(chain(base, inputs, extra = Clean))
    assert(
      message.contains(
        s"${Out.dir(j01Result, Outputs.RejectedDir)}: holds 0 part files and 0 bytes"
      ),
      message
    )
    assert(message.contains("which its sidecar does not state"), message)
  }

  // README, "Chain safety": bytes and file count are compared, not content.
  test("P30 accepted limit: a same-size edit in an upstream part file passes and is reused") {
    val (base, inputs, first) = cleanChain("p30")
    val part = partOf(first("J01-DblpExtract"), Outputs.Works)
    val bytes = Files.readAllBytes(part)
    val at = new String(bytes, ISO_8859_1).indexOf("A Title.")
    assert(at >= 0, "the fixture's title is in the part file")
    bytes(at) = 'B'.toByte
    Files.write(part, bytes)
    val again = chain(base, inputs, extra = Clean)
    assert(again.results.forall(_.reused), again.results.map(r => r.stage -> r.reused).toString)
    assertEquals(again.results.map(_.provenance), first.results.map(_.provenance))
    assert(
      Out.lines(again("J01-DblpExtract"), Outputs.Works).exists(_.contains("B Title.")),
      "the edited line is what a reader of the reused output now gets"
    )
  }
